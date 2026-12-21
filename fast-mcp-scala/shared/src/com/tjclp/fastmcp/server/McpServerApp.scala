package com.tjclp.fastmcp
package server

import zio.*

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.core.skills.McpSkill
import com.tjclp.fastmcp.macros.RegistrationMacro.*
import com.tjclp.fastmcp.server.skills.SkillProvider

/** Runtime-scan capture of annotated methods on a specific singleton type. The `inline given` in
  * the companion expands at the subclass's *instantiation* site — where `Self` is concrete — so the
  * embedded `scanAnnotationsQuiet[Self]` macro sees the real singleton and emits registrations for
  * every `@Tool` / `@Prompt` / `@Resource` method on it.
  */
trait SelfScan[Self]:
  def apply(core: McpServerCore[Any]): McpServerCore[Any]

object SelfScan:

  inline given [Self <: Singleton]: SelfScan[Self] = new SelfScan[Self]:
    def apply(core: McpServerCore[Any]): McpServerCore[Any] =
      core.scanAnnotationsQuiet[Self]

/** Declarative entry point for building an MCP server.
  *
  * Extend this trait on a top-level `object` to mount annotated tools/prompts/resources and/or
  * typed contracts. The transport is a phantom type parameter — compile-time dispatch selects
  * `runStdio()` or `runHttp()` based on the matching [[TransportRunner]] given.
  *
  * {{{
  *   object HelloWorld extends McpServerApp[Stdio, HelloWorld.type]:
  *     @Tool(name = Some("add"))
  *     def add(@Param("a") a: Int, @Param("b") b: Int): Int = a + b
  * }}}
  *
  * Override `name`, `version`, `settings`, or the `tools` / `prompts` / `staticResources` /
  * `templateResources` lists to compose annotation scanning with typed contracts, and `completion`
  * to answer `completion/complete`.
  *
  * The default `McpServerApp` flow pins `R = Any`, so annotated methods must return effects that
  * don't depend on a ZIO environment. For layer-aware servers, build an `McpServer.typed[R]`
  * directly and call `runHttp().provide(...)`.
  *
  * The ZIO `bootstrap` layer defaults to the transport's ([[TransportRunner.bootstrap]]): on stdio,
  * ZIO's default logger is replaced by the same format on stderr, because stdout is the wire
  * ([[transport.StdioLogging]]). To install your own logger, override it — as a `val`, which is how
  * `ZIOAppDefault` declares it:
  * {{{
  *   override val bootstrap: ZLayer[ZIOAppArgs, Any, Any] =
  *     Runtime.removeDefaultLoggers ++ Runtime.addLogger(myLogger)
  * }}}
  *
  * @tparam T
  *   transport marker ([[Transport.Stdio]] or [[Transport.Http]])
  * @tparam Self
  *   singleton type of the enclosing object; the annotation-scan macro targets this type so `@Tool`
  *   / `@Prompt` / `@Resource` methods declared alongside get registered
  */
trait McpServerApp[T <: Transport, Self <: Singleton](using
    runner: TransportRunner[T],
    factory: McpServerCoreFactory,
    selfScan: SelfScan[Self]
) extends zio.ZIOAppDefault:

  def name: String = getClass.getSimpleName.stripSuffix("$")
  def version: String = "0.1.0"
  def settings: McpServerSettings = McpServerSettings()

  def tools: List[McpTool[?, ?]] = Nil
  def prompts: List[McpPrompt[?]] = Nil
  def staticResources: List[McpStaticResource] = Nil
  def templateResources: List[McpTemplateResource[?]] = Nil

  /** The `completion/complete` provider (argument autocompletion for prompts and resource
    * templates). `None`, the default, registers nothing: the `completions` capability is not
    * advertised and the method answers `-32601`.
    * {{{
    *   override def completion: Option[CompletionHandler[Any]] = Some { (request, _) =>
    *     ZIO.succeed(Completion(languages.filter(_.startsWith(request.argument.value))))
    *   }
    * }}}
    */
  def completion: Option[CompletionHandler[Any]] = None

  /** Extensions to register ([[McpExtension]]): each is declared under `capabilities.extensions`
    * and its methods are routed. A duplicate identifier or a method-name collision fails startup.
    */
  def extensions: List[McpExtension[Any]] = Nil

  /** Event types to register (Events extension, [[core.McpEvent]]). */
  def events: List[McpEvent[?, ?, Any]] = Nil

  /** Skills to publish (Skills extension). Published as one atomic batch after the resources, so a
    * skill file colliding with a static resource fails startup instead of shadowing it.
    */
  def skills: List[McpSkill] = Nil

  /** Generated / remote / authorization-scoped skill catalogs (Skills extension). */
  def skillProviders: List[SkillProvider[Any]] = Nil

  /** Transport-provided runtime layer (stdio: ZIO logs to stderr, see [[transport.StdioLogging]]).
    * Override with your own `val` to install a different logger.
    */
  override val bootstrap: ZLayer[ZIOAppArgs, Any, Any] = runner.bootstrap

  final def buildCore: ZIO[Any, Throwable, McpServerCore[Any]] =
    val core = factory.build(name, version, settings)
    val _ = selfScan(core)
    for
      _ <- ZIO.foreachDiscard(tools)(core.tool(_))
      _ <- ZIO.foreachDiscard(prompts)(core.prompt(_))
      _ <- ZIO.foreachDiscard(staticResources)(core.resource(_))
      _ <- ZIO.foreachDiscard(templateResources)(core.resource(_))
      _ <- ZIO.foreachDiscard(completion)(core.completion(_))
      _ <- ZIO.foreachDiscard(extensions)(core.extension(_))
      _ <- ZIO.foreachDiscard(events)(core.event(_))
      _ <- ZIO.when(skills.nonEmpty)(core.skills(skills))
      _ <- ZIO.foreachDiscard(skillProviders)(core.skillProvider(_))
    yield core

  override final def run: ZIO[Any, Throwable, Unit] =
    buildCore.flatMap(runner.run)
