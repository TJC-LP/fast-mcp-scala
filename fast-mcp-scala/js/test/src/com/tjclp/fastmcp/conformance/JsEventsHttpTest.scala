package com.tjclp.fastmcp
package conformance

import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.scalajs.js

import org.scalatest.flatspec.AsyncFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.stream.ZStream

import com.tjclp.fastmcp.server.transport.startStatefulHttp
import com.tjclp.fastmcp.testkit.Eventually

case class JsEventArgs(region: Option[String])
case class JsEventData(id: String)

/** The Events extension over the Bun HTTP backend on 2026-07-28 (TJC-7022), over a real `Bun.serve`
  * listener. The twin of `EventsHttpHandlerTest`: `Mcp-Name` and `Mcp-Param-*` are checked against
  * the body.
  *
  * Ports 28997 and 28998: no other Scala.js suite uses them.
  */
class JsEventsHttpTest extends AsyncFlatSpec with Matchers:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def fromJsPromise[A](p: js.Promise[A]): Future[A] =
    val promise = Promise[A]()
    val _ = p.`then`[Unit](
      (value: A) => { val _ = promise.trySuccess(value); () },
      (err: scala.Any) =>
        val t = err match
          case th: Throwable => th
          case other => new RuntimeException(String.valueOf(other))
        val _ = promise.tryFailure(t)
        ()
    )
    promise.future

  private val port = 28997

  private val event = McpEvent[JsEventArgs, JsEventData]("incident.created", "An event")
    .withInputSchema(
      ToolInputSchema.unsafeFromJsonString(
        """{"type":"object","properties":{"region":{"type":"string","x-mcp-header":"Region"}}}"""
      )
    )
    .poll((_, _) => ZIO.succeed("0"))((_, _) => ZIO.succeed(EventBatch(Nil, "0")))

  private def runZio[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

  private def send(
      port: Int,
      method: String,
      params: String,
      extra: (String, String)*
  ): Future[js.Dynamic] =
    val headers = Seq(
      "content-type" -> "application/json",
      "accept" -> "application/json, text/event-stream",
      "mcp-protocol-version" -> "2026-07-28",
      "mcp-method" -> method
    ) ++ extra
    val init = js.Dynamic.literal(
      method = "POST",
      headers = js.Dictionary[String](headers*),
      body =
        s"""{"jsonrpc":"2.0","id":7,"method":"$method","params":{$params"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
    )
    fromJsPromise(
      js.Dynamic.global
        .fetch(s"http://127.0.0.1:$port/mcp", init)
        .asInstanceOf[js.Promise[js.Dynamic]]
    )

  private def post(method: String, params: String, extra: (String, String)*): Future[(Int, String)] =
    for
      resp <- send(port, method, params, extra*)
      text <- fromJsPromise(resp.text().asInstanceOf[js.Promise[String]])
    yield (resp.status.asInstanceOf[Int], text)

  "events/list and events/poll (Bun)" should "be served, with Mcp-Name and Mcp-Param checked" in {
    val server = com.tjclp.fastmcp.server
      .McpServer("JsEvents", "0.1.0", McpServerSettings(host = "127.0.0.1", port = port))
    Unsafe.unsafe { implicit u =>
      val _ = Runtime.default.unsafe.run(server.event(event)).getOrThrowFiberFailure()
    }
    val handle = server.startStatefulHttp()
    val params = """"name":"incident.created","arguments":{"region":"us-west1"},"""
    val name = "mcp-name" -> "incident.created"
    val checks =
      for
        list <- post("events/list", "")
        served <- post("events/poll", params, name, "mcp-param-region" -> "us-west1")
        noName <- post("events/poll", params, "mcp-param-region" -> "us-west1")
        noParam <- post("events/poll", params, name)
      yield
        list._1 shouldBe 200
        list._2 should include(""""delivery":["poll"]""")
        served._1 shouldBe 200
        served._2 should include(""""cursor":"0"""")
        List(noName, noParam).foreach { (status, body) =>
          status shouldBe 400
          body should include("-32020")
        }
        succeed
    checks.andThen { case _ => handle.stop() }
  }

  /** One SSE event: each is written in one piece, and read before the next is caused. */
  private def readEvent(reader: js.Dynamic, read: String = ""): Future[String] =
    if read.contains("\n\n") then Future.successful(read)
    else
      fromJsPromise(reader.read().asInstanceOf[js.Promise[js.Dynamic]]).flatMap { chunk =>
        if chunk.done.asInstanceOf[Boolean] then
          Future.failed(new RuntimeException(s"the stream ended early; read so far: $read"))
        else
          val piece = js.Dynamic
            .newInstance(js.Dynamic.global.TextDecoder)()
            .decode(chunk.value)
            .asInstanceOf[String]
          readEvent(reader, read + piece)
      }

  "events/stream (Bun)" should "push events, and release the source when the client cancels" in {
    val streamPort = 28998
    val server = com.tjclp.fastmcp.server
      .McpServer("JsStream", "0.1.0", McpServerSettings(host = "127.0.0.1", port = streamPort))
    val setup =
      for
        events <- Queue.unbounded[EventOccurrence[JsEventData]]
        released <- Ref.make(false)
        _ <- server.event(McpEvent[Unit, JsEventData]("pushed", "An event").push { (_, _) =>
          ZIO
            .acquireRelease(ZIO.unit)(_ => released.set(true))
            .as(EventFeed.live(ZStream.fromQueue(events)))
        })
      yield (events, released)
    runZio(setup).flatMap { (events, released) =>
      val handle = server.startStatefulHttp()
      val checks =
        for
          resp <- send(streamPort, "events/stream", """"name":"pushed",""", "mcp-name" -> "pushed")
          reader = resp.body.getReader()
          confirmed <- readEvent(reader)
          _ <- runZio(
            events.offer(EventOccurrence("e1", java.time.Instant.EPOCH, JsEventData("i1")))
          )
          event <- readEvent(reader)
          _ <- fromJsPromise(reader.cancel().asInstanceOf[js.Promise[js.Any]])
          _ <- runZio(Eventually("the source is released")(released.get)(identity))
        yield
          resp.status.asInstanceOf[Int] shouldBe 200
          confirmed should include("notifications/events/active")
          event should include(""""eventId":"e1"""")
      checks.andThen { case _ => handle.stop() }
    }
  }
