package com.tjclp.fastmcp.server.router

import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.{Protocol, SetLevelRequestParams}
import com.tjclp.fastmcp.core.wire.*
import com.tjclp.fastmcp.jsonrpc.McpError
import com.tjclp.fastmcp.server.{CompletionHandler, LimitSettings, McpContext, SkillSettings}
import com.tjclp.fastmcp.server.manager.{
  PromptManager,
  ResourceManager,
  ResourceNotFoundError,
  ToolManager,
  ToolNotFoundError
}
import com.tjclp.fastmcp.server.skills.SkillRegistry

/** The built-in MCP request/notification handlers, parameterized on the server environment `R`.
  *
  * Each handler decodes its `params` (failing with `-32602` on bad shape), drives the relevant
  * manager, maps the result to the wire type ([[WireMapping]]), and returns the result as JSON.
  * Manager failures surface as [[McpError]] via `McpError.fromThrowable`.
  *
  * Built-ins are registered with the router only when their backing capability is present (e.g.
  * `completion/complete` only if a completion provider is wired) — which is exactly what makes
  * [[McpRouter.deriveCapabilities]] honest and fixes issue #56.
  */
final class Builtins[R](
    serverInfo: Implementation,
    instructions: Option[String],
    capabilities: ServerCapabilities,
    modernCapabilities: ServerCapabilities,
    toolManager: ToolManager[R],
    promptManager: PromptManager[R],
    resourceManager: ResourceManager[R],
    tasksEnabled: Boolean,
    exposeTemplates: Boolean,
    completionHandler: Option[CompletionHandler[R]] = None,
    hooks: ServerHooks[R] = ServerHooks.noop[R],
    limits: LimitSettings = LimitSettings(),
    skills: Option[SkillRegistry[R]] = None,
    skillSettings: SkillSettings = SkillSettings()
):

  // Binary compatibility with 1.0.x: the 12-parameter constructor, from before the Skills
  // extension. `skills` and `skillSettings` take their defaults.
  private[fastmcp] def this(
      serverInfo: Implementation,
      instructions: Option[String],
      capabilities: ServerCapabilities,
      modernCapabilities: ServerCapabilities,
      toolManager: ToolManager[R],
      promptManager: PromptManager[R],
      resourceManager: ResourceManager[R],
      tasksEnabled: Boolean,
      exposeTemplates: Boolean,
      completionHandler: Option[CompletionHandler[R]],
      hooks: ServerHooks[R],
      limits: LimitSettings
  ) =
    this(
      serverInfo,
      instructions,
      capabilities,
      modernCapabilities,
      toolManager,
      promptManager,
      resourceManager,
      tasksEnabled,
      exposeTemplates,
      completionHandler,
      hooks,
      limits,
      skills = None
    )

  /** Bound a client-supplied resource URI BEFORE it reaches the template matcher, the resource
    * lookup, or the session's subscription set. `-32602` in both eras: this is malformed input, not
    * a miss (the legacy `-32002` re-coding stays for real misses).
    */
  private def checkUriLength(ctx: String, uri: String): IO[McpError, Unit] =
    ZIO
      .fail(
        McpError.invalidParams(
          s"$ctx: uri exceeds limits.maxUriChars (${limits.maxUriChars} characters)"
        )
      )
      .when(uri.length > limits.maxUriChars)
      .unit

  /** Helper: decode `params` into `A`, failing with InvalidParams. */
  private def decodeParams[A: JsonDecoder](params: Json, ctx: String): IO[McpError, A] =
    ZIO.fromEither(params.as[A]).mapError(err => McpError.invalidParams(s"$ctx: $err"))

  /** Helper: render any encodable result to JSON. */
  private def ok[A: JsonEncoder](value: A): UIO[Json] =
    ZIO.succeed(value.toJsonAST.getOrElse(Json.Obj()))

  val discover: RequestHandler[R] = (_, _) =>
    ok(
      DiscoverResult(
        supportedVersions = Protocol.SupportedProtocolVersions,
        capabilities = modernCapabilities,
        instructions = instructions
      )
    )

  // ---- lifecycle ----

  val ping: RequestHandler[R] = (_, _) => ok(EmptyResult())

  val initialize: RequestHandler[R] = (session, params) =>
    for
      // A durable session keeps `clientInfo` and `capabilities` for its whole life, so their size
      // is bounded before anything is decoded or stored (see [[ClientRetention]]). Stdio and the
      // sessionless legacy adapter hold one client or nothing at all, and are left alone.
      _ <- ZIO
        .foreachDiscard(ClientRetention.overBudget(params)) { reason =>
          ZIO.fail(McpError.invalidParams(s"initialize: $reason"))
        }
        .when(session.isProtocolSession)
      req <- decodeParams[InitializeRequestParams](params, "initialize")
      negotiated = negotiateVersion(req.protocolVersion)
      _ <- session.setProtocolVersion(negotiated)
      _ <- session.setClientInfo(req.clientInfo, req.capabilities)
      // The pre-init gate opens once initialize is answered (not only on notifications/
      // initialized) — clients routinely issue requests right after the response, and the TS SDK
      // server accepts them. Re-initialize is lenient: it just renegotiates.
      _ <- session.markInitialized
      result = InitializeResult(
        protocolVersion = negotiated,
        // The legacy task surface needs a session that outlives one request. A session without it
        // (the stateless adapter) is refused every legacy task method, so it is not told of them.
        capabilities =
          if session.supportsTasks then capabilities else capabilities.copy(tasks = None),
        serverInfo = serverInfo,
        instructions = instructions
      )
      json <- ok(result)
    yield json

  // markInitialized is a UIO (cannot fail); it widens to ZIO[R, McpError, Unit] directly.
  val initialized: NotificationHandler[R] = (session, _) => session.markInitialized

  /** Pick the protocol version to respond with: echo the client's if we support it, else our
    * latest. (The client disconnects if it can't accept our choice.)
    */
  private def negotiateVersion(clientVersion: String): String =
    if Protocol.LegacyProtocolVersions.contains(clientVersion) then clientVersion
    else Protocol.LegacyProtocolVersions.head

  // ---- tools ----

  val toolsList: RequestHandler[R] = (session, _) =>
    for
      modern <- session.currentRequestContext
      // The revision this reply is written for: the request's own on the 2026-07-28 path, the
      // one `initialize` negotiated on a legacy session. Each tool carries only that revision's
      // fields (`WireMapping.toolForVersion`).
      version <- modern match
        case Some(context) => ZIO.succeed(context.protocolVersion)
        case None => session.protocolVersion
      tools = toolManager
        .listDefinitions()
        .sortBy(_.name)
        // `execution.taskSupport` is a 2025-11-25 field (`toolForVersion` keeps it for that
        // revision alone), and only for a session that can use the legacy task surface: the
        // stateless adapter declares no `tasks` capability.
        .map(d =>
          WireMapping.toolForVersion(
            WireMapping.toolToWire(d, tasksEnabled && session.supportsTasks),
            version
          )
        )
      json <- ok(ListToolsResult(tools = tools))
    yield json

  val toolsCall: RequestHandler[R] = (session, params) =>
    for
      req <- decodeParams[CallToolRequestParams](params, "tools/call")
      // `ToolManager.callTool` and the macro-generated `Map[String, Any] => Any` handlers need a
      // Map; the object is already bounded to `limits.maxObjectFields` members by the transport
      // choke point (MessageLoop.parseFrame), so this build is O(maxObjectFields²) at worst.
      args <- req.arguments match
        case Some(Json.Obj(fields)) => ZIO.succeed(fields.toMap: Map[String, Any])
        case None => ZIO.succeed(Map.empty[String, Any])
        case Some(_) =>
          ZIO.fail(McpError.invalidParams("tools/call: `arguments` must be a JSON object"))
      ctx <- contextFor(session, req._meta)
      modern <- session.currentRequestContext.map(_.isDefined)
      _ <- hooks.beforeToolCall(req.name, params, session)
      outcome <- toolManager.callTool(req.name, args, Some(ctx)).either
      outputSchema = toolManager.getToolDefinition(req.name).flatMap(_.outputSchema)
      json <- outcome match
        case Right(result) => ok(WireMapping.toolResultToWire(result, outputSchema))
        case Left(err) if McpError.inputRequiredResult(err).isDefined =>
          ZIO.succeed(McpError.inputRequiredResult(err).get)
        // Unknown tool is bad input (protocol error) in both eras. Modern (2026-07-28): a
        // handler-raised McpError is a protocol error by contract — -32021 in particular must
        // escape to the HTTP 400 mapping. Legacy keeps the 0.5.0 in-band contract: every handler
        // failure, McpError included, surfaces as isError:true so the model can self-correct.
        case Left(_: ToolNotFoundError) =>
          ZIO.fail(McpError.invalidParams(s"Unknown tool: ${req.name}"))
        case Left(err: McpError) if modern => ZIO.fail(err)
        case Left(err) => ok(WireMapping.toolErrorToWire(err))
      _ <- hooks.afterToolCall(req.name, json, session)
    yield json

  // ---- resources ----

  val resourcesList: RequestHandler[R] = (_, _) =>
    val resources = resourceManager
      .listDefinitions()
      // An unlisted resource (`ResourceDefinition.listed = false`) is read, not listed.
      .filter(d => !d.isTemplate && d.listed)
      .sortBy(_.uri)
      .map(WireMapping.resourceToWire)
    ok(ListResourcesResult(resources = resources))

  /** Answered whenever resources exist — clients probe it unconditionally and treat `-32601` as an
    * error. Actual template listing stays behind `exposeTemplatesEndpoint`: when off, clients
    * derive templates from `{}` URIs and this returns an empty page.
    */
  val resourcesTemplatesList: RequestHandler[R] = (_, _) =>
    val templates =
      if exposeTemplates then
        resourceManager
          .listDefinitions()
          .filter(d => d.isTemplate && d.listed)
          .sortBy(_.uri)
          .map(WireMapping.templateToWire)
      else List.empty
    ok(ListResourceTemplatesResult(resourceTemplates = templates))

  val resourcesRead: RequestHandler[R] = (session, params) =>
    for
      req <- decodeParams[ReadResourceRequestParams](params, "resources/read")
      _ <- checkUriLength("resources/read", req.uri)
      ctx <- contextFor(session)
      modern <- session.currentRequestContext.map(_.isDefined)
      // Through `readResourceWithMime`, as in 1.2.0: a subclass that overrides it is honoured.
      read <- resourceManager
        .readResourceWithMime(req.uri, Some(ctx))
        .mapError {
          // 2026-07-28 folded resource misses into -32602; legacy sessions keep the reserved
          // -32002 their spec revisions promise. The manager is era-blind, so re-code here.
          case e: ResourceNotFoundError if !modern => McpError.legacyResourceNotFound(e.uri)
          case other => McpError.fromThrowable(other)
        }
      (mime, body) = read
      contentsMeta = resourceManager.contentsMetaOf(req.uri)
      contents = WireMapping.resourceContentsToWire(req.uri, mime, body, contentsMeta)
      json <- ok(ReadResourceResult(contents = List(contents)))
    yield json

  // ---- skills (io.modelcontextprotocol/skills) ----

  /** `skills/list` — one page of the catalog. Metadata only: no supporting file is read. */
  val skillsList: RequestHandler[R] = (session, params) =>
    skills match
      case None => ZIO.fail(McpError.methodNotFound(Methods.SkillsList))
      case Some(registry) =>
        for
          cursor <- params match
            case Json.Null => ZIO.succeed(Option.empty[com.tjclp.fastmcp.core.Cursor])
            case other => decodeParams[PaginatedRequestParams](other, "skills/list").map(_.cursor)
          ctx <- contextFor(session)
          page <- registry.listPage(cursor, ctx)
          json <- ok(
            ListSkillsResult(
              skills = page._1,
              nextCursor = page._2,
              ttlMs = skillSettings.ttlMs,
              cacheScope = skillSettings.cacheScope
            )
          )
        yield json

  /** `skills/get` — the entry for one skill by its `SKILL.md` URI, listed or not. An unknown or
    * malformed URI is `-32602`, the code `resources/read` uses for unknown resources.
    */
  val skillsGet: RequestHandler[R] = (session, params) =>
    skills match
      case None => ZIO.fail(McpError.methodNotFound(Methods.SkillsGet))
      case Some(registry) =>
        for
          req <- decodeParams[GetSkillRequestParams](params, "skills/get")
          _ <- checkUriLength("skills/get", req.uri)
          ctx <- contextFor(session)
          entry <- registry.get(req.uri, ctx)
          skill <- ZIO
            .fromOption(entry)
            .orElseFail(McpError.invalidParams(s"No skill is served at ${req.uri}"))
          json <- ok(
            GetSkillResult(
              skill = skill,
              ttlMs = skillSettings.ttlMs,
              cacheScope = skillSettings.cacheScope
            )
          )
        yield json

  /** `resources/directory/read` — the direct children of a directory resource, paginated.
    * Registered only when `directoryRead: true` is advertised. A URI that is not a served directory
    * (unknown, or a file) is `-32602`.
    */
  val resourcesDirectoryRead: RequestHandler[R] = (session, params) =>
    skills match
      case None => ZIO.fail(McpError.methodNotFound(Methods.ResourcesDirectoryRead))
      case Some(registry) =>
        for
          req <- decodeParams[ReadResourceDirectoryRequestParams](
            params,
            "resources/directory/read"
          )
          _ <- checkUriLength("resources/directory/read", req.uri)
          ctx <- contextFor(session)
          page <- registry.readDirectoryPage(req.uri, req.cursor, ctx)
          result <- ZIO
            .fromOption(page)
            .orElseFail(McpError.invalidParams(s"${req.uri} is not a directory resource"))
          json <- ok(
            ReadResourceDirectoryResult(
              resources = result._1,
              nextCursor = result._2,
              ttlMs = skillSettings.ttlMs,
              cacheScope = skillSettings.cacheScope
            )
          )
        yield json

  /** `resources/subscribe` — record the client's interest in a URI (returns an empty result).
    * Registered only when `settings.resourcesSubscribe` is on, so the `resources.subscribe`
    * capability stays honest. The core does not yet push `notifications/resources/updated`.
    */
  val resourcesSubscribe: RequestHandler[R] = (session, params) =>
    for
      req <- decodeParams[SubscribeRequestParams](params, "resources/subscribe")
      _ <- checkUriLength("resources/subscribe", req.uri)
      // Bound the per-session subscription set: a NEW distinct URI beyond
      // `limits.maxSubscriptionsPerSession` is refused with -32602; re-subscribing a URI the
      // session already holds is always fine (it adds nothing to the set).
      admitted <- session.trySubscribe(req.uri, limits.maxSubscriptionsPerSession)
      _ <- ZIO
        .fail(
          McpError.invalidParams(
            s"resources/subscribe: subscription limit reached (limits.maxSubscriptionsPerSession = ${limits.maxSubscriptionsPerSession})"
          )
        )
        .when(!admitted)
      json <- ok(EmptyResult())
    yield json

  /** `resources/unsubscribe` — drop a previously recorded subscription. */
  val resourcesUnsubscribe: RequestHandler[R] = (session, params) =>
    for
      req <- decodeParams[UnsubscribeRequestParams](params, "resources/unsubscribe")
      _ <- checkUriLength("resources/unsubscribe", req.uri)
      _ <- session.unsubscribe(req.uri)
      json <- ok(EmptyResult())
    yield json

  // ---- prompts ----

  val promptsList: RequestHandler[R] = (_, _) =>
    val prompts = promptManager.listDefinitions().sortBy(_.name).map(WireMapping.promptToWire)
    ok(ListPromptsResult(prompts = prompts))

  // ---- subscriptions ----

  val subscriptionsListen: RequestHandler[R] = (session, params) =>
    for
      req <- decodeParams[SubscriptionsListenRequestParams](params, "subscriptions/listen")
      // SEP-2663 ("Task Status Notifications"): a client that asks for task status notifications
      // without declaring the Tasks extension on the request MUST get -32021. A declaring client
      // is acknowledged with no task ids: pushing `notifications/tasks` is optional and this
      // server does not, so tasks are polled with `tasks/get`.
      context <- session.currentRequestContext
      _ <- ZIO
        .fail(TaskMiddleware.missingTasksCapability)
        .when(
          TaskMiddleware.requestsTaskNotifications(params) &&
            context.exists(!TaskMiddleware.declaresTasks(_))
        )
      requestId <- session.currentRequestId.someOrFail(
        McpError.internalError("subscriptions/listen is missing its request id")
      )
      subscriptionId = requestId.toJsonAST.getOrElse(Json.Null)
      requested = req.notifications
      supportsResourceSubscriptions = modernCapabilities.resources
        .flatMap(_.subscribe)
        .contains(true)
      agreed = SubscriptionFilter(
        toolsListChanged = requested.toolsListChanged.filter(_ => false),
        promptsListChanged = requested.promptsListChanged.filter(_ => false),
        resourcesListChanged = requested.resourcesListChanged.filter(_ => false),
        resourceSubscriptions = requested.resourceSubscriptions
          .filter(_ => supportsResourceSubscriptions)
          .map(
            // Over-long URIs are silently not acknowledged — the matcher never sees them.
            _.filter(uri =>
              uri.length <= limits.maxUriChars &&
                (resourceManager.getResourceDefinition(uri).isDefined ||
                  resourceManager.findMatchingTemplate(uri).isDefined)
            )
          )
          .filter(_.nonEmpty)
      )
      notificationParams = SubscriptionsAcknowledgedNotificationParams(
        notifications = agreed,
        _meta = Some(Map("io.modelcontextprotocol/subscriptionId" -> subscriptionId))
      )
      _ <- session.send(
        com.tjclp.fastmcp.jsonrpc.JsonRpcMessage.Notification(
          NotificationMethods.SubscriptionsAcknowledged,
          notificationParams.toJsonAST.toOption
        )
      )
      // The subscription lasts as long as the request's transport. On stdio that ends at stdin
      // EOF: the handler owes no reply, so it ends there instead of holding the EOF drain.
      result <- session.awaitInboundClosed *> ZIO.interrupt
    yield result

  val promptsGet: RequestHandler[R] = (session, params) =>
    for
      req <- decodeParams[GetPromptRequestParams](params, "prompts/get")
      args = req.arguments.getOrElse(Map.empty).view.mapValues(v => v: Any).toMap
      ctx <- contextFor(session)
      messages <- promptManager
        .getPrompt(req.name, args, Some(ctx))
        .mapError(McpError.fromThrowable)
      result = GetPromptResult(
        messages = WireMapping.promptMessagesToWire(messages),
        description = promptManager.getPromptDefinition(req.name).flatMap(_.description)
      )
      json <- ok(result)
    yield json

  // ---- logging ----

  val loggingSetLevel: RequestHandler[R] = (session, params) =>
    for
      req <- decodeParams[SetLevelRequestParams](params, "logging/setLevel")
      _ <- session.setLogLevel(req.level)
      json <- ok(EmptyResult())
    yield json

  // ---- completion ----

  /** `completion/complete` — argument autocompletion. Registered only when a completion provider is
    * wired (so the `completions` capability stays honest); the `None` branch is therefore
    * defensive.
    */
  val complete: RequestHandler[R] = (session, params) =>
    completionHandler match
      case None =>
        ZIO.fail(McpError.methodNotFound(Methods.CompletionComplete))
      case Some(handler) =>
        for
          req <- decodeParams[CompleteRequestParams](params, "completion/complete")
          ctx <- contextFor(session)
          completion <- handler(req, Some(ctx)).mapError(McpError.fromThrowable)
          json <- ok(CompleteResult(completion = completion))
        yield json

  /** Build an [[McpContext]] for the current request, bound to its session (so handlers can push
    * log/progress notifications) and snapshotting the client info/capabilities captured at
    * `initialize` (so handlers can read them synchronously).
    */
  private def contextFor(
      session: Session,
      requestMeta: Option[Map[String, Json]] = None
  ): UIO[McpContext] =
    for
      modern <- session.currentRequestContext
      legacyInfo <- session.clientInfo
      legacyCaps <- session.clientCapabilities
      headers <- RequestHeaders.current
    yield McpContext.forRequest(
      session,
      modern.flatMap(_.clientInfo).orElse(legacyInfo),
      modern.map(_.clientCapabilities).orElse(legacyCaps),
      requestMeta.orElse(modern.map(_.meta)),
      modern.flatMap(_.requestState),
      headers
    )
