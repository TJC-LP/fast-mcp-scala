package com.tjclp.fastmcp
package server.transport

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.http.*
import zio.stream.ZPipeline

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.server.*
import com.tjclp.fastmcp.server.transport.JvmTransportBackend.given
import com.tjclp.fastmcp.testkit.Eventually
import com.tjclp.fastmcp.testkit.LocalRoutes.*

/** Change notifications through the zio-http backend (TJC-7021): the bytes of a 2026-07-28
  * `subscriptions/listen` reply stream and of a legacy session's GET stream, and the listener
  * registry after streams are dropped. Requests are driven through the zio-http `Routes` in memory,
  * as in `JvmHttpTransportTest`; the MCP semantics are the shared handler's
  * (`ChangeNotificationsHandlerTest`).
  */
class JvmHttpChangeNotificationsTest extends AnyFunSuite with Matchers:

  private case class NoArgs()

  private val SessionIdHeader = "mcp-session-id"

  private val initFrame =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"t","version":"1.0"}}}"""

  private val initializedFrame = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""

  private def runUnsafe[A](effect: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(effect).getOrThrowFiberFailure())

  private def fixture(): (McpServer[Any], Routes[Any, Response]) =
    val server = McpServer.typed[Any](
      "JvmChanges",
      "0.1.0",
      McpServerSettings(changeNotifications = ChangeNotificationSettings.all)
    )
    runUnsafe(server.tool(McpTool[NoArgs, String](name = "first")(_ => "ok")))
    val routes = runUnsafe(
      server.buildRouter.flatMap(r =>
        JvmHttpBackend.httpRoutes(r, server.settings, ZEnvironment.empty)
      )
    )
    (server, routes)

  private def listenRequest(id: String): Request =
    Request
      .post(
        URL(Path.root / "mcp"),
        Body.fromString(
          s"""{"jsonrpc":"2.0","id":"$id","method":"subscriptions/listen","params":{"notifications":{"toolsListChanged":true},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
        )
      )
      .addHeader(Header.Custom("content-type", "application/json"))
      .addHeader(Header.Custom("accept", "application/json, text/event-stream"))
      .addHeader(Header.Custom("mcp-protocol-version", "2026-07-28"))
      .addHeader(Header.Custom("mcp-method", "subscriptions/listen"))

  private def post(routes: Routes[Any, Response], body: String, sid: Option[String]): Response =
    val base = Request
      .post(URL(Path.root / "mcp"), Body.fromString(body))
      .addHeader(Header.Custom("content-type", "application/json"))
      .addHeader(Header.Custom("accept", "application/json, text/event-stream"))
    val req = sid.fold(base)(s => base.addHeader(Header.Custom(SessionIdHeader, s)))
    runUnsafe(ZIO.scoped(routes.runLocal(req)))

  /** Read a response's SSE body on a fiber of its own and hand its `data:` lines to a queue. */
  private def dataLines(response: Response): ZIO[Any, Nothing, (Queue[String], Fiber.Runtime[?, ?])] =
    for
      lines <- Queue.unbounded[String]
      fiber <- response.body.asStream
        .via(ZPipeline.utf8Decode >>> ZPipeline.splitLines)
        .filter(_.startsWith("data: "))
        .runForeach(line => lines.offer(line.stripPrefix("data: ")))
        .ignore
        .forkDaemon
    yield (lines, fiber)

  private def take(lines: Queue[String]): ZIO[Any, Throwable, String] =
    lines.take.timeoutFail(new RuntimeException("no SSE event arrived"))(60.seconds)

  private def awaitListeners(server: McpServer[Any], count: Int): ZIO[Any, Throwable, Int] =
    Eventually(s"$count listeners")(ZIO.succeed(server.changeHub.registry.listenerCount))(
      _ == count
    )

  test("2026-07-28: the listen reply is an SSE stream that carries each change") {
    val (server, routes) = fixture()
    val (contentType, buffering, acknowledgement, changed) = runUnsafe(
      ZIO.scoped {
        for
          response <- routes.runLocal(listenRequest("jvm-1"))
          (lines, reader) <- dataLines(response)
          acknowledgement <- take(lines)
          _ <- server.notifyToolsListChanged
          changed <- take(lines)
          _ <- awaitListeners(server, 1)
          _ <- reader.interrupt
          _ <- awaitListeners(server, 0)
        yield (
          response.rawHeader("content-type"),
          response.rawHeader("x-accel-buffering"),
          acknowledgement,
          changed
        )
      }
    )
    contentType.getOrElse("") should startWith("text/event-stream")
    buffering shouldBe Some("no")
    acknowledgement should include("notifications/subscriptions/acknowledged")
    acknowledgement should include(""""notifications":{"toolsListChanged":true}""")
    changed shouldBe
      """{"jsonrpc":"2.0","method":"notifications/tools/list_changed","params":{"_meta":{"io.modelcontextprotocol/subscriptionId":"jvm-1"}}}"""
  }

  test("legacy session: a change arrives on the GET stream, registration included") {
    val (server, routes) = fixture()
    val init = post(routes, initFrame, None)
    val initBody = runUnsafe(init.body.asString)
    val sid = init.rawHeader(SessionIdHeader).getOrElse(fail("no session id"))
    initBody should include(""""tools":{"listChanged":true}""")
    post(routes, initializedFrame, Some(sid)).status shouldBe Status.Accepted
    val (explicit, registered) = runUnsafe(
      ZIO.scoped {
        for
          response <- routes.runLocal(
            Request.get(URL(Path.root / "mcp")).addHeader(Header.Custom(SessionIdHeader, sid))
          )
          (lines, reader) <- dataLines(response)
          _ <- server.notifyToolsListChanged
          explicit <- take(lines)
          // Registering a tool on a running server tells the session by itself.
          _ <- server.tool(McpTool[NoArgs, String](name = "later")(_ => "ok"))
          registered <- take(lines)
          _ <- reader.interrupt
        yield (explicit, registered)
      }
    )
    explicit shouldBe """{"jsonrpc":"2.0","method":"notifications/tools/list_changed"}"""
    registered shouldBe explicit
    post(routes, """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""", Some(sid)).status shouldBe
      Status.Ok
  }

  test("dropped listen streams leave no listener behind") {
    val (server, routes) = fixture()
    def openReadAckAndDrop(id: Int): ZIO[Any, Throwable, Unit] =
      ZIO.scoped {
        routes.runLocal(listenRequest(s"drop-$id")).flatMap { response =>
          response.body.asStream
            .via(ZPipeline.utf8Decode)
            .scan("")(_ + _)
            .takeUntil(_.contains("acknowledged"))
            .runLast
            .timeoutFail(new RuntimeException("no acknowledgement"))(60.seconds)
            .unit
        }
        // Scope close ends the response stream mid-listen.
      }
    runUnsafe(
      ZIO.foreachDiscard(1 to 25)(id =>
        openReadAckAndDrop(id) *> server.notifyToolsListChanged
      ) *> awaitListeners(server, 0)
    )
    server.changeHub.registry.listenerCount shouldBe 0
  }
