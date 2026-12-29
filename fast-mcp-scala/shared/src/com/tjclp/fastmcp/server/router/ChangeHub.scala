package com.tjclp.fastmcp.server.router

import zio.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.{ErrorCodes, McpEvents}
import com.tjclp.fastmcp.core.wire.{NotificationMethods, ServerCapabilities}
import com.tjclp.fastmcp.jsonrpc.{JsonRpcMessage, McpError}
import com.tjclp.fastmcp.server.{ChangeNotificationSettings, McpServerSettings}

/** The change notifications of one server: who is listening ([[registry]]), which notifications the
  * server's settings turned on, and what each topic looks like on the wire.
  *
  * Owned by the `McpServer` and handed to every router it builds, so a publisher that holds the
  * server reaches the clients of whichever transport is running.
  *
  * Two delivery paths, one per protocol era:
  *   - MCP 2026-07-28: a `subscriptions/listen` request opens a [[Listener]] for the filters the
  *     server acknowledged, and its handler writes each notification on that request's stream with
  *     the subscription id in `_meta` (`Builtins.subscriptionsListen`);
  *   - earlier revisions: a session that has an out-of-request channel (stdio, a durable legacy
  *     streamable-HTTP session on a backend with a GET stream) is attached once it has sent
  *     `notifications/initialized`, and gets the notification on that channel
  *     ([[Session.sendOutOfRequest]]) — never on the reply stream of some request.
  */
private[fastmcp] final class ChangeHub(serverSettings: McpServerSettings):

  val settings: ChangeNotificationSettings = serverSettings.changeNotifications

  val registry: ListenerRegistry =
    new ListenerRegistry(settings.maxListeners, settings.maxListenersPerClient)

  // A list-changed notification is published only when its flag is on: no listener was
  // acknowledged for it otherwise, and a legacy client was not told to expect it.
  def toolsListChanged: UIO[Unit] =
    if settings.tools then registry.publish(Topic.ToolsList) else ZIO.unit

  def promptsListChanged: UIO[Unit] =
    if settings.prompts then registry.publish(Topic.PromptsList) else ZIO.unit

  def resourcesListChanged: UIO[Unit] =
    if settings.resources then registry.publish(Topic.ResourcesList) else ZIO.unit

  /** Whether the server told its clients that its event types may change
    * (`McpServerSettings.events.listChanged`). MCP 2026-07-28 only, like the Events extension.
    */
  val eventsListEnabled: Boolean = serverSettings.events.listChanged

  def eventsListChanged: UIO[Unit] =
    if eventsListEnabled then registry.publish(Topic.EventsList) else ZIO.unit

  /** Reaches the listeners acknowledged for `uri` and the legacy sessions subscribed to it; there
    * are none unless `resourceSubscriptions` or the legacy `resourcesSubscribe` is on.
    */
  def resourceUpdated(uri: String): UIO[Unit] = registry.publish(Topic.resource(uri))

  /** Reaches the listeners acknowledged for that task id. */
  def taskChanged(taskId: String): UIO[Unit] = registry.publish(Topic.task(taskId))

  // ---- legacy sessions ----

  private val legacyDelivery: Boolean =
    settings.anyListChanged || settings.resourceSubscriptions || serverSettings.resourcesSubscribe

  /** Attach a legacy session so that it receives change notifications on its out-of-request
    * channel. Nothing is attached when the server publishes nothing, or when the session has no
    * such channel (Bun HTTP, the legacy stateless adapter): a notification for it would be
    * discarded by [[Session.send]] anyway. Idempotent; the entry leaves with the session
    * (`terminate`: DELETE, idle or cap eviction) or with its channel (stdin EOF).
    */
  def attachLegacy(session: Session): UIO[Unit] =
    if !legacyDelivery || session.outboundCapacity <= 0 then ZIO.unit
    else
      val detach = registry.detach(session)
      // The two hooks are registered by the call that attached, once: a client may repeat
      // `notifications/initialized` as often as it likes. One uninterruptible step: a client that
      // disconnects interrupts this fiber, and an entry without its hooks would never be removed.
      registry
        .attach(session, legacyAccepts(session), deliverLegacy(session))
        .flatMap { attached =>
          if attached then
            session.addFinalizer(ChangeHub.FinalizerKey)(detach) *> session.onOutboundClosed(detach)
          else ZIO.unit
        }
        .uninterruptible

  private def legacyAccepts(session: Session)(topic: Topic): UIO[Boolean] =
    topic match
      case Topic.ToolsList => ZIO.succeed(settings.tools)
      case Topic.PromptsList => ZIO.succeed(settings.prompts)
      case Topic.ResourcesList => ZIO.succeed(settings.resources)
      case other =>
        Topic.resourceUri(other) match
          case Some(uri) => session.isSubscribed(uri)
          // `notifications/tasks` and `notifications/events/list_changed` belong to 2026-07-28
          // extensions.
          case None => ZIO.succeed(false)

  private def deliverLegacy(session: Session)(topics: Chunk[Topic]): UIO[Unit] =
    ZIO.foreachDiscard(topics) { topic =>
      // Asked again at delivery: a URI unsubscribed while its update was pending is not sent.
      legacyAccepts(session)(topic).flatMap { wanted =>
        ChangeHub.notification(topic, None) match
          case Some(message) if wanted => session.sendOutOfRequest(message)
          case _ => ZIO.unit
      }
    }

  /** The capabilities `initialize` tells `session`. A legacy session without an out-of-request
    * channel cannot be sent a change notification, so it is not told to expect one: `listChanged`
    * is left out. `resources.subscribe` is left out there too, unless the older
    * `resourcesSubscribe` setting asked for it — that one has always been advertised on every
    * transport, and stays byte for byte what it was.
    */
  def legacyCapabilities(capabilities: ServerCapabilities, session: Session): ServerCapabilities =
    if session.outboundCapacity > 0 || !(settings.anyListChanged || settings.resourceSubscriptions)
    then capabilities
    else
      capabilities.copy(
        tools = capabilities.tools.map(_.copy(listChanged = None)),
        prompts = capabilities.prompts.map(_.copy(listChanged = None)),
        resources = capabilities.resources.map(r =>
          r.copy(
            listChanged = None,
            subscribe = r.subscribe.filter(_ => serverSettings.resourcesSubscribe)
          )
        )
      )

private[fastmcp] object ChangeHub:

  private val FinalizerKey = "change-notifications"

  /** The `_meta` key every message of a `subscriptions/listen` stream carries. */
  val SubscriptionIdKey: String = "io.modelcontextprotocol/subscriptionId"

  def subscriptionMeta(subscriptionId: Json): Json =
    Json.Obj(SubscriptionIdKey -> subscriptionId)

  /** The notification of a list or resource topic. `subscriptionId` is `Some` on a
    * `subscriptions/listen` stream (`params._meta` names the subscription) and `None` on a legacy
    * session, where a list-changed notification has no params at all. `None` for a topic that is
    * rendered elsewhere (a task).
    */
  def notification(topic: Topic, subscriptionId: Option[Json]): Option[JsonRpcMessage] =
    val meta = subscriptionId.map(id => "_meta" -> subscriptionMeta(id)).toList
    def listChanged(method: String): JsonRpcMessage =
      JsonRpcMessage.Notification(method, Option.when(meta.nonEmpty)(Json.Obj(meta*)))
    topic match
      case Topic.ToolsList => Some(listChanged(NotificationMethods.ToolsListChanged))
      case Topic.PromptsList => Some(listChanged(NotificationMethods.PromptsListChanged))
      case Topic.ResourcesList => Some(listChanged(NotificationMethods.ResourcesListChanged))
      case Topic.EventsList => Some(listChanged(McpEvents.NotificationListChanged))
      case other =>
        Topic.resourceUri(other).map { uri =>
          JsonRpcMessage.Notification(
            NotificationMethods.ResourcesUpdated,
            Some(Json.Obj((meta :+ ("uri" -> Json.Str(uri)))*))
          )
        }

  /** The result of a `subscriptions/listen` the server ended: nothing but the subscription id (the
    * router adds `resultType: "complete"`).
    */
  private[fastmcp] def closure(subscriptionId: Json): Json =
    Json.Obj("_meta" -> subscriptionMeta(subscriptionId))

  private[fastmcp] def listenerRefused(refusal: ListenerRegistry.Refusal): McpError =
    val detail = refusal match
      case ListenerRegistry.Refusal.ServerFull(max) =>
        s"the server already serves $max subscriptions (changeNotifications.maxListeners)"
      case ListenerRegistry.Refusal.ClientFull(max) =>
        s"this client already holds $max subscriptions (changeNotifications.maxListenersPerClient)"
    McpError(ErrorCodes.CapacityExceeded, s"subscriptions/listen: $detail")
