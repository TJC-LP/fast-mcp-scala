package com.tjclp.fastmcp
package server

import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.codec.JsonLimits
import com.tjclp.fastmcp.core.{
  JsonSchemaValidator,
  LoggingLevel,
  LoggingMessageNotificationParams,
  McpApps,
  ProgressToken
}
import com.tjclp.fastmcp.core.wire.{
  ClientCapabilities,
  CreateMessageRequestParams,
  CreateMessageResult,
  ElicitRequestParams,
  ElicitRequestUrlParams,
  ElicitResult,
  Implementation,
  ListRootsResult,
  NotificationMethods,
  ProgressNotificationParams
}
import com.tjclp.fastmcp.jsonrpc.{JsonFields, JsonRpcMessage, McpError}
import com.tjclp.fastmcp.server.router.{
  ChangeHub,
  ExtensionSupport,
  RequestHeaders,
  Session,
  TaskHandoff
}

/** Platform-independent MCP request context handed to handlers as `Option[McpContext]`.
  *
  * In the native core there is no per-platform subclass: the context simply carries the request's
  * [[Session]], through which a handler can read the connection id and push server→client messages
  * (log notifications, progress) over the session's outbound channel. The transport drains that
  * channel to the wire.
  */
open class McpContext private[fastmcp] (
    private[fastmcp] val session: Option[Session] = None,
    private val clientInfoSnapshot: Option[Implementation] = None,
    private val clientCapabilitiesSnapshot: Option[ClientCapabilities] = None,
    private val requestMeta: Option[Map[String, Json]] = None,
    private val requestStateSnapshot: Option[String] = None,
    private val requestHeaders: Map[String, String] = Map.empty,
    private val changeHub: Option[ChangeHub] = None,
    private val principalSnapshot: Option[String] = None
):

  /** Who is calling, as `WebhookSettings` identifies the caller. Set for the sources of event types
    * on a server with webhooks, and `None` everywhere else. For a webhook subscription it is all
    * the context has: the source runs outside of any request.
    */
  def principal: Option[String] = principalSnapshot

  private[fastmcp] def withPrincipal(principal: Option[String]): McpContext =
    new McpContext(
      session,
      clientInfoSnapshot,
      clientCapabilitiesSnapshot,
      requestMeta,
      requestStateSnapshot,
      requestHeaders,
      changeHub,
      principal
    )

  /** Tell the clients that are listening for it that the resource `uri` changed
    * (`notifications/resources/updated`): the same as `McpServer.notifyResourceUpdated`, for a
    * handler that does not hold the server (an `McpServerApp`). Returns at once; it never waits for
    * a client. Does nothing on a context that is not bound to a server (`McpContext.empty`).
    */
  def notifyResourceUpdated(uri: String): UIO[Unit] =
    changeHub.fold(ZIO.unit)(_.resourceUpdated(uri))

  /** `notifications/tools/list_changed`, as `McpServer.notifyToolsListChanged`. */
  def notifyToolsListChanged: UIO[Unit] = changeHub.fold(ZIO.unit)(_.toolsListChanged)

  /** `notifications/prompts/list_changed`, as `McpServer.notifyPromptsListChanged`. */
  def notifyPromptsListChanged: UIO[Unit] = changeHub.fold(ZIO.unit)(_.promptsListChanged)

  /** `notifications/resources/list_changed`, as `McpServer.notifyResourcesListChanged`. */
  def notifyResourcesListChanged: UIO[Unit] = changeHub.fold(ZIO.unit)(_.resourcesListChanged)

  /** `notifications/events/list_changed`, as `McpServer.notifyEventsListChanged`. */
  def notifyEventsListChanged: UIO[Unit] = changeHub.fold(ZIO.unit)(_.eventsListChanged)

  /** The legacy connection/session id, or a stand-in: the ephemeral request id used by the modern
    * transport, `"stateless"` on the legacy stateless adapter, `"stdio"` on stdio. Use
    * [[protocolSessionId]] for "the protocol session, if there is one".
    *
    * A protocol session id is a credential: see [[protocolSessionId]] before you log it.
    */
  def sessionId: Option[String] = session.map(_.sessionId)

  /** The MCP protocol session this request belongs to: the value of `Mcp-Session-Id` on a durable
    * legacy (pre-2026-07-28) streamable-HTTP session. `None` for a 2026-07-28 request, for legacy
    * stateless mode and for stdio — none of which has a protocol session, whatever [[sessionId]]
    * returns for them.
    *
    * A live session id is a bearer credential: whoever presents it can use the session, read and
    * cancel its tasks, answer its pending requests and end it. Do not write it to a log and do not
    * return it from a tool. On a server that several users share,
    * `McpServerSettings.sessionPrincipal` ties a session to the caller that opened it.
    */
  def protocolSessionId: Option[String] = session.filter(_.isProtocolSession).map(_.sessionId)

  /** The HTTP request headers the server allow-listed in `McpServerSettings.contextHeaders`, keyed
    * by lower-cased name. Empty unless the server lists names, and always empty on stdio.
    *
    * The values are those of the HTTP request that carried this call — read per request, so a
    * header that changes between two calls of one legacy session is seen with its new value. A
    * header sent more than once appears as its `", "`-joined value. A task keeps the headers of the
    * request that created it.
    *
    * These are whatever the peer sent. They are trustworthy only when a proxy in front of the
    * server sets or strips them; a client that reaches the server directly can send any header.
    */
  def headers: Map[String, String] = requestHeaders

  /** One allow-listed request header, matched case-insensitively. See [[headers]]. */
  def header(name: String): Option[String] =
    if requestHeaders.isEmpty then None
    else requestHeaders.get(RequestHeaders.normaliseName(name))

  /** The client's declared identity from per-request metadata or legacy `initialize`, if known. */
  def getClientInfo: Option[Implementation] = clientInfoSnapshot

  /** The client's per-request capabilities, or the legacy initialized capabilities, if known. */
  def getClientCapabilities: Option[ClientCapabilities] = clientCapabilitiesSnapshot

  /** The settings object the client declared for the extension `id`
    * (`capabilities.extensions[id]`), exactly as it sent it: from the request's own capabilities on
    * 2026-07-28, from the capabilities negotiated at `initialize` on a legacy session. `None` when
    * the client did not declare the extension, or when nothing is known about the client.
    *
    * This reads the declaration only. Whether the client's `revision` is the one a registered
    * extension implements is [[McpExtension.enabledFor]].
    */
  def clientExtension(id: String): Option[Json] =
    clientCapabilitiesSnapshot.flatMap(_.extensions).flatMap(_.get(id))

  /** Whether the client declared the extension `id`; see [[clientExtension]]. */
  def clientDeclaresExtension(id: String): Boolean = clientExtension(id).isDefined

  /** The content types the client said it renders as MCP Apps UI: `mimeTypes` of its
    * `io.modelcontextprotocol/ui` declaration. `None` when the client did not declare the extension
    * (or declared a `revision`, which the stable extension does not have: SEP-3392, the rule of
    * [[McpExtension.enabledFor]]); `Some(Nil)` when it declared it without a usable `mimeTypes`.
    * Entries that are not strings are skipped.
    */
  def clientUiMimeTypes: Option[List[String]] =
    if !ExtensionSupport.enabled(clientCapabilitiesSnapshot, McpApps.ExtensionId, None) then None
    else
      Some(
        clientExtension(McpApps.ExtensionId)
          .flatMap(JsonFields.get(_, "mimeTypes"))
          .collect { case Json.Arr(items) =>
            items.collect { case Json.Str(value) => value }.toList
          }
          .getOrElse(Nil)
      )

  /** Whether the client renders MCP Apps UI resources: it declared `io.modelcontextprotocol/ui`
    * with `text/html;profile=mcp-app` among its `mimeTypes`. A tool reads it to choose between a
    * result meant for its view and a text-only one.
    */
  def clientSupportsUi: Boolean = clientUiMimeTypes.exists(_.contains(McpApps.MimeType))

  /** The request's complete `_meta` object. This preserves extension fields and the W3C
    * `traceparent`, `tracestate`, and `baggage` propagation keys defined by MCP 2026-07-28.
    */
  def getRequestMeta: Map[String, Json] = requestMeta.getOrElse(Map.empty)

  /** Read one request metadata value without interpreting extension-owned content. */
  def requestMetadata(key: String): Option[Json] = getRequestMeta.get(key)

  /** Opaque state returned with an earlier `input_required` result and echoed on this retry. */
  def getRequestState: Option[String] = requestStateSnapshot

  /** The request's `_meta.progressToken`, if the client supplied one on this request. Echo it back
    * via [[sendProgress]] so the client correlates progress notifications to its originating call;
    * the client drops progress whose token doesn't match what it sent.
    */
  def progressToken: Option[ProgressToken] =
    requestMeta.flatMap(_.get("progressToken")).flatMap(_.as[ProgressToken].toOption)

  /** Emit a `notifications/message` log to the client, honoring the request's modern `_meta` log
    * level or the legacy `logging/setLevel` threshold. Modern requests without an explicit level
    * never receive log notifications. Inside a 2026-07-28 task body this is a no-op on every
    * transport: the Tasks extension does not support log notifications on tasks.
    */
  def sendLogMessage(
      level: LoggingLevel,
      data: Json,
      logger: Option[String] = None
  ): UIO[Unit] =
    session match
      case None => ZIO.unit
      case Some(s) =>
        ZIO.unlessZIODiscard(TaskHandoff.isBearerTaskBody)(s.currentRequestContext.flatMap {
          case Some(context) =>
            context.logLevel match
              case None => ZIO.unit
              case Some(min) if level.severity < min.severity => ZIO.unit
              case Some(_) => emitLog(s, level, data, logger)
          case None =>
            s.logLevel.flatMap {
              case Some(min) if level.severity < min.severity => ZIO.unit
              case _ => emitLog(s, level, data, logger)
            }
        })

  private def emitLog(
      session: Session,
      level: LoggingLevel,
      data: Json,
      logger: Option[String]
  ): UIO[Unit] =
    val params = LoggingMessageNotificationParams(level, data, logger)
    session.send(
      JsonRpcMessage.Notification(NotificationMethods.Message, params.toJsonAST.toOption)
    )

  /** Emit a `notifications/progress` update for the given progress token. No-op without a session,
    * and inside a 2026-07-28 task body on every transport: the Tasks extension does not support
    * progress notifications on tasks.
    */
  def sendProgress(
      progressToken: ProgressToken,
      progress: Double,
      total: Option[Double] = None,
      message: Option[String] = None
  ): UIO[Unit] =
    session match
      case None => ZIO.unit
      case Some(s) =>
        val params = ProgressNotificationParams(progressToken, progress, total, message)
        ZIO.unlessZIODiscard(TaskHandoff.isBearerTaskBody)(
          s.send(
            JsonRpcMessage.Notification(NotificationMethods.Progress, params.toJsonAST.toOption)
          )
        )

  // --- additional client input: modern MRTR, with legacy server-request fallback ---

  /** Request additional client input. Modern calls produce an `InputRequiredResult` and consume
    * `inputResponses` on a retry of the original request; legacy calls use a correlated
    * server-initiated request on a session-bearing transport.
    *
    * Modern keys are opaque to clients and derived from the request content (see
    * [[com.tjclp.fastmcp.server.router.Session.nextInputRequestKey]]) — the derivation assumes the
    * handler builds the same params on every replay, which holds for derived encoders and fixed
    * construction. N parallel questions cost N round trips: the dispatcher surfaces one
    * `input_required` per trip and `zipPar` interrupts siblings after the first failure; unanswered
    * siblings re-ask on the next replay.
    */
  def sendRequest(
      method: String,
      params: Option[Json],
      timeout: Duration = McpContext.DefaultRequestTimeout,
      requestState: Option[String] = None
  ): IO[McpError, Json] =
    session match
      case None =>
        ZIO.fail(
          McpError.internalError(
            "server-initiated requests require a session-bearing transport (stdio or streamable HTTP)"
          )
        )
      case Some(s) =>
        s.currentRequestContext.flatMap {
          case None => s.sendRequest(method, params, timeout)
          case Some(context) =>
            // Strip BEFORE key derivation so the key hashes exactly what the client sees.
            val modernParams =
              if method == "elicitation/create" then
                params.map {
                  case Json.Obj(fields) =>
                    Json.Obj(fields.filterNot(_._1 == "elicitationId")*)
                  case other => other
                }
              else params
            for
              key <- s.nextInputRequestKey(method, modernParams)
              result <- context.inputResponses.get(key) match
                case Some(response) => ZIO.succeed(response)
                case None =>
                  val request = Json.Obj(
                    "method" -> Json.Str(method),
                    "params" -> modernParams.getOrElse(Json.Obj())
                  )
                  ZIO.fail(McpError.inputRequired(key, request, requestState))
            yield result
        }

  /** `roots/list` — ask the client for its workspace roots. Requires the client to have declared
    * the `roots` capability.
    */
  def listRoots(
      timeout: Duration = McpContext.DefaultRequestTimeout
  ): IO[McpError, ListRootsResult] =
    requireCapability("roots", _.roots.isDefined) *>
      sendRequest("roots/list", None, timeout).flatMap(decodeResult[ListRootsResult]("roots/list"))

  /** `sampling/createMessage` — ask the client to sample its LLM. Requires the `sampling`
    * capability.
    */
  def createMessage(
      params: CreateMessageRequestParams,
      timeout: Duration = McpContext.DefaultRequestTimeout
  ): IO[McpError, CreateMessageResult] =
    requireCapability("sampling", _.sampling.isDefined) *>
      requireCapability(
        "sampling.tools",
        _.sampling.flatMap(_.tools).isDefined,
        Some(Json.Obj("sampling" -> Json.Obj("tools" -> Json.Obj()))),
        legacyCheck = Some(_.sampling.isDefined)
      ).when(params.tools.isDefined || params.toolChoice.isDefined).unit *>
      requireCapability(
        "sampling.context",
        _.sampling.flatMap(_.context).isDefined,
        Some(Json.Obj("sampling" -> Json.Obj("context" -> Json.Obj()))),
        legacyCheck = Some(_.sampling.isDefined)
      ).when(params.includeContext.exists(_ != "none")).unit *>
      sendRequest("sampling/createMessage", Some(encode(params)), timeout)
        .flatMap(decodeResult[CreateMessageResult]("sampling/createMessage"))

  /** `elicitation/create` (form mode) — ask the client to collect structured input from the user.
    * Requires the `elicitation` capability.
    *
    * The answer is checked before it is returned, whichever way it arrives (the reply on a legacy
    * session, `inputResponses` on a 2026-07-28 retry, `tasks/update`): `action` is `accept`,
    * `decline` or `cancel`, and the `content` of an accepted answer conforms to `requestedSchema`.
    * Anything else fails the call as a malformed response. The check is the one of tool arguments
    * ([[core.JsonSchemaValidator]]) and covers the same keywords. `pattern`, `format` (`email`,
    * `uri`, `date`, ...), `multipleOf` and `uniqueItems` are NOT enforced: check those in the
    * handler. An answer read with [[sendRequest]] is not checked.
    */
  def elicit(
      params: ElicitRequestParams,
      timeout: Duration = McpContext.DefaultRequestTimeout
  ): IO[McpError, ElicitResult] =
    requireCapability("elicitation", _.elicitation.isDefined) *>
      sendRequest("elicitation/create", Some(encode(params)), timeout)
        .flatMap(elicitResult)
        .tap(answer =>
          malformedElicitation("the content does not conform to the requested schema")
            .when(answer.action == "accept" && !conforms(answer, params.requestedSchema))
        )

  /** `elicitation/create` URL mode. Modern MRTR omits the removed `elicitationId`; applications
    * that need cross-retry correlation carry an integrity-protected identifier in request state.
    * The optional field remains encoded only for the legacy adapter, which also keeps accepting a
    * bare `elicitation: {}` declaration (the `url` sub-capability is a 2026-07-28 shape). As for
    * [[elicit]], an `action` other than `accept`, `decline` and `cancel` fails the call.
    */
  def elicitUrl(
      params: ElicitRequestUrlParams,
      timeout: Duration = McpContext.DefaultRequestTimeout
  ): IO[McpError, ElicitResult] =
    requireCapability(
      "elicitation.url",
      _.elicitation.flatMap(_.url).isDefined,
      Some(Json.Obj("elicitation" -> Json.Obj("url" -> Json.Obj()))),
      legacyCheck = Some(_.elicitation.isDefined)
    ) *>
      sendRequest(
        "elicitation/create",
        Some(encode(params)),
        timeout,
        requestState = params.elicitationId
      )
        .flatMap(elicitResult)

  /** Hand the rest of this tool call over to a task (SEP-2663, "Composition with Multi Round-Trip
    * Requests"): the client gets a task handle as the reply to its request, and everything after
    * this call runs in the task.
    *
    * It is for a tool registered with `McpTool.withDeferredTask`. Such a tool starts each call as
    * an ordinary request, so what it asks its client before this call ([[elicit]],
    * [[createMessage]], [[listRoots]], [[sendRequest]]) is asked with an `input_required` result on
    * the request itself and no task exists yet. Calling this is what creates the task.
    *
    * Returns `true` when the handler is running as a task from here on, and `false` when the call
    * stays a request: the server has tasks off, the tool's task support is `forbidden`, the client
    * did not declare the tasks extension for a tool whose task support is `optional`, or the
    * session speaks 2025-11-25 and did not ask for a task. In a tool that was not registered with
    * `withDeferredTask` the task, if there is one, exists before the handler starts, and this only
    * reports it.
    *
    * The hand-off is a replay, like an MRTR retry: on the request this call ends the attempt, the
    * server creates the task, and the handler runs again from the start inside it with the same
    * arguments and `inputResponses` — the questions it asked are answered, this call returns
    * `true`, and the handler continues. So everything before this call runs once more in the task;
    * keep it to gathering input, and do the work that must happen once after it. Do not recover
    * from this call's failure (`catchAll`, `orElse`, `either`): on the request it is how the
    * hand-off is signalled.
    *
    * The failure can also be a real one: the task store refuses a task it has no room for
    * (`-32003`, or `-32602` for a request above `TaskSettings.maxRequestBytes`), and the client
    * gets that error.
    */
  def continueAsTask: IO[McpError, Boolean] = TaskHandoff.continue

  /** Fail unless the client declared the capability `check` looks for. The predicate is picked by
    * era first: 2026-07-28 sub-capability requirements must not retroactively break legacy clients
    * that declared only the base capability (pass the pre-2026 predicate as `legacyCheck`).
    * Failures are era-shaped too: -32021 with `requiredCapabilities` on the modern path, -32600 on
    * the legacy one. No session means legacy semantics (fixtures and direct in-process calls).
    */
  private def requireCapability(
      name: String,
      check: ClientCapabilities => Boolean,
      requiredCapabilities: Option[Json] = None,
      legacyCheck: Option[ClientCapabilities => Boolean] = None
  ): IO[McpError, Unit] =
    def evaluate(modern: Boolean): IO[McpError, Unit] =
      val effective = if modern then check else legacyCheck.getOrElse(check)
      if clientCapabilitiesSnapshot.exists(effective) then ZIO.unit
      else if modern then
        ZIO.fail(
          McpError.missingRequiredClientCapability(
            requiredCapabilities.getOrElse(Json.Obj(name -> Json.Obj()))
          )
        )
      else ZIO.fail(McpError.invalidRequest(s"client did not declare the '$name' capability"))

    session match
      case Some(s) => s.currentRequestContext.flatMap(ctx => evaluate(ctx.isDefined))
      case None => evaluate(modern = false)

  private def elicitResult(json: Json): IO[McpError, ElicitResult] =
    decodeResult[ElicitResult]("elicitation/create")(json).tap(answer =>
      malformedElicitation("the action is not accept, decline or cancel")
        .unless(McpContext.ElicitActions(answer.action))
    )

  private def conforms(answer: ElicitResult, schema: Json): Boolean =
    val content = Json.Obj(Chunk.fromIterable(answer.content.getOrElse(Map.empty)))
    !JsonLimits.repeatsMember(content) &&
    JsonSchemaValidator.compile(schema).validate(content).isEmpty

  private def malformedElicitation(problem: String): IO[McpError, Nothing] =
    ZIO.fail(McpError.internalError(s"elicitation/create: malformed response: $problem"))

  private def encode[A: JsonEncoder](a: A): Json = a.toJsonAST.getOrElse(Json.Obj())

  private def decodeResult[A: JsonDecoder](method: String)(json: Json): IO[McpError, A] =
    ZIO
      .fromEither(json.as[A])
      .mapError(e => McpError.internalError(s"$method: malformed response: $e"))

object McpContext:

  /** Default timeout for legacy server-initiated requests. Modern MRTR returns immediately.
    */
  val DefaultRequestTimeout: Duration = 60.seconds

  private val ElicitActions: Set[String] = Set("accept", "decline", "cancel")

  /** Default empty context — used by macros / direct calls when no session is available. */
  def empty: McpContext = new McpContext

  /** The context `McpServerSettings.sessionPrincipal` names a caller from: the allow-listed headers
    * of the HTTP request, and nothing else.
    */
  private[fastmcp] def forHeaders(requestHeaders: Map[String, String]): McpContext =
    new McpContext(requestHeaders = requestHeaders)

  /** The context of an event source that works for a webhook subscription. */
  private[fastmcp] def forPrincipal(
      principal: String,
      changeHub: Option[ChangeHub]
  ): McpContext =
    new McpContext(changeHub = changeHub, principalSnapshot = Some(principal))

  /** Context bound to a request's session (used by the built-in handlers). The client info /
    * capabilities are snapshotted so handlers can read them synchronously.
    */
  def withSession(
      session: Session,
      clientInfo: Option[Implementation] = None,
      clientCapabilities: Option[ClientCapabilities] = None,
      requestMeta: Option[Map[String, Json]] = None,
      requestState: Option[String] = None
  ): McpContext =
    new McpContext(Some(session), clientInfo, clientCapabilities, requestMeta, requestState)

  /** [[withSession]] plus the request's allow-listed HTTP headers (the built-in handlers' form). */
  private[fastmcp] def forRequest(
      session: Session,
      clientInfo: Option[Implementation],
      clientCapabilities: Option[ClientCapabilities],
      requestMeta: Option[Map[String, Json]],
      requestState: Option[String],
      requestHeaders: Map[String, String],
      changeHub: Option[ChangeHub] = None
  ): McpContext =
    new McpContext(
      Some(session),
      clientInfo,
      clientCapabilities,
      requestMeta,
      requestState,
      requestHeaders,
      changeHub
    )
