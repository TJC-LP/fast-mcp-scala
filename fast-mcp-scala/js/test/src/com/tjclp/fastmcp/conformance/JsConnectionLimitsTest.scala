package com.tjclp.fastmcp
package conformance

import scala.concurrent.{ExecutionContext, Future}
import scala.scalajs.js

import org.scalatest.flatspec.AsyncFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.json.*

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.server.transport.{BunHttpHandle, JsTransportBackend, startHttpHandleOn}
import com.tjclp.fastmcp.testkit.{Eventually, ManualClock}

/** How long a connection to Bun may go on, and what stops with it (TJC-9389), over raw sockets. The
  * twin of `ConnectionLimitsContract`; Bun's timer is coarse, so its cases share one server and one
  * wait. Every server binds a free port.
  */
@SuppressWarnings(Array("org.wartremover.warts.Var"))
class JsConnectionLimitsTest extends AsyncFlatSpec with Matchers:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  case class NoArgs(unused: Option[String] = None)
  given JsonDecoder[NoArgs] = DeriveJsonDecoder.gen[NoArgs]

  private val noArgs =
    ToolInputSchema.unsafeFromJsonString("""{"type":"object","properties":{}}""")

  /** A tool that answers once `gate` is completed, and what became of its calls. */
  private final class Held(gate: Promise[Nothing, Unit]):
    var started = 0
    var interrupted = 0
    val work: UIO[String] =
      (ZIO.succeed { started += 1 } *> gate.await)
        .onInterrupt(ZIO.succeed { interrupted += 1 })
        .as("let go")
    val open: UIO[Any] = gate.succeed(())
    val tool: McpTool[NoArgs, String] =
      McpTool.withSchema[NoArgs, String](name = "held", inputSchema = noArgs)(_ => work)

  private val held: UIO[Held] = Promise.make[Nothing, Unit].map(new Held(_))

  /** What a raw client has seen. */
  private final class Client(port: Int, address: String, reads: Boolean):
    var received = ""
    var closed = false
    private val socket =
      js.Dynamic.global.process.getBuiltinModule("node:net").connect(port, address)
    socket.setEncoding("latin1")
    socket.on("error", (_: js.Any) => ())
    socket.on("close", (_: js.Any) => closed = true)
    if reads then
      val _ = socket.on("data", (text: String) => received += text)
    else socket.pause()

    def send(text: String): Client =
      val _ = socket.write(text)
      this

    def leave(): Unit =
      val _ = socket.destroy()

  private def client(
      handle: BunHttpHandle,
      address: String = "127.0.0.1",
      reads: Boolean = true
  ): Client = new Client(handle.port, address, reads)

  private def openRequests(handle: BunHttpHandle): UIO[Int] =
    ZIO.succeed(handle.server.asInstanceOf[js.Dynamic].pendingRequests.asInstanceOf[Int])

  private def withServer(
      settings: McpServerSettings,
      clock: server.ServerClock = server.ServerClock.system
  )(
      register: server.McpServer[Any] => ZIO[Any, Throwable, Any]
  )(body: (server.McpServer[Any], BunHttpHandle) => ZIO[Any, Throwable, Any]): Future[org.scalatest.Assertion] =
    val built = server.McpServer("JsConnections", "0.1.0", settings.copy(port = 0))
    val run = register(built) *>
      ZIO.acquireReleaseWith(ZIO.attempt(startHttpHandleOn(built, clock)))(handle =>
        ZIO.succeed(handle.stop())
      )(handle => body(built, handle))
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(run.as(succeed)))

  private def post(body: String, headers: String = ""): String =
    "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n" +
      s"Accept: application/json, text/event-stream\r\n${headers}Content-Length: ${body.length}\r\n\r\n$body"

  private def legacyCall(tool: String): String =
    post(
      s"""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"$tool","arguments":{}}}"""
    )

  private val legacyList = post("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")

  private def modern(method: String, params: String, name: Option[String] = None): String =
    post(
      s"""{"jsonrpc":"2.0","id":"m","method":"$method","params":{$params"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}""",
      s"MCP-Protocol-Version: 2026-07-28\r\nMcp-Method: $method\r\n" +
        name.fold("")(n => s"Mcp-Name: $n\r\n")
    )

  private def modernCall(tool: String): String =
    modern("tools/call", s""""name":"$tool","arguments":{},""", Some(tool))

  "a connection to Bun" should "be closed when its client makes no progress, and only then" in {
    val second = java.time.Duration.ofSeconds(1)
    val huge = "x" * (24 * 1024 * 1024)
    val big = McpTool.withSchema[NoArgs, String](name = "big", inputSchema = noArgs)(_ => huge)
    val settings = McpServerSettings(
      stateless = true,
      connections = ConnectionSettings(second, second, second)
    )
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(held)).flatMap { tool =>
      withServer(settings)(s => s.tool(tool.tool) *> s.tool(big)) {
        (_, handle) =>
          val slow = client(handle).send(modernCall("held"))
          val silent = client(handle)
          val head = client(handle).send("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\n")
          val body = client(handle).send(legacyList.dropRight(5))
          val padding = "a" * (100 * 1024)
          val largeBody = client(handle).send(post(padding + padding).dropRight(padding.length))
          val used = client(handle).send(legacyList)
          val unread = client(handle, reads = false).send(legacyCall("big"))
          for
            _ <- Eventually("the stalled connections are closed")(
              ZIO.succeed(List(silent, head, body, largeBody, used).map(_.closed))
            )(_.forall(identity))
            _ = silent.received shouldBe ""
            _ = body.received should startWith("HTTP/1.1 408")
            _ = largeBody.received should startWith("HTTP/1.1 408")
            _ = used.received should startWith("HTTP/1.1 200")
            // Only the slow call is left: the reply nobody reads was given up.
            _ <- Eventually("requests under way")(openRequests(handle))(_ == 1)
            // A connection made now is idle for as long as the call has been quiet, and closed.
            later = client(handle)
            _ <- Eventually("the later connection is closed")(ZIO.succeed(later.closed))(identity)
            _ = slow.closed shouldBe false
            _ <- tool.open
            _ <- Eventually("the slow reply")(ZIO.succeed(slow.received))(_.contains("let go"))
          yield
            unread.leave()
            tool.interrupted shouldBe 0
      }
    }
  }

  it should "be closed when an event of a stream is not read, also when no other follows" in {
    val huge = "x" * (24 * 1024 * 1024)
    var streams = 0
    var streamsStopped = 0
    // A small event, then one larger than the socket's buffers, then nothing: only the unfinished
    // write of the last can tell that the client does not read.
    val bigStream = McpTool
      .withSchema[NoArgs, String](name = "bigStream", inputSchema = noArgs)
      .contextual { (_, ctx) =>
        val token = ProgressToken.StringToken("t")
        (ctx.get.sendProgress(token, 0.1) *> ZIO.sleep(Eventually.Pause) *>
          ctx.get.sendProgress(token, 0.5, message = Some(huge)) *>
          ZIO.succeed { streams += 1 } *> ZIO.never)
          .onInterrupt(ZIO.succeed { streamsStopped += 1 })
          .as("")
      }
    val settings = McpServerSettings(
      connections = ConnectionSettings(writeStallTimeout = java.time.Duration.ofSeconds(1))
    )
    // The server's clock stands still: no heartbeat comes to the help of Bun's timer.
    withServer(settings, new ManualClock)(_.tool(bigStream)) { (_, handle) =>
      val unread = client(handle, reads = false).send(modernCall("bigStream"))
      for
        _ <- Eventually("the stream runs")(ZIO.succeed(streams))(_ == 1)
        _ <- Eventually("the stream's handler is stopped")(ZIO.succeed(streamsStopped))(_ == 1)
        _ <- Eventually("requests under way")(openRequests(handle))(_ == 0)
      yield unread.leave()
    }
  }

  it should "accept an upload that is slow and steady" in {
    // 100 KiB in 20 parts, each sent when the last was surely read: longer in all than the time a
    // request starts with, which the bytes extend.
    val filler = " " * (100 * 1024)
    val request =
      post(s"""{"jsonrpc":"2.0","id":2,$filler"method":"tools/list"}""")
    val settings = McpServerSettings(
      stateless = true,
      connections = ConnectionSettings(requestReadTimeout = java.time.Duration.ofMillis(500))
    )
    withServer(settings)(_ => ZIO.unit) { (_, handle) =>
      val upload = client(handle)
      for
        _ <- ZIO.foreachDiscard(request.grouped(request.length / 20 + 1).toList)(part =>
          ZIO.succeed(upload.send(part)) *> ZIO.sleep(100.millis)
        )
        _ <- Eventually("the reply")(ZIO.succeed(upload.received))(_.startsWith("HTTP/1.1 200"))
      yield ()
    }
  }

  "a client that leaves (Bun)" should "stop its legacy stateless call and its httpRoutes handler" in {
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(held.zip(held))).flatMap {
      (call, route) =>
        val settings = McpServerSettings(
          stateless = true,
          httpRoutes = List(HttpRoute.get("/slow")(_ => route.work.map(HttpRouteResponse.text(_))))
        )
        withServer(settings)(_.tool(call.tool)) { (_, handle) =>
          val get = "GET /slow HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
          val leaving = List(client(handle).send(legacyCall("held")), client(handle).send(get))
          val staying = List(client(handle).send(legacyCall("held")), client(handle).send(get))
          for
            _ <- Eventually("both handlers run twice")(
              ZIO.succeed((call.started, route.started))
            )(_ == (2, 2))
            _ = leaving.foreach(_.leave())
            _ <- Eventually("interrupted handlers")(
              ZIO.succeed((call.interrupted, route.interrupted))
            )(_ == (1, 1))
            // The rest of a body and the end of its connection arrive together.
            split = legacyCall("held").splitAt(200)
            hasty = client(handle).send(split._1)
            _ <- Eventually("its body is being read")(openRequests(handle))(_ == 3)
            _ = hasty.send(split._2).leave()
            _ <- Eventually("requests under way")(openRequests(handle))(_ == 2)
            _ <- Eventually("calls still running")(
              ZIO.succeed(call.started - call.interrupted)
            )(_ == 1)
            _ <- call.open *> route.open
            _ <- Eventually("the clients that stayed are answered")(
              ZIO.succeed(staying.map(_.received))
            )(_.forall(_.contains("let go")))
          yield ()
        }
    }
  }

  // Finding 20: both caps are per client, so they need the peer's address whatever the settings.

  private def filledByOne(
      settings: McpServerSettings,
      request: String,
      opened: String,
      refused: String
  )(register: server.McpServer[Any] => ZIO[Any, Throwable, Any]): Future[org.scalatest.Assertion] =
    withServer(settings.copy(host = "::", dnsRebindingProtection = false))(register) { (_, handle) =>
      val streams = List.fill(64)(client(handle).send(request))
      for
        _ <- Eventually("64 streams are open")(
          ZIO.succeed(streams.count(_.received.contains(opened)))
        )(_ == 64)
        oneMore = client(handle).send(request)
        _ <- Eventually("the refusal")(ZIO.succeed(oneMore.received))(_.contains(refused))
        other = client(handle, address = "::1").send(request)
        _ <- Eventually("another client's stream")(ZIO.succeed(other.received))(_.contains(opened))
      yield (oneMore :: other :: streams).foreach(_.leave())
    }

  "events/stream (Bun, default settings)" should "count streams per client address" in {
    val event = McpEvent[NoArgs, JsEventData]("tick", "An event")
      .push((_, _) => ZIO.succeed(EventFeed.live(zio.stream.ZStream.never)))
    filledByOne(
      McpServerSettings(),
      modern("events/stream", """"name":"tick","arguments":{},""", Some("tick")),
      opened = "notifications/events/active",
      refused = "-32025"
    )(_.event(event))
  }

  "subscriptions/listen (Bun, events.listChanged only)" should "count listeners per client address" in {
    filledByOne(
      McpServerSettings(events = EventSettings(listChanged = true)),
      modern("subscriptions/listen", """"notifications":{"eventsListChanged":true},"""),
      opened = "notifications/subscriptions/acknowledged",
      refused = "-32003"
    )(_ => ZIO.unit)
  }

  "connections.maxConnections (Bun)" should "be reported as having no effect" in {
    val logged = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val sink = Runtime.addLogger(ZLogger.default.map(logged.add(_)))
    val settings = McpServerSettings(
      port = 0,
      connections = ConnectionSettings(maxConnections = Some(5))
    )
    val built = server.McpServer("JsConnections", "0.1.0", settings)
    val check =
      for
        router <- built.buildRouter
        serving <- JsTransportBackend.serveHttp(router, settings).fork
        _ <- Eventually("the warning")(ZIO.succeed(logged.toString))(
          _.contains("maxConnections = 5 has no effect on Bun")
        )
        _ <- serving.interrupt
      yield succeed
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(check.provideLayer(sink)))
  }
