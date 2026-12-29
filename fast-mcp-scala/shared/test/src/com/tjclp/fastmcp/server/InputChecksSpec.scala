package com.tjclp.fastmcp.server

import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.core.Tasks
import com.tjclp.fastmcp.core.wire.{ClientCapabilities, ElicitRequestParams, ElicitRequestUrlParams}
import com.tjclp.fastmcp.jsonrpc.{JsonFields, JsonRpcMessage}
import com.tjclp.fastmcp.server.manager.ToolRegistrationOptions
import com.tjclp.fastmcp.server.router.{McpRouter, Session}
import com.tjclp.fastmcp.server.transport.MessageLoop
import com.tjclp.fastmcp.testkit.Eventually

case class IcNone()
case class IcSize(size: Int)
case class IcRatio(
    @Param("r", schema = Some("""{"type":"number","exclusiveMaximum":1}""")) ratio: Double,
    more: Option[Json] = None
)
case class IcPattern(@Param("p", schema = Some("""{"type":"string","pattern":"^a+$"}""")) id: String)
case class IcAuthored(value: String) derives JsonCodec
object IcAuthored:
  given McpSchema[IcAuthored] = McpSchema.instance(
    """{"type":"object","properties":{"value":{"$ref":"#/$defs/Missing"}}}"""
  )

/** TJC-9386 at the router: elicitation answers, repeated members of the arguments object itself,
  * event arguments, and the startup warning about constraints that are not enforced. Compiled into
  * the JVM, Scala.js and Scala Native test modules.
  */
class InputChecksSpec extends AsyncFunSuite:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def run[A](effect: Task[A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

  extension (json: Json)
    private def at(path: String*): Option[Json] =
      path.foldLeft(Option(json))((current, key) => current.flatMap(JsonFields.get(_, key)))

  private val capabilities =
    s"""{"elicitation":{"url":{}},"extensions":{"${Tasks.ExtensionId}":{}}}"""

  private val meta =
    s""""_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":$capabilities}"""

  private def send(router: McpRouter[Any], session: Session, method: String, body: String): Task[Json] =
    MessageLoop
      .handleFrame(
        router,
        session,
        s"""{"jsonrpc":"2.0","id":7,"method":"$method","params":{$body,$meta}}"""
      )
      .flatMap(reply => ZIO.fromEither(reply.getOrElse("").fromJson[Json]).mapError(new Exception(_)))

  // ---- elicitation answers ----

  private val schema = """{"type":"object","properties":{
    "color":{"type":"string","enum":["red","blue"]},
    "count":{"type":"integer","minimum":1}},"required":["color"]}""".fromJson[Json].getOrElse(Json.Null)

  /** What a handler must not be given, and what it may. */
  private val malformed = List(
    """{"action":"accept","content":{"color":"green"}}""",
    """{"action":"accept","content":{"count":1}}""",
    """{"action":"accept","content":{"color":1}}""",
    """{"action":"accept","content":{"color":"red","count":0}}""",
    """{"action":"accept"}""",
    """{"action":"approve","content":{"color":"red"}}""",
    """{"action":"ACCEPT","content":{"color":"red"}}"""
  )

  private val wellFormed = List(
    """{"action":"accept","content":{"color":"red","count":2}}""" -> "accept",
    """{"action":"decline"}""" -> "decline",
    """{"action":"decline","content":{"color":"green"}}""" -> "decline",
    """{"action":"cancel"}""" -> "cancel"
  )

  private def asking(server: McpServer[Any], delivered: AtomicReference[List[String]]) =
    def tool(name: String)(ask: McpContext => IO[Throwable, ElicitResult]) =
      server.tool(
        McpTool[IcNone, String](name)
          .contextual((_, context) =>
            ask(context.getOrElse(McpContext.empty)).map { answer =>
              val _ = delivered.updateAndGet(answer.action :: _)
              answer.action
            }
          )
          .withTaskSupport(
            if name == "form-task" then TaskSupport.Required else TaskSupport.Forbidden
          )
      )
    tool("form")(_.elicit(ElicitRequestParams("Color?", schema))) *>
      tool("form-task")(_.elicit(ElicitRequestParams("Color?", schema))) *>
      tool("url")(_.elicitUrl(ElicitRequestUrlParams("Open", "https://example.com")))

  private def taskServer(name: String): McpServer[Any] =
    McpServer(name, settings = McpServerSettings(tasks = TaskSettings(enabled = true)))

  test("32: a legacy reply is delivered only if it conforms") {
    val caps = capabilities.fromJson[ClientCapabilities].toOption
    def answer(url: Boolean, reply: String): Task[Either[String, String]] =
      for
        router <- McpServer("ic-legacy").buildRouter
        session <- Session.make("ic-legacy")
        context = McpContext.withSession(session, clientCapabilities = caps)
        ask =
          if url then context.elicitUrl(ElicitRequestUrlParams("Open", "https://example.com"))
          else context.elicit(ElicitRequestParams("Color?", schema))
        fiber <- ask.fork
        id <- session.outbound.take.flatMap {
          case JsonRpcMessage.Request(id, _, _) => ZIO.succeed(id)
          case other => ZIO.fail(new Exception(s"not a request: $other"))
        }
        body <- ZIO.fromEither(reply.fromJson[Json]).mapError(new Exception(_))
        _ <- router.dispatch(session, JsonRpcMessage.Success(id, body))
        outcome <- fiber.join.mapError(_.getMessage).map(_.action).either
      yield outcome
    val action = """{"action":"approve"}"""
    run(
      ZIO.foreach(malformed)(answer(false, _)) <*>
        ZIO.foreach(wellFormed.map(_._1))(answer(false, _)) <*>
        answer(true, action) <*>
        answer(true, """{"action":"accept"}""")
    ).map { (bad, good, badUrl, goodUrl) =>
      assert(
        (badUrl :: bad).forall(_.left.exists(_.contains("malformed response"))) &&
          good == wellFormed.map((_, action) => Right(action)) && goodUrl == Right("accept"),
        s"$bad $good $badUrl $goodUrl"
      )
    }
  }

  test("32: inputResponses of a 2026-07-28 retry are delivered only if they conform") {
    val delivered = new AtomicReference[List[String]](Nil)
    val server = McpServer("ic-modern")
    def answered(router: McpRouter[Any], tool: String, reply: String): Task[Json] =
      for
        session <- Session.make("ic-modern")
        asked <- send(router, session, "tools/call", s""""name":"$tool","arguments":{}""")
        key = asked.at("result", "inputRequests").flatMap(_.asObject).map(_.fields.head._1)
        _ <- ZIO.succeed(delivered.set(Nil))
        reply <- send(
          router,
          session,
          "tools/call",
          s""""name":"$tool","arguments":{},"inputResponses":{"${key.getOrElse("")}":$reply}"""
        )
      yield reply
    val program =
      for
        _ <- asking(server, delivered)
        router <- server.buildRouter
        bad <- ZIO.foreach(malformed)(reply =>
          answered(router, "form", reply).map(_ -> delivered.get)
        )
        badUrl <- answered(router, "url", """{"action":"approve"}""").map(_ -> delivered.get)
        good <- ZIO.foreach(wellFormed)((reply, action) =>
          answered(router, "form", reply).as(delivered.get == List(action))
        )
      yield (badUrl :: bad, good)
    run(program).map { (bad, good) =>
      assert(
        bad.forall((reply, seen) => reply.at("error").isDefined && seen.isEmpty) && good.forall(identity),
        s"$bad $good"
      )
    }
  }

  test("32: tasks/update delivers an answer to the handler only if it conforms") {
    val delivered = new AtomicReference[List[String]](Nil)
    val server = taskServer("ic-task")
    def outcome(router: McpRouter[Any], reply: String): Task[(String, List[String])] =
      for
        session <- Session.make("ic-task")
        _ <- ZIO.succeed(delivered.set(Nil))
        created <- send(router, session, "tools/call", """"name":"form-task","arguments":{}""")
        id = created.at("result", "taskId").flatMap(_.asString).getOrElse("")
        until = (statuses: Set[String]) =>
          Eventually(s"the task becomes $statuses")(
            send(router, session, "tasks/get", s""""taskId":"$id"""")
          )(_.at("result", "status").flatMap(_.asString).exists(statuses))
        waiting <- until(Set("input_required"))
        key = waiting.at("result", "inputRequests").flatMap(_.asObject).map(_.fields.head._1)
        _ <- send(
          router,
          session,
          "tasks/update",
          s""""taskId":"$id","inputResponses":{"${key.getOrElse("")}":$reply}"""
        )
        done <- until(Set("completed", "failed"))
      yield (done.at("result", "status").flatMap(_.asString).getOrElse(""), delivered.get)
    val program =
      for
        _ <- asking(server, delivered)
        built <- server.buildRouterWithTasks
        (router, tasks) = built
        bad <- ZIO.foreach(malformed)(outcome(router, _))
        good <- outcome(router, wellFormed.head._1)
        _ <- ZIO.foreachDiscard(tasks)(_.shutdown)
      yield (bad, good)
    run(program).map { (bad, good) =>
      assert(bad.forall(_ == ("failed", Nil)) && good == ("completed", List("accept")), s"$bad $good")
    }
  }

  // ---- repeated members, and events ----

  test("08: a member repeated in the arguments object itself is an isError result") {
    val server = McpServer("ic-repeated")
    val open = McpServer("ic-open", settings = McpServerSettings(validateToolInput = false))
    val tool = McpTool[IcSize, String]("size")(in => ZIO.succeed(s"size ${in.size}"))
    val body = """"name":"size","arguments":{"size":1,"size":2}"""
    def reply(server: McpServer[Any]) =
      server.tool(tool) *> server.buildRouter.flatMap(router =>
        Session.make("ic").flatMap(send(router, _, "tools/call", body))
      )
    run(reply(server) <*> reply(open)).map { (refused, unchecked) =>
      val text = refused.toJson
      assert(
        refused.at("result", "isError").contains(Json.Bool(true)) && !text.contains("size 2") &&
          text.contains("two members of the same name") && unchecked.toJson.contains("size 2"),
        s"$refused $unchecked"
      )
    }
  }

  test("07 and 08: event arguments get the same checks") {
    val seen = new AtomicReference[List[IcRatio]](Nil)
    val event = McpEvent[IcRatio, IcSize]("ratio", "An event")
      .poll((ratio, _) =>
        ZIO.succeed {
          val _ = seen.updateAndGet(ratio :: _)
          "0"
        }
      )((_, _) => ZIO.succeed(EventBatch(Nil, "0")))
    val server = McpServer("ic-events")
    def poll(router: McpRouter[Any], arguments: String) =
      Session
        .make("ic")
        .flatMap(send(router, _, "events/poll", s""""name":"ratio","arguments":$arguments"""))
        .map(_.at("error", "code"))
    val program =
      for
        _ <- server.event(event)
        router <- server.buildRouter
        rounded <- poll(router, """{"ratio":0.99999999999999999999}""")
        repeated <- poll(router, """{"ratio":0.5,"more":{"a":1,"a":2}}""")
        fine <- poll(router, """{"ratio":0.5}""")
      yield (rounded, repeated, fine)
    run(program).map { outcome =>
      val invalid = Some(Json.Num(-32602))
      assert(outcome == (invalid, invalid, None) && seen.get == List(IcRatio(0.5)), outcome.toString)
    }
  }

  // ---- the startup warning ----

  private def warningsOf(effect: Task[Any]): Task[List[String]] =
    ZIO.suspendSucceed {
      val seen = new AtomicReference[List[String]](Nil)
      val capture = new ZLogger[String, Unit]:
        def apply(
            trace: Trace,
            fiberId: FiberId,
            logLevel: LogLevel,
            message: () => String,
            cause: Cause[Any],
            context: FiberRefs,
            spans: List[LogSpan],
            annotations: Map[String, String]
        ): Unit =
          if logLevel == LogLevel.Warning then
            val _ = seen.updateAndGet(message() :: _)
      effect
        .provideLayer(Runtime.removeDefaultLoggers ++ Runtime.addLogger(capture))
        .as(seen.get.reverse)
    }

  private def lookup(name: String) = McpTool[IcPattern, String](name)(in => ZIO.succeed(in.id))

  test("30: the server warns once per tool, at startup, about constraints it does not enforce") {
    val settings = McpServerSettings(acknowledgedUnenforcedSchemas = Set("known"))
    val server = McpServer("ic-warn", settings = settings)
    val off = ToolRegistrationOptions(validateInputSchema = false)
    val register =
      server.tool(lookup("lookup")) *> server.tool(lookup("known")) *>
        server.tool(lookup("off"), off) *>
        server.tool(McpTool[IcSize, String]("size")(_ => ZIO.succeed("ok"))) *>
        server.tool(McpTool[IcAuthored, String]("dangling")(_ => ZIO.succeed("ok")))
    val program =
      for
        before <- warningsOf(register)
        starting <- warningsOf(server.buildRouter)
        // Registered while the server runs: reported with the loggers it was started with.
        late <- warningsOf(server.buildRouter *> server.tool(lookup("late")))
      yield (before, starting, late.filter(_.contains("'late'")))
    run(program).map { (before, starting, late) =>
      assert(
        before.isEmpty && starting.length == 2 &&
          starting.exists(w => w.contains("'lookup'") && w.contains("pattern")) &&
          starting.exists(w => w.contains("'dangling'") && w.contains("#/$defs/Missing")) &&
          late.length == 1,
        s"$before\n$starting\n$late"
      )
    }
  }
