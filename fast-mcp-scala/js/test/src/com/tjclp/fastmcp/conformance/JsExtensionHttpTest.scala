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

import com.tjclp.fastmcp.server.transport.{BunHttpHandle, startStatefulHttp}

case class JsHttpEchoParams(text: String)

object JsHttpEchoParams:
  given JsonCodec[JsHttpEchoParams] = DeriveJsonCodec.gen[JsHttpEchoParams]

/** A registered extension's method over the Bun HTTP backend on 2026-07-28 (TJC-7019), over a real
  * `Bun.serve` listener and the global `fetch`. Bun renders HTTP itself, so this is the twin of
  * `ExtensionHttpHandlerTest`: the `Mcp-Method` header names the extension method, `-32021` is a
  * 400, an unregistered method is 404.
  *
  * Ports 28995–28996: no other Scala.js suite uses them.
  */
class JsExtensionHttpTest extends AsyncFlatSpec with Matchers:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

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

  private val method = "com.example/echo"

  private val echo = McpExtension("com.example/echo").requiringClient
    .method(method)((p: JsHttpEchoParams, _: McpContext) => ZIO.succeed(p))

  private def frame(capabilities: String): String =
    s"""{"jsonrpc":"2.0","id":7,"method":"$method","params":{"text":"hi","_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":$capabilities}}}"""

  private val declared = """{"extensions":{"com.example/echo":{}}}"""

  private def post(port: Int, body: String, mcpMethod: String = method): Future[(Int, String)] =
    val headers = Map(
      "content-type" -> "application/json",
      "accept" -> "application/json, text/event-stream",
      "mcp-protocol-version" -> "2026-07-28",
      "mcp-method" -> mcpMethod
    )
    val init = js.Dynamic.literal(
      method = "POST",
      headers = js.Dictionary[String](headers.toSeq*),
      body = body
    )
    for
      resp <- fromJsPromise(
        js.Dynamic.global
          .fetch(s"http://127.0.0.1:$port/mcp", init)
          .asInstanceOf[js.Promise[js.Dynamic]]
      )
      text <- fromJsPromise(resp.text().asInstanceOf[js.Promise[String]])
    yield (resp.status.asInstanceOf[Int], text)

  private def start(port: Int, extensions: McpExtension[Any]*): BunHttpHandle =
    val server = com.tjclp.fastmcp.server
      .McpServer("JsExt", "0.1.0", McpServerSettings(host = "127.0.0.1", port = port))
    Unsafe.unsafe { implicit u =>
      val _ = Runtime.default.unsafe
        .run(ZIO.foreachDiscard(extensions)(server.extension(_)))
        .getOrThrowFiberFailure()
    }
    server.startStatefulHttp()

  private def withServer[A](port: Int, extensions: McpExtension[Any]*)(
      checks: => Future[A]
  ): Future[A] =
    val handle = start(port, extensions*)
    checks.andThen { case _ => handle.stop() }

  "an extension method (Bun)" should "be served on a 2026-07-28 POST whose Mcp-Method names it, and gated with a 400" in {
    val port = 28995
    withServer(port, echo) {
      for
        served <- post(port, frame(declared))
        mismatch <- post(port, frame(declared), mcpMethod = "tools/list")
        undeclared <- post(port, frame("{}"))
      yield
        served._1 shouldBe 200
        served._2 should include(""""text":"hi"""")
        served._2 should include(""""resultType":"complete"""")
        mismatch._1 shouldBe 400
        mismatch._2 should include("-32020")
        undeclared._1 shouldBe 400
        undeclared._2 should include(""""code":-32021""")
        undeclared._2 should include(
          """"requiredCapabilities":{"extensions":{"com.example/echo":{}}}"""
        )
    }
  }

  it should "be 404 and -32601 on a server that did not register the extension" in {
    val port = 28996
    withServer(port) {
      post(port, frame(declared)).map { (status, body) =>
        status shouldBe 404
        body should include("-32601")
      }
    }
  }
