package com.tjclp.fastmcp
package server.transport

import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.http.Server as ZServer

import com.tjclp.fastmcp.server.*
import com.tjclp.fastmcp.server.transport.JvmTransportBackend.given
import com.tjclp.fastmcp.testkit.Await

/** The Host/Origin guard on the zio-http backend with a real connection behind the request
  * (TJC-9390): a listener on every interface tells a connection on loopback from another, and a
  * request without `Host` is refused where names are checked. `SocketHttpBackendTest` holds the
  * socket backend to the same.
  */
class JvmHttpHostGuardWireTest extends AnyFunSuite with Matchers:

  private val list = """{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""

  private def runUnsafe[A](effect: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(effect).getOrThrowFiberFailure())

  private val logged = new java.util.concurrent.ConcurrentLinkedQueue[String]()

  private val capture = new ZLogger[String, Unit]:
    def apply(
        trace: Trace,
        fiberId: FiberId,
        logLevel: LogLevel,
        message: () => String,
        cause: Cause[Any],
        context: FiberRefs,
        spans: List[LogSpan],
        annotations: Map[String, String]
    ): Unit =
      val _ = logged.add(message())

  private def withServer[A](settings: McpServerSettings)(body: Int => A): A =
    val server = McpServer.typed[Any]("W", "0.1.0", settings.copy(stateless = true))
    runUnsafe(
      ZIO
        .scoped {
          for
            router <- server.buildRouter
            routes <- JvmHttpBackend.httpRoutes(router, server.settings, ZEnvironment.empty)
            port <- ZServer.install(routes)
            result <- ZIO.attemptBlocking(body(port))
          yield result
        }
        .provide(ZServer.defaultWith(_.binding("0.0.0.0", 0)), Runtime.addLogger(capture))
        .timeoutFail(new RuntimeException("zio-http wire test timed out"))(60.seconds)
    )

  /** The status of a `tools/list` POST sent to `127.0.0.1` with these head lines added. */
  private def post(port: Int, head: String*): Int =
    val socket = new Socket()
    try
      socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000)
      socket.setSoTimeout(10_000)
      val lines = head ++ List(
        "Content-Type: application/json",
        "Accept: application/json, text/event-stream",
        s"Content-Length: ${list.length}"
      )
      socket.getOutputStream.write(
        s"POST /mcp HTTP/1.1\r\n${lines.mkString("\r\n")}\r\n\r\n$list"
          .getBytes(StandardCharsets.UTF_8)
      )
      socket.getOutputStream.flush()
      val reply = scala.io.Source.fromInputStream(socket.getInputStream, "UTF-8")
      reply.getLines().next().split(' ')(1).toInt
    finally socket.close()

  test("a wildcard bind holds a connection on loopback to the loopback names, and says so once") {
    withServer(McpServerSettings(host = "0.0.0.0")) { port =>
      post(port, s"Host: localhost:$port") shouldBe 200
      post(port, "Host: evil.example.com") shouldBe 403
      post(port, "Host: evil.example.com") shouldBe 403
      post(port, "Host: localhost", "Origin: http://evil.example.com") shouldBe 403
      post(port) shouldBe 403
      def warnings = logged.toArray.count(_ == HttpRequestGuards.LoopbackRefusalWarning)
      Await.holds("the refusal is logged")(warnings == 1)
    }
  }

  test("an allow-list and the opt-out decide by themselves") {
    val wildcard = McpServerSettings(host = "0.0.0.0")
    withServer(wildcard.copy(allowedHosts = Some(Set("mcp.example.com")))) { port =>
      post(port, "Host: mcp.example.com") shouldBe 200
      post(port, "Host: localhost") shouldBe 403
    }
    withServer(wildcard.copy(allowedOrigins = Some(Set("https://app.example.com")))) { port =>
      post(port, "Host: mcp.example.com") shouldBe 200
      post(port, "Host: mcp.example.com", "Origin: https://app.example.com") shouldBe 200
      post(port) shouldBe 200
    }
    withServer(wildcard.copy(dnsRebindingProtection = false)) { port =>
      post(port, "Host: evil.example.com", "Origin: http://evil.example.com") shouldBe 200
      post(port) shouldBe 200
    }
  }
