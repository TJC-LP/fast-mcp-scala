package com.tjclp.fastmcp.server.router

import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.{Protocol, SetLevelRequestParams, Tasks}
import com.tjclp.fastmcp.core.wire.*
import com.tjclp.fastmcp.jsonrpc.{JsonFields, JsonRpcMessage, McpError}
import com.tjclp.fastmcp.server.{
  CompletionHandler,
  HandlerFailure,
  LimitSettings,
  McpContext,
  SkillSettings
}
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
    skillSettings: SkillSettings = SkillSettings(),
    /** The server's change notifications: who listens and what is published. `None` (a `Builtins`
      * built without one) declines every `subscriptions/listen` filter, as before 1.3.0.
      */
    changeHub: Option[ChangeHub] = None,
    /** The `tasks/get` view of a 2026-07-28 task, for `notifications/tasks` on a
      * `subscriptions/listen` stream; `None` when tasks are off.
      */
    taskSnapshot: Option[String => UIO[Option[Json]]] = None,
    /** `McpServerSettings.maskToolErrors`. */
    maskToolErrors: Boolean = false
):

  // Binary compatibility with 1.3.0: the 16-parameter constructor, from before `maskToolErrors`.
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
      limits: LimitSettings,
      skills: Option[SkillRegistry[R]],
      skillSettings: SkillSettings,
      changeHub: Option[ChangeHub],
      taskSnapshot: Option[String => UIO[Option[Json]]]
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
      skills,
      skillSettings,
      changeHub,
      taskSnapshot,
      maskToolErrors = false
    )

  // Binary compatibility with 1.1.0 to 1.2.0: the 14-parameter constructor, from before the change
  // publishers. `changeHub` and `taskSnapshot` take their defaults.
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
      limits: LimitSettings,
      skills: Option[SkillRegistry[R]],
      skillSettings: SkillSettings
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
      skills,
      skillSettings,
      changeHub = None
    )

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
        capabilities = advertisedTo(
          session,
          if session.supportsTasks then capabilities else capabilities.copy(tasks = None)
        ),
        serverInfo = serverInfo,
        instructions = instructions
      )
      json <- ok(result)
    yield json

  /** Change notifications are advertised to a legacy session only when it can be sent one. */
  private def advertisedTo(session: Session, capabilities: ServerCapabilities): ServerCapabilities =
    changeHub.fold(capabilities)(_.legacyCapabilities(capabilities, session))

  // markInitialized is a UIO (cannot fail); it widens to ZIO[R, McpError, Unit] directly.
  //
  // This is also where a legacy session starts to receive change notifications: before
  // `notifications/initialized` a server sends nothing but pings and logging (lifecycle rules of
  // the pre-2026-07-28 revisions), and a notification written ahead of the `initialize` result
  // would be exactly that. A 2026-07-28 request never comes this way: it listens with
  // `subscriptions/listen`.
  val initialized: NotificationHandler[R] = (session, _) =>
    session.markInitialized *> ZIO.foreachDiscard(changeHub)(_.attachLegacy(session))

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
      // The map above kept one member per name; `callTool` looks for repeated names further down.
      repeated = req.arguments
        .collect { case Json.Obj(fields) if fields.length > args.size => req.name }
        .flatMap(toolManager.repeatedMemberError)
      // Rendering the result runs code of the author too (its `toString`).
      outcome <- HandlerFailure
        .guarded(
          repeated
            .fold(toolManager.callTool(req.name, args, Some(ctx)))(ZIO.fail(_))
            .map(result =>
              WireMapping.toolResultToWire(
                result,
                toolManager.getToolDefinition(req.name).flatMap(_.outputSchema)
              )
            )
        )
        .either
      json <- outcome match
        case Right(result) => ok(result)
        case Left(err) if McpError.inputRequiredResult(err).isDefined =>
          ZIO.succeed(McpError.inputRequiredResult(err).get)
        // Unknown tool is bad input (protocol error) in both eras. Modern (2026-07-28): a
        // handler-raised McpError is a protocol error by contract — -32021 in particular must
        // escape to the HTTP 400 mapping. Legacy keeps the 0.5.0 in-band contract: every handler
        // failure, McpError included, surfaces as isError:true so the model can self-correct.
        case Left(_: ToolNotFoundError) =>
          ZIO.fail(McpError.invalidParams(s"Unknown tool: ${req.name}"))
        case Left(err: McpError) if modern => ZIO.fail(err)
        case Left(err) =>
          HandlerFailure.log(s"Tool '${req.name}'", err) *>
            ok(WireMapping.toolErrorToWire(req.name, err, maskToolErrors))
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
    * capability stays honest. `McpServer.notifyResourceUpdated(uri)` sends
    * `notifications/resources/updated` to the sessions subscribed to `uri` ([[ChangeHub]]).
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

  /** `subscriptions/listen` (MCP 2026-07-28, "Subscriptions"): acknowledge the filters this server
    * honours, then stay open and write the notifications they ask for.
    *
    * What is acknowledged — "the subset the server agreed to honor" — is what the server's
    * `changeNotifications` settings turned on: a list-changed flag whose capability is declared;
    * resource URIs that name a resource or match a template, when `resourceSubscriptions` is on;
    * the ids of known tasks, when tasks are enabled and the client declared the extension. Entries
    * beyond `limits.maxSubscriptionsPerSession` (per kind) or `maxSubscribedChars` are left out of
    * the acknowledgement. Only what was acknowledged is ever sent ("The server MUST NOT send
    * notification types the client has not explicitly requested").
    *
    * A request within its budget ([[ClientRetention.listenOverBudget]]: it is kept for as long as
    * it is open) is registered with the server's [[ListenerRegistry]] BEFORE the acknowledgement is
    * sent — a change published from then on is pending for it — and the acknowledgement is the
    * first message, so nothing precedes it on the subscription. One with nothing acknowledged is a
    * listener too: it receives nothing, and counts towards the caps like any open stream.
    * Registration and removal are one acquire/release: the entry is gone however the request ends
    * (the HTTP stream closing, `notifications/cancelled`, stdin EOF, the server ending it).
    *
    * Publishers never wait for this stream. They mark a topic as pending; this fiber writes one
    * notification per pending topic, so a stream that is slow is told once about each thing that
    * changed meanwhile. On stdio the write waits for the stdout writer (`Session.outbound` applies
    * back-pressure). On HTTP nothing sent here is ever dropped, so the backlog is checked before
    * each batch: when the transport has `limits.maxOutboundMessages` messages it has not taken, the
    * client is not reading, and the reply is cut off ([[ReplyChannel.cutOff]]).
    *
    * The request's result is the spec's graceful closure: `resultType: "complete"` with the
    * subscription id in `_meta`. It is sent when the server ends the subscription itself. At stdin
    * EOF, and on a reply that was cut off, there is nobody to read it.
    */
  val subscriptionsListen: RequestHandler[R] = (session, params) =>
    for
      _ <- ZIO.foreachDiscard(
        ClientRetention.listenOverBudget(
          params,
          limits.maxSubscriptionsPerSession,
          changeHub.fold(0)(_.settings.maxSubscribedChars)
        )
      )(reason => ZIO.fail(McpError.invalidParams(s"subscriptions/listen: $reason")))
      req <- decodeParams[SubscriptionsListenRequestParams](params, "subscriptions/listen")
      // SEP-2663 ("Task Status Notifications"): a client that asks for task status notifications
      // without declaring the Tasks extension on the request MUST get -32021.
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
      enabled = changeHub.map(_.settings)
      listFlag = (asked: Option[Boolean], on: Boolean) => asked.filter(wanted => wanted && on)
      budget = new SubscriptionBudget(
        limits.maxSubscriptionsPerSession,
        enabled.fold(0)(_.maxSubscribedChars)
      )
      agreed = SubscriptionFilter(
        toolsListChanged = listFlag(
          requested.toolsListChanged,
          enabled.exists(_.tools) && modernCapabilities.tools.isDefined
        ),
        promptsListChanged = listFlag(
          requested.promptsListChanged,
          enabled.exists(_.prompts) && modernCapabilities.prompts.isDefined
        ),
        resourcesListChanged = listFlag(
          requested.resourcesListChanged,
          enabled.exists(_.resources) && modernCapabilities.resources.isDefined
        ),
        resourceSubscriptions = requested.resourceSubscriptions
          .filter(_ => modernCapabilities.resources.flatMap(_.subscribe).contains(true))
          .map(uris =>
            budget.admit(
              // Over-long URIs are silently not acknowledged — the matcher never sees them.
              uris.filter(uri =>
                uri.length <= limits.maxUriChars &&
                  (resourceManager.getResourceDefinition(uri).isDefined ||
                    resourceManager.findMatchingTemplate(uri).isDefined)
              )
            )
          )
          .filter(_.nonEmpty)
      )
      // `notifications/tasks` (SEP-2663): optional, and offered for the ids that name a task now.
      // The client declared the extension, or it was refused above.
      taskIds <- (taskSnapshot.filter(_ => changeHub.isDefined), requestedTaskIds(params)) match
        case (Some(snapshot), ids) if ids.nonEmpty =>
          ZIO.filter(budget.admit(ids))(id => snapshot(id).map(_.isDefined))
        case _ => ZIO.succeed(Nil)
      eventsList = changeHub.exists(_.eventsListEnabled) && requestsEventsList(params)
      acknowledgement = JsonRpcMessage.Notification(
        NotificationMethods.SubscriptionsAcknowledged,
        Some(acknowledged(agreed, eventsList, taskIds, subscriptionId))
      )
      topics = Set
        .newBuilder[Topic]
        .addAll(agreed.toolsListChanged.map(_ => Topic.ToolsList))
        .addAll(agreed.promptsListChanged.map(_ => Topic.PromptsList))
        .addAll(agreed.resourcesListChanged.map(_ => Topic.ResourcesList))
        .addAll(agreed.resourceSubscriptions.getOrElse(Nil).map(Topic.resource))
        .addAll(Option.when(eventsList)(Topic.EventsList))
        .addAll(taskIds.map(Topic.task))
        .result()
      result <- changeHub match
        case Some(hub) =>
          listen(hub, session, topics, taskIds, acknowledgement, subscriptionId)
        case None =>
          // A router built without a server (`McpServer` always has a hub): nothing to deliver
          // and nothing to count with. On stdio the request ends at stdin EOF: the handler owes no
          // reply, so it ends there instead of holding the EOF drain.
          session.send(acknowledgement) *> session.awaitInboundClosed *> ZIO.interrupt
    yield result

  private def requestedTaskIds(params: Json): List[String] =
    JsonFields
      .get(params, "notifications")
      .flatMap(JsonFields.get(_, "taskIds"))
      .collect { case Json.Arr(ids) => ids.collect { case Json.Str(id) => id }.toList }
      .getOrElse(Nil)

  /** The Events extension's field of the filter. */
  private def requestsEventsList(params: Json): Boolean =
    JsonFields
      .get(params, "notifications")
      .flatMap(JsonFields.get(_, "eventsListChanged"))
      .contains(Json.Bool(true))

  /** The acknowledgement's params: the agreed filter (plus `eventsListChanged` and `taskIds`, which
    * are fields of extensions and not part of the base filter type) and the subscription id.
    */
  private def acknowledged(
      agreed: SubscriptionFilter,
      eventsList: Boolean,
      taskIds: List[String],
      id: Json
  ): Json =
    val filter = agreed.toJsonAST.toOption.collect { case Json.Obj(fields) => fields }
    val events =
      if eventsList then Chunk("eventsListChanged" -> Json.Bool(true)) else Chunk.empty
    val tasks =
      if taskIds.isEmpty then Chunk.empty
      else Chunk("taskIds" -> Json.Arr(taskIds.map(Json.Str(_))*))
    Json.Obj(
      "notifications" -> Json.Obj(filter.getOrElse(Chunk.empty) ++ events ++ tasks),
      "_meta" -> ChangeHub.subscriptionMeta(id)
    )

  private def listen(
      hub: ChangeHub,
      session: Session,
      topics: Set[Topic],
      taskIds: List[String],
      acknowledgement: JsonRpcMessage,
      subscriptionId: Json
  ): ZIO[R, McpError, Json] =
    ZIO.acquireReleaseWith(hub.registry.open(session.clientKey, topics))(opened =>
      ZIO.foreachDiscard(opened.toOption)(hub.registry.close)
    ) {
      case Left(refusal) => ZIO.fail(ChangeHub.listenerRefused(refusal))
      case Right(listener) =>
        // A task named in the filter is reported once at the start: its status as of now. A task
        // that changed between its handle and this request would otherwise never be reported.
        val initial = ZIO.foreachDiscard(taskIds)(id => listener.offer(Topic.task(id)))
        // Stdin EOF: nothing more can be read, and no reply is owed. `forkDaemon`, like every
        // fiber of a request (no weak reference to a parent); stopped with the request.
        (session.awaitInboundClosed *> listener.end(Listener.End.Abrupt)).forkDaemon.flatMap {
          watcher =>
            (session.send(acknowledgement) *> initial *> forward(session, listener, subscriptionId))
              // Signalled, not awaited: the watcher has nothing to finish.
              .ensuring(ZIO.fiberIdWith(id => watcher.interruptAsFork(id)))
        }
    }

  /** Write what becomes pending until the subscription ends. */
  private def forward(session: Session, listener: Listener, subscriptionId: Json): UIO[Json] =
    listener.take.flatMap {
      case Left(Listener.End.Abrupt) => ZIO.interrupt
      case Left(Listener.End.Graceful) => ZIO.succeed(ChangeHub.closure(subscriptionId))
      case Right(batch) =>
        session.sinkBacklog.flatMap { backlog =>
          if backlog >= limits.maxOutboundMessages then
            ZIO
              .logWarning(
                s"subscriptions/listen: the client has not read $backlog messages " +
                  s"(limits.maxOutboundMessages = ${limits.maxOutboundMessages}); the subscription " +
                  "is ended. The client learns of later changes when it listens again."
              ) *> session.cutOffSink.as(ChangeHub.closure(subscriptionId))
          else
            ZIO.foreachDiscard(batch) { topic =>
              // A task's notification carries its result, which can be megabytes: it is written
              // only once the transport has taken everything before it, so at most one waits. What
              // changes meanwhile stays pending, once per task.
              session.awaitSinkTaken.when(Topic.taskId(topic).isDefined) *>
                rendered(topic, subscriptionId).flatMap(ZIO.foreachDiscard(_)(session.send))
            } *> forward(session, listener, subscriptionId)
        }
    }

  /** A pending topic as the notification that is true NOW: a task is read when it is written, so
    * what is pending for a stream never holds a task's result, and a slow stream gets the latest
    * status only. (A notification already written and not yet read by an HTTP client does hold its
    * result, like any reply; [[forward]] writes one of those at a time.)
    */
  private def rendered(topic: Topic, subscriptionId: Json): UIO[Option[JsonRpcMessage]] =
    Topic.taskId(topic) match
      case None => ZIO.succeed(ChangeHub.notification(topic, Some(subscriptionId)))
      case Some(taskId) =>
        taskSnapshot.fold(ZIO.none)(_(taskId)).map {
          // Swept (its TTL passed) or evicted: there is no status left to report.
          case None => None
          case Some(task) =>
            val fields = task match
              case Json.Obj(values) => values
              case _ => Chunk.empty
            Some(
              JsonRpcMessage.Notification(
                Tasks.NotificationTasks,
                Some(Json.Obj(fields :+ ("_meta" -> ChangeHub.subscriptionMeta(subscriptionId))))
              )
            )
        }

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
          completion <- HandlerFailure.forReply("The completion provider")(
            handler(req, Some(ctx))
          )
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
      headers,
      changeHub
    )

/** How many resource URIs or task ids one `subscriptions/listen` request is acknowledged for: at
  * most `maxEntries` of each kind, and `maxChars` characters over both. What does not fit is left
  * out, in the order the client listed it; duplicates count once.
  */
private final class SubscriptionBudget(maxEntries: Int, maxChars: Int):

  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  private var chars: Long = 0L

  def admit(entries: List[String]): List[String] =
    val kept = List.newBuilder[String]
    val seen = scala.collection.mutable.HashSet.empty[String]
    val it = entries.iterator
    while it.hasNext && seen.size < maxEntries do
      val entry = it.next()
      if !seen.contains(entry) && chars + entry.length <= maxChars then
        chars += entry.length
        seen += entry
        kept += entry
    kept.result()
