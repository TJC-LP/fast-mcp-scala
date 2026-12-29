package com.tjclp.fastmcp
package conformance

import scala.concurrent.{ExecutionContext, Future, Promise as SPromise}
import scala.scalajs.js

import org.scalatest.flatspec.AsyncFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.json.*

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.server.transport.{BunHttpHandle, startStatefulHttp}
import com.tjclp.fastmcp.testkit.Eventually

/** How a request's reply ends on Bun (TJC-9388): a fiber the handler left behind stops at its next
  * send, and a stream whose client does not read is given up together with its connection. The JVM
  * twins are `StreamableHttpHandlerTest` and `JvmHttpUnreadStreamTest`.
  *
  * Port 28954: no other Scala.js suite uses it.
  */
class JsUnreadStreamTest extends AsyncFlatSpec with Matchers:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  case class NoArgs(unused: Option[String] = None)
  given JsonDecoder[NoArgs] = DeriveJsonDecoder.gen[NoArgs]

  private val port = 28954

  private def runZio[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

  private def fromJsPromise[A](p: js.Any): Future[A] =
    val promise = SPromise[A]()
    val _ = p
      .asInstanceOf[js.Promise[A]]
      .`then`[Unit](
        (value: A) => { val _ = promise.trySuccess(value); () },
        (err: scala.Any) => { val _ = promise.tryFailure(new RuntimeException(s"$err")); () }
      )
    promise.future

  private def withServer[A](settings: McpServerSettings)(
      register: server.McpServer[Any] => ZIO[Any, Throwable, Any]
  )(body: (server.McpServer[Any], BunHttpHandle) => Future[A]): Future[A] =
    val built = server.McpServer("JsUnread", "0.1.0", settings.copy(host = "127.0.0.1", port = port))
    runZio(register(built)).flatMap { _ =>
      val handle = built.startStatefulHttp()
      body(built, handle).andThen { case _ => handle.stop() }
    }

  private val meta =
    """"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}"""

  "a streamed reply (Bun)" should "stop a fiber the handler left behind, once it has ended" in {
    val emitter = SPromise[Fiber.Runtime[Nothing, Nothing]]()
    val tool = McpTool
      .withSchema[NoArgs, String](
        name = "leaves",
        inputSchema = ToolInputSchema.unsafeFromJsonString("""{"type":"object","properties":{}}""")
      )
      .contextual { (_, ctx) =>
        val report = ctx.get.sendProgress(ProgressToken.StringToken("t"), 0.5)
        report *> (report *> ZIO.sleep(Eventually.Pause)).forever.forkDaemon
          .map(fiber => emitter.success(fiber))
          .as("left")
      }
    withServer(McpServerSettings())(_.tool(tool)) { (_, _) =>
      for
        resp <- fromJsPromise[js.Dynamic](
          js.Dynamic.global.fetch(
            s"http://127.0.0.1:$port/mcp",
            js.Dynamic.literal(
              method = "POST",
              headers = js.Dictionary[String](
                "content-type" -> "application/json",
                "accept" -> "application/json, text/event-stream",
                "mcp-protocol-version" -> "2026-07-28",
                "mcp-method" -> "tools/call",
                "mcp-name" -> "leaves"
              ),
              body =
                s"""{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"leaves","arguments":{},$meta}}"""
            )
          )
        )
        text <- fromJsPromise[String](resp.text())
        fiber <- emitter.future
        exit <- runZio(
          fiber.await.timeoutFail(new RuntimeException("the emitter still runs"))(Eventually.Deadline)
        )
      yield
        text should include("notifications/progress")
        text should include("left")
        exit.isInterrupted shouldBe true
    }
  }

  "subscriptions/listen (Bun)" should "drop the connection of a client that does not read" in {
    // Long URIs: a round of updates is about 64 KB, so the socket buffers fill in a few rounds.
    val uris = (1 to 8).map(n => s"test://$n/" + "u" * 8000).toList
    val body =
      s"""{"jsonrpc":"2.0","id":"l","method":"subscriptions/listen","params":{"notifications":{"resourceSubscriptions":${uris.toJson}},$meta}}"""
    val settings = McpServerSettings(
      limits = LimitSettings(maxOutboundMessages = 4),
      changeNotifications = ChangeNotificationSettings.all
    )
    withServer(settings)(s =>
      ZIO.foreachDiscard(uris)(uri => s.resource(McpStaticResource(uri)("x")))
    ) { (built, handle) =>
      val net = js.Dynamic.global.process.getBuiltinModule("node:net")
      val socket = net.connect(port, "127.0.0.1")
      socket.on("error", (_: js.Any) => ())
      socket.pause()
      val _ = socket.write(
        s"POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Type: application/json\r\n" +
          "Accept: application/json, text/event-stream\r\nMCP-Protocol-Version: 2026-07-28\r\n" +
          s"Mcp-Method: subscriptions/listen\r\nContent-Length: ${body.length}\r\n\r\n$body"
      )
      val listeners = ZIO.succeed(built.changeHub.registry.listenerCount)
      val open =
        ZIO.succeed(handle.server.asInstanceOf[js.Dynamic].pendingRequests.asInstanceOf[Int])
      val checks =
        for
          _ <- Eventually("the listener is registered")(listeners)(_ == 1)
          _ <- Eventually("the unread stream was given up")(
            ZIO.foreachDiscard(uris)(built.notifyResourceUpdated) *> listeners
          )(_ == 0)
          // The client still has not read a byte.
          _ <- Eventually("open requests")(open)(_ == 0)
        yield succeed
      runZio(checks).andThen { case _ => socket.destroy() }
    }
  }
