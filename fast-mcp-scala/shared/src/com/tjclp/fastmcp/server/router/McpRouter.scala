package com.tjclp.fastmcp.server.router

import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.core.wire.*
import com.tjclp.fastmcp.jsonrpc.*
import com.tjclp.fastmcp.jsonrpc.JsonRpcMessage.*
import com.tjclp.fastmcp.server.{ChangeNotificationSettings, LimitSettings, ServerClock}
import com.tjclp.fastmcp.server.transport.HttpHeaderValidation

/** Canonical MCP request method names. */
object Methods:
  val ServerDiscover = "server/discover"
  val Initialize = "initialize"
  val Ping = "ping"
  val ToolsList = "tools/list"
  val ToolsCall = "tools/call"
  val ResourcesList = "resources/list"
  val ResourcesRead = "resources/read"
  val ResourcesTemplatesList = "resources/templates/list"
  val ResourcesSubscribe = "resources/subscribe"
  val ResourcesUnsubscribe = "resources/unsubscribe"
  val PromptsList = "prompts/list"
  val PromptsGet = "prompts/get"
  val CompletionComplete = "completion/complete"
  val LoggingSetLevel = "logging/setLevel"
  val SubscriptionsListen = "subscriptions/listen"
  // Skills extension (io.modelcontextprotocol/skills, SEP-2640)
  val SkillsList = Skills.MethodSkillsList
  val SkillsGet = Skills.MethodSkillsGet
  val ResourcesDirectoryRead = Skills.MethodResourcesDirectoryRead

/** The MCP dispatcher — the native-Scala replacement for the Java SDK's `McpAsyncServer` and the TS
  * SDK's `Server`.
  *
  * Built once per server start from an immutable handler map (M5 registers the built-ins). The
  * dispatcher:
  *   - routes each [[JsonRpcMessage]] to its registered handler, wrapping the request pipeline in
  *     the middleware chain (validation → tasks → handler → error mapping),
  *   - maps handler `McpError`s to JSON-RPC error responses; unknown methods → `-32601`,
  *   - forks each request so an incoming `notifications/cancelled` can interrupt it by id,
  *   - **derives [[ServerCapabilities]] from which handlers are registered** and renders separate
  *     modern-discovery and legacy-initialize capability shapes.
  *
  * @param requestHandlers
  *   terminal handlers keyed by method
  * @param notificationHandlers
  *   terminal notification handlers keyed by method
  * @param middlewares
  *   applied around every request handler; head = outermost
  * @param hooks
  *   observability hooks
  * @param tasksEnabled
  *   whether legacy Tasks and the modern Tasks extension are advertised
  * @param resourcesSubscribe
  *   advertise legacy `resources.subscribe`
  * @param listChanged
  *   advertise `listChanged` on tools/resources/prompts
  * @param limits
  *   inbound input limits; transports read `router.limits` and hand it to `MessageLoop.parseFrame`
  *   so every frame on every transport is bounded by the server's settings
  */
final class McpRouter[R] private[fastmcp] (
    serverInfo: Implementation,
    requestHandlers: Map[String, RequestHandler[R]],
    notificationHandlers: Map[String, NotificationHandler[R]],
    middlewares: List[Middleware[R]],
    hooks: ServerHooks[R],
    toolInputSchemas: Map[String, Json],
    tasksEnabled: Boolean,
    resourcesSubscribe: Boolean,
    listChanged: Boolean,
    val limits: LimitSettings,
    /** The clock of everything a transport builds for this router: its sessions (`lastSeen`, the
      * early-cancellation window), the idle sweep and cap eviction of the session stores, the
      * heartbeat and watchdog timers of the HTTP handler. [[ServerClock.system]] in production.
      */
    private[fastmcp] val clock: ServerClock,
    /** The declarations of registered extensions ([[com.tjclp.fastmcp.server.McpExtension]]), `id
      * -> settings`, in registration order.
      */
    extensionDeclarations: List[(String, Json)],
    /** Which change notifications the server publishes (`McpServerSettings.changeNotifications`):
      * the `listChanged` flags and the 2026-07-28 `resources.subscribe`.
      */
    changes: ChangeNotificationSettings,
    /** The input schema of a tool by name as registered at the moment of the call; `None` (a router
      * built without a tool manager) reads `toolInputSchemas`.
      */
    toolInputSchemaOf: Option[String => Option[Json]],
    /** The Events extension, when the server has event types: declared on 2026-07-28 only. */
    events: Option[EventRegistry[R]]
):

  /** The public constructor: a router on the system clock. */
  def this(
      serverInfo: Implementation,
      requestHandlers: Map[String, RequestHandler[R]],
      notificationHandlers: Map[String, NotificationHandler[R]],
      middlewares: List[Middleware[R]],
      hooks: ServerHooks[R],
      toolInputSchemas: Map[String, Json],
      tasksEnabled: Boolean,
      resourcesSubscribe: Boolean,
      listChanged: Boolean,
      limits: LimitSettings = LimitSettings()
  ) =
    this(
      serverInfo,
      requestHandlers,
      notificationHandlers,
      middlewares,
      hooks,
      toolInputSchemas,
      tasksEnabled,
      resourcesSubscribe,
      listChanged,
      limits,
      ServerClock.system,
      Nil,
      ChangeNotificationSettings(),
      None,
      None
    )

  /** Capabilities derived from the registered handler set. Issue #56 dies here: a capability is
    * present only when its handler is wired.
    */
  val capabilities: ServerCapabilities =
    McpRouter.deriveCapabilities(
      requestHandlers.keySet,
      tasksEnabled,
      resourcesSubscribe,
      McpRouter.listChangedFlags(listChanged, changes),
      extensionDeclarations
    )

  /** The 2026 discovery surface advertises Tasks only through the official extension map. The
    * legacy initialize adapter continues to expose the former top-level field to old clients.
    */
  val modernCapabilities: ServerCapabilities =
    McpRouter.toModernCapabilities(
      capabilities,
      tasksEnabled,
      changes.resourceSubscriptions,
      events.map(_.declaration)
    )

  def hasModernMethod(method: String): Boolean =
    requestHandlers.contains(method) && !removedFromStateless.contains(method)

  def validateHttpHeaders(
      request: JsonRpcMessage.Request,
      header: String => Option[String]
  ): Either[McpError, Unit] =
    HttpHeaderValidation.validateWith(
      request,
      header,
      toolInputSchema,
      name => events.flatMap(_.inputSchemaOf(name))
    )

  /** The routing headers of a POST on the legacy adapter: those that are present must agree with
    * the body ([[HttpHeaderValidation.validateLegacy]]).
    */
  private[fastmcp] def validateLegacyHttpHeaders(
      message: JsonRpcMessage,
      header: String => Option[String]
  ): Either[McpError, Unit] =
    HttpHeaderValidation.validateLegacy(message, header, toolInputSchema)

  private val toolInputSchema: String => Option[Json] =
    toolInputSchemaOf.getOrElse(toolInputSchemas.get)

  def validateHttpMethod(
      method: String,
      header: String => Option[String]
  ): Either[McpError, Unit] =
    HttpHeaderValidation.validateMethod(method, header)

  /** Dispatch one inbound message. Never fails — handler errors become JSON-RPC error responses.
    * Returns `Some(response)` for requests, `None` for notifications and cancelled requests.
    * Inbound responses (`Success`/`Failure`) are routed to the matching pending server-initiated
    * request via [[Session.completePending]] (a null-id error response can't be correlated, so it's
    * ignored).
    */
  def dispatch(session: Session, message: JsonRpcMessage): URIO[R, Option[JsonRpcMessage]] =
    message match
      case Request(id, method, params) =>
        dispatchRequest(session, id, method, params.getOrElse(Json.Null))
      case Notification(method, params) =>
        dispatchNotification(session, method, params.getOrElse(Json.Null)).as(None)
      case Success(id, result) =>
        session.completePending(id, Right(result)).as(None)
      case Failure(Some(id), error) =>
        session.completePending(id, Left(error)).as(None)
      case Failure(None, _) =>
        ZIO.none
      case Invalid(id, reason) =>
        // Structurally invalid frame: answer -32600 with the offender's id (null when unknown).
        ZIO.some(Failure(id, McpError.invalidRequest(s"Invalid Request: $reason").toErrorObject))

  private def dispatchRequest(
      session: Session,
      id: RequestId,
      method: String,
      params: Json
  ): URIO[R, Option[JsonRpcMessage]] =
    RequestContext.declaredProtocolVersion(params) match
      case Some(_) => dispatchStateless(session, id, method, params)
      case None if modernOnlyMethods.contains(method) =>
        // Method identity beats session state: -32601 is the truthful answer whether or not the
        // legacy session initialized, mirroring removedFromStateless on the modern direction.
        ZIO.succeed(
          Some(Failure(Some(id), McpError.methodNotFound(method).toErrorObject))
        )
      case None =>
        session.isInitialized.flatMap { initialized =>
          // Compatibility adapter for MCP <= 2025-11-25.
          if !initialized && method != Methods.Initialize && method != Methods.Ping then
            ZIO.succeed(
              Some(
                Failure(
                  Some(id),
                  McpError.invalidRequest(McpRouter.notInitializedMessage(method)).toErrorObject
                )
              )
            )
          else dispatchInitialized(session, id, method, params, modern = false)
        }

  private val removedFromStateless: Set[String] = Set(
    Methods.Initialize,
    Methods.Ping,
    Methods.LoggingSetLevel,
    Methods.ResourcesSubscribe,
    Methods.ResourcesUnsubscribe,
    Tasks.MethodTasksList,
    Tasks.MethodTasksResult
  )

  /** Methods that exist only on the 2026-07-28 stateless path — the mirror of
    * [[removedFromStateless]]: legacy sessions get -32601, never a bogus success (server/discover)
    * or a misleading -32603 (subscriptions/listen).
    */
  private val modernOnlyMethods: Set[String] = Set(
    Methods.ServerDiscover,
    Methods.SubscriptionsListen,
    Tasks.MethodTasksUpdate
  ) ++ EventRegistry.Methods

  private val mrtrMethods: Set[String] = Set(
    Methods.ToolsCall,
    Methods.ResourcesRead,
    Methods.PromptsGet
  )

  private def dispatchStateless(
      session: Session,
      id: RequestId,
      method: String,
      params: Json
  ): URIO[R, Option[JsonRpcMessage]] =
    RequestContext.decode(params) match
      case Left(err) => ZIO.some(Failure(Some(id), err.toErrorObject))
      case Right(context) => dispatchModern(session, id, method, params, context)

  /** Dispatch a 2026-07-28 request whose [[RequestContext]] the transport has ALREADY decoded (via
    * `ModernHttpValidation.validateRequestContext`), skipping the second `RequestContext.decode`
    * that [[dispatch]] would otherwise perform. Same checks and semantics as the modern arm of
    * [[dispatch]]: version gate, methods removed from the stateless path, then the fiber-local
    * request context around the handler.
    */
  def dispatchModern(
      session: Session,
      request: JsonRpcMessage.Request,
      context: RequestContext
  ): URIO[R, Option[JsonRpcMessage]] =
    dispatchModern(
      session,
      request.id,
      request.method,
      request.params.getOrElse(Json.Null),
      context
    )

  private def dispatchModern(
      session: Session,
      id: RequestId,
      method: String,
      params: Json,
      context: RequestContext
  ): URIO[R, Option[JsonRpcMessage]] =
    if context.protocolVersion != Protocol.LatestProtocolVersion then
      ZIO.some(
        Failure(
          Some(id),
          McpError
            .unsupportedProtocolVersion(
              context.protocolVersion,
              Protocol.supportedVersionsFor(context.protocolVersion)
            )
            .toErrorObject
        )
      )
    else if removedFromStateless.contains(method) then
      ZIO.some(Failure(Some(id), McpError.methodNotFound(method).toErrorObject))
    else
      val effectiveContext =
        if modernCapabilities.logging.isDefined then context else context.copy(logLevel = None)
      session.runWithRequest(id, effectiveContext)(
        dispatchInitialized(session, id, method, params, modern = true)
      )

  private def dispatchInitialized(
      session: Session,
      id: RequestId,
      method: String,
      params: Json,
      modern: Boolean
  ): URIO[R, Option[JsonRpcMessage]] =
    if McpRouter.progressTokenTooLong(params, limits.maxIdChars) then
      val reason = s"progressToken must be at most ${limits.maxIdChars} characters"
      ZIO.some(Failure(Some(id), McpError.invalidParams(reason).toErrorObject))
    else dispatchAdmitted(session, id, method, params, modern)

  private def dispatchAdmitted(
      session: Session,
      id: RequestId,
      method: String,
      params: Json,
      modern: Boolean
  ): URIO[R, Option[JsonRpcMessage]] =
    requestHandlers.get(method) match
      case None =>
        ZIO.succeed(Some(Failure(Some(id), McpError.methodNotFound(method).toErrorObject)))
      case Some(handler) =>
        val pipeline = Middleware.chain(middlewares, method, handler)
        for
          // `forkDaemon`, not `fork`: the handler's lifetime is managed explicitly here (awaited,
          // and interrupted when this dispatch is), so it needs no parent scope — and a scoped
          // `fork` allocates a `WeakReference` to the parent plus a weak child-set entry per
          // request, which Scala Native's weak-reference registry cannot reclaim at request rates
          // (the heap grows without bound).
          //
          // A daemon fiber has no parent to interrupt it, so the fork, its registration and the
          // interrupt hook are installed under one `uninterruptibleMask`: an interrupt of this
          // dispatch (client disconnect, session termination) can only land once the hook exists,
          // never between the fork and the hook, where it would leave the handler running with
          // nothing tracking it. The handler itself and the wait for it stay interruptible.
          //
          // The hook interrupts the handler explicitly when its request-scoped response stream
          // closes. A long-lived subscriptions/listen handler otherwise outlives the dispatch
          // fiber and leaves a stale registry entry behind.
          exit <- ZIO.uninterruptibleMask { restore =>
            for
              fiber <- restore(pipeline(session, params)).forkDaemon
              _ <- session.trackInflight(id, method, fiber)
              exit <- restore(fiber.await)
                .onInterrupt(fiber.interrupt.unit)
                .ensuring(session.clearInflight(id))
            yield exit
          }
          resp <- exit match
            case Exit.Success(result) =>
              ZIO.succeed(Some(Success(id, WireMapping.completeResult(result, serverInfo, modern))))
            case Exit.Failure(cause) =>
              cause.failureOption match
                case Some(err)
                    if modern && mrtrMethods.contains(method) &&
                      McpError.inputRequiredResult(err).isDefined =>
                  ZIO.succeed(
                    Some(
                      Success(
                        id,
                        WireMapping.completeResult(
                          McpError.inputRequiredResult(err).get,
                          serverInfo,
                          modern = true
                        )
                      )
                    )
                  )
                case Some(err) if modern && McpError.inputRequiredResult(err).isDefined =>
                  val unsupported = McpError.internalError(
                    s"$method cannot return an input_required result"
                  )
                  hooks
                    .onError(method, unsupported, session)
                    .as(Some(Failure(Some(id), unsupported.toErrorObject)))
                case Some(err) =>
                  hooks.onError(method, err, session).as(Some(Failure(Some(id), err.toErrorObject)))
                case None =>
                  // The handler was stopped from outside this dispatch: no response is emitted.
                  if cause.isInterruptedOnly then endedWithoutReply(session, method).as(None)
                  else
                    // A defect. Its text is for the log and not for the client.
                    val err = McpError.internalError("Internal error")
                    ZIO.logWarningCause(s"Request '$method' ended with a defect", cause) *>
                      hooks
                        .onError(method, err, session)
                        .as(Some(Failure(Some(id), err.toErrorObject)))
        yield resp

  /** Say why a request got no reply. Its handler was interrupted by something other than the
    * request's own transport going away (that interrupts the dispatch itself and never gets here):
    *   - the session was terminated while the request ran — HTTP DELETE, idle eviction or eviction
    *     at the `maxSessions` cap. The client is left waiting for a reply that will not come, and
    *     until this line nothing in the server log said so: WARN.
    *   - the client cancelled it (`notifications/cancelled`), which asks for exactly this: DEBUG.
    * The method is logged, never the request id or any params: the id is a client-chosen string.
    */
  private def endedWithoutReply(session: Session, method: String): UIO[Unit] =
    session.isTerminated.flatMap { terminated =>
      if terminated then
        ZIO.logWarning(
          s"Request '$method' ended without a reply: session ${session.sessionId} was terminated " +
            "while it ran (DELETE, idle timeout or session-cap eviction). The client receives no " +
            "response for it; raise sessionIdleTimeout above the longest call, or run long calls " +
            "as tasks."
        )
      else ZIO.logDebug(s"Request '$method' was cancelled by the client; no reply is sent")
    }

  private def dispatchNotification(session: Session, method: String, params: Json): URIO[R, Unit] =
    if method == NotificationMethods.Cancelled then handleCancellation(session, params)
    else
      notificationHandlers.get(method) match
        case Some(h) => h(session, params).ignore // unknown-shape notifications are non-fatal
        case None => ZIO.unit // unknown notifications MUST be ignored per JSON-RPC

  private def handleCancellation(session: Session, params: Json): UIO[Unit] =
    params.as[CancelledNotificationParams] match
      case Right(p) =>
        p.requestId
          .flatMap(_.as[RequestId].toOption)
          .filterNot(RequestId.isTooLong(_, limits.maxIdChars)) match
          case Some(reqId) => session.cancelInflight(reqId)
          case None => ZIO.unit
      case Left(_) => ZIO.unit

object McpRouter:

  /** A handler repeats `_meta.progressToken` in every progress notification it sends, so its length
    * is checked before any handler runs.
    */
  private def progressTokenTooLong(params: Json, max: Int): Boolean =
    JsonFields.get(params, "_meta").flatMap(JsonFields.get(_, "progressToken")).exists {
      case Json.Str(token) => token.length > max
      case _ => false
    }

  /** The `-32600` text for a request that reached a session before `initialize` and without a
    * protocol version of its own. It names both ways to be served: the handshake of MCP <=
    * 2025-11-25, and the per-request `_meta` key of MCP 2026-07-28, which needs no handshake.
    */
  private[fastmcp] def notInitializedMessage(method: String): String =
    s"Server not initialized — send initialize before '$method', or send the request with " +
      s"_meta[\"${RequestContext.ProtocolVersionKey}\"] (MCP ${Protocol.LatestProtocolVersion}, " +
      "no handshake)"

  def toModernCapabilities(
      capabilities: ServerCapabilities,
      tasksEnabled: Boolean
  ): ServerCapabilities =
    toModernCapabilities(capabilities, tasksEnabled, resourceSubscriptions = false)

  /** [[toModernCapabilities]] for a server that may publish resource updates. In 2026-07-28
    * `resources.subscribe` says "the server supports resource-specific update notifications for
    * resources requested through subscriptions/listen": it is declared when
    * `changeNotifications.resourceSubscriptions` is on, and never taken over from the legacy
    * capability, which describes the `resources/subscribe` method that revision removed.
    */
  private[fastmcp] def toModernCapabilities(
      capabilities: ServerCapabilities,
      tasksEnabled: Boolean,
      resourceSubscriptions: Boolean,
      events: Option[Json] = None
  ): ServerCapabilities =
    val declared = capabilities.copy(
      tasks = None,
      resources =
        capabilities.resources.map(_.copy(subscribe = Option.when(resourceSubscriptions)(true))),
      extensions =
        if tasksEnabled then
          ExtensionSupport.declare(capabilities, Tasks.ExtensionId, Json.Obj()).extensions
        else capabilities.extensions
    )
    events.fold(declared)(ExtensionSupport.declare(declared, McpEvents.ExtensionId, _))

  /** The `io.modelcontextprotocol/skills` extension settings object: `{}` declares the extension
    * with no optional features; `{"directoryRead": true}` additionally commits the server to
    * `resources/directory/read`. Settings sit inline under the identifier (SEP-2133), never in an
    * envelope.
    */
  def skillsExtension(directoryRead: Boolean): Json =
    if directoryRead then Json.Obj("directoryRead" -> Json.Bool(true)) else Json.Obj()

  /** Derive the compatibility capability superset from registered methods plus settings. Modern
    * discovery transforms removed fields into their extension-era representation. The Skills
    * extension is declared (in BOTH eras — an older base revision does not disable it) exactly when
    * its methods are registered, with `directoryRead` mirroring `resources/directory/read`.
    */
  def deriveCapabilities(
      methods: Set[String],
      tasksEnabled: Boolean,
      resourcesSubscribe: Boolean,
      listChanged: Boolean
  ): ServerCapabilities =
    deriveCapabilities(methods, tasksEnabled, resourcesSubscribe, listChanged, Nil)

  /** [[deriveCapabilities]] plus the declarations of registered extensions, `id -> settings`, which
    * join Skills in the extension map of both eras. With none the result is the same value as
    * before extensions could be registered: `extensions` stays absent unless something declares
    * one.
    */
  def deriveCapabilities(
      methods: Set[String],
      tasksEnabled: Boolean,
      resourcesSubscribe: Boolean,
      listChanged: Boolean,
      extensionDeclarations: List[(String, Json)]
  ): ServerCapabilities =
    deriveCapabilities(
      methods,
      tasksEnabled,
      resourcesSubscribe,
      listChangedFlags(listChanged, ChangeNotificationSettings()),
      extensionDeclarations
    )

  /** The `listChanged` flags a router advertises: all three for the older all-or-nothing switch,
    * otherwise one per kind as the server's settings say.
    */
  private[fastmcp] def listChangedFlags(
      all: Boolean,
      changes: ChangeNotificationSettings
  ): ChangeNotificationSettings =
    if all then changes.copy(tools = true, prompts = true, resources = true) else changes

  /** [[deriveCapabilities]] with a `listChanged` flag per kind
    * (`McpServerSettings.changeNotifications`). With every flag off this is the same value as
    * before the flags existed.
    */
  private[fastmcp] def deriveCapabilities(
      methods: Set[String],
      tasksEnabled: Boolean,
      resourcesSubscribe: Boolean,
      listChanged: ChangeNotificationSettings,
      extensionDeclarations: List[(String, Json)]
  ): ServerCapabilities =
    def lc(on: Boolean): Option[Boolean] = Option.when(on)(true)
    val skills: List[(String, Json)] =
      if methods.contains(Methods.SkillsList) && methods.contains(Methods.SkillsGet) then
        List(
          Skills.ExtensionId -> skillsExtension(methods.contains(Methods.ResourcesDirectoryRead))
        )
      else Nil
    val extensions = ExtensionSupport.declarationMap(skills ++ extensionDeclarations)
    ServerCapabilities(
      extensions = extensions,
      tools = Option.when(methods.contains(Methods.ToolsList))(
        ToolsCapability(listChanged = lc(listChanged.tools))
      ),
      resources = Option.when(methods.contains(Methods.ResourcesList))(
        ResourcesCapability(
          subscribe = Option.when(resourcesSubscribe)(true),
          listChanged = lc(listChanged.resources)
        )
      ),
      prompts = Option.when(methods.contains(Methods.PromptsList))(
        PromptsCapability(listChanged = lc(listChanged.prompts))
      ),
      completions = Option.when(methods.contains(Methods.CompletionComplete))(Json.Obj()),
      logging = Option.when(methods.contains(Methods.LoggingSetLevel))(Json.Obj()),
      // 2025-11-25 `tasks` capability: `tasks/list` and `tasks/cancel` are registered together with
      // task-augmented `tools/call` whenever tasks are enabled (RouterBuilder), so all three flags
      // are declared together. (`tasks/get` and `tasks/result` have no flag in that revision.)
      tasks = Option.when(tasksEnabled)(
        ServerTasksCapability(
          list = Some(Json.Obj()),
          cancel = Some(Json.Obj()),
          requests = Some(
            ServerTasksRequests(tools = Some(ServerTasksToolsRequest(call = Some(Json.Obj()))))
          )
        )
      )
    )
