package com.tjclp.fastmcp
package server.transport

import java.io.{BufferedReader, InputStreamReader}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.net.{ServerSocket, Socket, URI}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.TimeUnit

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.tjclp.fastmcp.testkit.Await

/** A `StackOverflowError` in a handler fails that call and leaves the server running, on every JVM
  * transport. ZIO ends the process for one by default, so the server is a process of its own
  * ([[StackOverflowApp]]).
  */
class StackOverflowProcessTest extends AnyFunSuite with Matchers:

  /** Deeper than a thread's default stack holds, and well inside the 1 MiB body limit. */
  private val long = "x" * 500_000

  private abstract class Server(arguments: String*):
    private val log: Path = Files.createTempFile("stack-overflow", ".log")
    protected val process: Process = new ProcessBuilder(
      (List(
        Paths.get(sys.props("java.home"), "bin", "java").toString,
        "-XX:TieredStopAtLevel=1",
        "-Xss512k",
        "-cp",
        sys.props("java.class.path"),
        "com.tjclp.fastmcp.server.transport.StackOverflowApp"
      ) ++ arguments)*
    ).redirectError(log.toFile).start()

    /** The reply to one request. */
    def ask(frame: String): String

    def stderr: String = Files.readString(log)
    def isAlive: Boolean = process.isAlive
    def terminate(): Boolean =
      process.destroy() // SIGTERM
      process.waitFor(20, TimeUnit.SECONDS)
    def awaitExit(): Int =
      assert(process.waitFor(60, TimeUnit.SECONDS), "the server is still running")
      process.exitValue()
    def close(): Unit =
      val _ = process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
      val _ = Files.deleteIfExists(log)

  private final class StdioServer extends Server("stdio"):
    private val out = new BufferedReader(new InputStreamReader(process.getInputStream, UTF_8))
    def send(frame: String): Unit =
      process.getOutputStream.write((frame + "\n").getBytes(UTF_8))
      process.getOutputStream.flush()
    def ask(frame: String): String =
      send(frame)
      Option(out.readLine()).getOrElse(s"the server is gone:\n$stderr")

  private final class HttpServer(mode: String, port: Int) extends Server(mode, port.toString):
    process.getInputStream.close()
    private val client = HttpClient.newHttpClient()
    Await.holds("the HTTP server to accept") {
      !process.isAlive || scala.util.Using(new Socket("127.0.0.1", port))(_ => ()).isSuccess
    }
    def ask(frame: String): String =
      val request = HttpRequest
        .newBuilder(URI.create(s"http://127.0.0.1:$port/mcp"))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json, text/event-stream")
        .POST(HttpRequest.BodyPublishers.ofString(frame))
      headers(frame).foreach((name, value) => request.header(name, value))
      scala.util
        .Try(client.send(request.build(), HttpResponse.BodyHandlers.ofString()).body())
        .fold(error => s"no reply ($error):\n$stderr", identity)

    /** The routing headers of a 2026-07-28 request, read back from the frame. */
    private def headers(frame: String): List[(String, String)] =
      def member(name: String) =
        s""""$name":"([^"]{1,200})"""".r.findFirstMatchIn(frame).map(_.group(1))
      List(
        Some("MCP-Protocol-Version" -> "2026-07-28"),
        member("method").map("Mcp-Method" -> _),
        member("name").orElse(member("uri")).map("Mcp-Name" -> _)
      ).flatten

  private def withServer[S <: Server](server: S)(body: S => Unit): Unit =
    try body(server)
    finally server.close()

  private def frame(method: String, params: String): String =
    s"""{"jsonrpc":"2.0","id":1,"method":"$method","params":{$params,"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""

  private def tool(name: String, text: String): String =
    frame("tools/call", s""""name":"$name","arguments":{"text":"$text"}""")

  private val tools = List(
    "sync",
    "building",
    "step",
    "forked",
    "blocking",
    "callback",
    "guarded",
    "typed",
    "typed-step",
    "raw"
  )

  private val others = List(
    frame("prompts/get", s""""name":"prompt","arguments":{"text":"$long"}"""),
    frame("resources/read", """"uri":"deep://a""""),
    frame(
      "completion/complete",
      s""""ref":{"type":"ref/prompt","name":"prompt"},"argument":{"name":"text","value":"$long"}"""
    ),
    frame("com.example/deep", s""""text":"$long""""),
    frame("events/poll", s""""name":"event","arguments":{"text":"$long"}""")
  )

  private def survives(server: Server): Unit =
    // More rounds than the scheduler has threads: none may be lost to a failed call.
    val rounds = math.max(2, Runtime.getRuntime.availableProcessors / tools.length + 2)
    for _ <- 1 to rounds; name <- tools do
      val failed = server.ask(tool(name, long))
      failed should include(s""""text":"Tool '$name' failed"}],"isError":true""")
      failed should not include "StackOverflowError"
      server.ask(tool(name, "xxx")) should include(""""isError":false""")
    others.foreach { request =>
      val failed = server.ask(request)
      failed should include(""""code":-32603""")
      failed should not include "StackOverflowError"
    }
    server.isAlive shouldBe true

  private def freePort(): Int =
    scala.util.Using.resource(new ServerSocket(0))(_.getLocalPort)

  test("stdio: the call fails, the next one is answered, and SIGTERM still ends the server") {
    withServer(new StdioServer) { server =>
      survives(server)
      server.stderr should include("StackOverflowError")
      server.terminate() shouldBe true
      // ZIO's shutdown hook says this when it takes the process for broken.
      server.stderr should not include "Catastrophic"
    }
  }

  test("zio-http: the call fails and the next one is answered") {
    withServer(new HttpServer("http", freePort()))(survives)
  }

  test("socket backend: the call fails and the next one is answered") {
    withServer(new HttpServer("socket", freePort()))(survives)
  }

  test("an OutOfMemoryError stays fatal") {
    withServer(new StdioServer) { server =>
      server.send(frame("tools/call", """"name":"out-of-memory","arguments":{}"""))
      server.awaitExit() should not be 0
    }
  }
