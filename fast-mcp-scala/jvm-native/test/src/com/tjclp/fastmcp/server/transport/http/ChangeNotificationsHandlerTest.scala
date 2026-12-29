package com.tjclp.fastmcp
package server.transport.http

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.json.*

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.server.transport.TransportBackend
import com.tjclp.fastmcp.testkit.Eventually
import com.tjclp.fastmcp.testkit.LocalHost

/** Change notifications through the shared streamable-HTTP handler (TJC-7021), which the socket
  * backend and the zio-http backend both render: a 2026-07-28 `subscriptions/listen` POST whose
  * reply stream carries them, and a legacy session's GET stream. Runs on the JVM and inside the
  * Scala Native test binary (`jvm-native/test`).
  */
class ChangeNotificationsHandlerTest extends AnyFunSuite with Matchers:

  private def runUnsafe[A](effect: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(effect).getOrThrowFiberFailure())

  case class NoArgs()
  given JsonDecoder[NoArgs] = DeriveJsonDecoder.gen[NoArgs]

  private val ResourceA = "test://a"

  private def serverWith(settings: McpServerSettings): McpServer[Any] =
    val server = McpServer.typed[Any]("ChangesHttp", "0.1.0", settings)
    val tool = McpTool.withSchema[NoArgs, String](
      name = "first",
      inputSchema = ToolInputSchema.unsafeFromJsonString("""{"type":"object","properties":{}}""")
    )(_ => "ok")
    runUnsafe(server.tool(tool) *> server.resource(McpStaticResource(ResourceA)("a")))
    server

  private def handlerOf(server: McpServer[Any]): StreamableHttpHandler[Any] =
    runUnsafe(
      server.buildRouter.flatMap { router =>
        StreamableHttpHandler.make(router, server.settings, summon[TransportBackend].randomId())
      }
    )

  private val AllOn = McpServerSettings(changeNotifications = ChangeNotificationSettings.all)

  private val postHeaders =
    Map("accept" -> "application/json, text/event-stream", "content-type" -> "application/json")

  private def modernHeaders(method: String): Map[String, String] =
    postHeaders ++ Map("mcp-protocol-version" -> "2026-07-28", "mcp-method" -> method)

  private def request(method: String, headers: Map[String, String], body: String = ""): HttpRequest =
    val lookup: String => Option[String] = LocalHost.lookup(headers)
    HttpRequest(method, "/mcp", lookup, lookup, ZIO.succeed(body))

  private def listenBody(id: String, filter: String): String =
    s"""{"jsonrpc":"2.0","id":"$id","method":"subscriptions/listen","params":{"notifications":$filter,"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""

  private val initFrame =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"t","version":"1.0"}}}"""

  private val initializedFrame = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""

  private def framesOf(reply: HttpReply) =
    reply match
      case HttpReply.Sse(_, frames, _) => frames
      case HttpReply.SseComplete(_, frame) => zio.stream.ZStream.succeed(frame)
      case other => fail(s"expected an SSE reply, got $other")

  /** Read a reply's stream on a fiber of its own, as a backend does, into a queue the test takes
    * from one frame at a time.
    */
  private def reading(reply: HttpReply): (Queue[SseFrame], Fiber.Runtime[Nothing, Unit]) =
    runUnsafe(
      for
        frames <- Queue.unbounded[SseFrame]
        fiber <- framesOf(reply).runForeach(frames.offer(_)).forkDaemon
      yield (frames, fiber)
    )

  private def nextData(frames: Queue[SseFrame]): String =
    runUnsafe(frames.take.timeoutFail(new RuntimeException("no frame arrived"))(60.seconds)).data

  private def awaitListeners(server: McpServer[Any], count: Int): Unit =
    val _ = runUnsafe(
      Eventually(s"$count listeners")(ZIO.succeed(server.changeHub.registry.listenerCount))(
        _ == count
      )
    )

  /** Initialize a legacy session, tell the server it is initialized, and return the session id. */
  private def openSession(handler: StreamableHttpHandler[Any]): String =
    val init = runUnsafe(handler.post(request("POST", postHeaders, initFrame)))
    init.status shouldBe 200
    runUnsafe(framesOf(init).runDrain)
    val sid = init.headers
      .collectFirst { case (name, value) if name.equalsIgnoreCase("mcp-session-id") => value }
      .getOrElse(fail("initialize did not mint a session"))
    val initialized = runUnsafe(
      handler.post(request("POST", postHeaders + ("mcp-session-id" -> sid), initializedFrame))
    )
    initialized.status shouldBe 202
    sid

  private def getStream(handler: StreamableHttpHandler[Any], sid: String): HttpReply =
    val reply = runUnsafe(
      handler.get(request("GET", Map("accept" -> "text/event-stream", "mcp-session-id" -> sid)))
    )
    reply.status shouldBe 200
    reply

  test("2026-07-28: a subscriptions/listen POST streams the acknowledgement, then each change") {
    val server = serverWith(AllOn)
    val handler = handlerOf(server)
    val reply = runUnsafe(
      handler.post(
        request(
          "POST",
          modernHeaders("subscriptions/listen"),
          listenBody(
            "http-1",
            s"""{"toolsListChanged":true,"resourceSubscriptions":["$ResourceA"]}"""
          )
        )
      )
    )
    reply.status shouldBe 200
    reply.headers should contain("X-Accel-Buffering" -> "no")
    val (frames, reader) = reading(reply)

    val acknowledgement = nextData(frames)
    acknowledgement should include("notifications/subscriptions/acknowledged")
    acknowledgement should include(
      s""""notifications":{"toolsListChanged":true,"resourceSubscriptions":["$ResourceA"]}"""
    )

    runUnsafe(server.notifyToolsListChanged)
    nextData(frames) shouldBe
      """{"jsonrpc":"2.0","method":"notifications/tools/list_changed","params":{"_meta":{"io.modelcontextprotocol/subscriptionId":"http-1"}}}"""

    runUnsafe(server.notifyResourceUpdated(ResourceA))
    nextData(frames) shouldBe
      s"""{"jsonrpc":"2.0","method":"notifications/resources/updated","params":{"_meta":{"io.modelcontextprotocol/subscriptionId":"http-1"},"uri":"$ResourceA"}}"""

    // The client closes the stream: the request is cancelled and its listener is gone.
    awaitListeners(server, 1)
    runUnsafe(reader.interrupt)
    awaitListeners(server, 0)
    runUnsafe(server.notifyToolsListChanged)
  }

  test("2026-07-28: a stream the client does not read is cut off, and what it has not read is gone") {
    val uris = (1 to 6).map(n => s"test://slow/$n").toList
    val server = serverWith(
      McpServerSettings(
        limits = LimitSettings(maxOutboundMessages = 2),
        changeNotifications = ChangeNotificationSettings.all
      )
    )
    runUnsafe(ZIO.foreachDiscard(uris)(uri => server.resource(McpStaticResource(uri)("x"))))
    val handler = handlerOf(server)
    val reply = runUnsafe(
      handler.post(
        request(
          "POST",
          modernHeaders("subscriptions/listen"),
          listenBody("slow", s"""{"resourceSubscriptions":${uris.toJson}}""")
        )
      )
    )
    reply.status shouldBe 200
    awaitListeners(server, 1)
    // Nothing reads the reply. Changes keep coming until the server gives the stream up; a round
    // of the six URIs is more than the bound of two unread messages allows.
    val round = ZIO.foreachDiscard(uris)(server.notifyResourceUpdated)
    val _ = runUnsafe(
      Eventually("the unread stream was ended")(
        round.as(server.changeHub.registry.listenerCount)
      )(_ == 0)
    )
    // The client reads at last: nothing is left for it, not even the result. The stream is broken
    // off, not ended, which is what has the backend close the connection.
    val (all, exit) = runUnsafe(
      for
        read <- Ref.make(List.empty[String])
        exit <- framesOf(reply).runForeach(frame => read.update(_ :+ frame.data)).exit
        all <- read.get
      yield (all, exit)
    )
    exit.isInterrupted shouldBe true
    all.size should be <= 1
    all.foreach(_ should include("notifications/subscriptions/acknowledged"))
  }

  test("2026-07-28: a cut-off reply runs the backend's hook, whether or not its stream was started") {
    val server = serverWith(
      McpServerSettings(
        limits = LimitSettings(maxOutboundMessages = 1),
        changeNotifications = ChangeNotificationSettings.all
      )
    )
    val reply = runUnsafe(
      handlerOf(server).post(
        request(
          "POST",
          modernHeaders("subscriptions/listen"),
          listenBody("hook", s"""{"resourceSubscriptions":["$ResourceA"]}""")
        )
      )
    ) match
      case sse: HttpReply.Sse => sse
      case other => fail(s"expected a stream, got $other")
    runUnsafe(
      for
        ended <- Promise.make[Nothing, Unit]
        _ <- reply.onCutOff(ended.succeed(()).unit)
        publisher <- server.notifyResourceUpdated(ResourceA).forever.fork
        _ <- ended.await.timeoutFail(new RuntimeException("the hook did not run"))(60.seconds)
        _ <- publisher.interrupt
      yield ()
    )
    awaitListeners(server, 0)
  }

  test("2026-07-28: a listen whose body is padded past its budget is refused, not kept") {
    val server = serverWith(McpServerSettings())
    val body = listenBody("padded", "{}") + " " * 500_000
    val reply = runUnsafe(
      handlerOf(server).post(request("POST", modernHeaders("subscriptions/listen"), body))
    )
    reply match
      case HttpReply.Json(400, json, _) => json should include("-32602")
      case other => fail(s"expected a refusal, got $other")
    server.changeHub.registry.listenerCount shouldBe 0
  }

  test("legacy session: changes arrive on the GET stream, and not before it is initialized") {
    val server = serverWith(AllOn)
    val handler = handlerOf(server)
    val sid = openSession(handler)
    server.changeHub.registry.attachedCount shouldBe 1

    // Published before the GET stream is open: it waits in the session's channel.
    runUnsafe(server.notifyToolsListChanged)
    val (frames, reader) = reading(getStream(handler, sid))
    nextData(frames) shouldBe """{"jsonrpc":"2.0","method":"notifications/tools/list_changed"}"""

    val subscribe = runUnsafe(
      handler.post(
        request(
          "POST",
          postHeaders + ("mcp-session-id" -> sid),
          s"""{"jsonrpc":"2.0","id":2,"method":"resources/subscribe","params":{"uri":"$ResourceA"}}"""
        )
      )
    )
    subscribe.status shouldBe 200
    // The reply to the POST carries its result and nothing else.
    runUnsafe(framesOf(subscribe).runCollect).map(_.data).toList shouldBe
      List("""{"jsonrpc":"2.0","id":2,"result":{}}""")

    runUnsafe(server.notifyResourceUpdated(ResourceA))
    nextData(frames) shouldBe
      s"""{"jsonrpc":"2.0","method":"notifications/resources/updated","params":{"uri":"$ResourceA"}}"""

    // DELETE ends the session: its entry among the receivers goes with it.
    val deleted = runUnsafe(handler.delete(request("DELETE", Map("mcp-session-id" -> sid))))
    deleted.status shouldBe 200
    server.changeHub.registry.attachedCount shouldBe 0
    runUnsafe(reader.await.unit)
    runUnsafe(server.notifyToolsListChanged)
  }

  test("legacy session: a session that never sent notifications/initialized receives nothing") {
    val server = serverWith(AllOn)
    val handler = handlerOf(server)
    val init = runUnsafe(handler.post(request("POST", postHeaders, initFrame)))
    runUnsafe(framesOf(init).runDrain)
    server.changeHub.registry.attachedCount shouldBe 0
  }

  test("legacy stateless adapter: no listChanged is advertised and nothing is attached") {
    val server = serverWith(AllOn.copy(stateless = true))
    val handler = handlerOf(server)
    val init = runUnsafe(
      handler.post(request("POST", Map("accept" -> "application/json") ++ postHeaders, initFrame))
    )
    val body = init match
      case HttpReply.Json(_, json, _) => json
      case other => fail(s"expected a JSON reply, got $other")
    body should include(""""tools":{}""")
    body should include(""""resources":{}""")
    body should not include "listChanged"
    val _ = runUnsafe(
      handler.post(request("POST", postHeaders, initializedFrame))
    )
    server.changeHub.registry.attachedCount shouldBe 0
  }
