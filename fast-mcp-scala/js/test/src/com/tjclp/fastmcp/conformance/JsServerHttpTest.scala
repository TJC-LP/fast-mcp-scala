package com.tjclp.fastmcp
package conformance

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.scalajs.js

import org.scalatest.{Assertion, BeforeAndAfterAll}
import org.scalatest.flatspec.AsyncFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.json.*

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.server.{ServerClock, TaskSettings}
import com.tjclp.fastmcp.core.wire.Implementation
import com.tjclp.fastmcp.server.router.{Middleware, RequestHandler, RouterBuilder, Session}
import com.tjclp.fastmcp.server.transport.{
  BunHttpHandle,
  JsTransportBackend,
  startHttpHandleOn,
  startStatefulHttp,
  startStatelessHttp
}
import com.tjclp.fastmcp.testkit.{Eventually, ManualClock}

/** Exercises the shared `McpServer` over `JsTransportBackend`'s Bun HTTP listener (stateless +
  * stateful) using the global `fetch` API. No TS SDK client involvement — just a raw HTTP wire
  * check.
  */
class JsServerHttpTest extends AsyncFlatSpec with Matchers with BeforeAndAfterAll:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  case class PingArgs(msg: String)
  given JsonDecoder[PingArgs] = DeriveJsonDecoder.gen[PingArgs]
  case class PingResult(echo: String)
  given JsonEncoder[PingResult] = DeriveJsonEncoder.gen[PingResult]

  private val pingSchema = ToolInputSchema.unsafeFromJsonString(
    """{"type":"object","properties":{"msg":{"type":"string"}},"required":["msg"]}"""
  )

  private val pingTool = McpTool.withSchema[PingArgs, PingResult, Any](
    name = "ping",
    description = Some("echo"),
    inputSchema = pingSchema
  )(args => PingResult(args.msg))

  private val needsRootsTool = McpTool
    .withSchema[PingArgs, String](
      name = "needs-roots",
      inputSchema = pingSchema,
      description = Some("Requires the roots capability")
    )
    .contextual((_, context) => context.get.listRoots().as("roots received"))

  private val port = 28917

  @SuppressWarnings(Array("org.wartremover.warts.Null"))
  private var bunServer: BunHttpHandle = scala.compiletime.uninitialized

  @SuppressWarnings(Array("org.wartremover.warts.Null"))
  private var fiber: Fiber.Runtime[Throwable, Unit] = scala.compiletime.uninitialized

  private def runZio[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    val promise = Promise[A]()
    Unsafe.unsafe { implicit unsafe =>
      Runtime.default.unsafe.runToFuture(effect).onComplete {
        case scala.util.Success(a) => val _ = promise.trySuccess(a)
        case scala.util.Failure(e) => val _ = promise.tryFailure(e)
      }
    }
    promise.future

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

  override def afterAll(): Unit =
    if bunServer != null then bunServer.stop()
    keepAliveHandle.foreach(_.stop())
    contextHandle.foreach(_.stop())
    abortHandle.foreach(_.stop())
    idleTimeoutHandle.foreach(_.stop())
    super.afterAll()

  private def delay(ms: Int): Future[Unit] =
    val promise = Promise[Unit]()
    val _ = js.timers.setTimeout(ms.toDouble)(promise.success(()))
    promise.future

  /** Fail `f` with a clear message instead of hanging the suite when a stream never closes. */
  private def withTimeout[A](f: Future[A], ms: Int, what: String): Future[A] =
    val promise = Promise[A]()
    val timer = js.timers.setTimeout(ms.toDouble) {
      val _ = promise.tryFailure(
        new java.util.concurrent.TimeoutException(s"$what did not complete within ${ms}ms")
      )
    }
    f.onComplete { result =>
      js.timers.clearTimeout(timer)
      val _ = promise.tryComplete(result)
    }
    promise.future

  private def text(resp: js.Dynamic): Future[String] =
    fromJsPromise(resp.text().asInstanceOf[js.Promise[String]])

  private def status(resp: js.Dynamic): Int = resp.status.asInstanceOf[Int]

  private def header(resp: js.Dynamic, name: String): Option[String] =
    Option(resp.headers.get(name).asInstanceOf[String])

  private def fetchAt(port: Int, init: js.Dynamic, path: String = "/mcp"): Future[js.Dynamic] =
    fromJsPromise(
      js.Dynamic.global
        .fetch(s"http://127.0.0.1:$port$path", init)
        .asInstanceOf[js.Promise[js.Dynamic]]
    )

  private val legacyInitBody =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"t","version":"1.0"}}}"""
  private val legacyListBody = """{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""

  private def jsonHeaders(extra: (String, String)*): js.Dictionary[String] =
    val headers = js.Dictionary[String](
      "content-type" -> "application/json",
      "accept" -> "application/json, text/event-stream"
    )
    extra.foreach { case (k, v) => headers(k) = v }
    headers

  private def statefulServer(
      name: String,
      port: Int,
      tweak: McpServerSettings => McpServerSettings,
      clock: ServerClock = ServerClock.system
  ): BunHttpHandle =
    startHttpHandleOn(
      com.tjclp.fastmcp.server.McpServer(
        name,
        "0.1.0",
        tweak(
          McpServerSettings(host = "127.0.0.1", port = port, httpEndpoint = "/mcp", stateless = false)
        )
      ),
      clock
    )

  private def setupStatelessServer(): Future[Unit] =
    val server = com.tjclp.fastmcp.server.McpServer(
      "JsHttpStatelessServer",
      "0.1.0",
      McpServerSettings(
        host = "127.0.0.1",
        port = port,
        httpEndpoint = "/mcp",
        stateless = true
      )
    )
    runZio(server.tool(pingTool) *> server.tool(needsRootsTool).unit).map { _ =>
      // Start the Bun listener directly — `runHttp()` would be a ZIO.never that we'd have to
      // fork & interrupt; tests prefer the direct handle so afterAll can `stop()` cleanly.
      bunServer = server.startStatelessHttp()
      ()
    }

  private def httpFetch(path: String, init: js.Dynamic): Future[js.Dynamic] =
    val url = s"http://127.0.0.1:$port$path"
    fromJsPromise(
      js.Dynamic.global
        .fetch(url, init)
        .asInstanceOf[js.Promise[js.Dynamic]]
    )

  private def serverReady: Future[Unit] =
    if bunServer != null then Future.successful(())
    else setupStatelessServer()

  "runHttp (stateless)" should "accept an initialize POST and return JSON carrying the server name" in {
    serverReady.flatMap { _ =>
      val init = js.Dynamic.literal(
        method = "POST",
        headers = js.Dictionary(
          "content-type" -> "application/json",
          "accept" -> "application/json, text/event-stream"
        ),
        body =
          """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"http-test","version":"0.1.0"}}}"""
      )
      for
        resp <- httpFetch("/mcp", init)
        body <- fromJsPromise(resp.text().asInstanceOf[js.Promise[String]])
      yield body should include("JsHttpStatelessServer")
    }
  }

  it should "reject a bogus mcp-protocol-version header with -32022, not -32602" in {
    serverReady.flatMap { _ =>
      val init = js.Dynamic.literal(
        method = "POST",
        headers = js.Dictionary(
          "content-type" -> "application/json",
          "accept" -> "application/json, text/event-stream",
          "mcp-protocol-version" -> "2099-01-01",
          "mcp-method" -> "tools/list"
        ),
        body = """{"jsonrpc":"2.0","id":7,"method":"tools/list"}"""
      )
      for
        resp <- httpFetch("/mcp", init)
        body <- fromJsPromise(resp.text().asInstanceOf[js.Promise[String]])
      yield
        resp.status.asInstanceOf[Int] shouldBe 400
        body should include(""""code":-32022""")
        body should include("2026-07-28")
        body should not include "-32602"
    }
  }

  it should "serve a session-free 2026 discovery request with the required response metadata" in {
    serverReady.flatMap { _ =>
      val init = js.Dynamic.literal(
        method = "POST",
        headers = js.Dictionary(
          "content-type" -> "application/json",
          "accept" -> "application/json, text/event-stream",
          "mcp-protocol-version" -> "2026-07-28",
          "mcp-method" -> "server/discover",
          "mcp-session-id" -> "ignored-legacy-session"
        ),
        body =
          """{"jsonrpc":"2.0","id":10,"method":"server/discover","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{},"io.modelcontextprotocol/clientInfo":{"name":"http-test","version":"1.0"}}}}"""
      )
      for
        resp <- httpFetch("/mcp", init)
        body <- fromJsPromise(resp.text().asInstanceOf[js.Promise[String]])
      yield
        resp.status.asInstanceOf[Int] shouldBe 200
        Option(resp.headers.get("mcp-session-id").asInstanceOf[String]) shouldBe None
        resp.headers.get("x-accel-buffering").asInstanceOf[String] shouldBe "no"
        body should include("\"resultType\":\"complete\"")
        body should include("JsHttpStatelessServer")
    }
  }

  it should "reject a modern notification whose Mcp-Method header does not match" in {
    serverReady.flatMap { _ =>
      val init = js.Dynamic.literal(
        method = "POST",
        headers = js.Dictionary(
          "content-type" -> "application/json",
          "accept" -> "application/json, text/event-stream",
          "mcp-protocol-version" -> "2026-07-28",
          "mcp-method" -> "notifications/wrong"
        ),
        body =
          """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":10}}"""
      )
      for
        resp <- httpFetch("/mcp", init)
        body <- fromJsPromise(resp.text().asInstanceOf[js.Promise[String]])
      yield
        resp.status.asInstanceOf[Int] shouldBe 400
        body should include("-32020")
    }
  }

  it should "refuse a repeated routing header with -32020 (Headers.get joins the repeats)" in {
    serverReady.flatMap { _ =>
      val call =
        """{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"needs-roots","arguments":{"msg":"x"},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
      // Each header once, then one of them a second time: the server-side lookup returns the
      // `", "`-joined value, which names neither a version, nor the method, nor the tool.
      def send(repeat: (String, String)): Future[(Int, String)] =
        val headers = js.Dynamic.newInstance(js.Dynamic.global.Headers)()
        List(
          "content-type" -> "application/json",
          "accept" -> "application/json, text/event-stream",
          "mcp-protocol-version" -> "2026-07-28",
          "mcp-method" -> "tools/call",
          "mcp-name" -> "needs-roots",
          repeat
        ).foreach { case (name, value) =>
          val _ = headers.append(name, value)
        }
        for
          resp <- httpFetch("/mcp", js.Dynamic.literal(method = "POST", headers = headers, body = call))
          body <- text(resp)
        yield (status(resp), body)
      for
        name <- send("mcp-name" -> "other")
        sameName <- send("mcp-name" -> "needs-roots")
        method <- send("mcp-method" -> "tools/list")
        version <- send("mcp-protocol-version" -> "2026-07-28")
        legacyVersion <- send("mcp-protocol-version" -> "2025-11-25")
      yield
        val replies = List(name, sameName, method, version, legacyVersion)
        replies.map(_._1) shouldBe List.fill(replies.size)(400)
        all(replies.map(_._2)) should include("-32020")
    }
  }

  it should "return HTTP 400 for a missing required client capability" in {
    serverReady.flatMap { _ =>
      val init = js.Dynamic.literal(
        method = "POST",
        headers = js.Dictionary(
          "content-type" -> "application/json",
          "accept" -> "application/json, text/event-stream",
          "mcp-protocol-version" -> "2026-07-28",
          "mcp-method" -> "tools/call",
          "mcp-name" -> "needs-roots"
        ),
        body =
          """{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"needs-roots","arguments":{"msg":"x"},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
      )
      for
        resp <- httpFetch("/mcp", init)
        body <- fromJsPromise(resp.text().asInstanceOf[js.Promise[String]])
      yield
        resp.status.asInstanceOf[Int] shouldBe 400
        body should include("-32021")
    }
  }

  it should "reject GET with 405" in {
    serverReady.flatMap { _ =>
      httpFetch("/mcp", js.Dynamic.literal(method = "GET"))
        .map(resp => resp.status.asInstanceOf[Int] shouldBe 405)
    }
  }

  it should "reject POST with a non-JSON Accept (406)" in {
    serverReady.flatMap { _ =>
      httpFetch(
        "/mcp",
        js.Dynamic.literal(
          method = "POST",
          headers = js.Dictionary("content-type" -> "application/json", "accept" -> "text/plain"),
          body = "{}"
        )
      ).map(resp => resp.status.asInstanceOf[Int] shouldBe 406)
    }
  }

  // ---- F5 §2: Content-Type gate, before body read or minting ----

  it should "reject a text/plain legacy POST with 415 and no session header (stateless)" in {
    serverReady.flatMap { _ =>
      // A string body with no explicit content-type: Bun's fetch sends text/plain;charset=UTF-8 —
      // exactly the CORS-simple request a cross-site page can fire without a preflight.
      val init = js.Dynamic.literal(
        method = "POST",
        headers = js.Dictionary("accept" -> "application/json, text/event-stream"),
        body = legacyInitBody
      )
      for
        resp <- httpFetch("/mcp", init)
        body <- text(resp)
      yield
        status(resp) shouldBe 415
        header(resp, "mcp-session-id") shouldBe None
        body should include("-32000")
        body should include("application/json")
    }
  }

  it should "reject a Content-Type-less Blob legacy tools/call with 415 (stateless)" in {
    serverReady.flatMap { _ =>
      val callBody =
        """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"ping","arguments":{"msg":"csrf"}}}"""
      val blob = js.Dynamic.newInstance(js.Dynamic.global.Blob)(js.Array(callBody))
      val init = js.Dynamic.literal(method = "POST", body = blob)
      for
        resp <- httpFetch("/mcp", init)
        body <- text(resp)
      yield
        status(resp) shouldBe 415
        body should not include "csrf"
    }
  }

  it should "accept application/json with a charset parameter" in {
    serverReady.flatMap { _ =>
      httpFetch(
        "/mcp",
        js.Dynamic.literal(
          method = "POST",
          headers = js.Dictionary(
            "content-type" -> "application/json; charset=utf-8",
            "accept" -> "application/json, text/event-stream"
          ),
          body = legacyListBody
        )
      ).map(resp => status(resp) shouldBe 200)
    }
  }

  // ---- F10: header sentinel + error boundary ----

  it should "answer `Mcp-Name: =?base64?=` with a small JSON -32020, never a trace or a debug page" in {
    serverReady.flatMap { _ =>
      val init = js.Dynamic.literal(
        method = "POST",
        headers = jsonHeaders(
          "mcp-protocol-version" -> "2026-07-28",
          "mcp-method" -> "tools/call",
          "mcp-name" -> "=?base64?="
        ),
        body =
          """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"x","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
      )
      for
        resp <- httpFetch("/mcp", init)
        body <- text(resp)
      yield
        status(resp) shouldBe 400
        header(resp, "content-type").getOrElse("") should include("application/json")
        body should include("-32020")
        body should include("Malformed Base64 header sentinel")
        body should not include "Exception"
        body should not include "StringIndexOutOfBounds"
        body should not include "main.js"
        body should not include "    at "
        body should not include "<html"
        body.length should be < 512
    }
  }

  it should "answer `Mcp-Name: =?base64??=` (empty payload) with -32020 as well" in {
    serverReady.flatMap { _ =>
      val init = js.Dynamic.literal(
        method = "POST",
        headers = jsonHeaders(
          "mcp-protocol-version" -> "2026-07-28",
          "mcp-method" -> "tools/call",
          "mcp-name" -> "=?base64??="
        ),
        body =
          """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"x","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
      )
      for
        resp <- httpFetch("/mcp", init)
        body <- text(resp)
      yield
        status(resp) shouldBe 400
        body should include("-32020")
        body should not include "Exception"
    }
  }

  "Bun.serve options" should "run with development=false, an error callback, the body cap and the idle timeout (NODE_ENV-independent)" in {
    val settings = McpServerSettings(
      host = "127.0.0.1",
      port = 1, // never bound: serveOptions does not call Bun.serve
      stateless = true,
      maxRequestBodyBytes = 4096
    )
    val server = com.tjclp.fastmcp.server.McpServer("JsHttpOptionsServer", "0.1.0", settings)
    runZio(server.tool(pingTool) *> server.buildRouter).flatMap { router =>
      val opts =
        JsTransportBackend.serveOptions(router, Runtime.default, settings, js.Dictionary.empty[Session])
      opts.development.getOrElse(true) shouldBe false
      opts.maxRequestBodySize.getOrElse(0) shouldBe 4096
      opts.port.getOrElse(0) shouldBe 1
      opts.error.isDefined shouldBe true
      // For connections without a request; one being served is exempt (`JsConnectionLimitsTest`).
      opts.idleTimeout.getOrElse(-1) shouldBe 60
      // Bun calls fetch(request, server): the closure must take both.
      opts.fetch.asInstanceOf[js.Dynamic].length.asInstanceOf[Int] shouldBe 2

      val errorResponse = opts.error.map(_(js.Dynamic.literal(message = "kaboom"))).getOrElse(fail())
      // Fake Web Requests drive handleFetch below Bun's own network layer, so the FIRST-PARTY
      // gates (postGate 413 on Content-Length, post-read bodyTooLarge 413) are what answers.
      def fakeRequest(headers: Map[String, String], body: String): js.Dynamic =
        js.Dynamic.literal(
          url = "http://127.0.0.1:1/mcp",
          method = "POST",
          headers = js.Dynamic.newInstance(js.Dynamic.global.Headers)(js.Dictionary(headers.toSeq*)),
          text = js.Any.fromFunction0(() => js.Promise.resolve[String](body))
        )
      val json = Map(
        "host" -> "127.0.0.1:1",
        "content-type" -> "application/json",
        "accept" -> "application/json"
      )
      def call(req: js.Dynamic): Future[(Int, String)] =
        fromJsPromise(opts.fetch(req, js.undefined.asInstanceOf[js.Dynamic]))
          .flatMap(resp => text(resp).map(body => (status(resp), body)))
      for
        errorBody <- text(errorResponse)
        // First-party boundary: a request object that makes handleFetch throw synchronously
        // (no `headers`) must resolve — not reject — to a JSON-RPC 500.
        boundaryResponse <- fromJsPromise(
          opts.fetch(
            js.Dynamic.literal(url = "not a url", method = "POST"),
            js.undefined.asInstanceOf[js.Dynamic]
          )
        )
        boundaryBody <- text(boundaryResponse)
        declared <- call(fakeRequest(json + ("content-length" -> "9999"), legacyListBody))
        oversized <- call(fakeRequest(json, "x" * 5000))
        fine <- call(fakeRequest(json, legacyListBody))
        // A body read that fails is a controlled 400, never a rejected promise.
        brokenRead <- call(
          js.Dynamic.literal(
            url = "http://127.0.0.1:1/mcp",
            method = "POST",
            headers = js.Dynamic.newInstance(js.Dynamic.global.Headers)(js.Dictionary(json.toSeq*)),
            text = js.Any.fromFunction0(() => js.Promise.reject(js.Error("socket reset")).asInstanceOf[js.Promise[String]])
          )
        )
      yield
        declared._1 shouldBe 413
        declared._2 should include("-32000")
        declared._2 should include("4096 bytes")
        oversized._1 shouldBe 413
        oversized._2 should include("-32000")
        oversized._2 should not include "-32700"
        fine._1 shouldBe 200
        fine._2 should include("\"tools\"")
        brokenRead._1 shouldBe 400
        brokenRead._2 should include("-32000")
        brokenRead._2 should not include "socket reset"
        status(errorResponse) shouldBe 500
        errorBody should include("-32000")
        errorBody should include("Internal server error")
        errorBody should not include "kaboom"
        status(boundaryResponse) shouldBe 500
        header(boundaryResponse, "content-type").getOrElse("") should include("application/json")
        boundaryBody should include("-32000")
        boundaryBody should include("Internal server error")
        boundaryBody should not include "Exception"
        boundaryBody should not include "    at "
        boundaryBody should not include "not a url"
    }
  }

  "a dying tool on Bun" should "be answered in-band as JSON (router boundary), never a raw 500 or HTML" in {
    val boomPort = 28927
    val boomTool = McpTool
      .withSchema[PingArgs, String](
        name = "boom",
        inputSchema = pingSchema,
        description = Some("Dies with a defect")
      )
      .contextual((_, _) => ZIO.die(new IllegalStateException("boom: secret handler state")))
    val server = com.tjclp.fastmcp.server.McpServer(
      "JsHttpBoomServer",
      "0.1.0",
      McpServerSettings(host = "127.0.0.1", port = boomPort, httpEndpoint = "/mcp", stateless = true)
    )
    runZio(server.tool(boomTool).unit).flatMap { _ =>
      val handle = server.startStatelessHttp()
      val checked = for
        resp <- fetchAt(
          boomPort,
          js.Dynamic.literal(
            method = "POST",
            headers = jsonHeaders(),
            body =
              """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"boom","arguments":{"msg":"x"}}}"""
          )
        )
        body <- text(resp)
      yield
        status(resp) shouldBe 200
        header(resp, "content-type").getOrElse("") should include("application/json")
        body should include("\"jsonrpc\"")
        body should not include "<html"
        body should not include "    at "
      checked.andThen { case _ => handle.stop() }
    }
  }

  // ---- F1 §2: body cap ----

  "maxRequestBodyBytes on Bun" should "answer 413 for a declared oversize body and never 200/500 for a streamed one" in {
    val capPort = 28926
    val handle = statefulServer(
      "JsHttpBodyCapServer",
      capPort,
      _.copy(stateless = true, maxRequestBodyBytes = 64)
    )
    val big = "a" * 200
    val declared = fetchAt(
      capPort,
      js.Dynamic.literal(method = "POST", headers = jsonHeaders(), body = big)
    ).flatMap(resp => text(resp).map(body => (status(resp), body)))

    val encoder = js.Dynamic.newInstance(js.Dynamic.global.TextEncoder)()
    val source = js.Dynamic.literal(
      start = js.Any.fromFunction1((controller: js.Dynamic) =>
        val _ = controller.enqueue(encoder.encode(big))
        val _ = controller.close()
      )
    )
    val stream = js.Dynamic.newInstance(js.Dynamic.global.ReadableStream)(source)
    val streamed: Future[Option[Int]] = fetchAt(
      capPort,
      js.Dynamic.literal(method = "POST", headers = jsonHeaders(), body = stream, duplex = "half")
    ).map(resp => Some(status(resp))).recover { case _: Throwable => None }

    val small = fetchAt(
      capPort,
      js.Dynamic.literal(method = "POST", headers = jsonHeaders(), body = legacyListBody)
    ).map(status)

    val checked = for
      (declaredStatus, declaredBody) <- declared
      streamedStatus <- streamed
      smallStatus <- small
    yield
      // Bun enforces `maxRequestBodySize` itself first (an empty 413 for a declared oversize body,
      // an errored body read for a streamed one — which `guarded` maps to a JSON 413); the
      // first-party gates behind it are proven on fake requests in the "Bun.serve options" test.
      // Never 200 (parsed) and never 500 (escaped as a defect).
      declaredStatus shouldBe 413
      if declaredBody.nonEmpty then declaredBody should include("-32000")
      streamedStatus.foreach(st => st shouldBe 413)
      smallStatus shouldBe 200
    checked.andThen { case _ => handle.stop() }
  }

  it should "return 404 for unknown paths" in {
    serverReady.flatMap { _ =>
      httpFetch("/other", js.Dynamic.literal(method = "POST", body = "{}"))
        .map(resp => resp.status.asInstanceOf[Int] shouldBe 404)
    }
  }

  it should "reject malformed JSON with 400 and a -32700 body" in {
    serverReady.flatMap { _ =>
      httpFetch(
        "/mcp",
        js.Dynamic.literal(
          method = "POST",
          headers = js.Dictionary(
            "content-type" -> "application/json",
            "accept" -> "application/json, text/event-stream"
          ),
          body = "not json"
        )
      ).flatMap { resp =>
        fromJsPromise(resp.text().asInstanceOf[js.Promise[String]]).map { body =>
          resp.status.asInstanceOf[Int] shouldBe 400
          body should include("-32700")
        }
      }
    }
  }

  "HostGuard on Bun" should "match Origin as a full origin: cross-port/scheme/null are 403, same authority 200" in {
    val originPort = 28924
    val handle = statefulServer(
      "JsHttpOriginServer",
      originPort,
      _.copy(stateless = true, allowedHosts = Some(Set("127.0.0.1", "localhost")))
    )
    def withOrigin(origin: String): Future[(String, Int, Option[String])] =
      fetchAt(
        originPort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders("origin" -> origin),
          body = legacyListBody
        )
      ).map(resp => (origin, status(resp), header(resp, "mcp-session-id")))

    val refused = List(
      "http://localhost:3000",
      "https://localhost",
      "http://127.0.0.1:1",
      "null",
      "http://localhost:99999",
      "http://evil.example.com",
      s"http://localhost:$originPort" // listed hostname, right port, but not this request's Host
    )
    val checked = for
      refusedResults <- Future.sequence(refused.map(withOrigin))
      same <- withOrigin(s"http://127.0.0.1:$originPort")
      sameUpper <- withOrigin(s"HTTP://127.0.0.1:$originPort")
      none <- fetchAt(
        originPort,
        js.Dynamic.literal(method = "POST", headers = jsonHeaders(), body = legacyListBody)
      ).map(status)
    yield
      refusedResults.foreach { case (origin, st, sid) =>
        withClue(s"Origin: $origin") {
          st shouldBe 403
          sid shouldBe None
        }
      }
      same._2 shouldBe 200
      sameUpper._2 shouldBe 200
      none shouldBe 200
    checked.andThen { case _ => handle.stop() }
  }

  it should "admit an explicitly listed allowedOrigins entry" in {
    val listedPort = 28930
    val handle = statefulServer(
      "JsHttpAllowedOriginsServer",
      listedPort,
      _.copy(
        stateless = true,
        allowedHosts = Some(Set("127.0.0.1", "localhost")),
        allowedOrigins = Some(Set("http://localhost:3000"))
      )
    )
    def withOrigin(origin: String): Future[Int] =
      fetchAt(
        listedPort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders("origin" -> origin),
          body = legacyListBody
        )
      ).map(status)
    val checked = for
      listed <- withOrigin("http://localhost:3000")
      other <- withOrigin("http://localhost:3001")
    yield
      listed shouldBe 200
      other shouldBe 403
    checked.andThen { case _ => handle.stop() }
  }

  it should "refuse to start on an unparseable allowedOrigins entry" in {
    val server = com.tjclp.fastmcp.server.McpServer(
      "JsHttpBadOriginsServer",
      "0.1.0",
      McpServerSettings(
        host = "127.0.0.1",
        port = 28931,
        stateless = true,
        allowedOrigins = Some(Set("app.example.com"))
      )
    )
    val thrown = intercept[IllegalArgumentException](server.startStatelessHttp())
    thrown.getMessage should include("allowedOrigins")
    Future.successful(succeed)
  }

  it should "refuse to start on a contextHeaders entry that is not a header name" in {
    // On Bun, `Headers.get` throws for such a name, so without this check every POST would
    // answer 500 on a server that started normally.
    val server = com.tjclp.fastmcp.server.McpServer(
      "JsHttpBadContextHeaderServer",
      "0.1.0",
      McpServerSettings(
        host = "127.0.0.1",
        port = 28940,
        stateless = true,
        contextHeaders = Set("x-forwarded-email:")
      )
    )
    val thrown = intercept[IllegalArgumentException](server.startStatelessHttp())
    thrown.getMessage should include("contextHeaders")
    Future.successful(succeed)
  }

  it should "reject a foreign Origin with 403 when allowedHosts is set" in {
    val guardPort = 28920
    val guardServer = com.tjclp.fastmcp.server.McpServer(
      "JsHttpGuardServer",
      "0.1.0",
      McpServerSettings(
        host = "127.0.0.1",
        port = guardPort,
        httpEndpoint = "/mcp",
        stateless = true,
        allowedHosts = Some(Set("127.0.0.1", "localhost"))
      )
    )
    val guardBunServer = guardServer.startStatelessHttp()
    val init = js.Dynamic.literal(
      method = "POST",
      headers = js.Dictionary(
        "content-type" -> "application/json",
        "accept" -> "application/json, text/event-stream",
        "origin" -> "http://evil.example.com"
      ),
      body = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""
    )
    val done = fromJsPromise(
      js.Dynamic.global
        .fetch(s"http://127.0.0.1:$guardPort/mcp", init)
        .asInstanceOf[js.Promise[js.Dynamic]]
    ).map(resp => resp.status.asInstanceOf[Int] shouldBe 403)
    done.andThen { case _ => guardBunServer.stop() }
  }

  "streamable session lifecycle on Bun" should "mint, reuse, DELETE, then 404" in {
    val lifePort = 28921
    val lifeServer = com.tjclp.fastmcp.server.McpServer(
      "JsHttpLifecycleServer",
      "0.1.0",
      McpServerSettings(
        host = "127.0.0.1",
        port = lifePort,
        httpEndpoint = "/mcp",
        stateless = false
      )
    )
    val lifeBunServer = lifeServer.startStatefulHttp()

    def send(
        method: String,
        body: Option[String],
        sid: Option[String],
        protocolVersion: Option[String] = None
    ): Future[js.Dynamic] =
      val headers = js.Dictionary[String](
        "content-type" -> "application/json",
        "accept" -> "application/json, text/event-stream"
      )
      sid.foreach(s => headers("mcp-session-id") = s)
      protocolVersion.foreach(version => headers("mcp-protocol-version") = version)
      val init = body match
        case Some(b) => js.Dynamic.literal(method = method, headers = headers, body = b)
        case None => js.Dynamic.literal(method = method, headers = headers)
      fromJsPromise(
        js.Dynamic.global
          .fetch(s"http://127.0.0.1:$lifePort/mcp", init)
          .asInstanceOf[js.Promise[js.Dynamic]]
      )

    val initBody =
      """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"t","version":"1.0"}}}"""
    val listBody = """{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""

    val done = for
      initResp <- send("POST", Some(initBody), None)
      sid = initResp.headers.get("mcp-session-id").asInstanceOf[String]
      list <- send("POST", Some(listBody), Some(sid))
      modernDelete <- send("DELETE", None, Some(sid), Some("2026-07-28"))
      stillLive <- send("POST", Some(listBody), Some(sid))
      del <- send("DELETE", None, Some(sid))
      after <- send("POST", Some(listBody), Some(sid))
    yield
      initResp.status.asInstanceOf[Int] shouldBe 200
      list.status.asInstanceOf[Int] shouldBe 200
      modernDelete.status.asInstanceOf[Int] shouldBe 405
      stillLive.status.asInstanceOf[Int] shouldBe 200
      del.status.asInstanceOf[Int] shouldBe 200
      after.status.asInstanceOf[Int] shouldBe 404

    done.andThen { case _ => lifeBunServer.stop() }
  }

  "runHttp (streamable minting)" should "400 a headerless non-initialize POST without minting" in {
    val mintPort = 28919
    val mintServer = com.tjclp.fastmcp.server.McpServer(
      "JsHttpMintServer",
      "0.1.0",
      McpServerSettings(
        host = "127.0.0.1",
        port = mintPort,
        httpEndpoint = "/mcp",
        stateless = false
      )
    )
    val mintBunServer = mintServer.startStatefulHttp()
    val init = js.Dynamic.literal(
      method = "POST",
      headers = js.Dictionary(
        "content-type" -> "application/json",
        "accept" -> "application/json, text/event-stream"
      ),
      body = """{"jsonrpc":"2.0","id":9,"method":"tools/list"}"""
    )
    val done = fromJsPromise(
      js.Dynamic.global
        .fetch(s"http://127.0.0.1:$mintPort/mcp", init)
        .asInstanceOf[js.Promise[js.Dynamic]]
    ).map { resp =>
      resp.status.asInstanceOf[Int] shouldBe 400
      Option(resp.headers.get("mcp-session-id").asInstanceOf[String]) shouldBe None
    }
    done.andThen { case _ => mintBunServer.stop() }
  }

  "runHttp (streamable gates)" should "415 a text/plain or Blob initialize and mint nothing" in {
    val gatePort = 28925
    val handle = statefulServer("JsHttpGateServer", gatePort, identity)
    val textPlain = fetchAt(
      gatePort,
      js.Dynamic.literal(
        method = "POST",
        headers = js.Dictionary("accept" -> "application/json, text/event-stream"),
        body = legacyInitBody
      )
    )
    val blob = js.Dynamic.newInstance(js.Dynamic.global.Blob)(js.Array(legacyInitBody))
    val blobPost = fetchAt(gatePort, js.Dynamic.literal(method = "POST", body = blob))
    val checked = for
      tp <- textPlain
      tpBody <- text(tp)
      bl <- blobPost
      guessed <- fetchAt(
        gatePort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders("mcp-session-id" -> "guessed-session-id"),
          body = legacyListBody
        )
      )
    yield
      status(tp) shouldBe 415
      header(tp, "mcp-session-id") shouldBe None
      tpBody should include("-32000")
      status(bl) shouldBe 415
      header(bl, "mcp-session-id") shouldBe None
      status(guessed) shouldBe 404 // nothing was minted by the refused POSTs
    checked.andThen { case _ => handle.stop() }
  }

  // ---- F12: sweeper on every entry + bounded store ----

  // Regression net: the sweeper used `repeat(Schedule.spaced(..))`, whose driver reads
  // `Clock.currentDateTime` → scala-java-time `ZoneId.systemDefault()` → `ZoneRulesException` on
  // Scala.js without tzdb — the fiber died silently after its first tick and never evicted.
  "evictIdleSessions on Bun" should "drop an idle session from the dictionary when forked via unsafe.fork" in {
    // On a clock the test moves: the sweep runs once at the start (nothing is idle yet), then
    // after each interval (a quarter of the timeout, at least a second).
    val clock = new ManualClock
    val settings = McpServerSettings(sessionIdleTimeout = Some(java.time.Duration.ofMillis(100)))
    runZio(Session.makeOn(clock, "idle-unit")).flatMap { session =>
      val store = js.Dictionary[Session]("idle-unit" -> session)
      val sweeper = Unsafe.unsafe(implicit u =>
        Runtime.default.unsafe.fork(JsTransportBackend.evictIdleSessions(store, settings, clock))
      )
      runZio(
        for
          _ <- clock.awaitSleeping(1.second)
          beforeInterval = store.contains("idle-unit")
          _ <- clock.advance(1.second)
          _ <- Eventually.holds("the idle session leaves the store")(ZIO.succeed(store.isEmpty))
          // The loop went on to its next wait: it did not die after its first tick.
          _ <- clock.awaitSleeping(1.second)
          _ <- sweeper.interrupt
        yield beforeInterval
      ).map(beforeInterval => beforeInterval shouldBe true)
    }
  }

  "startStatefulHttp" should "run the idle-session sweeper: a session idle past sessionIdleTimeout 404s" in {
    val idlePort = 28928
    // An 8 s timeout is swept every 2 s of the server's clock, which only this test moves.
    val clock = new ManualClock
    val sweepEvery = 2.seconds
    val handle = statefulServer(
      "JsHttpIdleServer",
      idlePort,
      _.copy(sessionIdleTimeout = Some(java.time.Duration.ofSeconds(8))),
      clock
    )
    def listWith(sid: String): Future[Int] =
      fetchAt(
        idlePort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders("mcp-session-id" -> sid),
          body = legacyListBody
        )
      ).map(status)
    // One sweep: wake the sweeper, then wait until it is asleep again (the sweep is over).
    def sweep(): Future[Unit] =
      runZio(clock.advance(sweepEvery) *> clock.awaitSleeping(sweepEvery))
    val checked = for
      _ <- runZio(clock.awaitSleeping(sweepEvery))
      initResp <- fetchAt(
        idlePort,
        js.Dynamic.literal(method = "POST", headers = jsonHeaders(), body = legacyInitBody)
      )
      _ <- text(initResp)
      sid = initResp.headers.get("mcp-session-id").asInstanceOf[String]
      live <- listWith(sid)
      // Swept 2 s after its last use: well inside the timeout, so it stays (and this request
      // counts as a use).
      _ <- sweep()
      stillLive <- listWith(sid)
      // Idle for 8 s at the fourth sweep from here: not yet past the timeout. For 10 s at the
      // fifth: evicted.
      _ <- sweep().flatMap(_ => sweep()).flatMap(_ => sweep()).flatMap(_ => sweep())
      _ <- sweep()
      afterIdle <- listWith(sid)
    yield
      status(initResp) shouldBe 200
      live shouldBe 200
      stillLive shouldBe 200
      afterIdle shouldBe 404
    checked.andThen { case _ => handle.stop() }
  }

  /** The cap test: `between` runs wherever the clock may or may not move between two uses. */
  private def evictsTheLongestIdle(
      name: String,
      capPort: Int,
      clock: ManualClock,
      between: () => Unit
  ): Future[Assertion] =
    val handle = statefulServer(name, capPort, _.copy(maxSessions = Some(2)), clock)
    def init(): Future[String] =
      fetchAt(
        capPort,
        js.Dynamic.literal(method = "POST", headers = jsonHeaders(), body = legacyInitBody)
      ).flatMap { resp =>
        text(resp).map { _ =>
          status(resp) shouldBe 200
          resp.headers.get("mcp-session-id").asInstanceOf[String]
        }
      }
    def listWith(sid: String): Future[Int] =
      fetchAt(
        capPort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders("mcp-session-id" -> sid),
          body = legacyListBody
        )
      ).map { resp => between(); status(resp) }
    val checked = for
      sid1 <- init()
      _ = between()
      sid2 <- init()
      _ = between()
      touched2 <- listWith(sid2) // sid1 is now unambiguously the longest-idle session
      sid3 <- init() // at the cap: evicts sid1, admits sid3
      _ = between()
      after1 <- listWith(sid1)
      after2 <- listWith(sid2)
      after3 <- listWith(sid3)
      sid4 <- init() // still capped at 2: evicts the next-oldest idle (sid2)
      after2b <- listWith(sid2)
      after4 <- listWith(sid4)
    yield
      touched2 shouldBe 200
      after1 shouldBe 404
      after2 shouldBe 200
      after3 shouldBe 200
      after2b shouldBe 404
      after4 shouldBe 200
      Option(sid3) should not be None
    checked.andThen { case _ => handle.stop() }

  "maxSessions on Bun" should "evict the longest-idle session at the cap instead of growing the store" in {
    // Every use happens at a reading of its own on the server's clock.
    val clock = new ManualClock
    evictsTheLongestIdle("JsHttpSessionCapServer", 28929, clock, () => clock.advanceMs(10L))
  }

  it should "evict the session used longest ago when all were last seen in the same millisecond" in {
    // The clock never moves: every `lastSeen` is equal, and the order of use alone decides.
    evictsTheLongestIdle("JsHttpSessionCapTieServer", 28944, new ManualClock, () => ())
  }

  "runHttp (stateful tasks)" should "handle tasks/list without params" in {
    val taskPort = 28918
    val taskServer = com.tjclp.fastmcp.server.McpServer(
      "JsHttpTasksServer",
      "0.1.0",
      McpServerSettings(
        host = "127.0.0.1",
        port = taskPort,
        httpEndpoint = "/mcp",
        stateless = false,
        tasks = TaskSettings(enabled = true)
      )
    )
    val taskBunServer = taskServer.startStatefulHttp()

    def fetchTasks(body: String, sessionId: Option[String] = None): Future[js.Dynamic] =
      val headers = js.Dictionary[String](
        "content-type" -> "application/json",
        "accept" -> "application/json, text/event-stream"
      )
      sessionId.foreach(sid => headers("mcp-session-id") = sid)
      val init = js.Dynamic.literal(
        method = "POST",
        headers = headers,
        body = body
      )
      val url = s"http://127.0.0.1:$taskPort/mcp"
      fromJsPromise(
        js.Dynamic.global
          .fetch(url, init)
          .asInstanceOf[js.Promise[js.Dynamic]]
      )

    val done = for
      initResp <- fetchTasks(
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"http-test","version":"0.1.0"}}}"""
      )
      sid = initResp.headers.get("mcp-session-id").asInstanceOf[String]
      listResp <- fetchTasks(
        """{"jsonrpc":"2.0","id":2,"method":"tasks/list"}""",
        Some(sid)
      )
      body <- fromJsPromise(listResp.text().asInstanceOf[js.Promise[String]])
    yield
      listResp.status.asInstanceOf[Int] shouldBe 200
      body should include(""""tasks":[]""")

    done.andThen { case _ => taskBunServer.stop() }
  }

  // TJC-2353 twin of TaskHttpTransportTest: a legacy tasks/result for a cancelled task must be
  // answered with an error frame on Bun too (the stream used to be closed with nothing in it).
  it should "answer tasks/result for a cancelled task with -32602 instead of closing the stream" in {
    val cancelPort = 28937
    val server = com.tjclp.fastmcp.server.McpServer(
      "JsHttpCancelledResultServer",
      "0.1.0",
      McpServerSettings(
        host = "127.0.0.1",
        port = cancelPort,
        httpEndpoint = "/mcp",
        stateless = false,
        tasks = TaskSettings(enabled = true, pollIntervalMs = 50)
      )
    )
    val slowTaskTool = McpTool
      .withSchema[PingArgs, PingResult](
        name = "slow-task",
        inputSchema = pingSchema,
        description = Some("Never finishes: there to be cancelled")
      )
      .contextual((args, _) => ZIO.never.as(PingResult(args.msg)))
      .withTaskSupport(TaskSupport.Optional)
    val taskIdPattern = """"taskId":"([^"]+)"""".r

    def post(body: String, sid: Option[String]): Future[js.Dynamic] =
      fetchAt(
        cancelPort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders(sid.toList.map("mcp-session-id" -> _)*),
          body = body
        )
      )

    runZio(server.tool(slowTaskTool).unit).flatMap { _ =>
      val bun = server.startStatefulHttp()
      val checked = for
        initResp <- post(legacyInitBody, None)
        _ <- text(initResp)
        sid = header(initResp, "mcp-session-id").getOrElse(fail("no session id"))
        created <- post(
          """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"slow-task","arguments":{"msg":"hi"},"task":{"ttl":60000}}}""",
          Some(sid)
        ).flatMap(text)
        taskId = taskIdPattern
          .findFirstMatchIn(created)
          .map(_.group(1))
          .getOrElse(fail(s"no taskId in: $created"))
        cancelled <- post(
          s"""{"jsonrpc":"2.0","id":3,"method":"tasks/cancel","params":{"taskId":"$taskId"}}""",
          Some(sid)
        ).flatMap(text)
        result <- post(
          s"""{"jsonrpc":"2.0","id":4,"method":"tasks/result","params":{"taskId":"$taskId"}}""",
          Some(sid)
        ).flatMap(text)
      yield
        cancelled should include(""""status":"cancelled"""")
        withClue(s"tasks/result body after cancel: <$result> ") {
          result should include(""""id":4""")
          result should include(""""code":-32602""")
          result should include(s"Task $taskId was cancelled")
        }
      checked.andThen { case _ => bun.stop() }
    }
  }

  // --- keepalive: one stateful server (legacy sessions AND modern POSTs) shared by the tests below ---

  case class SleepArgs(millis: Int)
  given JsonDecoder[SleepArgs] = DeriveJsonDecoder.gen[SleepArgs]

  private val sleepSchema = ToolInputSchema.unsafeFromJsonString(
    """{"type":"object","properties":{"millis":{"type":"integer"}},"required":["millis"]}"""
  )

  /** Sleeps exactly `millis`, then replies. Shared by the keepalive server (called with a multiple
    * of `keepAliveMs`, so the reply is offered in the same tick as a heartbeat) and the
    * keepalive-less idle-timeout server below. Given a progress token it first emits a
    * notification, which makes the reply the stream's SECOND frame — the only shape in which a
    * modern POST (whose first frame is taken before the SSE response exists) is exposed to the
    * keepalive path.
    */
  private val sleepTool = McpTool
    .withSchema[SleepArgs, String](
      name = "sleep",
      inputSchema = sleepSchema,
      description = Some("Sleeps for millis, then replies")
    )
    .contextual { (args, ctx) =>
      ZIO.foreachDiscard(ctx.get.progressToken)(t => ctx.get.sendProgress(t, 0.0)) *>
        ZIO.sleep(args.millis.millis).as(s"slept ${args.millis}")
    }

  /** Heartbeat period of the shared keepalive server. The `sleep` tool below is called with N and
    * 3N so its reply lands ON a heartbeat tick.
    */
  private val keepAliveMs = 150
  private val keepAlivePort = 28923

  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  private var keepAliveHandle: Option[BunHttpHandle] = None

  private def keepAliveServer(): Future[BunHttpHandle] =
    keepAliveHandle match
      case Some(handle) => Future.successful(handle)
      case None =>
        val server = com.tjclp.fastmcp.server.McpServer(
          "JsHttpKeepaliveServer",
          "0.1.0",
          McpServerSettings(
            host = "127.0.0.1",
            port = keepAlivePort,
            httpEndpoint = "/mcp",
            stateless = false,
            keepAliveInterval = Some(java.time.Duration.ofMillis(keepAliveMs.toLong))
          )
        )
        val slowProgressTool = McpTool
          .withSchema[PingArgs, String](
            name = "slow-progress",
            inputSchema = pingSchema,
            description = Some("Reports progress, then never finishes")
          )
          .contextual { (_, ctx) =>
            // The early notification opens the SSE stream; the tool then never finishes, which
            // leaves the stream quiet for pings.
            ZIO.foreachDiscard(ctx.get.progressToken)(t => ctx.get.sendProgress(t, 0.5)) *>
              ZIO.never.as("done")
          }
        runZio(server.tool(slowProgressTool) *> server.tool(sleepTool).unit).map { _ =>
          val handle = server.startStatefulHttp()
          keepAliveHandle = Some(handle)
          handle
        }

  "runHttp (keepalive)" should "emit pings on a quiet modern POST SSE stream" in {
    def readUntilPing(reader: js.Dynamic, acc: String, remaining: Int): Future[String] =
      if acc.contains("ping") || remaining <= 0 then Future.successful(acc)
      else
        fromJsPromise(reader.read().asInstanceOf[js.Promise[js.Dynamic]]).flatMap { chunk =>
          if chunk.done.asInstanceOf[Boolean] then Future.successful(acc)
          else
            val piece = js.Dynamic
              .newInstance(js.Dynamic.global.TextDecoder)()
              .decode(chunk.value)
              .asInstanceOf[String]
            readUntilPing(reader, acc + piece, remaining - 1)
        }

    keepAliveServer().flatMap { _ =>
      for
        resp <- fetchAt(
          keepAlivePort,
          js.Dynamic.literal(
            method = "POST",
            headers = jsonHeaders(
              "mcp-protocol-version" -> "2026-07-28",
              "mcp-method" -> "tools/call",
              "mcp-name" -> "slow-progress"
            ),
            body =
              """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"slow-progress","arguments":{"msg":"hi"},"_meta":{"progressToken":"kp","io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
          )
        )
        reader = resp.body.getReader()
        seen <- readUntilPing(reader, "", remaining = 40)
      yield
        val _ = reader.cancel()
        seen should include("ping")
    }
  }

  // TJC-2337: a `take.timeout(interval)` keepalive interrupted a take whose promise already held the
  // reply; the next pull then took the close sentinel and the stream ended as pings-only, HTTP 200.
  it should "deliver the reply when the tool completes on a heartbeat tick (legacy + modern, N and 3N)" in {
    val callTimeoutMs = 10 * keepAliveMs + 5000

    // Legacy: plain per-request SSE, the reply is frame 1 (the D4 dogfood repro shape).
    def legacyCall(sid: String, id: Int, millis: Int): Future[String] =
      fetchAt(
        keepAlivePort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders("mcp-session-id" -> sid),
          body =
            s"""{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"sleep","arguments":{"millis":$millis}}}"""
        )
      ).flatMap(text)

    // Modern: the progress token makes the reply frame 2, i.e. taken under the keepalive path.
    def modernCall(id: Int, millis: Int): Future[String] =
      fetchAt(
        keepAlivePort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders(
            "mcp-protocol-version" -> "2026-07-28",
            "mcp-method" -> "tools/call",
            "mcp-name" -> "sleep"
          ),
          body =
            s"""{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"sleep","arguments":{"millis":$millis},"_meta":{"progressToken":"tick-$id","io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
        )
      ).flatMap(text)

    // One stream at a time per lane, like a client awaiting a slow tool; legacy and modern lanes
    // run side by side.
    def lane(label: String, n: Int)(call: Int => Future[String]): Future[List[String]] =
      (1 to n).foldLeft(Future.successful(List.empty[String])) { (acc, i) =>
        acc.flatMap(bodies =>
          withTimeout(call(i), callTimeoutMs, s"$label call $i").map(bodies :+ _)
        )
      }

    def delivered(label: String, bodies: List[String]): String =
      val ok = bodies.count(b => b.contains("event: message") && b.contains("\"slept "))
      s"$label: $ok/${bodies.size} replies delivered"

    val labels = List(
      s"legacy sleep ${keepAliveMs}ms",
      s"modern sleep ${keepAliveMs}ms",
      s"legacy sleep ${3 * keepAliveMs}ms",
      s"modern sleep ${3 * keepAliveMs}ms"
    )

    val checked = for
      _ <- keepAliveServer()
      initResp <- fetchAt(
        keepAlivePort,
        js.Dynamic.literal(method = "POST", headers = jsonHeaders(), body = legacyInitBody)
      )
      sid = header(initResp, "mcp-session-id").getOrElse("")
      _ <- text(initResp)
      initialized <- fetchAt(
        keepAlivePort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders("mcp-session-id" -> sid),
          body = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
        )
      )
      onTick <- lane(labels(0), 20)(i => legacyCall(sid, 100 + i, keepAliveMs))
        .zip(lane(labels(1), 20)(i => modernCall(200 + i, keepAliveMs)))
      thirdTick <- lane(labels(2), 20)(i => legacyCall(sid, 300 + i, 3 * keepAliveMs))
        .zip(lane(labels(3), 20)(i => modernCall(400 + i, 3 * keepAliveMs)))
    yield
      status(initResp) shouldBe 200
      status(initialized) shouldBe 202
      val streams = List(onTick._1, onTick._2, thirdTick._1, thirdTick._2)
      val summary = labels.zip(streams).map(delivered)
      val firstLost = streams.flatten.find(b => !b.contains("event: message"))
      withClue(s"first reply-less stream: ${firstLost.map(_.replace("\n", "\\n"))}\n") {
        summary shouldBe labels.map(l => s"$l: 20/20 replies delivered")
      }
    checked
  }

  // --- Bun idleTimeout: a slow reply must survive with the documented default keepAliveInterval = None ---

  /** Port of the keepalive-less server, and how long its one `sleep` call takes: past `Bun.serve`'s
    * default 10 s `idleTimeout` (measured ~12 s on Bun 1.4.1), so a quiet per-request SSE response
    * is exposed to the runtime's own idle close. One call, once — the whole suite pays these
    * seconds exactly one time.
    *
    * The port must be unique across every Bun test suite in this module (they share one process):
    * 28932 is `JsServerLimitsTest`'s stateful port, and sharing it made this test fail with
    * "Failed to start server. Is port 28932 in use?" whenever the suites interleaved that way.
    */
  private val idleTimeoutPort = 28938
  private val slowReplyMs = 14000

  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  private var idleTimeoutHandle: Option[BunHttpHandle] = None

  private def idleTimeoutServer(): Future[BunHttpHandle] =
    idleTimeoutHandle match
      case Some(handle) => Future.successful(handle)
      case None =>
        // `keepAliveInterval` deliberately left at its default (None): nothing but the reply is
        // ever written to the stream, exactly the shape a slow tool has out of the box.
        val server = com.tjclp.fastmcp.server.McpServer(
          "JsHttpIdleTimeoutServer",
          "0.1.0",
          McpServerSettings(
            host = "127.0.0.1",
            port = idleTimeoutPort,
            httpEndpoint = "/mcp",
            stateless = false
          )
        )
        runZio(server.tool(sleepTool).unit).map { _ =>
          val handle = server.startStatefulHttp()
          idleTimeoutHandle = Some(handle)
          handle
        }

  // D6 8.15 (TJC-2337 follow-up): `Bun.serve` closes any connection with no bytes in either
  // direction after its default 10 s `idleTimeout` — a per-request SSE response waiting on a slow
  // tool included. With `keepAliveInterval = None` a tools/call longer than that lost its reply:
  // the stream ended replyless, HTTP 200, and the client saw only its own request timeout.
  "Bun idleTimeout" should "not cut a quiet legacy POST SSE stream before a 14 s tool reply (keepAliveInterval None)" in {
    val checked = for
      _ <- idleTimeoutServer()
      initResp <- fetchAt(
        idleTimeoutPort,
        js.Dynamic.literal(method = "POST", headers = jsonHeaders(), body = legacyInitBody)
      )
      sid = header(initResp, "mcp-session-id").getOrElse("")
      _ <- text(initResp)
      initialized <- fetchAt(
        idleTimeoutPort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders("mcp-session-id" -> sid),
          body = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
        )
      )
      started = java.lang.System.currentTimeMillis()
      body <- withTimeout(
        fetchAt(
          idleTimeoutPort,
          js.Dynamic.literal(
            method = "POST",
            headers = jsonHeaders("mcp-session-id" -> sid),
            body =
              s"""{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"sleep","arguments":{"millis":$slowReplyMs}}}"""
          )
        ).flatMap(text)
          // Bun's idle close cuts the socket mid-chunked-body, so the client's `text()` rejects
          // rather than ending cleanly: fold that into the body so the clue below reports WHEN.
          .recover { case e => s"<stream failed: ${e.getMessage}>" },
        slowReplyMs + 10000,
        s"legacy sleep ${slowReplyMs}ms"
      )
      elapsedMs = java.lang.System.currentTimeMillis() - started
    yield
      status(initResp) shouldBe 200
      status(initialized) shouldBe 202
      withClue(
        s"stream ended after ${elapsedMs}ms with body: ${body.replace("\n", "\\n")}\n"
      ) {
        body should include("event: message")
        body should include(s"\"slept $slowReplyMs\"")
      }
    checked
  }

  "runHttp (stateless tasks)" should "refuse legacy task augmentation on the shared stateless session" in {
    val statelessTaskPort = 28922
    val server = com.tjclp.fastmcp.server.McpServer(
      "JsHttpStatelessTasksServer",
      "0.1.0",
      McpServerSettings(
        host = "127.0.0.1",
        port = statelessTaskPort,
        httpEndpoint = "/mcp",
        stateless = true,
        tasks = TaskSettings(enabled = true)
      )
    )
    val taskTool = McpTool
      .withSchema[PingArgs, PingResult, Any](
        name = "taskable",
        description = Some("echo, task-capable"),
        inputSchema = pingSchema
      )(args => PingResult(args.msg))
      .withTaskSupport(TaskSupport.Optional)

    runZio(server.tool(taskTool).unit).flatMap { _ =>
      val bun = server.startStatelessHttp()
      val checked = for
        resp <- fromJsPromise(
          js.Dynamic.global
            .fetch(
              s"http://127.0.0.1:$statelessTaskPort/mcp",
              js.Dynamic.literal(
                method = "POST",
                headers = js.Dictionary(
                  "content-type" -> "application/json",
                  "accept" -> "application/json, text/event-stream"
                ),
                body =
                  """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"taskable","arguments":{"msg":"hi"},"task":{"ttl":60000}}}"""
              )
            )
            .asInstanceOf[js.Promise[js.Dynamic]]
        )
        body <- fromJsPromise(resp.text().asInstanceOf[js.Promise[String]])
      yield
        body should include(""""code":-32601""")
        body should include("stateless")
      checked.andThen { case _ => bun.stop() }
    }
  }

  "bearer tasks on Bun" should "be bucketed per peer address: two peers get independent caps (F9 wiring)" in {
    // Dual-stack listener: an IPv4 client arrives as `::ffff:127.0.0.1`, an IPv6 one as `::1` — two
    // distinct `server.requestIP` addresses on real sockets, hence two `Session.clientKey`s.
    val peerPort = 28935
    val settings = McpServerSettings(
      host = "::",
      port = peerPort,
      httpEndpoint = "/mcp",
      stateless = true,
      tasks = TaskSettings(enabled = true, maxConcurrentPerSession = 1)
    )
    val server = com.tjclp.fastmcp.server.McpServer("JsHttpPeerBucketServer", "0.1.0", settings)
    val blocky = McpTool
      .withSchema[PingArgs, String](
        name = "blocky",
        inputSchema = pingSchema,
        description = Some("Never completes; holds its owner's single running slot")
      )
      .contextual((_, _) => ZIO.never.as("done"))
      .withTaskSupport(TaskSupport.Optional)
    val taskMeta =
      s""""_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{"extensions":{"${Tasks.ExtensionId}":{}}}}"""
    def create(hostPart: String, id: Int): Future[String] =
      fromJsPromise(
        js.Dynamic.global
          .fetch(
            s"http://$hostPart:$peerPort/mcp",
            js.Dynamic.literal(
              method = "POST",
              headers = js.Dictionary(
                "content-type" -> "application/json",
                "accept" -> "application/json, text/event-stream",
                "mcp-protocol-version" -> "2026-07-28",
                "mcp-method" -> "tools/call",
                "mcp-name" -> "blocky"
              ),
              body =
                s"""{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"blocky","arguments":{"msg":"x"},$taskMeta}}"""
            )
          )
          .asInstanceOf[js.Promise[js.Dynamic]]
      ).flatMap(text)

    runZio(server.tool(blocky) *> server.buildRouterWithTasks).flatMap { (router, taskManager) =>
      val tm = taskManager.getOrElse(fail("tasks enabled but no TaskManager"))
      val handle = JsTransportBackend.startBun(router, Runtime.default, settings, onStop = tm.shutdown)
      val checked = for
        a1 <- create("127.0.0.1", 1) // peer A fills its single slot
        a2 <- create("127.0.0.1", 2) // peer A again: per-owner cap
        b1 <- create("[::1]", 3) // peer B: its own bucket, admitted
        stats <- runZio(tm.stats)
      yield
        a1 should include(""""taskId"""")
        a2 should include(""""code":-32602""")
        a2 should include("concurrency limit")
        b1 should include(""""taskId"""")
        // Both buckets are keyed on a transport client key — nothing landed in the anonymous one.
        val owners = stats.perOwner.keySet
        owners.size shouldBe 2
        owners should not contain None
        owners.flatten.filter(_.startsWith("client:")).size shouldBe 2
      checked.andThen { case _ => handle.stop() }
    }
  }

  it should "be bucketed per user behind one address when the owner key reads a header" in {
    val userPort = 28994
    val settings = McpServerSettings(
      host = "127.0.0.1",
      port = userPort,
      httpEndpoint = "/mcp",
      contextHeaders = Set("x-forwarded-user"),
      tasks = TaskSettings(
        enabled = true,
        maxConcurrentPerSession = 1,
        ownerKey = com.tjclp.fastmcp.core.TaskOwnerKey
          .CustomWithHeaders((_, header) => header("X-Forwarded-User"))
      )
    )
    val server = com.tjclp.fastmcp.server.McpServer("JsHttpUserBucketServer", "0.1.0", settings)
    val blocky = McpTool
      .withSchema[PingArgs, String](name = "blocky", inputSchema = pingSchema)
      .contextual((_, _) => ZIO.never.as("done"))
      .withTaskSupport(TaskSupport.Optional)
    val taskMeta =
      s""""_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{"extensions":{"${Tasks.ExtensionId}":{}}}}"""
    def modern(user: String): Future[String] =
      fetchAt(
        userPort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders(
            "mcp-protocol-version" -> "2026-07-28",
            "mcp-method" -> "tools/call",
            "mcp-name" -> "blocky",
            "x-forwarded-user" -> user
          ),
          body =
            s"""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"blocky","arguments":{"msg":"x"},$taskMeta}}"""
        )
      ).flatMap(text)
    // A legacy session per call, all from one address and without the header.
    def legacy(): Future[String] =
      for
        init <- fetchAt(
          userPort,
          js.Dynamic.literal(method = "POST", headers = jsonHeaders(), body = legacyInitBody)
        )
        _ <- text(init)
        reply <- fetchAt(
          userPort,
          js.Dynamic.literal(
            method = "POST",
            headers =
              jsonHeaders("mcp-session-id" -> header(init, "mcp-session-id").getOrElse("")),
            body =
              """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"blocky","arguments":{"msg":"x"},"task":{}}}"""
          )
        )
        body <- text(reply)
      yield body
    runZio(server.tool(blocky) *> server.buildRouterWithTasks).flatMap { (router, taskManager) =>
      val tm = taskManager.getOrElse(fail("tasks enabled but no TaskManager"))
      val handle = JsTransportBackend.startBun(router, Runtime.default, settings, onStop = tm.shutdown)
      val checked = for
        ada <- modern("ada")
        adaAgain <- modern("ada")
        bob <- modern("bob")
        session1 <- legacy()
        session2 <- legacy()
      yield
        ada should include(""""taskId"""")
        adaAgain should include("concurrency limit")
        bob should include(""""taskId"""")
        session1 should include(""""taskId"""")
        session2 should include("concurrency limit")
      checked.andThen { case _ => handle.stop() }
    }
  }

  "maxSessions on Bun" should "admit concurrent header-less initializes at the cap while idle sessions exist" in {
    val racePort = 28936
    val handle = statefulServer("JsHttpSessionCapRaceServer", racePort, _.copy(maxSessions = Some(2)))
    def init(): Future[(Int, String)] =
      fetchAt(
        racePort,
        js.Dynamic.literal(method = "POST", headers = jsonHeaders(), body = legacyInitBody)
      ).flatMap(resp => text(resp).map(_ => (status(resp), header(resp, "mcp-session-id").getOrElse(""))))
    def listWith(sid: String): Future[Int] =
      fetchAt(
        racePort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders("mcp-session-id" -> sid),
          body = legacyListBody
        )
      ).map(status)
    val checked = for
      idle <- Future.sequence(List(init(), init()))
      // 16 initializes race for the two slots: snapshot + decision + insert are one synchronous
      // step, so nobody is refused (503) while an idle, GET-less session exists.
      raced <- Future.sequence((1 to 16).toList.map(_ => init()))
      alive <- Future.sequence((idle ++ raced).map(_._2).map(listWith))
    yield
      idle.map(_._1).distinct shouldBe List(200)
      raced.map(_._1).distinct shouldBe List(200)
      raced.map(_._2).distinct.size shouldBe 16
      alive.count(_ == 200) shouldBe 2 // the cap held
    checked.andThen { case _ => handle.stop() }
  }

  // Bun twin of the legacy session-store tests in `StreamableHttpHandlerTest`: a session is stored
  // only for an `initialize` that succeeded and passed the retention budget.
  "a failed initialize on Bun" should "return no session id and leave the store unchanged at the cap" in {
    val failPort = 28961
    // One slot, taken by an idle session: the first candidate for eviction.
    val handle = statefulServer("JsHttpFailedInitServer", failPort, _.copy(maxSessions = Some(1)))
    def post(body: String, sid: Option[String] = None): Future[(Int, Option[String], String)] =
      fetchAt(
        failPort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders(sid.map("mcp-session-id" -> _).toSeq*),
          body = body
        )
      ).flatMap(resp => text(resp).map(t => (status(resp), header(resp, "mcp-session-id"), t)))
    def initWith(capabilities: String, clientInfo: String): String =
      s"""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":$capabilities,"clientInfo":$clientInfo}}"""
    val plainInfo = """{"name":"t","version":"1.0"}"""
    val undecodable =
      """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{}}}"""
    val tooManyValues =
      initWith(s"""{"experimental":{"x":${List.fill(300)("0").mkString("[", ",", "]")}}}""", plainInfo)
    val tooMuchText = initWith("{}", s"""{"name":"${"n" * (32 * 1024)}","version":"1.0"}""")
    // A body just under the 1 MiB default cap whose capability member is one very long flat array.
    val cap = McpServerSettings().maxRequestBodyBytes - 64
    val head =
      """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","clientInfo":{"name":"t","version":"1.0"},"capabilities":{"experimental":{"x":[0"""
    val tail = "]}}}}"
    val capSized = head + ",0" * ((cap - head.length - tail.length) / 2) + tail

    val checked = for
      first <- post(legacyInitBody)
      stored = first._2.getOrElse("")
      refused <- Future.sequence(List(undecodable, tooManyValues, tooMuchText).map(post(_)))
      afterRefused <- post(legacyListBody, Some(stored))
      big <- post(capSized)
      afterBig <- post(legacyListBody, Some(stored))
      next <- post(legacyInitBody) // a successful initialize is what takes the slot
      afterNext <- post(legacyListBody, Some(stored))
    yield
      first._1 shouldBe 200
      stored should not be empty
      refused.foreach { case (_, sid, body) =>
        body should include("-32602")
        body should not include "serverInfo"
        sid shouldBe None
      }
      afterRefused._1 shouldBe 200 // nobody was evicted for a failed initialize
      capSized.length should be <= cap
      // -32602 from the retention budget; a frame-level bound on array length, where configured
      // below this size, answers -32700 first. Either way: refused, nothing stored.
      big._3 should (include("-32602") or include("-32700"))
      big._3 should not include "serverInfo"
      big._2 shouldBe None
      afterBig._1 shouldBe 200
      next._1 shouldBe 200
      next._2 should not be empty
      afterNext._1 shouldBe 404
    checked.andThen { case _ => handle.stop() }
  }

  // --- request context: allow-listed headers, protocolSessionId, reply opening on a heartbeat ---
  // Bun twin of `RequestContextHandlerTest` (the JVM / Scala Native handler test).

  private val contextPort = 28939

  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  private var contextHandle: Option[BunHttpHandle] = None

  private val whoamiTool = McpTool
    .withSchema[PingArgs, String](
      name = "whoami",
      inputSchema = pingSchema,
      description = Some("Reports what the context says of the caller")
    )
    .contextual { (_, context) =>
      val ctx = context.get
      val email = ctx.header("X-Forwarded-eMail").getOrElse("<none>")
      val token = ctx.header("x-forwarded-access-token").getOrElse("<none>")
      val authorization = ctx.header("Authorization").getOrElse("<none>")
      val names = ctx.headers.keys.toList.sorted.mkString(",")
      s"email=$email;token=$token;authorization=$authorization;names=$names;" +
        s"protocolSession=${ctx.protocolSessionId.getOrElse("<none>")};"
    }

  private def contextServer(): Future[BunHttpHandle] =
    contextHandle match
      case Some(handle) => Future.successful(handle)
      case None =>
        val server = com.tjclp.fastmcp.server.McpServer(
          "JsHttpContextServer",
          "0.1.0",
          McpServerSettings(
            host = "127.0.0.1",
            port = contextPort,
            httpEndpoint = "/mcp",
            stateless = false,
            keepAliveInterval = Some(java.time.Duration.ofMillis(keepAliveMs.toLong)),
            contextHeaders = Set("X-Forwarded-Email", "x-forwarded-access-token")
          )
        )
        runZio(server.tool(whoamiTool) *> server.tool(sleepTool).unit).map { _ =>
          val handle = server.startStatefulHttp()
          contextHandle = Some(handle)
          handle
        }

  private def contextInit(): Future[String] =
    for
      resp <- fetchAt(
        contextPort,
        js.Dynamic.literal(method = "POST", headers = jsonHeaders(), body = legacyInitBody)
      )
      _ <- text(resp)
      sid = header(resp, "mcp-session-id").getOrElse(fail("initialize did not mint a session"))
      ack <- fetchAt(
        contextPort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders("mcp-session-id" -> sid),
          body = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
        )
      )
      _ <- text(ack)
    yield sid

  private def legacyWhoami(sid: String, id: Int, extra: (String, String)*): Future[String] =
    fetchAt(
      contextPort,
      js.Dynamic.literal(
        method = "POST",
        headers = jsonHeaders((("mcp-session-id" -> sid) +: extra)*),
        body =
          s"""{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"whoami","arguments":{"msg":"x"}}}"""
      )
    ).flatMap(text)

  private def modernWhoami(id: Int, extra: (String, String)*): Future[String] =
    fetchAt(
      contextPort,
      js.Dynamic.literal(
        method = "POST",
        headers = jsonHeaders(
          (List(
            "mcp-protocol-version" -> "2026-07-28",
            "mcp-method" -> "tools/call",
            "mcp-name" -> "whoami"
          ) ++ extra)*
        ),
        body =
          s"""{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"whoami","arguments":{"msg":"x"},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
      )
    ).flatMap(text)

  "contextHeaders (Bun)" should "show each legacy call the headers of its own request" in {
    for
      _ <- contextServer()
      sid <- contextInit()
      first <- legacyWhoami(
        sid,
        2,
        "X-Forwarded-Email" -> "ada@example.com",
        "X-Forwarded-Access-Token" -> "token-one"
      )
      // The proxy rotated the forwarded token during the session's life.
      second <- legacyWhoami(sid, 3, "X-Forwarded-Access-Token" -> "token-two")
    yield
      first should include("email=ada@example.com")
      first should include("token=token-one")
      first should include(s"protocolSession=$sid;")
      second should include("token=token-two")
      second should not include "token-one"
      second should include("email=<none>")
  }

  it should "show a 2026-07-28 call its allow-listed headers and nothing else" in {
    for
      _ <- contextServer()
      out <- modernWhoami(
        4,
        "X-FORWARDED-EMAIL" -> "grace@example.com",
        "authorization" -> "Bearer not-listed"
      )
    yield
      out should include("email=grace@example.com")
      out should include("names=x-forwarded-email;")
      out should include("authorization=<none>")
      out should not include "not-listed"
      out should include("protocolSession=<none>;")
  }

  "a silent 2026-07-28 call (Bun)" should "open its SSE reply at the first heartbeat, then deliver" in {
    // A server of its own, on a clock only this test moves: the heartbeat and the tool's silence
    // are both lengths of that clock, so "at the first heartbeat, long before the tool answers"
    // is checked as an order of events, not as a number of milliseconds on a busy machine.
    val silentPort = 28945
    val sleepMs = 8 * keepAliveMs
    val clock = new ManualClock
    val server = com.tjclp.fastmcp.server.McpServer(
      "JsHttpSilentServer",
      "0.1.0",
      McpServerSettings(
        host = "127.0.0.1",
        port = silentPort,
        httpEndpoint = "/mcp",
        keepAliveInterval = Some(java.time.Duration.ofMillis(keepAliveMs.toLong))
      )
    )
    val silentTool = McpTool
      .withSchema[SleepArgs, String](
        name = "sleep",
        inputSchema = sleepSchema,
        description = Some("Is silent for millis of the test's clock, then replies")
      )
      .contextual((args, _) => clock.sleep(args.millis.millis).as(s"slept ${args.millis}"))
    runZio(server.tool(silentTool).unit).flatMap { _ =>
      val handle = startHttpHandleOn(server, clock)
      @SuppressWarnings(Array("org.wartremover.warts.Var"))
      var headIn = false
      val pending = fetchAt(
        silentPort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders(
            "mcp-protocol-version" -> "2026-07-28",
            "mcp-method" -> "tools/call",
            "mcp-name" -> "sleep"
          ),
          // No progress token: the handler emits nothing until its reply.
          body =
            s"""{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"sleep","arguments":{"millis":$sleepMs},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
        )
      ).map { resp => headIn = true; resp }
      val checked = for
        // The request is in: its head timer and the tool are both waiting on the clock.
        _ <- runZio(
          clock.awaitSleeping(keepAliveMs.millis) *> clock.awaitSleeping(sleepMs.millis)
        )
        headBeforeHeartbeat = headIn
        _ <- runZio(clock.advance(keepAliveMs.millis))
        resp <- pending
        // The response head is here, and the tool has not answered: it is still asleep.
        toolSilentAtHead = clock.sleeping.contains(sleepMs.toLong)
        _ <- runZio(clock.advance(sleepMs.millis))
        body <- withTimeout(text(resp), WaitMs, "silent modern call")
      yield
        headBeforeHeartbeat shouldBe false
        status(resp) shouldBe 200
        header(resp, "content-type").getOrElse("") should include("text/event-stream")
        toolSilentAtHead shouldBe true
        body should startWith(": ping")
        body should include(s"slept $sleepMs")
      checked.andThen { case _ => handle.stop() }
    }
  }

  "a 2026-07-28 reply that is complete at once (Bun)" should "be a fixed-length SSE body" in {
    for
      _ <- contextServer()
      resp <- fetchAt(
        contextPort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders(
            "mcp-protocol-version" -> "2026-07-28",
            "mcp-method" -> "tools/call",
            "mcp-name" -> "whoami"
          ),
          body =
            """{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"whoami","arguments":{"msg":"x"},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
        )
      )
      body <- text(resp)
    yield
      status(resp) shouldBe 200
      header(resp, "content-type").getOrElse("") should include("text/event-stream")
      header(resp, "x-accel-buffering") shouldBe Some("no")
      // A streamed body has no Content-Length; this one is ASCII, so chars == bytes.
      header(resp, "content-length").map(_.toInt) shouldBe Some(body.length)
      body should startWith("event: message\ndata: ")
      body should include(""""id":6""")
      body should endWith("\n\n")
  }

  // --- sseRetryInterval -------------------------------------------------------------------------
  // The Bun twin of `SseRetryHandlerTest` / `SocketHttpBackendTest`: the same bytes, written by
  // this backend's own SSE writer. Bun serves no GET stream, so POST replies are all there is.

  "sseRetryInterval (Bun)" should "begin every legacy SSE body with the retry line, and no 2026-07-28 one" in {
    val retryPort = 28946
    val server = com.tjclp.fastmcp.server.McpServer(
      "JsHttpRetryServer",
      "0.1.0",
      McpServerSettings(
        host = "127.0.0.1",
        port = retryPort,
        httpEndpoint = "/mcp",
        stateless = false,
        sseRetryInterval = Some(java.time.Duration.ofSeconds(3))
      )
    )
    def legacy(sid: String, body: String): Future[(js.Dynamic, String)] =
      fetchAt(
        retryPort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders("mcp-session-id" -> sid),
          body = body
        )
      ).flatMap(resp => text(resp).map(resp -> _))
    val checked =
      for
        handle <- runZio(server.tool(pingTool) *> server.tool(sleepTool).unit)
          .map(_ => server.startStatefulHttp())
        result <- (for
          init <- fetchAt(
            retryPort,
            js.Dynamic.literal(method = "POST", headers = jsonHeaders(), body = legacyInitBody)
          )
          initBody <- text(init)
          sid = header(init, "mcp-session-id").getOrElse(fail("initialize did not mint a session"))
          (ack, _) <- legacy(sid, """{"jsonrpc":"2.0","method":"notifications/initialized"}""")
          // A reply that is complete at once: one fixed-length event.
          (quick, quickBody) <- legacy(
            sid,
            """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"ping","arguments":{"msg":"x"}}}"""
          )
          // Progress first, then the reply: a stream.
          (streamed, streamedBody) <- legacy(
            sid,
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"sleep","arguments":{"millis":0},"_meta":{"progressToken":"p3"}}}"""
          )
          modern <- fetchAt(
            retryPort,
            js.Dynamic.literal(
              method = "POST",
              headers = jsonHeaders(
                "mcp-protocol-version" -> "2026-07-28",
                "mcp-method" -> "tools/call",
                "mcp-name" -> "ping"
              ),
              body =
                """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"ping","arguments":{"msg":"x"},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
            )
          )
          modernBody <- text(modern)
        yield
          status(init) shouldBe 200
          // The retry line is the first line of the one event, and is counted in Content-Length
          // (ASCII, so chars == bytes).
          initBody should startWith("retry: 3000\nevent: message\ndata: ")
          initBody.indexOf("\n\n") shouldBe initBody.length - 2
          header(init, "content-length").map(_.toInt) shouldBe Some(initBody.length)
          status(ack) shouldBe 202

          status(quick) shouldBe 200
          quickBody should startWith("retry: 3000\nevent: message\ndata: ")
          quickBody should include(""""id":2""")
          header(quick, "content-length").map(_.toInt) shouldBe Some(quickBody.length)

          // A stream opens with an event that is only the retry line.
          status(streamed) shouldBe 200
          header(streamed, "content-length") shouldBe None
          streamedBody should startWith("retry: 3000\n\nevent: message\ndata: ")
          streamedBody should include("notifications/progress")
          streamedBody should include("slept 0")
          streamedBody.split("retry: ", -1).length shouldBe 2

          // 2026-07-28 has no stream to reconnect to.
          status(modern) shouldBe 200
          modernBody should startWith("event: message\ndata: ")
          modernBody should not include "retry"
        ).andThen { case _ => handle.stop() }
      yield result
    withTimeout(checked, 60000, "the sseRetryInterval round trip")
  }

  // --- a client that goes away before the response exists ---------------------------------------
  // Until the first frame there is no ReadableStream whose cancel hook could report the
  // disconnect; the request's abort signal has to.

  private val abortPort = 28942

  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  private var abortHandle: Option[BunHttpHandle] = None

  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  private var watchedInterrupted = 0

  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  private var watchedStarted = 0

  private val watchedTool = McpTool
    .withSchema[SleepArgs, String](
      name = "watched",
      inputSchema = sleepSchema,
      description = Some("Never answers; counts how often it started and was interrupted")
    )
    .contextual { (_, _) =>
      (ZIO.succeed { watchedStarted += 1 } *> ZIO.never)
        .as("watched done")
        .onInterrupt(ZIO.succeed { watchedInterrupted += 1 })
    }

  /** No `keepAliveInterval`, and a clock nobody moves, so the legacy head grace never passes
    * either: nothing but the abort signal can end the wait for a first frame.
    */
  private def abortServer(): Future[BunHttpHandle] =
    abortHandle match
      case Some(handle) => Future.successful(handle)
      case None =>
        val server = com.tjclp.fastmcp.server.McpServer(
          "JsHttpAbortServer",
          "0.1.0",
          McpServerSettings(host = "127.0.0.1", port = abortPort, httpEndpoint = "/mcp")
        )
        runZio(server.tool(watchedTool).unit).map { _ =>
          val handle = startHttpHandleOn(server, new ManualClock)
          abortHandle = Some(handle)
          handle
        }

  /** POST, then abort the request once `handlerRuns`, as a client that gives up does. */
  private def abortedPost(headers: js.Dictionary[String], body: String)(
      handlerRuns: => Boolean
  ): Future[Unit] =
    val controller = js.Dynamic.newInstance(js.Dynamic.global.AbortController)()
    val call = fetchAt(
      abortPort,
      js.Dynamic.literal(method = "POST", headers = headers, body = body, signal = controller.signal)
    )
    waitFor("the handler's start", WaitMs)(handlerRuns).flatMap { _ =>
      val _ = controller.abort()
      call.map(_ => ()).recover { case _ => () }
    }

  /** The deadline of a [[waitFor]]: far beyond what a healthy run needs on a busy host. */
  private val WaitMs = 60000

  private def waitFor(what: String, timeoutMs: Int)(done: => Boolean): Future[Unit] =
    def loop(left: Int): Future[Unit] =
      if done then Future.unit
      else if left <= 0 then Future.failed(new RuntimeException(s"$what did not happen in ${timeoutMs}ms"))
      else delay(5).flatMap(_ => loop(left - 5))
    loop(timeoutMs)

  "a client that goes away before the response exists (Bun)" should "cancel the handler on both protocol paths" in {
    for
      _ <- abortServer()
      init <- fetchAt(
        abortPort,
        js.Dynamic.literal(method = "POST", headers = jsonHeaders(), body = legacyInitBody)
      )
      _ <- text(init)
      sid = header(init, "mcp-session-id").getOrElse(fail("initialize did not mint a session"))
      ack <- fetchAt(
        abortPort,
        js.Dynamic.literal(
          method = "POST",
          headers = jsonHeaders("mcp-session-id" -> sid),
          body = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
        )
      )
      _ <- text(ack)
      before = watchedInterrupted
      started = watchedStarted
      // Legacy: aborted while the tool runs and before the head grace (which never passes on
      // this server's clock), so no response exists yet.
      _ <- abortedPost(
        jsonHeaders("mcp-session-id" -> sid),
        """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"watched","arguments":{"millis":30000}}}"""
      )(watchedStarted >= started + 1)
      _ <- waitFor("the legacy handler's interruption", WaitMs)(watchedInterrupted >= before + 1)
      // 2026-07-28: the wait for a first frame is unbounded without keepAliveInterval.
      _ <- abortedPost(
        jsonHeaders(
          "mcp-protocol-version" -> "2026-07-28",
          "mcp-method" -> "tools/call",
          "mcp-name" -> "watched"
        ),
        """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"watched","arguments":{"millis":30000},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
      )(watchedStarted >= started + 2)
      _ <- waitFor("the 2026-07-28 handler's interruption", WaitMs)(watchedInterrupted >= before + 2)
    yield watchedInterrupted shouldBe before + 2
  }

  // A header-less `initialize` is answered before a session is stored for it, so its dispatch does
  // not go through the per-request queue the tests above exercise. The request's abort signal must
  // own it all the same, and a client that left must not be given a slot in the store.

  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  private var initInterrupted = 0

  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  private var initParks = true

  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  private var initStarted = 0

  "a client that goes away during a header-less initialize (Bun)" should "stop its dispatch and store no session" in {
    val initPort = 28943
    val settings = McpServerSettings(host = "127.0.0.1", port = initPort, httpEndpoint = "/mcp")
    val server = com.tjclp.fastmcp.server.McpServer("JsHttpInitAbortServer", "0.1.0", settings)
    // The handler chain parks before `initialize` answers, as a slow middleware would.
    val slowInitialize = new Middleware[Any]:
      def wrap(method: String, next: RequestHandler[Any]): RequestHandler[Any] =
        if method != "initialize" then next
        else
          (session, params) =>
            ZIO.suspendSucceed {
              initStarted += 1
              (if initParks then ZIO.never else ZIO.unit)
                .onInterrupt(ZIO.succeed { initInterrupted += 1 })
            } *> next(session, params)
    val router = RouterBuilder.build[Any](
      serverInfo = Implementation(name = "JsHttpInitAbortServer", version = "0.1.0"),
      instructions = None,
      toolManager = server.toolManager,
      promptManager = server.promptManager,
      resourceManager = server.resourceManager,
      settings = settings,
      extraMiddlewares = List(slowInitialize)
    )
    val store = js.Dictionary.empty[Session]
    val handle = JsTransportBackend.startBun(router, Runtime.default, settings, store)
    def initialize(signal: js.UndefOr[js.Dynamic]): Future[js.Dynamic] =
      val init =
        js.Dynamic.literal(method = "POST", headers = jsonHeaders(), body = legacyInitBody)
      signal.foreach(s => init.updateDynamic("signal")(s))
      fetchAt(initPort, init)

    val checked =
      for
        // Aborted while the handler chain of an initialize that never answers is parked.
        _ <- {
          val controller = js.Dynamic.newInstance(js.Dynamic.global.AbortController)()
          val call = initialize(controller.signal)
          waitFor("the initialize dispatch's start", WaitMs)(initStarted >= 1).flatMap { _ =>
            val _ = controller.abort()
            call.map(_ => ()).recover { case _ => () }
          }
        }
        _ <- waitFor("the abandoned initialize's interruption", WaitMs)(initInterrupted >= 1)
        // Let whatever follows the interruption on the server settle before looking at the store.
        _ <- delay(100)
        abandonedStored = store.size
        // An initialize whose client stays is answered and stored as before.
        _ = initParks = false
        kept <- initialize(js.undefined)
        _ <- text(kept)
      yield
        abandonedStored shouldBe 0
        initInterrupted shouldBe 1
        status(kept) shouldBe 200
        header(kept, "mcp-session-id") should not be empty
        store.size shouldBe 1
    checked.andThen { case _ => handle.stop() }
  }
