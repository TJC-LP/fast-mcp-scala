package com.tjclp.fastmcp.server.router

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.core.wire.Implementation
import com.tjclp.fastmcp.server.webhook.WebhookSubscriptions
import com.tjclp.fastmcp.server.{CompletionHandler, McpExtension, McpServerSettings, ServerClock}
import com.tjclp.fastmcp.server.manager.{PromptManager, ResourceManager, TaskManager, ToolManager}
import com.tjclp.fastmcp.server.skills.SkillRegistry

/** Assembles an [[McpRouter]] from the populated managers + settings.
  *
  * Honest-capabilities principle: a method's built-in handler is registered ONLY when its backing
  * content exists (tools registered ⇒ `tools/list`+`tools/call`; prompts ⇒ the `prompts` group;
  * etc.). Since [[McpRouter.deriveCapabilities]] reads the registered method set, capabilities can
  * never over-advertise — issue #56 cannot recur.
  *
  * Called by the server orchestrator at `runStdio()` / `runHttp()`, after registration is done.
  */
object RouterBuilder:

  // Binary compatibility with 1.0.x: the 11-parameter `build`, from before the Skills extension.
  // No skill registry is wired.
  private[fastmcp] def build[R](
      serverInfo: Implementation,
      instructions: Option[String],
      toolManager: ToolManager[R],
      promptManager: PromptManager[R],
      resourceManager: ResourceManager[R],
      settings: McpServerSettings,
      taskManager: Option[TaskManager[R]],
      completionHandler: Option[CompletionHandler[R]],
      validator: SchemaValidator,
      extraMiddlewares: List[Middleware[R]],
      hooks: ServerHooks[R]
  ): McpRouter[R] =
    build(
      serverInfo,
      instructions,
      toolManager,
      promptManager,
      resourceManager,
      settings,
      taskManager,
      completionHandler,
      validator,
      extraMiddlewares,
      hooks,
      skillRegistry = None
    )

  def build[R](
      serverInfo: Implementation,
      instructions: Option[String],
      toolManager: ToolManager[R],
      promptManager: PromptManager[R],
      resourceManager: ResourceManager[R],
      settings: McpServerSettings,
      taskManager: Option[TaskManager[R]] = None,
      completionHandler: Option[CompletionHandler[R]] = None,
      validator: SchemaValidator = SchemaValidator.permissive,
      extraMiddlewares: List[Middleware[R]] = Nil,
      hooks: ServerHooks[R] = ServerHooks.noop[R],
      skillRegistry: Option[SkillRegistry[R]] = None
  ): McpRouter[R] =
    buildOn(
      ServerClock.system,
      serverInfo,
      instructions,
      toolManager,
      promptManager,
      resourceManager,
      settings,
      taskManager,
      completionHandler,
      validator,
      extraMiddlewares,
      hooks,
      skillRegistry
    )

  /** [[build]] with the router's clock stated ([[McpRouter.clock]]) and the registered extensions.
    * A `taskManager` passed here should have been built on the same clock; the caller has checked
    * `extensions` with [[ExtensionSupport.registrationProblem]] (`McpServer.extension` does).
    *
    * The public [[build]] does not take extensions: `RouterBuilder.build[Any]` is used as a
    * 12-argument function value by code compiled against 1.1.0 - 1.2.0
    * (`downstream.SourceCompatibilityTest`), and a thirteenth parameter would not compile there.
    */
  private[fastmcp] def buildOn[R](
      clock: ServerClock,
      serverInfo: Implementation,
      instructions: Option[String],
      toolManager: ToolManager[R],
      promptManager: PromptManager[R],
      resourceManager: ResourceManager[R],
      settings: McpServerSettings,
      taskManager: Option[TaskManager[R]],
      completionHandler: Option[CompletionHandler[R]],
      validator: SchemaValidator,
      extraMiddlewares: List[Middleware[R]],
      hooks: ServerHooks[R],
      skillRegistry: Option[SkillRegistry[R]],
      extensions: List[McpExtension[R]] = Nil,
      // The server's change notifications (`McpServer` owns the hub). Without one nothing is
      // delivered, so nothing is advertised either, whatever the settings say.
      changeHub: Option[ChangeHub] = None,
      eventRegistry: Option[EventRegistry[R]] = None,
      webhooks: Option[WebhookSubscriptions[R]] = None
  ): McpRouter[R] =
    // Events extension: declared and routed when the server has an event type, or said that its
    // event types will change.
    val events = eventRegistry.filter(registry => registry.nonEmpty || registry.listChanged)
    val tasksOn = settings.tasks.enabled && taskManager.isDefined
    val changes =
      if changeHub.isDefined then settings.changeNotifications
      else
        settings.changeNotifications
          .copy(tools = false, prompts = false, resources = false, resourceSubscriptions = false)

    // Skills extension: declared when explicitly enabled or when a skill / provider is registered.
    // A declaring server MUST also declare `resources` (skill files are read via resources/read),
    // so an enabled catalog counts as "has resources" even when it is empty.
    val skillsOn = skillRegistry.exists(r => settings.skills.enabled || r.nonEmpty)
    val directoryReadOn =
      skillsOn && settings.skills.directoryRead && skillRegistry.exists(_.directoryReadSupported)

    // A kind whose list-changed notification is on is declared and routed even when nothing of
    // that kind is registered yet: the server said its list will change, and the first one
    // registered later must find its list method answering, not `-32601`.
    val resourceDefs = resourceManager.listDefinitions()
    val hasTools = toolManager.listDefinitions().nonEmpty || changes.tools
    val hasStatic = resourceDefs.exists(!_.isTemplate)
    val hasTemplates = resourceDefs.exists(_.isTemplate)
    val hasResources = hasStatic || hasTemplates || skillsOn || changes.resources
    val hasPrompts = promptManager.listDefinitions().nonEmpty || changes.prompts
    val hasCompletion = completionHandler.isDefined
    // Read per request when the resource list may change, so a template registered later is
    // listed; otherwise decided once, as before.
    val exposeTemplates =
      (hasTemplates || changes.resources) && settings.exposeTemplatesEndpoint
    val loggingEnabled = settings.loggingEnabled
    // Subscribe only matters when resources exist; advertised + wired only when opted in — by the
    // legacy-only `resourcesSubscribe`, or by `changeNotifications.resourceSubscriptions`, which
    // covers both eras.
    val resourcesSubscribe =
      (settings.resourcesSubscribe || changes.resourceSubscriptions) && hasResources

    // Which request methods this server will answer — drives capability derivation.
    val methods: Set[String] = Set(
      Methods.ServerDiscover,
      Methods.SubscriptionsListen,
      Methods.Ping,
      Methods.Initialize
    ) ++
      Option.when(hasTools)(Set(Methods.ToolsList, Methods.ToolsCall)).getOrElse(Set.empty) ++
      Option
        .when(hasResources)(Set(Methods.ResourcesList, Methods.ResourcesRead))
        .getOrElse(Set.empty) ++
      // templates/list is part of the `resources` capability — clients (e.g. MCP Inspector) probe
      // it unconditionally, and -32601 renders as an error. Register it whenever resources exist;
      // whether actual templates are LISTED stays behind `exposeTemplatesEndpoint` (Builtins).
      Option.when(hasResources)(Set(Methods.ResourcesTemplatesList)).getOrElse(Set.empty) ++
      Option.when(hasPrompts)(Set(Methods.PromptsList, Methods.PromptsGet)).getOrElse(Set.empty) ++
      Option.when(hasCompletion)(Set(Methods.CompletionComplete)).getOrElse(Set.empty) ++
      Option.when(loggingEnabled)(Set(Methods.LoggingSetLevel)).getOrElse(Set.empty) ++
      Option
        .when(resourcesSubscribe)(Set(Methods.ResourcesSubscribe, Methods.ResourcesUnsubscribe))
        .getOrElse(Set.empty) ++
      Option.when(skillsOn)(Set(Methods.SkillsList, Methods.SkillsGet)).getOrElse(Set.empty) ++
      Option.when(directoryReadOn)(Set(Methods.ResourcesDirectoryRead)).getOrElse(Set.empty)

    // The older all-or-nothing switch of the router's public constructor; the per-kind flags
    // travel in `changes`.
    val listChanged = false

    // MCP Apps: declared when the server has a UI resource or a tool that names one, never
    // otherwise, so a server without UI sends the capabilities it always sent.
    val extensionDeclarations =
      AppsSupport.declaration(toolManager.listDefinitions(), resourceDefs) ++
        ExtensionSupport.declarations(extensions)

    val capabilities =
      McpRouter.deriveCapabilities(
        methods,
        tasksOn,
        resourcesSubscribe,
        changes,
        extensionDeclarations
      )
    val modernCapabilities =
      McpRouter.toModernCapabilities(
        capabilities,
        tasksOn,
        changes.resourceSubscriptions,
        events.map(_.declaration)
      )

    val builtins = new Builtins[R](
      serverInfo = serverInfo,
      instructions = instructions,
      capabilities = capabilities,
      modernCapabilities = modernCapabilities,
      toolManager = toolManager,
      promptManager = promptManager,
      resourceManager = resourceManager,
      tasksEnabled = tasksOn,
      exposeTemplates = exposeTemplates,
      completionHandler = completionHandler,
      hooks = hooks,
      limits = settings.limits,
      skills = skillRegistry.filter(_ => skillsOn),
      skillSettings = settings.skills,
      changeHub = changeHub,
      taskSnapshot = taskManager.filter(_ => tasksOn).map(TaskHandlers.snapshotOf),
      maskToolErrors = settings.maskToolErrors
    )

    val taskHandlers = taskManager.map(tm => new TaskHandlers[R](tm))
    // `notifications/tasks`: each status change of a task marks it for the listeners that named
    // it. One hook per task manager; a manager built without a hub tells nobody.
    for
      hub <- changeHub
      tm <- taskManager if tasksOn
    do tm.onStatusChanged(hub.taskChanged)

    // Map each registered method to its built-in handler.
    // Extension methods first: a built-in of the same name, which registration refuses, would win.
    val requestHandlers: Map[String, RequestHandler[R]] =
      ExtensionSupport.requestHandlers(extensions, changeHub) ++
        events.fold(Map.empty)(registry =>
          EventRegistry
            .requestHandlers(
              registry,
              new EventStreams(registry, new EventFeeds(registry, clock), settings, clock),
              webhooks,
              changeHub
            )
        ) ++ Map(
          Methods.ServerDiscover -> builtins.discover,
          Methods.SubscriptionsListen -> builtins.subscriptionsListen,
          Methods.Ping -> builtins.ping,
          Methods.Initialize -> builtins.initialize
        ) ++
        (if hasTools then
           Map(Methods.ToolsList -> builtins.toolsList, Methods.ToolsCall -> builtins.toolsCall)
         else Map.empty) ++
        (if hasResources then
           Map(
             Methods.ResourcesList -> builtins.resourcesList,
             Methods.ResourcesRead -> builtins.resourcesRead
           )
         else Map.empty) ++
        (if resourcesSubscribe then
           Map(
             Methods.ResourcesSubscribe -> builtins.resourcesSubscribe,
             Methods.ResourcesUnsubscribe -> builtins.resourcesUnsubscribe
           )
         else Map.empty) ++
        (if hasResources then Map(Methods.ResourcesTemplatesList -> builtins.resourcesTemplatesList)
         else Map.empty) ++
        (if hasPrompts then
           Map(
             Methods.PromptsList -> builtins.promptsList,
             Methods.PromptsGet -> builtins.promptsGet
           )
         else Map.empty) ++
        (if loggingEnabled then Map(Methods.LoggingSetLevel -> builtins.loggingSetLevel)
         else Map.empty) ++
        (if hasCompletion then Map(Methods.CompletionComplete -> builtins.complete)
         else Map.empty) ++
        (if skillsOn then
           Map(Methods.SkillsList -> builtins.skillsList, Methods.SkillsGet -> builtins.skillsGet)
         else Map.empty) ++
        (if directoryReadOn then
           Map(Methods.ResourcesDirectoryRead -> builtins.resourcesDirectoryRead)
         else Map.empty) ++
        (taskHandlers match
          case Some(th) if tasksOn =>
            Map(
              Tasks.MethodTasksGet -> th.get,
              Tasks.MethodTasksUpdate -> th.update,
              Tasks.MethodTasksList -> th.list,
              Tasks.MethodTasksCancel -> th.cancel,
              Tasks.MethodTasksResult -> th.result
            )
          case _ => Map.empty
        )

    val notificationHandlers: Map[String, NotificationHandler[R]] =
      Map(com.tjclp.fastmcp.core.wire.NotificationMethods.Initialized -> builtins.initialized)

    // Chain order (head = outermost): the unknown-tool check (plus any router-level validator)
    // runs first, then task augmentation, then the handler. Input-schema enforcement itself is in
    // ToolManager.callTool, so it covers every path that reaches a handler.
    val middlewares: List[Middleware[R]] =
      (new ValidationMiddleware[R](validator, toolManager) :: Nil) ++
        taskManager.filter(_ => tasksOn).map(tm => new TaskMiddleware[R](tm, toolManager)).toList ++
        extraMiddlewares

    new McpRouter[R](
      serverInfo = serverInfo,
      requestHandlers = requestHandlers,
      notificationHandlers = notificationHandlers,
      middlewares = middlewares,
      hooks = hooks,
      toolInputSchemas =
        toolManager.listDefinitions().map(d => d.name -> d.inputSchema.toAst).toMap,
      tasksEnabled = tasksOn,
      resourcesSubscribe = resourcesSubscribe,
      listChanged = listChanged,
      limits = settings.limits,
      clock = clock,
      extensionDeclarations = extensionDeclarations,
      changes = changes,
      // The snapshot above is the tools of this moment. A server that announces tool changes is
      // asked at each call instead, so a tool registered later has its header rules checked.
      toolInputSchemaOf = Option.when(changes.tools)((name: String) =>
        toolManager.getToolDefinition(name).map(_.inputSchema.toAst)
      ),
      events = events
    )
