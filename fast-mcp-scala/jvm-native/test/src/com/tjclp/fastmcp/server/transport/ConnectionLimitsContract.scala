package com.tjclp.fastmcp
package server.transport

import java.io.IOException
import java.net.{InetSocketAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.json.*

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.server.{ConnectionSettings, McpServerSettings}
import com.tjclp.fastmcp.testkit.Await

/** `McpServerSettings.connections` on a real socket (TJC-9389), for a backend with a connection
  * ceiling: a connection that makes no progress is closed in each of its phases, one that waits for
  * the server is not, and one client cannot take every connection with quiet streams. The limits
  * are contracts in real time, so they are set short; nothing here fails for being slow.
  *
  * A freed connection is shown the hard way: the server has one, and the next client is served.
  */
abstract class ConnectionLimitsContract(serve: HttpTransportBackend)
    extends AnyFunSuite
    with Matchers:

  case class NoArgs(unused: Option[String] = None)
  given JsonDecoder[NoArgs] = DeriveJsonDecoder.gen[NoArgs]

  private val noArgs = ToolInputSchema.unsafeFromJsonString("""{"type":"object","properties":{}}""")

  /** The `held` tool answers once the test lets it, and counts the calls that were interrupted. */
  private final class Held:
    val gate: Promise[Nothing, Unit] =
      Unsafe.unsafe(implicit u => Promise.unsafe.make[Nothing, Unit](FiberId.None))
    val interrupted = new AtomicInteger(0)
    def open(): Unit =
      val _ = Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(gate.succeed(())))

  private val short = java.time.Duration.ofMillis(400)
  private val long = java.time.Duration.ofSeconds(120)

  /** Every limit out of the way but the ones a test sets. */
  private val relaxed =
    ConnectionSettings(idleTimeout = long, requestReadTimeout = long, writeStallTimeout = long)

  private def freePort(): Int =
    val probe = new ServerSocket(0)
    try probe.getLocalPort
    finally probe.close()

  private def withServer[A](
      connections: ConnectionSettings,
      stateless: Boolean = true
  )(body: (Int, Held) => A): A =
    val port = freePort()
    val held = new Held
    val server = McpServer(
      "ConnectionLimits",
      "0.1.0",
      McpServerSettings(port = port, stateless = stateless, connections = connections)
    )
    val tools =
      server.tool(
        McpTool.withSchema[NoArgs, String](name = "held", inputSchema = noArgs)(_ =>
          held.gate.await
            .as("let go")
            .onInterrupt(ZIO.succeed(held.interrupted.incrementAndGet()))
        )
      ) *> server.tool(
        McpTool.withSchema[NoArgs, String](name = "big", inputSchema = noArgs)(_ =>
          ZIO.succeed("x" * (16 * 1024 * 1024))
        )
      )
    Unsafe.unsafe { implicit u =>
      val runtime = Runtime.default.unsafe
      val listener = runtime.fork(
        tools *> server.buildRouter.flatMap(router => serve.serveHttp(router, server.settings))
      )
      try
        Await.holds("the server listens") {
          try
            new Client(port).close()
            true
          catch case _: IOException => false
        }
        body(port, held)
      finally
        val _ = runtime.run(listener.interrupt)
    }

  private final class Client(port: Int):
    private val socket = new Socket()
    socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000)
    socket.setSoTimeout(60_000)
    private val in = new java.io.BufferedInputStream(socket.getInputStream)

    def send(raw: String): Client =
      socket.getOutputStream.write(raw.getBytes(StandardCharsets.UTF_8))
      socket.getOutputStream.flush()
      this

    def close(): Unit = socket.close()

    /** The head of the next reply: status line and header lines. */
    def head(): String =
      val text = new java.lang.StringBuilder
      while text.length < 4 || text.substring(text.length - 4) != "\r\n\r\n" do
        val byte = in.read()
        if byte < 0 then fail(s"closed inside a reply's head: '$text'")
        text.append(byte.toChar)
      text.toString

    def status(): Int = head().substring(9, 12).toInt

    /** A whole reply with a `Content-Length`. */
    def reply(): (Int, String) =
      val lines = head()
      val length = lines.linesIterator
        .collectFirst { case s"$name: $value" if name.equalsIgnoreCase("content-length") => value }
        .getOrElse(fail(s"no Content-Length: $lines"))
      (lines.substring(9, 12).toInt, String(in.readNBytes(length.trim.toInt), StandardCharsets.UTF_8))

    /** Whether any byte of a reply has arrived. */
    def answered: Boolean = in.available() > 0

    /** Everything until the server closes the connection. */
    def untilClosed(): String =
      val text = new java.lang.StringBuilder
      try
        var byte = in.read()
        while byte >= 0 do
          text.append(byte.toChar)
          byte = in.read()
      catch
        case e: java.net.SocketTimeoutException => fail("the server did not close the connection", e)
        case _: IOException => () // reset: closed as well
      text.toString

  private def post(body: String, headers: String = ""): String =
    "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n" +
      s"Accept: application/json, text/event-stream\r\n${headers}Content-Length: ${body.length}\r\n\r\n$body"

  private def call(tool: String): String =
    post(
      s"""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"$tool","arguments":{}}}"""
    )

  private val list = post("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")

  private def served(port: Int): Unit =
    val client = new Client(port)
    try client.send(list).reply()._1 shouldBe 200
    finally client.close()

  test("an unfinished request head is given up, and its connection freed") {
    withServer(relaxed.copy(requestReadTimeout = short, maxConnections = Some(1))) { (port, _) =>
      val stalled = new Client(port).send("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\n")
      served(port)
      stalled.untilClosed() should startWith("HTTP/1.1 408")
    }
  }

  test("an unfinished request body is given up, and its connection freed") {
    withServer(relaxed.copy(requestReadTimeout = short, maxConnections = Some(1))) { (port, _) =>
      val stalled = new Client(port).send(list.dropRight(5))
      served(port)
      stalled.untilClosed() should startWith("HTTP/1.1 408")
    }
  }

  test("a connection with no request on it is closed: before the first, and after one") {
    withServer(relaxed.copy(idleTimeout = short, maxConnections = Some(1))) { (port, _) =>
      val silent = new Client(port)
      served(port)
      silent.untilClosed() shouldBe ""
      val used = new Client(port).send(list)
      used.reply()._1 shouldBe 200
      served(port)
      used.untilClosed() shouldBe ""
    }
  }

  test("a client that does not read its reply is disconnected, and its connection freed") {
    withServer(relaxed.copy(writeStallTimeout = short, maxConnections = Some(1))) { (port, _) =>
      val stalled = new Client(port).send(call("big"))
      served(port)
      stalled.close()
    }
  }

  test("a slow tool call outlives every timeout, and is stopped when its client leaves") {
    val all = ConnectionSettings(short, short, short)
    withServer(all) { (port, held) =>
      val slow = new Client(port).send(call("held"))
      val leaving = new Client(port).send(call("held"))
      // Opened later and closed by the idle timeout: by then the call has been quiet for longer.
      new Client(port).untilClosed() shouldBe ""
      new Client(port).untilClosed() shouldBe ""
      leaving.close()
      Await.holds("the abandoned call is interrupted")(held.interrupted.get == 1)
      held.open()
      slow.reply()._2 should include("let go")
      held.interrupted.get shouldBe 1
    }
  }

  test("a quiet GET stream outlives every timeout") {
    withServer(ConnectionSettings(short, short, short), stateless = false) { (port, _) =>
      val sid = session(port)
      val stream = new Client(port).send(get(sid))
      stream.status() shouldBe 200
      new Client(port).untilClosed() shouldBe ""
      new Client(port).untilClosed() shouldBe ""
      // Still there: the session has room for one GET stream, and it is taken.
      new Client(port).send(get(sid)).status() shouldBe 409
      stream.close()
      Await.holds("the stream is released") {
        val next = new Client(port).send(get(sid))
        try next.status() == 200
        finally next.close()
      }
    }
  }

  test("a request sent behind a quiet GET stream is answered once the stream ends") {
    withServer(ConnectionSettings(short, short, short), stateless = false) { (port, _) =>
      val sid = session(port)
      val stream = new Client(port).send(get(sid))
      stream.status() shouldBe 200
      val _ = stream.send(post(initialize))
      new Client(port).untilClosed() shouldBe ""
      new Client(port)
        .send(s"DELETE /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nMcp-Session-Id: $sid\r\n\r\n")
        .status() shouldBe 200
      // The rest of the stream, then the reply, then the idle timeout.
      stream.untilClosed() should include("protocolVersion")
    }
  }

  test("beyond maxConnections a client waits for a connection to end") {
    withServer(relaxed.copy(maxConnections = Some(2))) { (port, _) =>
      val first = new Client(port).send(list)
      val second = new Client(port).send(list)
      first.reply()._1 shouldBe 200
      second.reply()._1 shouldBe 200
      val waiting = new Client(port).send(list)
      // Both connections still work while the third gets nothing.
      (1 to 20).foreach { _ =>
        first.send(list).reply()._1 shouldBe 200
        waiting.answered shouldBe false
      }
      first.close()
      waiting.reply()._1 shouldBe 200
    }
  }

  test("one client cannot take every connection with quiet streams") {
    withServer(relaxed.copy(maxConnections = Some(4)), stateless = false) { (port, _) =>
      // The automatic share of four connections is three.
      val streams = List.fill(3)(session(port)).map(sid => new Client(port).send(get(sid)))
      streams.foreach(_.status() shouldBe 200)
      val another = session(port)
      val oneMore = new Client(port).send(get(another))
      oneMore.reply()._1 shouldBe 503
      oneMore.close()
      // `subscriptions/listen` draws on the same share, whatever it is acknowledged for.
      val listen = new Client(port).send(listenRequest)
      listen.reply()._1 shouldBe 503
      listen.close()
      // The remaining connection serves everything else.
      session(port)
      streams.head.close()
      Await.holds("the freed share admits a stream") {
        val next = new Client(port).send(listenRequest)
        try next.status() == 200
        finally next.close()
      }
    }
  }

  private val listenRequest = post(
    """{"jsonrpc":"2.0","id":"l","method":"subscriptions/listen","params":{"notifications":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}""",
    "MCP-Protocol-Version: 2026-07-28\r\nMcp-Method: subscriptions/listen\r\n"
  )

  private val initialize =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}"""

  private def session(port: Int): String =
    val client = new Client(port)
    try
      client
        .send(post(initialize))
        .head()
        .linesIterator
        .collectFirst { case s"$name: $id" if name.equalsIgnoreCase("mcp-session-id") => id.trim }
        .getOrElse(fail("initialize minted no session"))
    finally client.close()

  private def get(sid: String): String =
    s"GET /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nAccept: text/event-stream\r\nMcp-Session-Id: $sid\r\n\r\n"

/** The socket backend, in the JVM and the Scala Native test binaries. */
class SocketConnectionLimitsTest
    extends ConnectionLimitsContract(new SocketHttpBackend(summon[TransportBackend]))
