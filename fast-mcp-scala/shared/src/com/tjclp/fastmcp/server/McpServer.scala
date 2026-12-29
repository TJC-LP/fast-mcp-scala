package com.tjclp.fastmcp
package server

import zio.*

import com.tjclp.fastmcp.codec.DefaultDecodeContext
import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.core.wire.{CompleteRequestParams, Completion, Implementation}
import com.tjclp.fastmcp.core.skills.{McpSkill, SkillError}
import com.tjclp.fastmcp.server.manager.*
import com.tjclp.fastmcp.server.router.{McpRouter, RouterBuilder, SchemaValidator, ServerHooks}
import com.tjclp.fastmcp.server.skills.{SkillProvider, SkillRegistry}
import com.tjclp.fastmcp.server.transport.{HttpTransportBackend, StdioLogging, TransportBackend}

/** A completion provider for `completion/complete` (argument autocompletion): given the request
  * (ref + argument + optional context), return candidate values. Registered via
  * [[McpServer.completion]]; when one is registered the server advertises the `completions`
  * capability and routes `completion/complete` to it.
  */
type CompletionHandler[R] =
  (CompleteRequestParams, Option[McpContext]) => ZIO[R, Throwable, Completion]

/** The single, platform-neutral MCP server.
  *
  * Replaces the old `FastMcpServer` (JVM) and `JsMcpServer` (JS) with ONE class in `shared/`.
  * Registration (`tool` / `resource` / `prompt` / annotation scanning) lives entirely here against
  * the platform-neutral managers; the ONLY platform-specific piece is the [[TransportBackend]]
  * given, which drives stdin/stdout or the HTTP server. Identical behavior on JVM and Scala.js.
  *
  * Prefer the [[McpServer$]] factory (`McpServer("name")` / `McpServer.typed[R]("name")`) over
  * constructing this directly.
  *
  * @tparam R
  *   the ZIO environment all handlers may require; provided via `runHttp().provide(...)`.
  */
final class McpServer[R](
    val name: String = "FastMCPScala",
    val version: String = "0.1.0",
    val settings: McpServerSettings = McpServerSettings()
)(using backend: TransportBackend)
    extends McpServerCore[R]:

  // Embedded-JSON bounds (objects/arrays inside string arguments) and the number bounds in front
  // of every argument decoder follow the server's own limits.
  protected val decodeContext: McpDecodeContext =
    new DefaultDecodeContext(
      settings.limits.maxDepth,
      settings.limits.maxObjectFields,
      settings.limits.maxArrayElements,
      settings.limits.maxValues,
      settings.limits.maxNumberDigits,
      settings.limits.maxNumberExponent
    )

  val toolManager: ToolManager[R] = new ToolManager[R](settings.validateToolInput)
  val resourceManager: ResourceManager[R] = new ResourceManager[R]()
  val promptManager: PromptManager[R] = new PromptManager[R]()

  /** The Skills extension catalog. Mounted into the resource manager so skill files are ordinary
    * resources; consulted by the router for `skills/list`, `skills/get` and
    * `resources/directory/read`. Digests come from the platform backend (`MessageDigest` on the
    * JVM, the portable SHA-256 elsewhere).
    */
  val skillRegistry: SkillRegistry[R] =
    SkillRegistry.make[R](settings.skills, backend.sha256, resourceManager.describeConflict)
  resourceManager.addSource(skillRegistry)

  /** Who listens for change notifications, and which of them the settings turned on. Every router
    * this server builds delivers through it, so a publisher reaches the clients of whichever
    * transport is running.
    */
  private[fastmcp] val changeHub: router.ChangeHub = new router.ChangeHub(settings)

  // Optional argument-completion provider; when set, `completion/complete` is wired and the
  // `completions` capability is advertised. (Single handler, so a plain atomic holder, not a manager.)
  private val completionRef =
    new java.util.concurrent.atomic.AtomicReference[Option[CompletionHandler[R]]](None)

  // Registered extensions, in registration order; read when the router is built.
  private val extensionsRef =
    new java.util.concurrent.atomic.AtomicReference[Vector[McpExtension[R]]](Vector.empty)

  // --- Registration (the trait's overloads delegate to these four abstracts) ---

  override def tool[R1 >: R](
      definition: ToolDefinition,
      handler: ContextualToolHandler[R1],
      options: ToolRegistrationOptions
  ): ZIO[Any, Throwable, McpServerCore[R]] =
    registerTool(definition, handler, options, deferTask = false)

  override private[fastmcp] def registerTool[R1 >: R](
      definition: ToolDefinition,
      handler: ContextualToolHandler[R1],
      options: ToolRegistrationOptions,
      deferTask: Boolean
  ): ZIO[Any, Throwable, McpServerCore[R]] =
    toolManager
      .addTool(
        definition.name,
        handler.asInstanceOf[ContextualToolHandler[R]],
        definition,
        options,
        deferTask
      )
      .zipLeft(changeHub.toolsListChanged)
      // Before the server runs, the start reports it: a logger that is safe on stdio is not
      // installed yet. After that, the loggers of the running server are used.
      .zipLeft(
        ZIO.foreachDiscard(servingFiberRefs.get)(refs =>
          (ZIO.setFiberRefs(refs) *> warnUnenforcedTools(_ == definition.name)).fork
            .flatMap(_.await)
        )
      )
      .as(this)

  // Of the fiber that built the last router: what a tool registered later is reported with.
  private val servingFiberRefs =
    new java.util.concurrent.atomic.AtomicReference[Option[FiberRefs]](None)

  /** One WARN per tool whose advertised `inputSchema` declares what the server does not enforce. */
  private def warnUnenforcedTools(selected: String => Boolean): UIO[Unit] =
    warnUnenforced(
      "tool",
      toolInputValidation.collect {
        case (tool, report) if selected(tool) && report.enforced => tool -> report.unenforced
      }
    )

  private def warnUnenforced(kind: String, unenforced: Map[String, List[String]]): UIO[Unit] =
    ZIO.foreachDiscard(unenforced.toList.sortBy(_._1).filter { (name, gaps) =>
      gaps.nonEmpty && !settings.acknowledgedUnenforcedSchemas(name)
    }) { (name, gaps) =>
      ZIO.logWarning(
        s"The inputSchema of $kind '$name' declares constraints that the server advertises and " +
          s"does not enforce: ${gaps.mkString(", ")}. A request that breaks them reaches the " +
          "handler. Check them in the handler or in the type's decoder (the decoders of " +
          "java.time, UUID, URI and Set parameters already do), then list the name in " +
          "McpServerSettings.acknowledgedUnenforcedSchemas."
      )
    }

  override def resource[R1 >: R](
      definition: ResourceDefinition,
      handler: ResourceHandler[R1]
  ): ZIO[Any, Throwable, McpServerCore[R]] =
    resourceManager
      .addStaticResource(definition.uri, handler.asInstanceOf[ResourceHandler[R]], definition)
      .zipLeft(changeHub.resourcesListChanged)
      .as(this)

  override def resourceTemplate[R1 >: R](
      definition: ResourceDefinition,
      handler: ResourceTemplateHandler[R1]
  ): ZIO[Any, Throwable, McpServerCore[R]] =
    resourceManager
      .addTemplateResource(
        definition.uri,
        handler.asInstanceOf[ResourceTemplateHandler[R]],
        definition
      )
      .zipLeft(changeHub.resourcesListChanged)
      .as(this)

  override def prompt[R1 >: R](
      definition: PromptDefinition,
      handler: PromptHandler[R1]
  ): ZIO[Any, Throwable, McpServerCore[R]] =
    promptManager
      .addPrompt(definition.name, handler.asInstanceOf[PromptHandler[R]], definition)
      .zipLeft(changeHub.promptsListChanged)
      .as(this)

  override def promptContextual[R1 >: R](
      definition: PromptDefinition,
      handler: ContextualPromptHandler[R1]
  ): ZIO[Any, Throwable, McpServerCore[R]] =
    promptManager
      .addContextualPrompt(
        definition.name,
        handler.asInstanceOf[ContextualPromptHandler[R]],
        definition
      )
      .zipLeft(changeHub.promptsListChanged)
      .as(this)

  /** Register the `completion/complete` argument-completion provider. Advertises the `completions`
    * capability and routes completion requests to `handler`.
    */
  override def completion[R1 >: R](
      handler: CompletionHandler[R1]
  ): ZIO[Any, Throwable, McpServerCore[R]] =
    ZIO.succeed {
      completionRef.set(Some(handler.asInstanceOf[CompletionHandler[R]]))
      this
    }

  /** Register an extension: its declaration joins `capabilities.extensions` and its methods are
    * routed. Check and insertion are one step, so two registrations cannot both take an identifier
    * or a method name.
    */
  override def extension(extension: McpExtension[R]): ZIO[Any, Throwable, McpServerCore[R]] =
    ZIO.suspendSucceed {
      @scala.annotation.tailrec
      def register(): Option[String] =
        val current = extensionsRef.get()
        router.ExtensionSupport.registrationProblem(current, extension) match
          case Some(problem) => Some(problem)
          case None =>
            if extensionsRef.compareAndSet(current, current :+ extension) then None
            else register()
      register() match
        case Some(problem) => ZIO.fail(new IllegalArgumentException(problem))
        case None => ZIO.succeed(this)
    }

  // The Events extension's event types; consulted by the router at each request.
  private val eventRegistry =
    new router.EventRegistry[R](decodeContext, settings = settings.events)

  // Belongs to the server and not to a router: a subscription outlives requests, and is the same one
  // on every transport. Built with the clock of the first router.
  private val webhooksRef =
    new java.util.concurrent.atomic.AtomicReference[Option[webhook.WebhookSubscriptions[R]]](None)

  private def webhooksOn(
      clock: ServerClock,
      fiberRefs: FiberRefs
  ): Option[webhook.WebhookSubscriptions[R]] =
    settings.events.webhooks.flatMap(webhooks =>
      webhooksRef.updateAndGet(
        _.orElse(
          Some(
            new webhook.WebhookSubscriptions[R](
              eventRegistry,
              new router.EventFeeds(eventRegistry, clock),
              webhooks,
              settings.limits.jsonBounds,
              clock,
              backend.randomId(),
              backend.sha256,
              changeHub,
              fiberRefs
            )
          )
        )
      )
    )

  /** The webhook subscriptions, once a router was built. */
  private[fastmcp] def webhooks: Option[webhook.WebhookSubscriptions[R]] = webhooksRef.get()

  /** Webhook subscriptions are resumed when the server starts to serve and stopped when it ends. */
  private def servingWebhooks[A](serve: ZIO[R, Throwable, A]): ZIO[R, Throwable, A] =
    webhooks.fold(serve)(webhooks =>
      ZIO.acquireReleaseWith(webhooks.start)(_ => webhooks.stop)(_ => serve)
    )

  override def event(event: McpEvent[?, ?, R]): ZIO[Any, Throwable, McpServerCore[R]] =
    ZIO
      .suspendSucceed(ZIO.fromEither(eventRegistry.register(event)))
      .mapError(new IllegalArgumentException(_))
      .zipLeft(changeHub.eventsListChanged)
      .as(this)

  override def toolInputValidation: Map[String, ToolInputValidation] =
    toolManager.inputValidationReport

  // --- Skills (io.modelcontextprotocol/skills) ---

  // Skill files are ordinary resources, and the Skills extension defines no notification of its
  // own: a change of the catalog is a change of the resource list.
  override def skills(skills: List[McpSkill]): ZIO[Any, Throwable, McpServerCore[R]] =
    skillRegistry
      .publish(skills)
      .mapError(e => new SkillError.Exception(e))
      .zipLeft(changeHub.resourcesListChanged)
      .as(this)

  override def removeSkills(rootUris: List[String]): ZIO[Any, Throwable, McpServerCore[R]] =
    skillRegistry.remove(rootUris).zipLeft(changeHub.resourcesListChanged).as(this)

  override def skillProvider[R1 >: R](
      provider: SkillProvider[R1]
  ): ZIO[Any, Throwable, McpServerCore[R]] =
    skillRegistry
      .addProvider(provider.asInstanceOf[SkillProvider[R]])
      .mapError(e => new SkillError.Exception(e))
      .zipLeft(changeHub.resourcesListChanged)
      .as(this)

  // --- Change notifications ---

  override def notifyResourceUpdated(uri: String): UIO[Unit] = changeHub.resourceUpdated(uri)
  override def notifyToolsListChanged: UIO[Unit] = changeHub.toolsListChanged
  override def notifyPromptsListChanged: UIO[Unit] = changeHub.promptsListChanged
  override def notifyResourcesListChanged: UIO[Unit] = changeHub.resourcesListChanged
  override def notifyEventsListChanged: UIO[Unit] = changeHub.eventsListChanged

  // --- Lifecycle ---

  /** Build the immutable router from the (now-populated) managers + settings. Allocates a
    * [[TaskManager]] only when tasks are enabled.
    */
  private[fastmcp] def buildRouter: IO[Throwable, McpRouter[R]] =
    buildRouterWithTasks.map(_._1)

  /** [[buildRouter]] that also hands back the [[TaskManager]] (when tasks are enabled) so the serve
    * loops (and the JS `startStatefulHttp()` / `startStatelessHttp()` handles) can stop its sweeper
    * and interrupt running tasks on shutdown.
    */
  private[fastmcp] def buildRouterWithTasks: IO[Throwable, (McpRouter[R], Option[TaskManager[R]])] =
    buildRouterWithTasksOn(ServerClock.system)

  /** [[buildRouter]] on `clock`: the router, the sessions its transports build and the task manager
    * all read it. For tests that move time themselves (CONTRIBUTING.md, "Tests and time").
    */
  private[fastmcp] def buildRouterOn(clock: ServerClock): IO[Throwable, McpRouter[R]] =
    buildRouterWithTasksOn(clock).map(_._1)

  private[fastmcp] def buildRouterWithTasksOn(
      clock: ServerClock
  ): IO[Throwable, (McpRouter[R], Option[TaskManager[R]])] =
    val taskMgr: UIO[Option[TaskManager[R]]] =
      if settings.tasks.enabled then
        TaskManager.make[R](settings.tasks, backend.randomId(), clock).map(Some(_))
      else ZIO.none
    // MCP Apps: "Resource MUST exist on the server". Registration is effectful and unordered (a
    // tool may be registered before the UI resource it names), so the reference is checked here,
    // once everything is registered, and a dangling one fails startup.
    val uiReferences: IO[Throwable, Unit] =
      ZIO.suspendSucceed {
        router.AppsSupport.referenceProblems(toolManager.listDefinitions(), resourceManager) match
          case Nil => ZIO.unit
          case problems => ZIO.fail(new IllegalArgumentException(problems.mkString("; ")))
      }
    val warnings = warnUnenforcedTools(_ => true) *>
      ZIO.suspendSucceed(warnUnenforced("event type", eventRegistry.unenforced))
    (uiReferences *> warnings *> taskMgr <*> ZIO.getFiberRefs).map { (tm, fiberRefs) =>
      servingFiberRefs.set(Some(fiberRefs))
      val router = RouterBuilder.buildOn[R](
        clock = clock,
        serverInfo = Implementation(name = name, version = version),
        instructions = settings.instructions,
        toolManager = toolManager,
        promptManager = promptManager,
        resourceManager = resourceManager,
        settings = settings,
        taskManager = tm,
        completionHandler = completionRef.get(),
        validator = SchemaValidator.permissive,
        extraMiddlewares = Nil,
        hooks = ServerHooks.noop[R],
        skillRegistry = Some(skillRegistry),
        extensions = extensionsRef.get().toList,
        changeHub = Some(changeHub),
        eventRegistry = Some(eventRegistry),
        webhooks = webhooksOn(clock, fiberRefs)
      )
      (router, tm)
    }

  /** stdout is the wire: if ZIO's stock stdout logger is still installed (a `ZIOAppDefault` that
    * calls `runStdio()` directly, without `McpServerApp`'s `bootstrap`), it is swapped for the same
    * format on stderr for the loop's lifetime; user-installed loggers are left alone
    * ([[transport.StdioLogging]]).
    */
  override def runStdio(): ZIO[R, Throwable, Unit] =
    StdioLogging.redirectDefaultLoggers {
      backend.containingStackOverflow {
        buildRouterWithTasks.flatMap { (router, tm) =>
          servingWebhooks(backend.serveStdio(router, settings))
            .ensuring(tm.fold(ZIO.unit)(_.shutdown))
        }
      }
    }

  override def runHttp()(using http: HttpTransportBackend): ZIO[R, Throwable, Unit] =
    backend.containingStackOverflow {
      buildRouterWithTasks.flatMap { (router, tm) =>
        servingWebhooks(http.serveHttp(router, settings)).ensuring(tm.fold(ZIO.unit)(_.shutdown))
      }
    }

/** The public `McpServer` factory — one definition for both platforms (replaces the per-platform
  * `McpServerBuilders`). Each platform need only provide a `given TransportBackend` in scope.
  *
  * {{{
  *   val server = McpServer("MyServer", "0.1.0")            // McpServer[Any]
  *   val typed  = McpServer.typed[Client]("MyServer")       // McpServer[Client]
  *   typed.runHttp().provide(Client.default)
  * }}}
  */
object McpServer:

  /** Lets the shared `McpServerApp` sugar build a server without naming the concrete type. */
  given (using TransportBackend): McpServerCoreFactory with

    def build(name: String, version: String, settings: McpServerSettings): McpServerCore[Any] =
      new McpServer[Any](name, version, settings)

  def apply(
      name: String = "FastMCPScala",
      version: String = "0.1.0",
      settings: McpServerSettings = McpServerSettings()
  )(using TransportBackend): McpServer[Any] =
    new McpServer[Any](name, version, settings)

  /** Layer-aware factory: `McpServer.typed[Client]("name")` → `McpServer[Client]`; complete
    * `runHttp()` / `runStdio()` with `.provide(...)`.
    */
  def typed[R](
      name: String = "FastMCPScala",
      version: String = "0.1.0",
      settings: McpServerSettings = McpServerSettings()
  )(using TransportBackend): McpServer[R] =
    new McpServer[R](name, version, settings)

  /** Create + run on HTTP in one step (streamable by default; `settings.stateless = true` for
    * stateless).
    */
  def http(
      name: String = "FastMCPScala",
      version: String = "0.1.0",
      settings: McpServerSettings = McpServerSettings()
  )(using TransportBackend, HttpTransportBackend): ZIO[Any, Throwable, Unit] =
    ZIO.succeed(apply(name, version, settings)).flatMap(_.runHttp())

  /** Create + run on stdio in one step. */
  def stdio(
      name: String = "FastMCPScala",
      version: String = "0.1.0",
      settings: McpServerSettings = McpServerSettings()
  )(using TransportBackend): ZIO[Any, Throwable, Unit] =
    ZIO.succeed(apply(name, version, settings)).flatMap(_.runStdio())
