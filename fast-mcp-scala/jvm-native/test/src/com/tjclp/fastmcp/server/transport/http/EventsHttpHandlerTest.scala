package com.tjclp.fastmcp
package server.transport.http

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.stream.ZStream

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.core.LoggingLevel
import com.tjclp.fastmcp.server.transport.TransportBackend
import com.tjclp.fastmcp.testkit.Eventually
import com.tjclp.fastmcp.testkit.LocalHost

case class HttpEventArgs(region: Option[String])
case class HttpEventData(id: String)

/** The Events extension over streamable HTTP (TJC-7022), on the handler the zio-http and socket
  * backends render, on the JVM and on Scala Native: `Mcp-Name` is the event name, an argument
  * annotated with `x-mcp-header` is mirrored in `Mcp-Param-*`. The Bun twin is `JsEventsHttpTest`.
  */
class EventsHttpHandlerTest extends AnyFunSuite with Matchers:

  private def runUnsafe[A](effect: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(effect).getOrThrowFiberFailure())

  private val event = McpEvent[HttpEventArgs, HttpEventData]("incident.created", "An event")
    .withInputSchema(
      ToolInputSchema.unsafeFromJsonString(
        """{"type":"object","properties":{"region":{"type":"string","x-mcp-header":"Region"}}}"""
      )
    )
    .poll((_, _) => ZIO.succeed("0"))((_, _) => ZIO.succeed(EventBatch(Nil, "0")))

  private lazy val handler =
    val server = McpServer("EventsHttp")
    runUnsafe(
      server.event(event) *> server.buildRouter.flatMap(
        StreamableHttpHandler.make(_, server.settings, summon[TransportBackend].randomId())
      )
    )

  private def reply(
      to: StreamableHttpHandler[Any],
      method: String,
      params: String,
      extra: (String, String)*
  ): HttpReply =
    val headers = Map(
      "accept" -> "application/json, text/event-stream",
      "content-type" -> "application/json",
      "mcp-protocol-version" -> "2026-07-28",
      "mcp-method" -> method
    ) ++ extra
    val lookup: String => Option[String] = LocalHost.lookup(headers)
    val body =
      s"""{"jsonrpc":"2.0","id":7,"method":"$method","params":{$params"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
    runUnsafe(to.handle(HttpRequest("POST", "/mcp", lookup, lookup, ZIO.succeed(body))))

  private def post(method: String, params: String, extra: (String, String)*): (Int, String) =
    val answer = reply(handler, method, params, extra*)
    val text = answer match
      case HttpReply.Json(_, json, _) => json
      case HttpReply.Empty(_, _) => ""
      case HttpReply.SseComplete(_, sse) => sse.encode
      case sse: HttpReply.Sse => runUnsafe(sse.frames.runCollect.map(_.map(_.encode).mkString))
    (answer.status, text)

  private val named = """"name":"incident.created","""

  test("events/list needs no Mcp-Name") {
    val (status, body) = post("events/list", "")
    status shouldBe 200
    body should include(""""name":"incident.created"""")
  }

  test("events/poll is served with Mcp-Name, plain or Base64") {
    val (status, body) = post("events/poll", named, "mcp-name" -> "incident.created")
    status shouldBe 200
    body should include(""""cursor":"0"""")
    post("events/poll", named, "mcp-name" -> "=?base64?aW5jaWRlbnQuY3JlYXRlZA==?=")._1 shouldBe 200
  }

  test("a missing or different Mcp-Name is 400 and -32020") {
    val missing = post("events/poll", named)
    val different = post("events/poll", named, "mcp-name" -> "other")
    List(missing, different).foreach { (status, body) =>
      status shouldBe 400
      body should include("-32020")
    }
  }

  test("an annotated argument must be mirrored in its Mcp-Param header") {
    val params = named + """"arguments":{"region":"us-west1"},"""
    val name = "mcp-name" -> "incident.created"
    post("events/poll", params, name, "mcp-param-region" -> "us-west1")._1 shouldBe 200
    val missing = post("events/poll", params, name)
    val different = post("events/poll", params, name, "mcp-param-region" -> "eu")
    val unexpected = post("events/poll", named, name, "mcp-param-region" -> "eu")
    List(missing, different, unexpected).foreach { (status, body) =>
      status shouldBe 400
      body should include("-32020")
    }
  }

  test("the webhook methods are routed by Mcp-Name too, and know the caller by a header") {
    val settings = McpServerSettings(
      contextHeaders = Set("x-user"),
      events =
        EventSettings(webhooks = Some(WebhookSettings(ctx => ZIO.succeed(ctx.header("x-user")))))
    )
    val server = McpServer("EventsHttp", "1", settings)
    val hooks = runUnsafe(
      server.event(event.webhookFromPoll(10.seconds)) *> server.buildRouter.flatMap(
        StreamableHttpHandler.make(_, server.settings, summon[TransportBackend].randomId())
      )
    )
    def unsubscribe(extra: (String, String)*): (Int, String) =
      reply(
        hooks,
        "events/unsubscribe",
        named + """"delivery":{"url":"https://hooks.test/"},""",
        extra*
      ) match
        case HttpReply.Json(status, json, _) => (status, json)
        case done @ HttpReply.SseComplete(_, sse) => (done.status, sse.encode)
        case other => fail(s"unexpected $other")
    val name = "mcp-name" -> "incident.created"
    val (missing, mismatch) = unsubscribe("x-user" -> "alice")
    missing shouldBe 400
    mismatch should include("-32020")
    unsubscribe(name)._2 should include("-32024")
    unsubscribe(name, "x-user" -> "alice")._2 should include("-32023")
  }

  test("an unknown event is a JSON-RPC error, -32023") {
    val (_, body) = post("events/poll", """"name":"nope",""", "mcp-name" -> "nope")
    body should include("-32023")
  }

  test("events/stream answers with an SSE stream of the subscription's messages only") {
    val events = runUnsafe(Queue.unbounded[EventOccurrence[HttpEventData]])
    val released = runUnsafe(Ref.make(false))
    val pushed = McpEvent[Unit, HttpEventData]("pushed", "An event").push { (_, ctx) =>
      ctx.sendLogMessage(LoggingLevel.Error, zio.json.ast.Json.Str("from the source")) *>
        ZIO
          .acquireRelease(ZIO.unit)(_ => released.set(true))
          .as(EventFeed.live(ZStream.fromQueue(events)))
    }
    val server = McpServer("EventsHttp", "1", McpServerSettings(loggingEnabled = true))
    val streaming = runUnsafe(
      server.event(pushed) *> server.buildRouter.flatMap(
        StreamableHttpHandler.make(_, server.settings, summon[TransportBackend].randomId())
      )
    )
    val answer =
      reply(streaming, "events/stream", """"name":"pushed",""", "mcp-name" -> "pushed") match
        case sse: HttpReply.Sse => sse
        case other => fail(s"expected a stream, got $other")
    answer.status shouldBe 200
    runUnsafe(
      for
        frames <- Queue.unbounded[SseFrame]
        reader <- answer.frames.runForeach(frames.offer(_)).forkDaemon
        confirmed <- frames.take
        _ <- events.offer(EventOccurrence("e1", java.time.Instant.EPOCH, HttpEventData("i1")))
        event <- frames.take
        // The client closes the stream: the source is released.
        _ <- reader.interrupt
        _ <- Eventually("the source is released")(released.get)(identity)
      yield
        confirmed.data shouldBe
          """{"jsonrpc":"2.0","method":"notifications/events/active","params":{"cursor":null,"truncated":false,"heartbeatMs":30000,"_meta":{"io.modelcontextprotocol/subscriptionId":7}}}"""
        event.data should include(""""eventId":"e1"""")
        event.data should include(""""io.modelcontextprotocol/subscriptionId":7""")
    )
  }

  test("events/stream refuses with one JSON-RPC error, and checks Mcp-Name") {
    val (_, unsupported) =
      post("events/stream", named, "mcp-name" -> "incident.created")
    unsupported should include("-32026")
    unsupported should not include "notifications/"
    post("events/stream", named)._1 shouldBe 400
  }
