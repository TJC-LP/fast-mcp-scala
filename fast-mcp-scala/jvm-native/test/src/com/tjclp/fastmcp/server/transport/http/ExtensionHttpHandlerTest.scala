package com.tjclp.fastmcp
package server.transport.http

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.json.*

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.server.transport.TransportBackend
import com.tjclp.fastmcp.testkit.LocalHost

case class HttpEchoParams(text: String)

object HttpEchoParams:
  given JsonCodec[HttpEchoParams] = DeriveJsonCodec.gen[HttpEchoParams]

/** A registered extension's method over streamable HTTP on 2026-07-28 (TJC-7019), on the shared
  * handler the zio-http and socket backends render, on the JVM and on Scala Native: the
  * `Mcp-Method` header names the extension method like any other, a method nothing registered is
  * 404, and the `-32021` of a required extension is a 400. The Bun twin is `JsExtensionHttpTest`.
  */
class ExtensionHttpHandlerTest extends AnyFunSuite with Matchers:

  private def runUnsafe[A](effect: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(effect).getOrThrowFiberFailure())

  private val method = "com.example/echo"

  private val echo = McpExtension("com.example/echo").requiringClient
    .method(method)((p: HttpEchoParams, _: McpContext) => ZIO.succeed(p))

  private def frame(capabilities: String): String =
    s"""{"jsonrpc":"2.0","id":7,"method":"$method","params":{"text":"hi","_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":$capabilities}}}"""

  private val declared = """{"extensions":{"com.example/echo":{}}}"""

  private def makeHandler(extensions: McpExtension[Any]*) =
    val server = McpServer.typed[Any]("ExtHttp", "0.1.0", McpServerSettings())
    runUnsafe(
      ZIO.foreachDiscard(extensions)(server.extension(_)) *>
        server.buildRouter.flatMap { router =>
          StreamableHttpHandler.make(router, server.settings, summon[TransportBackend].randomId())
        }
    )

  private def headers(mcpMethod: String): Map[String, String] = Map(
    "accept" -> "application/json, text/event-stream",
    "content-type" -> "application/json",
    "mcp-protocol-version" -> "2026-07-28",
    "mcp-method" -> mcpMethod
  )

  private def post(
      handler: StreamableHttpHandler[Any],
      body: String,
      mcpMethod: String = method
  ): (Int, String) =
    val all = headers(mcpMethod)
    val lookup: String => Option[String] = LocalHost.lookup(all)
    val reply = runUnsafe(handler.handle(HttpRequest("POST", "/mcp", lookup, lookup, ZIO.succeed(body))))
    val text = reply match
      case HttpReply.Json(_, json, _) => json
      case HttpReply.Empty(_, _) => ""
      case HttpReply.SseComplete(_, sse) => sse.encode
      case sse: HttpReply.Sse => runUnsafe(sse.frames.runCollect.map(_.map(_.encode).mkString))
    (reply.status, text)

  test("a 2026-07-28 POST with Mcp-Method naming an extension method is served") {
    val (status, body) = post(makeHandler(echo), frame(declared))
    status shouldBe 200
    body should include(""""text":"hi"""")
    body should include(""""resultType":"complete"""")
  }

  test("an Mcp-Method that does not match the body is still a header mismatch") {
    val (status, body) = post(makeHandler(echo), frame(declared), mcpMethod = "tools/list")
    status shouldBe 400
    body should include("-32020")
  }

  test("the -32021 of a required extension is a 400") {
    val (status, body) = post(makeHandler(echo), frame("{}"))
    status shouldBe 400
    body should include(""""code":-32021""")
    body should include(""""requiredCapabilities":{"extensions":{"com.example/echo":{}}}""")
  }

  test("the method is 404 and -32601 on a server that did not register the extension") {
    val (status, body) = post(makeHandler(), frame(declared))
    status shouldBe 404
    body should include("-32601")
  }
