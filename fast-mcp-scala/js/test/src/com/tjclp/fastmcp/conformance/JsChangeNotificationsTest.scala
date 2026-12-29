package com.tjclp.fastmcp
package conformance

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.scalajs.js

import org.scalatest.flatspec.AsyncFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.json.*

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.facades.node.NodeReadableStream
import com.tjclp.fastmcp.server.router.Session
import com.tjclp.fastmcp.server.transport.{
  BunHttpHandle,
  JsTransportBackend,
  MessageLoop,
  startStatefulHttp
}
import com.tjclp.fastmcp.testkit.{Eventually, ManualClock}

/** Change notifications on Bun (TJC-7021): a 2026-07-28 `subscriptions/listen` stream over a real
  * `Bun.serve` listener and the global `fetch`, what a legacy Bun HTTP session is told (it has no
  * out-of-request channel), and both protocol eras over the production stdin callbacks. The JVM /
  * Scala Native twins are `ChangeNotificationsHandlerTest` and `ChangeNotificationsStdioTest`.
  *
  * Ports 28955–28957: no other Scala.js suite uses them.
  */
class JsChangeNotificationsTest extends AsyncFlatSpec with Matchers:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  case class NoArgs(unused: Option[String] = None)
  given JsonDecoder[NoArgs] = DeriveJsonDecoder.gen[NoArgs]

  private def toolNamed(name: String) = McpTool.withSchema[NoArgs, String, Any](
    name = name,
    description = Some("a tool"),
    inputSchema = ToolInputSchema.unsafeFromJsonString("""{"type":"object","properties":{}}""")
  )(_ => "ok")

  private val tool = toolNamed("first")

  private def runZio[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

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

  private def serverOn(port: Int): Future[server.McpServer[Any]] =
    val built = com.tjclp.fastmcp.server.McpServer(
      "JsChanges",
      "0.1.0",
      McpServerSettings(
        host = "127.0.0.1",
        port = port,
        changeNotifications = ChangeNotificationSettings.all
      )
    )
    runZio(built.tool(tool).as(built))

  private def withServer[A](port: Int)(
      body: (server.McpServer[Any], BunHttpHandle) => Future[A]
  ): Future[A] =
    serverOn(port).flatMap { built =>
      val handle = built.startStatefulHttp()
      body(built, handle).transform { result =>
        handle.stop()
        result
      }
    }

  private def fetchAt(port: Int, init: js.Dynamic): Future[js.Dynamic] =
    fromJsPromise(
      js.Dynamic.global
        .fetch(s"http://127.0.0.1:$port/mcp", init)
        .asInstanceOf[js.Promise[js.Dynamic]]
    )

  private def headers(extra: (String, String)*): js.Dictionary[String] =
    val all = js.Dictionary[String](
      "content-type" -> "application/json",
      "accept" -> "application/json, text/event-stream"
    )
    extra.foreach { case (k, v) => all(k) = v }
    all

  private def listenBody(id: String, filter: String): String =
    s"""{"jsonrpc":"2.0","id":"$id","method":"subscriptions/listen","params":{"notifications":$filter,"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""

  private val initBody =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"t","version":"1.0"}}}"""

  private val initializedBody = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""

  /** Read the stream until what was read so far satisfies `done`. */
  private def readUntil(reader: js.Dynamic, acc: String)(done: String => Boolean): Future[String] =
    if done(acc) then Future.successful(acc)
    else
      fromJsPromise(reader.read().asInstanceOf[js.Promise[js.Dynamic]]).flatMap { chunk =>
        if chunk.done.asInstanceOf[Boolean] then
          Future.failed(new RuntimeException(s"the stream ended early; read so far: $acc"))
        else
          val piece = js.Dynamic
            .newInstance(js.Dynamic.global.TextDecoder)()
            .decode(chunk.value)
            .asInstanceOf[String]
          readUntil(reader, acc + piece)(done)
      }

  private def awaitListeners(built: server.McpServer[Any], count: Int): Future[Int] =
    runZio(
      Eventually(s"$count listeners")(ZIO.succeed(built.changeHub.registry.listenerCount))(
        _ == count
      )
    )

  "subscriptions/listen (Bun HTTP)" should "stream the acknowledgement, then each change, and drop the listener when the client cancels" in {
    withServer(28955) { (built, _) =>
      for
        resp <- fetchAt(
          28955,
          js.Dynamic.literal(
            method = "POST",
            headers = headers(
              "mcp-protocol-version" -> "2026-07-28",
              "mcp-method" -> "subscriptions/listen"
            ),
            body = listenBody("bun-1", """{"toolsListChanged":true,"resourceSubscriptions":["test://none"]}""")
          )
        )
        reader = resp.body.getReader()
        acknowledged <- readUntil(reader, "")(_.contains("\n\n"))
        _ <- runZio(built.notifyToolsListChanged)
        changed <- readUntil(reader, "")(_.contains("\n\n"))
        // Registering a tool on the running server tells the stream by itself.
        _ <- runZio(built.tool(toolNamed("later")))
        registered <- readUntil(reader, "")(_.contains("\n\n"))
        before <- awaitListeners(built, 1)
        _ <- fromJsPromise(reader.cancel().asInstanceOf[js.Promise[js.Any]])
        after <- awaitListeners(built, 0)
        _ <- runZio(built.notifyToolsListChanged)
      yield
        resp.status.asInstanceOf[Int] shouldBe 200
        // The URI names no resource of this server: it is left out of the acknowledgement.
        acknowledged should include(""""notifications":{"toolsListChanged":true}""")
        changed shouldBe
          "event: message\ndata: " +
          """{"jsonrpc":"2.0","method":"notifications/tools/list_changed","params":{"_meta":{"io.modelcontextprotocol/subscriptionId":"bun-1"}}}""" +
          "\n\n"
        registered shouldBe changed
        before shouldBe 1
        after shouldBe 0
    }
  }

  "a quiet stream (Bun HTTP)" should "get a comment every `connections.tcpKeepAliveIdle` without `keepAliveInterval`" in {
    val clock = new ManualClock
    val quiet = com.tjclp.fastmcp.server.McpServer(
      "JsQuiet",
      "0.1.0",
      McpServerSettings(
        host = "127.0.0.1",
        port = 28957,
        connections = ConnectionSettings(tcpKeepAliveIdle = java.time.Duration.ofSeconds(90)),
        changeNotifications = ChangeNotificationSettings.all
      )
    )
    val handle = com.tjclp.fastmcp.server.transport.startHttpHandleOn(quiet, clock)
    val checked = for
      resp <- fetchAt(
        28957,
        js.Dynamic.literal(
          method = "POST",
          headers = headers(
            "mcp-protocol-version" -> "2026-07-28",
            "mcp-method" -> "subscriptions/listen"
          ),
          body = listenBody("quiet", """{"toolsListChanged":true}""")
        )
      )
      reader = resp.body.getReader()
      _ <- readUntil(reader, "")(_.contains("\n\n"))
      _ <- runZio(clock.awaitSleeping(90.seconds) *> clock.advance(90.seconds))
      comment <- readUntil(reader, "")(_.contains("\n\n"))
      _ <- fromJsPromise(reader.cancel().asInstanceOf[js.Promise[js.Any]])
    yield comment should startWith(": ping")
    checked.andThen { case _ => handle.stop() }
  }

  "a legacy session (Bun HTTP)" should "not be told to expect change notifications: Bun serves no GET stream" in {
    withServer(28956) { (built, _) =>
      for
        init <- fetchAt(
          28956,
          js.Dynamic.literal(method = "POST", headers = headers(), body = initBody)
        )
        body <- fromJsPromise(init.text().asInstanceOf[js.Promise[String]])
        sid = Option(init.headers.get("mcp-session-id").asInstanceOf[String]).getOrElse("")
        initialized <- fetchAt(
          28956,
          js.Dynamic.literal(
            method = "POST",
            headers = headers("mcp-session-id" -> sid),
            body = initializedBody
          )
        )
        _ <- runZio(built.notifyToolsListChanged)
      yield
        sid should not be empty
        initialized.status.asInstanceOf[Int] shouldBe 202
        body should include(""""tools":{}""")
        body should not include "listChanged"
        built.changeHub.registry.attachedCount shouldBe 0
    }
  }

  // ---- stdio, through the production stdin callbacks ----

  private final class Wired(
      callbacks: js.Dictionary[js.Function1[js.Any, Unit]],
      val written: Ref[Chunk[String]],
      val finished: zio.Promise[Throwable, Unit],
      val session: Session
  ):
    /** The next message pushed outside a reply (`serveStdio`'s writer is not wired here). */
    def pushed: UIO[String] = session.outbound.take.map(MessageLoop.encodeOutbound)
    def data(text: String): UIO[Unit] = ZIO.succeed(callbacks("data")(text))
    def end: UIO[Unit] = ZIO.succeed(callbacks("end")(js.undefined))

  private def wire(built: server.McpServer[Any]): ZIO[Any, Throwable, Wired] =
    for
      router <- built.buildRouter
      session <- Session.makeDrained("stdio", Session.DefaultOutboundCapacity)
      written <- Ref.make(Chunk.empty[String])
      finished <- zio.Promise.make[Throwable, Unit]
      wired <- ZIO.succeed {
        val callbacks = js.Dictionary.empty[js.Function1[js.Any, Unit]]
        val stdin = js.Dynamic
          .literal(
            setEncoding = js.Any.fromFunction1((_: String) => ()),
            on = js.Any.fromFunction2((event: String, callback: js.Function1[js.Any, Unit]) =>
              callbacks(event) = callback
              ()
            )
          )
          .asInstanceOf[NodeReadableStream]
        val _ = JsTransportBackend.wireStdin(
          router,
          session,
          Runtime.default,
          settle =>
            val _ = Unsafe.unsafe(implicit unsafe =>
              Runtime.default.unsafe.fork(settle.intoPromise(finished))
            )
          ,
          stdin,
          line => written.update(_ :+ line),
          1.hour
        )
        new Wired(callbacks, written, finished, session)
      }
    yield wired

  "stdio (Bun)" should "deliver a change to a listen stream and to the initialized legacy connection" in {
    serverOn(28957).flatMap { built =>
      runZio(
        for
          wired <- wire(built)
          _ <- wired.data(listenBody("stdio-1", """{"toolsListChanged":true}""") + "\n")
          acknowledged <- wired.pushed
          _ <- wired.data(initBody + "\n" + initializedBody + "\n")
          _ <- Eventually("the connection is attached")(
            ZIO.succeed(built.changeHub.registry.attachedCount)
          )(_ == 1)
          _ <- built.notifyToolsListChanged
          // One for the subscription, one for the legacy connection, in either order.
          changes <- wired.pushed.zip(wired.pushed)
          _ <- wired.end *> wired.finished.await
          written <- wired.written.get
          listeners <- Eventually("the listener is removed at EOF")(
            ZIO.succeed(built.changeHub.registry.listenerCount)
          )(_ == 0)
        yield (acknowledged, Set(changes._1, changes._2), written, listeners)
      ).map { (acknowledged, changes, written, listeners) =>
        acknowledged should include("notifications/subscriptions/acknowledged")
        changes shouldBe Set(
          """{"jsonrpc":"2.0","method":"notifications/tools/list_changed","params":{"_meta":{"io.modelcontextprotocol/subscriptionId":"stdio-1"}}}""",
          """{"jsonrpc":"2.0","method":"notifications/tools/list_changed"}"""
        )
        // No reply to the listen request at EOF; the one reply written is `initialize`'s.
        written.count(_.contains("stdio-1")) shouldBe 0
        written.size shouldBe 1
        listeners shouldBe 0
      }
    }
  }
