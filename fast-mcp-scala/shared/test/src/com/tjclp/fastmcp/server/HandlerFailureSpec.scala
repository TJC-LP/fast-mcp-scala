package com.tjclp.fastmcp.server

import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.Assertion
import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.jsonrpc.McpError
import com.tjclp.fastmcp.server.router.{McpRouter, Session}
import com.tjclp.fastmcp.server.transport.MessageLoop

/** Stands in for a path, a host name or a statement in an exception's message. */
private val Marker = "/srv/secret/db.sqlite"

final class HfInternalException(message: String) extends RuntimeException(message)
final class HfSilentException extends RuntimeException

case class HfArgs(value: String = "")
case class HfNumber(n: Int)
case class HfResult(value: String)

case class HfParams(value: Option[String] = None)

object HfParams:
  given JsonDecoder[HfParams] = DeriveJsonDecoder.gen[HfParams]

object HfAnnotated:

  private def broken(): Nothing = throw new HfInternalException(Marker)

  @Tool(name = Some("ann-throws"))
  def throws(value: String = ""): String = broken()

  @Tool(name = Some("ann-effect-throws"))
  def effectThrows(value: String = ""): ZIO[Any, Throwable, String] = broken()

  @Tool(name = Some("ann-step-throws"))
  def stepThrows(value: String = ""): ZIO[Any, Throwable, String] = ZIO.unit.map(_ => broken())

  @Tool(name = Some("ann-silent"))
  def silent(value: String = ""): String = throw new HfSilentException

  @Tool(name = Some("ann-npe"))
  def npe(value: String = ""): String = throw new NullPointerException(s"field of $Marker")

  @Tool(name = Some("ann-only-cause"))
  def onlyCause(value: String = ""): String =
    throw new RuntimeException(new HfSilentException)

  @Tool(name = Some("ann-deliberate"))
  def deliberate(value: String = ""): String = throw McpError.invalidParams("pick another value")

  @Tool(name = Some("ann-number"))
  def number(n: Int): String = n.toString

  @Prompt(name = Some("ann-prompt"))
  def prompt(value: String = ""): String = broken()

  @Prompt(name = Some("ann-number-prompt"))
  def numberPrompt(n: Int): String = n.toString

  @Resource(uri = "ann://broken")
  def resource(): String = broken()

/** What a client is told, and what is logged, when code of the server's author fails: an exception
  * thrown while the handler's effect is built, by a step of it, by an encoder, or as a defect.
  * Compiled into the JVM, Scala.js and Scala Native test modules.
  */
class HandlerFailureSpec extends AsyncFunSuite:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def run[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

  private def broken(): Nothing = throw new HfInternalException(Marker)

  private object provider extends SkillProvider[Any]:
    override val namespaces = List(SkillUri.unsafeParse("skill://broken"))
    override def list(context: McpContext) = ZIO.fail(new HfInternalException(Marker))
    override def get(uri: String, context: McpContext) =
      if uri.contains("deliberate") then ZIO.fail(McpError.forbidden("not yours")) else broken()
    override def read(uri: String, context: McpContext) = ZIO.die(new HfInternalException(Marker))
    override def readDirectory(uri: String, context: McpContext) =
      ZIO.unit.map(_ => broken())

  private val event = McpEvent[HfParams, HfParams]("broken.event", "Fails")(using
    summon[ToolSchemaProvider[HfParams]],
    summon,
    summon,
    summon
  ).poll((_, _) => broken())((_, _) => ZIO.fail(new HfInternalException(Marker)))

  private def serverOf(settings: McpServerSettings): Task[McpRouter[Any]] =
    val server = McpServer("Failures", "0.1.0", settings)
    for
      _ <- ZIO.attempt(server.scanAnnotations[HfAnnotated.type])
      _ <- server.tool(McpTool[HfArgs, String](name = "typed-throws")(_ => broken()))
      _ <- server.tool(
        McpTool[HfArgs, String](name = "typed-effect-throws")(_ =>
          if true then broken() else ZIO.succeed("")
        )
      )
      _ <- server.tool(
        McpTool[HfArgs, String](name = "typed-dies")(_ => ZIO.die(new HfInternalException(Marker)))
      )
      _ <- server.tool(
        McpTool[HfArgs, String](name = "typed-fails")(_ => ZIO.fail(new HfInternalException(Marker)))
      )
      _ <- server.tool {
        given McpEncoder[HfResult] = McpEncoder.instance(_ => broken())
        McpTool[HfArgs, HfResult](name = "typed-encoder")(a => HfResult(a.value))
      }
      _ <- server.prompt(
        McpPrompt[HfArgs](name = "typed-prompt")(_ => ZIO.die(new HfInternalException(Marker)))
      )
      _ <- server.prompt(
        McpPrompt[HfArgs](name = "deliberate-prompt")(_ =>
          ZIO.fail(McpError.invalidParams("no such chapter"))
        )
      )
      _ <- server.resource[Any](ResourceDefinition("raw://broken", None, None), () => broken())
      _ <- server.resourceTemplate[Any](
        ResourceDefinition(
          "raw://{id}/broken",
          None,
          None,
          arguments = Some(List(ResourceArgument("id", None)))
        ),
        (_: Map[String, String]) => ZIO.unit.map(_ => broken())
      )
      _ <- server.completion[Any]((_, _) => broken())
      _ <- server.extension(
        McpExtension("com.example/broken").method("com.example/broken") {
          (_: HfParams, _: McpContext) => (broken(): ZIO[Any, Throwable, String])
        }
      )
      _ <- server.skillProvider[Any](provider)
      _ <- server.event(event)
      router <- server.buildRouter
    yield router

  /** The reply to `method` on a 2026-07-28 request or on a legacy session, and the log of it. */
  private def ask(
      method: String,
      params: String,
      modern: Boolean,
      settings: McpServerSettings = McpServerSettings()
  ): Task[(String, List[String])] =
    val log = new AtomicReference(List.empty[String])
    val capture = ZLogger.default
      .map { line => val _ = log.updateAndGet(line :: _) }
      .filterLogLevel(_ >= LogLevel.Warning)
    val meta =
      if !modern then ""
      else
        (if params.isEmpty then "" else ",") +
          """"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}"""
    val frame = s"""{"jsonrpc":"2.0","id":7,"method":"$method","params":{$params$meta}}"""
    val asked = for
      router <- serverOf(settings)
      session <- Session.make("failures")
      _ <- MessageLoop
        .handleFrame(
          router,
          session,
          """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}"""
        )
        .unless(modern)
      reply <- MessageLoop.handleFrame(router, session, frame)
    yield (reply.getOrElse("no reply"), log.get())
    asked.provideLayer(Runtime.removeDefaultLoggers ++ Runtime.addLogger(capture))

  private def eras(check: Boolean => Task[Assertion]): Future[Assertion] =
    run(check(true) *> check(false))

  /** Fixed text to the client, the exception once in the log, nothing of the call in either. */
  private def assertHidden(reply: String, log: List[String], text: String): Assertion =
    assert(reply.contains(s""""message":"$text""""), reply)
    assert(!reply.contains("secret") && !reply.contains("Exception"), reply)
    assert(log.count(_.contains(Marker)) == 1, log)
    assert(!log.mkString.contains("client-value"), log)

  private val hidden = List(
    ("prompts/get", """"name":"ann-prompt","arguments":{"value":"client-value"}""", "Error rendering prompt 'ann-prompt'"),
    ("prompts/get", """"name":"typed-prompt","arguments":{"value":"client-value"}""", "Error rendering prompt 'typed-prompt'"),
    ("resources/read", """"uri":"ann://broken"""", "Error accessing static resource 'ann://broken'"),
    ("resources/read", """"uri":"raw://broken"""", "Error accessing static resource 'raw://broken'"),
    ("resources/read", """"uri":"skill://broken/x/SKILL.md"""", "Error accessing resource 'skill://broken/x/SKILL.md'"),
    ("completion/complete", """"ref":{"type":"ref/prompt","name":"ann-prompt"},"argument":{"name":"value","value":"client-value"}""", "Internal error"),
    ("com.example/broken", """"value":"client-value"""", "Internal error"),
    ("skills/list", "", "The skill provider failed"),
    ("skills/get", """"uri":"skill://broken/client-value/SKILL.md"""", "The skill provider failed"),
    ("resources/directory/read", """"uri":"skill://broken/client-value"""", "The skill provider failed")
  )

  hidden.foreach { (method, params, text) =>
    test(s"$method $params: a fixed text to the client, the exception in the log") {
      eras(modern =>
        ask(method, params, modern).map((reply, log) => assertHidden(reply, log, text))
      )
    }
  }

  test("a resource template's failure is logged under the template, without the URI") {
    eras(modern =>
      ask("resources/read", """"uri":"raw://client-value/broken"""", modern).map { (reply, log) =>
        assert(!reply.contains("secret"), reply)
        assert(log.count(_.contains(Marker)) == 1, log)
        assert(log.mkString.contains("raw://{id}/broken") && !log.mkString.contains("client-value"))
      }
    )
  }

  test("events/poll: a source that fails, with a cursor and without one") {
    run(
      ZIO
        .foreach(List("", ""","cursor":"1""""))(cursor =>
          ask("events/poll", s""""name":"broken.event","arguments":{"value":"client-value"}$cursor""", modern = true)
        )
        .map(_.map((reply, log) => assertHidden(reply, log, "Internal error")).last)
    )
  }

  // ---- tools ----

  private val failingTools = List(
    "ann-throws",
    "ann-effect-throws",
    "ann-step-throws",
    "typed-throws",
    "typed-effect-throws",
    "typed-dies",
    "typed-fails",
    "typed-encoder"
  )

  private def result(text: String): String =
    s""""content":[{"type":"text","text":"$text"}],"isError":true"""

  private def callTool(name: String, modern: Boolean, masked: Boolean = false, arguments: String = """{"value":"client-value"}""") =
    ask("tools/call", s""""name":"$name","arguments":$arguments""", modern, McpServerSettings(maskToolErrors = masked))

  failingTools.foreach { name =>
    test(s"tool $name: an isError result with the message, or without it when masked") {
      eras(modern =>
        for
          (open, openLog) <- callTool(name, modern)
          (masked, maskedLog) <- callTool(name, modern, masked = true)
        yield
          assert(open.contains(result(Marker)), open)
          assert(masked.contains(result(s"Tool '$name' failed")), masked)
          assert(List(openLog, maskedLog).forall(_.count(_.contains(Marker)) == 1), openLog)
          assert(!(openLog ++ maskedLog).mkString.contains("client-value"))
      )
    }
  }

  test("an exception without a message never sends its class name") {
    eras(modern =>
      ZIO
        .foreach(for tool <- List("ann-silent", "ann-only-cause"); masked <- List(true, false) yield (tool, masked)) {
          (tool, masked) =>
            callTool(tool, modern, masked).map { (reply, log) =>
              assert(reply.contains(result(s"Tool '$tool' failed")), reply)
              assert(log.mkString.contains("HfSilentException"), log)
            }
        }
        .map(_.last)
    )
  }

  test("masked: a NullPointerException's text is not sent") {
    eras(modern =>
      callTool("ann-npe", modern, masked = true).map((reply, _) =>
        assert(reply.contains(result("Tool 'ann-npe' failed")), reply)
      )
    )
  }

  test("masked: a deliberate error and a refusal of the arguments keep their wording, unlogged") {
    eras(modern =>
      for
        (deliberate, log1) <- callTool("ann-deliberate", modern, masked = true)
        (missing, log2) <- callTool("ann-number", modern, masked = true, "{}")
        unchecked = McpServerSettings(maskToolErrors = true, validateToolInput = false)
        (undecoded, log3) <- ask("tools/call", """"name":"ann-number","arguments":{}""", modern, unchecked)
        (mistyped, log4) <- ask("tools/call", """"name":"ann-number","arguments":{"n":"x"}""", modern, unchecked)
      yield
        assert(deliberate.contains("pick another value"), deliberate)
        assert(missing.contains("missing required property 'n'"), missing)
        assert(undecoded.contains(result("Missing required argument 'n'")), undecoded)
        assert(mistyped.contains("Failed to decode parameter 'n'"), mistyped)
        assert((log1 ++ log2 ++ log3 ++ log4).isEmpty)
    )
  }

  // ---- what stays as it was ----

  test("prompts, skill providers: a deliberate McpError and argument errors reach the client") {
    eras(modern =>
      for
        (deliberate, log1) <- ask("prompts/get", """"name":"deliberate-prompt"""", modern)
        (missing, log2) <- ask("prompts/get", """"name":"ann-number-prompt"""", modern)
        (mistyped, log3) <- ask("prompts/get", """"name":"ann-number-prompt","arguments":{"n":"x"}""", modern)
        (forbidden, log4) <- ask("skills/get", """"uri":"skill://broken/deliberate/SKILL.md"""", modern)
      yield
        assert(deliberate.contains(""""code":-32602,"message":"no such chapter""""), deliberate)
        assert(missing.contains("Missing required arguments for prompt 'ann-number-prompt': n"), missing)
        assert(mistyped.contains("Failed to decode parameter 'n'"), mistyped)
        assert(forbidden.contains(""""code":-32024,"message":"not yours""""), forbidden)
        assert((log1 ++ log2 ++ log3 ++ log4).isEmpty)
    )
  }

  test("a defect outside every handler is a fixed -32603 and is logged") {
    val log = new AtomicReference(List.empty[String])
    val capture = ZLogger.default
      .map { line => val _ = log.updateAndGet(line :: _) }
      .filterLogLevel(_ >= LogLevel.Warning)
    val hooks = new router.ServerHooks[Any]:
      override def beforeToolCall(name: String, args: Json, session: Session) =
        ZIO.die(new HfInternalException(Marker))
    val tools = new manager.ToolManager[Any]()
    run(
      (for
        _ <- tools.addTool("t", (_, _) => ZIO.succeed("ok"), ToolDefinition("t", None, ToolInputSchema.default))
        router = com.tjclp.fastmcp.server.router.RouterBuilder.build[Any](
          com.tjclp.fastmcp.core.wire.Implementation("n", "v"),
          None,
          tools,
          new manager.PromptManager[Any](),
          new manager.ResourceManager[Any](),
          McpServerSettings(),
          hooks = hooks
        )
        session <- Session.make("defect")
        _ <- session.markInitialized
        reply <- MessageLoop.handleFrame(
          router,
          session,
          """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"t","arguments":{}}}"""
        )
      yield assertHidden(reply.getOrElse(""), log.get(), "Internal error"))
        .provideLayer(Runtime.removeDefaultLoggers ++ Runtime.addLogger(capture))
    )
  }

  test("tasks/result: the defect of a task body is a fixed error, logged when the task ended") {
    val log = new AtomicReference(List.empty[String])
    val capture = ZLogger.default
      .map { line => val _ = log.updateAndGet(line :: _) }
      .filterLogLevel(_ >= LogLevel.Warning)
    val tasks = manager.TaskManager.makeUnsafe[Any](TaskSettings(enabled = true), ZIO.succeed("t1"))
    val handlers = new router.TaskHandlers[Any](tasks)
    run(
      (for
        session <- Session.make("task-defect")
        created <- tasks.create(
          manager.TaskScope.session(session.sessionId),
          None,
          ZIO.die(new HfInternalException(Marker)),
          _ => ZIO.unit
        )
        params = Json.Obj("taskId" -> Json.Str(created.task.taskId))
        first <- handlers.result(session, params).either
        second <- handlers.result(session, params).either
      yield
        assert(List(first, second).forall(_ == Left(McpError.internalError("Task failed"))))
        assert(log.get().count(_.contains(Marker)) == 1, log.get())
      ).provideLayer(Runtime.removeDefaultLoggers ++ Runtime.addLogger(capture))
    )
  }
