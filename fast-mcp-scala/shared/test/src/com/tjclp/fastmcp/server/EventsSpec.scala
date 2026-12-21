package com.tjclp.fastmcp.server

import java.time.Instant

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.core.JsonSchemaValidator
import com.tjclp.fastmcp.jsonrpc.{JsonFields, McpError}
import com.tjclp.fastmcp.server.router.{EventRegistry, McpRouter, Session}
import com.tjclp.fastmcp.server.transport.MessageLoop

case class EvFilter(@Param("Only this severity") severity: Option[String])
case class EvIncident(id: String, severity: String)

/** Rendered as text when a tool returns it; an event must still deliver its fields. */
case class EvTextual(id: String)

object EvTextual:
  given McpEncoder[EvTextual] = McpEncoder.instance(v => List(TextContent(s"textual ${v.id}")))

/** A payload whose author chose the JSON. */
case class EvRenamed(id: String)

object EvRenamed:

  given JsonEncoder[EvRenamed] =
    JsonEncoder[Json].contramap(v => Json.Obj("identifier" -> Json.Str(v.id)))

/** A scalar with a hand-written schema, which the compile-time check trusts. */
final class EvCode(val value: String)

object EvCode:
  given McpSchema[EvCode] = McpSchema.instance("""{"type":"string"}""")
  given JsonEncoder[EvCode] = JsonEncoder.string.contramap(_.value)

object EventsApp extends McpServerApp[Stdio, EventsApp.type]:
  override def events: List[McpEvent[?, ?, Any]] = List(EventsSpec.incidents)

object EventsSpec:

  private val severities = List("P1", "P2", "P1", "P3", "P1")

  /** Five incidents a day apart, the last one now; a cursor is the number of incidents read. */
  private def log(now: Instant): List[EventOccurrence[EvIncident]] =
    severities.zipWithIndex.map { (severity, i) =>
      EventOccurrence(
        s"evt_$i",
        now.minusSeconds(86400L * (severities.length - 1 - i)),
        EvIncident(s"i$i", severity)
      )
    }

  val incidents: McpEvent[EvFilter, EvIncident, Any] =
    McpEvent[EvFilter, EvIncident]("incident.created", "Fires when an incident is created")
      .poll((_, _) => ZIO.succeed(severities.length.toString)) { (request, _) =>
        for
          from <- ZIO
            .fromOption(request.cursor.toIntOption)
            .orElseFail(McpError.invalidParams("unknown cursor"))
          now <- Clock.instant
          unread = log(now).zipWithIndex
            .drop(from)
            .filter((event, _) => request.arguments.severity.forall(_ == event.data.severity))
          page = unread.take(request.maxEvents)
          more = unread.length > page.length
        yield EventBatch(
          page.map(_._1),
          if more then (page.last._2 + 1).toString else severities.length.toString,
          hasMore = more
        )
      }

/** The Events extension (`io.modelcontextprotocol/events`, TJC-7022): the declaration, `events/list`
  * and `events/poll` at the router, and the registrations that are refused. Compiled into the JVM,
  * Scala.js and Scala Native test modules.
  */
class EventsSpec extends AsyncFunSuite:
  import EventsSpec.incidents

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def run[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

  private def routerOf(events: McpEvent[?, ?, Any]*): Task[McpRouter[Any]] =
    val server = McpServer("Events", "0.1.0")
    ZIO.foreachDiscard(events)(server.event(_)) *> server.buildRouter

  private def frame(method: String, params: String): String =
    val members = if params.isEmpty then "" else params + ","
    s"""{"jsonrpc":"2.0","id":7,"method":"$method","params":{$members"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""

  private def call(router: McpRouter[Any], method: String, params: String = ""): Task[Json] =
    Session
      .make("events")
      .flatMap(MessageLoop.handleFrame(router, _, frame(method, params)))
      .flatMap(reply => ZIO.fromEither(reply.getOrElse("").fromJson[Json]).mapError(new Exception(_)))

  private def poll(params: String, events: McpEvent[?, ?, Any]*): Task[Json] =
    routerOf((if events.isEmpty then Seq(incidents) else events)*).flatMap(call(_, "events/poll", params))

  extension (json: Json)
    private def at(path: String*): Option[Json] =
      path.foldLeft(Option(json))((current, key) => current.flatMap(JsonFields.get(_, key)))
    private def text(path: String*): String = at(path*).fold("(absent)")(_.toJson)
    private def items(path: String*): List[Json] =
      at(path*).collect { case Json.Arr(values) => values.toList }.getOrElse(Nil)

  private def ids(reply: Json): List[String] = reply.items("result", "events").map(_.text("eventId"))

  /** The failure of an effect that must fail. */
  private def failure[E, A](effect: IO[E, A]): UIO[E] =
    effect.flip.orDieWith(value => new AssertionError(s"succeeded with $value"))

  private def quoted(values: String*): List[String] = values.map(v => s"\"$v\"").toList

  // --- declaration ----------------------------------------------------------------------------

  test("server/discover declares the extension with empty settings; initialize does not") {
    run(for
      router <- routerOf(incidents)
      discover <- call(router, "server/discover")
      session <- Session.make("legacy")
      init <- MessageLoop.handleFrame(
        router,
        session,
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}"""
      )
      legacy <- MessageLoop.handleFrame(
        router,
        session,
        """{"jsonrpc":"2.0","id":2,"method":"events/list"}"""
      )
    yield
      assert(
        discover.text("result", "capabilities") ==
          """{"extensions":{"io.modelcontextprotocol/events":{}}}"""
      )
      assert(router.modernCapabilities.extensions.exists(_.contains(McpEvents.ExtensionId)))
      assert(init.exists(!_.contains("io.modelcontextprotocol/events")))
      assert(legacy.exists(_.contains("-32601"))))
  }

  test("a server without event types declares nothing and answers -32601") {
    run(for
      router <- routerOf()
      discover <- call(router, "server/discover")
      list <- call(router, "events/list")
      polled <- call(router, "events/poll", """"name":"incident.created"""")
    yield
      assert(discover.text("result", "capabilities") == "{}")
      assert(list.text("error", "code") == "-32601")
      assert(polled.text("error", "code") == "-32601"))
  }

  test("push and webhook methods are not served") {
    run(for
      router <- routerOf(incidents)
      replies <- ZIO.foreach(List("events/stream", "events/subscribe", "events/unsubscribe"))(
        call(router, _, """"name":"incident.created"""")
      )
    yield assert(replies.map(_.text("error", "code")) == List.fill(3)("-32601")))
  }

  // --- events/list ----------------------------------------------------------------------------

  test("events/list describes an event type") {
    val described = incidents.withTitle("Incident created").withMeta(Map("k" -> Json.Str("v")))
    run(for
      router <- routerOf(described)
      reply <- call(router, "events/list")
    yield
      val event = reply.items("result", "events").head
      assert(reply.text("result", "resultType") == "\"complete\"")
      assert(reply.at("result", "nextCursor").isEmpty)
      assert(event.text("name") == "\"incident.created\"")
      assert(event.text("title") == "\"Incident created\"")
      assert(event.text("description") == "\"Fires when an incident is created\"")
      assert(event.text("delivery") == """["poll"]""")
      assert(event.text("inputSchema", "type") == "\"object\"")
      assert(
        event.text("inputSchema", "properties", "severity", "description") ==
          "\"Only this severity\""
      )
      assert(event.at("payloadSchema", "properties", "id").isDefined)
      assert(event.text("_meta") == """{"k":"v"}"""))
  }

  test("title and _meta are absent when not set") {
    run(routerOf(incidents).flatMap(call(_, "events/list")).map { reply =>
      val event = reply.items("result", "events").head
      assert(event.at("title").isEmpty)
      assert(event.at("_meta").isEmpty)
    })
  }

  private def named(name: String): McpEvent[Unit, EvIncident, Any] =
    McpEvent[Unit, EvIncident](name, "An event")
      .poll((_, _) => ZIO.succeed("0"))((_, _) => ZIO.succeed(EventBatch(Nil, "0")))

  test("events/list is paginated by name, and refuses a cursor that is not its own") {
    val registry = new EventRegistry[Any](new codec.DefaultDecodeContext(), pageSize = 2)
    val registered = List("c", "a", "b").map(name => registry.register(named(name)))
    def names(page: Json) = page.items("events").map(_.text("name"))
    run(for
      first <- registry.list(Json.Null)
      second <- registry.list(Json.Obj("cursor" -> first.at("nextCursor").getOrElse(Json.Null)))
      forged <- failure(registry.list(Json.Obj("cursor" -> Json.Str("nope"))))
      number <- failure(registry.list(Json.Obj("cursor" -> Json.Num(1))))
    yield
      assert(registered.forall(_.isRight))
      assert(names(first) == quoted("a", "b"))
      assert(names(second) == quoted("c"))
      assert(second.at("nextCursor").isEmpty)
      assert(forged.code == -32602)
      assert(number.code == -32602))
  }

  // --- events/poll ----------------------------------------------------------------------------

  test("a poll without a cursor starts from now: no events, a cursor, the recommended interval") {
    run(for
      absent <- poll(""""name":"incident.created"""")
      explicit <- poll(""""name":"incident.created","cursor":null""")
      // maxAgeMs is ignored without a cursor.
      aged <- poll(""""name":"incident.created","cursor":null,"maxAgeMs":1""")
    yield
      List(absent, explicit, aged).foreach { reply =>
        assert(reply.text("result", "events") == "[]")
        assert(reply.text("result", "cursor") == "\"5\"")
        assert(reply.text("result", "truncated") == "false")
        assert(reply.text("result", "hasMore") == "false")
        assert(reply.text("result", "nextPollMs") == "30000")
        assert(reply.text("result", "resultType") == "\"complete\"")
      }
      succeed)
  }

  test("a poll with a cursor returns the occurrences after it") {
    run(poll(""""name":"incident.created","cursor":"3"""").map { reply =>
      val events = reply.items("result", "events")
      assert(ids(reply) == quoted("evt_3", "evt_4"))
      assert(events.head.text("name") == "\"incident.created\"")
      assert(events.head.text("data") == """{"id":"i3","severity":"P3"}""")
      val timestamp = events.head.at("timestamp").collect { case Json.Str(value) => value }
      assert(timestamp.map(Instant.parse).isDefined)
      // Poll carries the cursor at the response level.
      assert(events.head.at("cursor").isEmpty)
      assert(events.head.at("_meta").isEmpty)
      assert(reply.text("result", "cursor") == "\"5\"")
    })
  }

  test("maxEvents pages through a backlog with hasMore, arguments applied") {
    def page(cursor: String) = poll(
      s""""name":"incident.created","arguments":{"severity":"P1"},"cursor":"$cursor","maxEvents":2"""
    )
    run(for
      first <- page("0")
      next = first.at("result", "cursor").collect { case Json.Str(value) => value }.getOrElse("")
      second <- page(next)
    yield
      assert(ids(first) == quoted("evt_0", "evt_2"))
      assert(first.text("result", "hasMore") == "true")
      assert(ids(second) == quoted("evt_4"))
      assert(second.text("result", "hasMore") == "false"))
  }

  test("the event type's own limit caps maxEvents, and applies when it is absent") {
    val capped = incidents.withMaxEvents(1)
    run(for
      absent <- poll(""""name":"incident.created","cursor":"0"""", capped)
      asked <- poll(""""name":"incident.created","cursor":"0","maxEvents":9000000000""", capped)
    yield
      assert(ids(absent) == quoted("evt_0"))
      assert(ids(asked) == quoted("evt_0")))
  }

  test("maxAgeMs drops older events and reports truncated") {
    val twoAndAHalfDays = 216000000L
    run(for
      aged <- poll(s""""name":"incident.created","cursor":"0","maxAgeMs":$twoAndAHalfDays""")
      all <- poll(s""""name":"incident.created","cursor":"0","maxAgeMs":${Long.MaxValue}""")
      recent <- poll(s""""name":"incident.created","cursor":"3","maxAgeMs":$twoAndAHalfDays""")
    yield
      assert(ids(aged) == quoted("evt_2", "evt_3", "evt_4"))
      assert(aged.text("result", "truncated") == "true")
      assert(ids(all).length == 5)
      assert(all.text("result", "truncated") == "false")
      assert(recent.text("result", "truncated") == "false"))
  }

  test("what the source reports is passed on: truncated, nextPoll, an occurrence's _meta") {
    val source = McpEvent[Unit, EvIncident]("gap", "An event")
      .poll((_, _) => ZIO.succeed("0")) { (request, _) =>
        val event = EventOccurrence(
          "e",
          Instant.EPOCH,
          EvIncident(request.notBefore.toString, "P1"),
          Some(Map("k" -> Json.Bool(true)))
        )
        ZIO.succeed(EventBatch(List(event), "9", truncated = true, nextPoll = Some(5.seconds)))
      }
    run(poll(""""name":"gap","cursor":"1"""", source).map { reply =>
      assert(reply.text("result", "truncated") == "true")
      assert(reply.text("result", "nextPollMs") == "5000")
      val event = reply.items("result", "events").head
      assert(event.text("timestamp") == "\"1970-01-01T00:00:00Z\"")
      assert(event.text("_meta") == """{"k":true}""")
      assert(event.text("data", "id") == "\"None\"")
    })
  }

  test("a source that returns more than maxEvents is an internal error, not a silent cut") {
    val greedy = McpEvent[Unit, EvIncident]("greedy", "An event")
      .poll((_, _) => ZIO.succeed("0")) { (_, _) =>
        val event = EventOccurrence("e", Instant.EPOCH, EvIncident("i", "P1"))
        ZIO.succeed(EventBatch(List(event, event), "2"))
      }
    run(poll(""""name":"greedy","cursor":"0","maxEvents":1""", greedy).map { reply =>
      assert(reply.text("error", "code") == "-32603")
    })
  }

  // --- errors ---------------------------------------------------------------------------------

  test("an unknown event is -32023 with data.kind") {
    run(poll(""""name":"nope"""").map { reply =>
      assert(reply.text("error", "code") == "-32023")
      assert(reply.text("error", "data") == """{"kind":"event"}""")
    })
  }

  test("malformed params and arguments that do not match the inputSchema are -32602") {
    val event = """"name":"incident.created""""
    val bad = List(
      "",
      """"name":1""",
      s"""$event,"arguments":[]""",
      s"""$event,"arguments":{"severity":4}""",
      // Arguments are checked on a first poll as on a later one.
      s"""$event,"arguments":{"severity":4},"cursor":"0"""",
      s"""$event,"cursor":4""",
      s"""$event,"cursor":"0","maxEvents":0""",
      s"""$event,"cursor":"0","maxEvents":1.5""",
      s"""$event,"cursor":"0","maxAgeMs":-1""",
      s"""$event,"cursor":"0","maxAgeMs":"1"""",
      s"""$event,"cursor":"not mine""""
    )
    run(ZIO.foreach(bad)(poll(_)).map { replies =>
      assert(replies.map(_.text("error", "code")) == bad.map(_ => "-32602"))
    })
  }

  test("a source refuses a subscription with forbidden, on the first poll or a later one") {
    val refused = ZIO.fail(McpError.forbidden("Access revoked"))
    val closed = McpEvent[Unit, EvIncident]("closed", "An event")
      .poll((_, _) => refused)((_, _) => refused)
    run(for
      first <- poll(""""name":"closed"""", closed)
      later <- poll(""""name":"closed","cursor":"1"""", closed)
    yield
      assert(first.text("error", "code") == "-32024")
      assert(later.text("error", "code") == "-32024"))
  }

  test("payloads are delivered as JSON whatever McpEncoder the type has") {
    def one[P](event: McpEvent[Unit, P, Any], payload: P) =
      event.poll((_, _) => ZIO.succeed("0"))((_, _) =>
        ZIO.succeed(EventBatch(List(EventOccurrence("e1", Instant.EPOCH, payload)), "1"))
      )
    val textual = one(McpEvent[Unit, EvTextual]("textual", "An event"), EvTextual("a"))
    val renamed = one(McpEvent[Unit, EvRenamed]("renamed", "An event"), EvRenamed("a"))
    val empty = one(McpEvent[Unit, Unit]("empty", "An event"), ())
    def data(event: McpEvent[?, ?, Any]) =
      poll(s""""name":"${event.name}","cursor":"0"""", event)
        .map(_.items("result", "events").map(_.text("data")))
    run(for
      first <- data(textual)
      second <- data(renamed)
      third <- data(empty)
    yield
      assert(first == List("""{"id":"a"}"""))
      assert(second == List("""{"identifier":"a"}"""))
      assert(third == List("{}")))
  }

  test("a payload with a hand-written schema that is not an object is refused at registration") {
    val code = McpEvent[Unit, EvCode]("code", "An event")
      .poll((_, _) => ZIO.succeed("0"))((_, _) => ZIO.succeed(EventBatch(Nil, "0")))
    run(failure(routerOf(code)).map(error => assert(error.getMessage.contains("JSON object"))))
  }

  test("the general-purpose errors carry their typed data") {
    val exhausted = McpError.resourceExhausted("full", "subscriptions", Some(5))
    val unsupported = McpError.unsupported("no", "deliveryMode", Some(Json.Str("push")))
    assert(exhausted.code == -32025)
    assert(exhausted.data.map(_.toJson).contains("""{"limit":"subscriptions","max":5}"""))
    assert(unsupported.code == -32026)
    assert(
      unsupported.data.map(_.toJson).contains("""{"feature":"deliveryMode","value":"push"}""")
    )
  }

  // --- registration ---------------------------------------------------------------------------

  test("registrations that cannot be served are refused") {
    def refused(events: McpEvent[?, ?, Any]*) =
      failure(routerOf(events*)).map(_.getMessage)
    val annotated = ToolInputSchema.unsafeFromJsonString(
      """{"type":"object","properties":{"a":{"type":"object","x-mcp-header":"A"}}}"""
    )
    val notObject = ToolInputSchema.unsafeFromJsonString("""{"type":"string"}""")
    run(for
      duplicate <- refused(incidents, incidents)
      noMode <- refused(McpEvent[Unit, EvIncident]("bare", "An event"))
      noName <- refused(named(""))
      header <- refused(named("h").withInputSchema(annotated))
      root <- refused(named("r").withInputSchema(notObject))
      extension <- failure(McpServer("Events").extension(McpExtension(McpEvents.ExtensionId)))
      method <- failure(
        McpServer("Events").extension(
          McpExtension("com.example/x")
            .method("events/stream")((_: Map[String, String], _: McpContext) => ZIO.succeed("x"))
        )
      )
    yield
      assert(duplicate.contains("already registered"))
      assert(noMode.contains("no delivery mode"))
      assert(noName.contains("must have a name"))
      assert(header.contains("x-mcp-header"))
      assert(root.contains("object"))
      assert(extension.getMessage.contains("built into"))
      assert(method.getMessage.contains("built-in MCP method")))
  }

  test("the builder refuses limits that make no sense") {
    assertThrows[IllegalArgumentException](incidents.withMaxEvents(0))
    assertThrows[IllegalArgumentException](incidents.withPollInterval(Duration.fromMillis(-1)))
    assert(incidents.withPollInterval(1.second).pollInterval == 1.second)
  }

  test("McpServerApp.events registers its event types") {
    run(for
      core <- EventsApp.buildCore
      router <- core match
        case server: McpServer[Any @unchecked] => server.buildRouter
        case other => ZIO.fail(new Exception(other.toString))
      reply <- call(router, "events/list")
    yield assert(reply.items("result", "events").length == 1))
  }

  test("the EventsServer example: a note added after the first poll is read by the next one") {
    val app = examples.EventsServer
    def add(router: McpRouter[Any], author: String) =
      call(router, "tools/call", s""""name":"add_note","arguments":{"author":"$author","text":"t"}""")
    def read(router: McpRouter[Any], cursor: Json) =
      call(
        router,
        "events/poll",
        s""""name":"note.added","arguments":{"author":"ada"},"cursor":${cursor.toJson},"maxEvents":1"""
      )
    def cursorOf(reply: Json) = reply.at("result", "cursor").getOrElse(Json.Null)
    run(for
      core <- app.buildCore
      router <- core match
        case server: McpServer[Any @unchecked] => server.buildRouter
        case other => ZIO.fail(new Exception(other.toString))
      start <- read(router, Json.Null)
      _ <- ZIO.foreachDiscard(List("ada", "bob", "ada"))(add(router, _))
      first <- read(router, cursorOf(start))
      second <- read(router, cursorOf(first))
      third <- read(router, cursorOf(second))
      forged <- read(router, Json.Str("999"))
    yield
      assert(start.items("result", "events").isEmpty)
      assert(ids(first) == quoted("note-0") && first.text("result", "hasMore") == "true")
      assert(ids(second) == quoted("note-2") && second.text("result", "hasMore") == "false")
      assert(ids(third).isEmpty)
      assert(forged.text("error", "code") == "-32602"))
  }

  test("an event source can need an environment the server provides") {
    val counted = McpEvent[Unit, EvIncident]("counted", "An event")
      .poll((_, _) => ZIO.serviceWith[Int](_.toString))((_, _) => ZIO.succeed(EventBatch(Nil, "0")))
    val server = McpServer.typed[Int]("Events")
    run(
      (server.event(counted) *> server.buildRouter.flatMap { router =>
        Session
          .make("env")
          .flatMap(MessageLoop.handleFrame(router, _, frame("events/poll", """"name":"counted"""")))
      }).provide(ZLayer.succeed(42))
    ).map(reply => assert(reply.exists(_.contains(""""cursor":"42""""))))
  }

  test("a delivered payload conforms to the advertised payloadSchema") {
    run(poll(""""name":"incident.created","cursor":"0"""").map { reply =>
      val validator = JsonSchemaValidator.compile(incidents.payloadSchema)
      val problems =
        reply.items("result", "events").flatMap(_.at("data")).flatMap(validator.validate(_))
      assert(problems.isEmpty)
    })
  }
