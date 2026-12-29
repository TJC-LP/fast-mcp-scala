package com.tjclp.fastmcp
package server.transport.http

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.json.*

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.core.TaskSupport
import com.tjclp.fastmcp.server.TaskSettings
import com.tjclp.fastmcp.server.router.Session
import com.tjclp.fastmcp.server.transport.{HttpRequestGuards, TransportBackend}
import com.tjclp.fastmcp.testkit.{Eventually, LocalHost, ManualClock}

/** `McpServerSettings.sessionPrincipal` (TJC-9390) on the shared handler, on the JVM and on Scala
  * Native: a legacy session belongs to the caller that opened it, and to every other caller its id
  * is an unknown one. The Bun twin is `JsGuardsAndHeadersTest`.
  */
class SessionPrincipalHandlerTest extends AnyFunSuite with Matchers:

  private def runUnsafe[A](effect: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(effect).getOrThrowFiberFailure())

  case class NoArgs(unused: Option[String] = None)
  given JsonDecoder[NoArgs] = DeriveJsonDecoder.gen[NoArgs]

  private val noArgs = ToolInputSchema.unsafeFromJsonString("""{"type":"object","properties":{}}""")

  private val settings = McpServerSettings(
    contextHeaders = Set("X-User", "X-Token"),
    tasks = TaskSettings(enabled = true),
    sessionPrincipal = Some(ctx =>
      ctx.header("x-user") match
        case Some("fails") => ZIO.fail(new RuntimeException("secret-lookup-failure"))
        case Some("dies") => ZIO.die(new RuntimeException("secret-lookup-failure"))
        case Some("throws") => throw new RuntimeException("secret-lookup-failure")
        case user => ZIO.succeed(user)
    )
  )

  /** A server whose `ask` tool waits for the client's answer to a `roots/list` request, and whose
    * `job` tool runs as a task.
    */
  private def start(clock: ManualClock): StreamableHttpHandler[Any] =
    val server = McpServer.typed[Any]("PrincipalT", "0.1.0", settings)
    val ask = McpTool
      .withSchema[NoArgs, String]("ask", noArgs)
      .contextual((_, ctx) => ctx.get.listRoots().map(r => s"roots ${r.roots.size}"))
    val job = McpTool
      .withSchema[NoArgs, String]("job", noArgs)(_ => "private result")
      .withTaskSupport(TaskSupport.Optional)
    runUnsafe(server.tool(ask) *> server.tool(job))
    runUnsafe(
      server
        .buildRouterOn(clock)
        .flatMap(StreamableHttpHandler.make(_, settings, summon[TransportBackend].randomId()))
    )

  private def request(
      method: String,
      user: Option[String],
      sid: Option[String] = None,
      body: String = "",
      token: String = "t1"
  ): HttpRequest =
    val headers = Map(
      "accept" -> "application/json, text/event-stream",
      "content-type" -> "application/json",
      "x-token" -> token
    ) ++ user.map("x-user" -> _) ++ sid.map("mcp-session-id" -> _)
    val lookup = LocalHost.lookup(headers)
    HttpRequest(method, "/mcp", lookup, lookup, ZIO.succeed(body), None, () => headers.keysIterator)

  private def textOf(reply: HttpReply): String =
    reply match
      case HttpReply.Json(_, body, _) => body
      case HttpReply.SseComplete(_, frame) => frame.data
      case sse: HttpReply.Sse => runUnsafe(sse.frames.runCollect).map(_.data).mkString("\n")
      case _ => ""

  private val init =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{"roots":{}},"clientInfo":{"name":"t","version":"1.0"}}}"""

  private val list = """{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""

  private def open(handler: StreamableHttpHandler[Any], user: String): String =
    val reply = runUnsafe(handler.handle(request("POST", Some(user), body = init)))
    reply.status shouldBe 200
    val sid = reply.headers.collectFirst { case (n, v) if n.equalsIgnoreCase("mcp-session-id") => v }.get
    val ready = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
    runUnsafe(handler.handle(request("POST", Some(user), Some(sid), ready))).status shouldBe 202
    sid

  private def stored(handler: StreamableHttpHandler[Any], sid: String): Session =
    runUnsafe(handler.session(sid)).getOrElse(fail("the session is gone"))

  test("another caller gets the unknown-session answer on every method, and touches nothing") {
    val clock = new ManualClock
    val handler = start(clock)
    val sid = open(handler, "ada")
    val before = runUnsafe(stored(handler, sid).lastSeen)
    runUnsafe(clock.advance(1.minute))
    val frames = List(
      list,
      """{"jsonrpc":"2.0","id":3,"method":"tasks/list","params":{}}""",
      """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":9}}""",
      """{"jsonrpc":"2.0","id":"srv-1","result":{"roots":[]}}""",
      init
    )
    for
      user <- List(Some("bob"), None, Some(""), Some("ADA"), Some("fails"), Some("dies"), Some("throws"))
      (method, body) <- frames.map("POST" -> _) ++ List("GET" -> "", "DELETE" -> "")
    do
      withClue(s"$user $method $body: ") {
        val reply = runUnsafe(handler.handle(request(method, user, Some(sid), body)))
        reply.status shouldBe 404
        // The same answer, byte for byte, as for an id nobody has.
        val unknown = runUnsafe(handler.handle(request(method, user, Some("nope"), body)))
        textOf(reply).replace(sid, "ID") shouldBe textOf(unknown).replace("nope", "ID")
        textOf(reply) should not include "secret"
      }
    runUnsafe(stored(handler, sid).lastSeen) shouldBe before
    // The owner is unaffected, also with a renewed token.
    val owner = runUnsafe(handler.handle(request("POST", Some("ada"), Some(sid), list, token = "t2")))
    owner.status shouldBe 200
    textOf(owner) should include("ask")
    runUnsafe(stored(handler, sid).lastSeen) should be > before
    runUnsafe(handler.handle(request("DELETE", Some("ada"), Some(sid)))).status shouldBe 200
    runUnsafe(handler.session(sid)) shouldBe None
  }

  test("another caller can neither answer the owner's pending request nor reach the owner's tasks") {
    val handler = start(new ManualClock)
    val sid = open(handler, "ada")
    def as(user: String, body: String): HttpReply =
      runUnsafe(handler.handle(request("POST", Some(user), Some(sid), body)))
    val created = textOf(
      as(
        "ada",
        """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"job","arguments":{},"task":{"ttl":60000}}}"""
      )
    )
    val taskId = "\"taskId\":\"([^\"]+)\"".r.findFirstMatchIn(created).map(_.group(1)).get
    def result(user: String) =
      as(user, s"""{"jsonrpc":"2.0","id":5,"method":"tasks/result","params":{"taskId":"$taskId"}}""")
    result("bob").status shouldBe 404
    textOf(result("ada")) should include("private result")

    def answer(roots: Int) =
      val listed = List.tabulate(roots)(n => s"""{"uri":"file:///$n"}""").mkString(",")
      s"""{"jsonrpc":"2.0","id":"srv-1","result":{"roots":[$listed]}}"""
    val reply = runUnsafe(
      for
        call <- handler
          .handle(
            request(
              "POST",
              Some("ada"),
              Some(sid),
              """{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"ask","arguments":{}}}"""
            )
          )
        // The streamed reply starts with the server's request, so it is pending now.
        frames <- call match
          case sse: HttpReply.Sse => sse.frames.runCollect.fork
          case other => ZIO.fail(new RuntimeException(s"expected a stream, got $other"))
        foreign <- handler.handle(request("POST", Some("bob"), Some(sid), answer(3)))
        own <- handler.handle(request("POST", Some("ada"), Some(sid), answer(1)))
        text <- frames.join.timeoutFail(new RuntimeException("no answer"))(Eventually.Deadline)
      yield (foreign.status, own.status, text.map(_.data).mkString("\n"))
    )
    reply._1 shouldBe 404
    reply._2 shouldBe 202
    reply._3 should include("roots 1")
  }

  test("an initialize whose caller has no name opens no session") {
    val handler = start(new ManualClock)
    for user <- List(None, Some(""), Some("fails"), Some("dies"), Some("throws")) do
      withClue(s"$user: ") {
        val reply = runUnsafe(handler.handle(request("POST", user, body = init)))
        reply.status shouldBe 403
        reply.headers.map(_._1.toLowerCase) should not contain "mcp-session-id"
        textOf(reply) should include("The caller could not be identified")
        textOf(reply) should not include "secret"
      }
  }

  test("sessionPrincipal without contextHeaders is refused at startup") {
    HttpRequestGuards
      .validateSettings(settings.copy(contextHeaders = Set.empty))
      .left
      .getOrElse("") should include("contextHeaders")
    HttpRequestGuards.validateSettings(settings) shouldBe Right(())
  }
