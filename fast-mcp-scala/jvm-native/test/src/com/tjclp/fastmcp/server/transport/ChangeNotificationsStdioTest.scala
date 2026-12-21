package com.tjclp.fastmcp
package server.transport

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.stream.*

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.server.router.Session
import com.tjclp.fastmcp.testkit.Eventually

/** Change notifications over stdio (TJC-7021), through [[StdioLoop]] on the JVM and inside the
  * Scala Native test binary: `subscriptions/listen` streams that share the one channel and are
  * told apart by their subscription id, a legacy connection, and stdin EOF. The Bun twin is in
  * `JsChangeNotificationsTest`.
  *
  * Stdin stays open until the test ends it, and every line is awaited on the queue the loop writes
  * to: nothing here waits for time to pass.
  */
class ChangeNotificationsStdioTest extends AnyFunSuite with Matchers:

  case class NoArgs(unused: Boolean = false)

  private def runUnsafe[A](effect: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe(implicit u =>
      Runtime.default.unsafe
        .run(effect.timeoutFail(new RuntimeException("stdio change test hung"))(60.seconds))
        .getOrThrowFiberFailure()
    )

  private val AllOn = McpServerSettings(changeNotifications = ChangeNotificationSettings.all)

  private def serverWith(settings: McpServerSettings): Task[McpServer[Any]] =
    val server = McpServer.typed[Any]("StdioChanges", "0.1.0", settings)
    server.tool(McpTool[NoArgs, String](name = "echo")(_ => "ok")).as(server)

  private def listen(id: String, filter: String): String =
    s"""{"jsonrpc":"2.0","id":"$id","method":"subscriptions/listen","params":{"notifications":$filter,"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""

  private val initFrame =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"t","version":"1.0"}}}"""

  private val initializedFrame = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""

  /** `frames`, then stdin stays open until `eof` completes. */
  private def stdin(frames: List[String], eof: Promise[Nothing, Unit]): ZStream[Any, Nothing, String] =
    ZStream.fromIterable(frames) ++ ZStream.fromZIO(eof.await).drain

  test("2026-07-28: two listen streams share stdout and each notification names its subscription") {
    val (lines, afterEof, listenersAfter) = runUnsafe(
      for
        server <- serverWith(AllOn)
        router <- server.buildRouter
        session <- Session.makeDrained("stdio", Session.DefaultOutboundCapacity)
        out <- Queue.unbounded[String]
        eof <- Promise.make[Nothing, Unit]
        in = stdin(
          List(
            listen("tools", """{"toolsListChanged":true}"""),
            listen("both", """{"toolsListChanged":true,"promptsListChanged":true}""")
          ),
          eof
        )
        loop <- StdioLoop.run(router, session, in, line => out.offer(line).unit, 1.hour).fork
        // Both acknowledgements, in either order: the two requests are dispatched concurrently.
        acknowledgements <- out.take.zip(out.take)
        _ <- server.notifyToolsListChanged
        toolsChanged <- out.take.zip(out.take)
        _ <- eof.succeed(())
        _ <- loop.join
        rest <- out.takeAll
      yield (
        List(acknowledgements._1, acknowledgements._2, toolsChanged._1, toolsChanged._2),
        rest,
        server.changeHub.registry.listenerCount
      )
    )
    val (acknowledgements, changes) = lines.splitAt(2)
    acknowledgements.foreach(_ should include("notifications/subscriptions/acknowledged"))
    acknowledgements.map(line => line.contains("""subscriptionId":"tools"""")).toSet shouldBe
      Set(true, false)
    changes.toSet shouldBe Set(
      """{"jsonrpc":"2.0","method":"notifications/tools/list_changed","params":{"_meta":{"io.modelcontextprotocol/subscriptionId":"tools"}}}""",
      """{"jsonrpc":"2.0","method":"notifications/tools/list_changed","params":{"_meta":{"io.modelcontextprotocol/subscriptionId":"both"}}}"""
    )
    // Stdin EOF: no reply is owed to a listen request, and both listeners are gone.
    afterEof shouldBe empty
    listenersAfter shouldBe 0
  }

  test("2026-07-28: notifications/cancelled ends one subscription and leaves the other") {
    val (changed, remaining) = runUnsafe(
      for
        server <- serverWith(AllOn)
        router <- server.buildRouter
        session <- Session.makeDrained("stdio", Session.DefaultOutboundCapacity)
        out <- Queue.unbounded[String]
        eof <- Promise.make[Nothing, Unit]
        cancel <- Promise.make[Nothing, Unit]
        in = ZStream.fromIterable(
          List(
            listen("keep", """{"toolsListChanged":true}"""),
            listen("drop", """{"toolsListChanged":true}""")
          )
        ) ++ ZStream.fromZIO(cancel.await).as(
          """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":"drop"}}"""
        ) ++ ZStream.fromZIO(eof.await).drain
        loop <- StdioLoop.run(router, session, in, line => out.offer(line).unit, 1.hour).fork
        _ <- out.take *> out.take
        _ <- cancel.succeed(())
        _ <- Eventually("the cancelled listener is removed")(
          ZIO.succeed(server.changeHub.registry.listenerCount)
        )(_ == 1)
        _ <- server.notifyToolsListChanged
        changed <- out.take
        remaining <- out.size
        _ <- eof.succeed(())
        _ <- loop.join
      yield (changed, remaining)
    )
    changed should include(""""io.modelcontextprotocol/subscriptionId":"keep"""")
    remaining shouldBe 0
  }

  test("legacy: an initialized stdio connection is sent list_changed; EOF detaches it") {
    val (initialize, changed, attachedAfter) = runUnsafe(
      for
        server <- serverWith(AllOn)
        router <- server.buildRouter
        session <- Session.makeDrained("stdio", Session.DefaultOutboundCapacity)
        out <- Queue.unbounded[String]
        eof <- Promise.make[Nothing, Unit]
        loop <- StdioLoop
          .run(
            router,
            session,
            stdin(List(initFrame, initializedFrame), eof),
            line => out.offer(line).unit,
            1.hour
          )
          .fork
        initialize <- out.take
        _ <- Eventually("the session is attached")(
          ZIO.succeed(server.changeHub.registry.attachedCount)
        )(_ == 1)
        _ <- server.notifyToolsListChanged
        changed <- out.take
        _ <- eof.succeed(())
        _ <- loop.join
        // Published after the loop has returned: there is nobody to tell, and it returns.
        _ <- server.notifyToolsListChanged
      yield (initialize, changed, server.changeHub.registry.attachedCount)
    )
    initialize should include(""""tools":{"listChanged":true}""")
    changed shouldBe """{"jsonrpc":"2.0","method":"notifications/tools/list_changed"}"""
    attachedAfter shouldBe 0
  }
