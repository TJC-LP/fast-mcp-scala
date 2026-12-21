package com.tjclp.fastmcp
package server.transport.http

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.*

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.server.transport.TransportBackend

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

  private def post(method: String, params: String, extra: (String, String)*): (Int, String) =
    val headers = Map(
      "accept" -> "application/json, text/event-stream",
      "content-type" -> "application/json",
      "mcp-protocol-version" -> "2026-07-28",
      "mcp-method" -> method
    ) ++ extra
    val lookup: String => Option[String] = name => headers.get(name.toLowerCase)
    val body =
      s"""{"jsonrpc":"2.0","id":7,"method":"$method","params":{$params"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
    val reply =
      runUnsafe(handler.handle(HttpRequest("POST", "/mcp", lookup, lookup, ZIO.succeed(body))))
    val text = reply match
      case HttpReply.Json(_, json, _) => json
      case HttpReply.Empty(_, _) => ""
      case HttpReply.SseComplete(_, sse) => sse.encode
      case sse: HttpReply.Sse => runUnsafe(sse.frames.runCollect.map(_.map(_.encode).mkString))
    (reply.status, text)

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

  test("an unknown event is a JSON-RPC error, -32023") {
    val (_, body) = post("events/poll", """"name":"nope",""", "mcp-name" -> "nope")
    body should include("-32023")
  }
