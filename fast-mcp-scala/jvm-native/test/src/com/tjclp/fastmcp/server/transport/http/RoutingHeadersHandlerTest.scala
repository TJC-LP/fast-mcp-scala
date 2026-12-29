package com.tjclp.fastmcp
package server.transport.http

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.json.*

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.server.transport.TransportBackend
import com.tjclp.fastmcp.testkit.LocalHost

/** The routing headers an intermediary may act on (`Mcp-Method`, `Mcp-Name`, `Mcp-Param-*`) against
  * the body the server acts on (TJC-9390), on the shared handler of the zio-http and socket
  * backends: on the legacy adapter in both of its modes, and for a tool registered or replaced after
  * the handler was built. The Bun twin is `JsGuardsAndHeadersTest`.
  */
class RoutingHeadersHandlerTest extends AnyFunSuite with Matchers:

  private def runUnsafe[A](effect: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(effect).getOrThrowFiberFailure())

  case class ShardArgs(shard: Int)
  given JsonDecoder[ShardArgs] = DeriveJsonDecoder.gen[ShardArgs]

  private val calls = new java.util.concurrent.atomic.AtomicInteger(0)

  private def shardTool(name: String, annotated: Boolean): McpTool[ShardArgs, String] =
    val annotation = if annotated then ""","x-mcp-header":"Shard"""" else ""
    McpTool.withSchema[ShardArgs, String](
      name,
      ToolInputSchema.unsafeFromJsonString(
        s"""{"type":"object","properties":{"shard":{"type":"integer"$annotation}},"required":["shard"]}"""
      )
    ) { args =>
      calls.incrementAndGet()
      s"shard ${args.shard}"
    }

  private def start(settings: McpServerSettings): (McpServer[Any], StreamableHttpHandler[Any]) =
    val server = McpServer.typed[Any]("RoutingT", "0.1.0", settings)
    runUnsafe(server.tool(shardTool("query", annotated = true)))
    runUnsafe(server.tool(shardTool("admin", annotated = false)))
    server -> runUnsafe(
      server.buildRouter.flatMap(
        StreamableHttpHandler.make(_, settings, summon[TransportBackend].randomId())
      )
    )

  private val base = Map(
    "accept" -> "application/json, text/event-stream",
    "content-type" -> "application/json"
  )

  private def post(
      handler: StreamableHttpHandler[Any],
      body: String,
      headers: Map[String, String]
  ): (Int, String, Map[String, String]) =
    val all = base ++ headers
    val lookup = LocalHost.lookup(all)
    val reply = runUnsafe(
      handler.handle(
        HttpRequest(
          "POST",
          "/mcp",
          lookup,
          lookup,
          ZIO.succeed(body),
          None,
          () => all.keysIterator
        )
      )
    )
    val text = reply match
      case HttpReply.Json(_, body, _) => body
      case HttpReply.SseComplete(_, frame) => frame.data
      case sse: HttpReply.Sse => runUnsafe(sse.frames.runCollect).map(_.data).mkString("\n")
      case _ => ""
    (reply.status, text, reply.headers.map((k, v) => k.toLowerCase -> v).toMap)

  private def call(tool: String, shard: Int, meta: String = ""): String =
    s"""{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"$tool","arguments":{"shard":$shard}$meta}}"""

  private val init =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"t","version":"1.0"}}}"""

  private def openSession(handler: StreamableHttpHandler[Any]): Map[String, String] =
    val (status, _, headers) = post(handler, init, Map.empty)
    status shouldBe 200
    val session = Map("mcp-session-id" -> headers("mcp-session-id"))
    post(handler, """{"jsonrpc":"2.0","method":"notifications/initialized"}""", session)._1 shouldBe
      202
    session

  private def refused(reply: (Int, String, Map[String, String]), id: String = "5"): Unit =
    reply._1 shouldBe 400
    reply._2 should include(""""code":-32020""")
    reply._2 should include(s""""id":$id""")
    val _ = calls.get shouldBe 0

  for stateless <- List(false, true) do
    test(s"a legacy POST whose routing headers disagree with its body is refused (stateless = $stateless)") {
      calls.set(0)
      val (_, handler) = start(McpServerSettings(stateless = stateless))
      val session = if stateless then Map.empty[String, String] else openSession(handler)
      for version <- List(None, Some("2025-11-25")) do
        val with_ = (headers: List[(String, String)]) =>
          session ++ version.map("mcp-protocol-version" -> _) ++ headers
        refused(post(handler, call("admin", 1), with_(List("mcp-method" -> "tools/list"))))
        refused(post(handler, call("admin", 1), with_(List("mcp-name" -> "query"))))
        refused(
          post(
            handler,
            call("admin", 1),
            with_(List("mcp-method" -> "tools/call", "mcp-name" -> "query"))
          )
        )
        refused(post(handler, call("query", 7), with_(List("mcp-param-shard" -> "8"))))
        refused(post(handler, call("query", 7), with_(List("mcp-name" -> "=?base64?YWRtaW4=?="))))
        // A name the body does not have at all.
        refused(
          post(
            handler,
            """{"jsonrpc":"2.0","id":5,"method":"tools/list"}""",
            with_(List("mcp-name" -> "query"))
          )
        )
        refused(
          post(
            handler,
            """{"jsonrpc":"2.0","id":5,"method":"tasks/result","params":{"taskId":"a"}}""",
            with_(List("mcp-name" -> "b"))
          )
        )
        // A notification and a client response carry no id to answer to, and no such name.
        refused(
          post(
            handler,
            """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":3}}""",
            with_(List("mcp-method" -> "notifications/progress"))
          ),
          "null"
        )
        refused(
          post(
            handler,
            """{"jsonrpc":"2.0","id":"srv-1","result":{}}""",
            with_(List("mcp-method" -> "tools/list"))
          ),
          "null"
        )
    }

    test(s"a legacy POST without routing headers, or with ones that agree, is served (stateless = $stateless)") {
      calls.set(0)
      val (_, handler) = start(McpServerSettings(stateless = stateless))
      val session = if stateless then Map.empty[String, String] else openSession(handler)
      for headers <- List(
          Map.empty[String, String],
          Map("mcp-method" -> "tools/call"),
          Map("mcp-name" -> "query"), // the parameter header it leaves out is not required here
          Map("mcp-method" -> "tools/call", "mcp-name" -> "query", "mcp-param-shard" -> "7"),
          Map("mcp-param-unknown" -> "x") // no such annotation: ignored, as on the modern path
        )
      do
        withClue(s"$headers: ") {
          val (status, body, _) = post(handler, call("query", 7), session ++ headers)
          status shouldBe 200
          body should include("shard 7")
        }
      calls.get shouldBe 5
    }

  // --- a tool registered or replaced while the server runs -------------------------------------

  private val modernMeta =
    ""","_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}"""

  private def modern(tool: String, extra: (String, String)*): Map[String, String] =
    Map(
      "mcp-protocol-version" -> "2026-07-28",
      "mcp-method" -> "tools/call",
      "mcp-name" -> tool
    ) ++ extra

  test("the header rules are those of the tool as registered now, with default changeNotifications") {
    calls.set(0)
    val (server, handler) = start(McpServerSettings())
    // `admin` had no annotation when the handler was built, and `late` did not exist.
    post(handler, call("admin", 1, modernMeta), modern("admin"))._1 shouldBe 200
    calls.set(0)
    runUnsafe(server.tool(shardTool("admin", annotated = true)))
    runUnsafe(server.tool(shardTool("late", annotated = true)))
    for tool <- List("admin", "late") do
      withClue(s"$tool: ") {
        refused(post(handler, call(tool, 1, modernMeta), modern(tool)))
        refused(post(handler, call(tool, 1, modernMeta), modern(tool, "mcp-param-shard" -> "2")))
        refused(post(handler, call(tool, 1), Map("mcp-name" -> tool, "mcp-param-shard" -> "2")))
        calls.set(0)
        post(handler, call(tool, 1, modernMeta), modern(tool, "mcp-param-shard" -> "1"))._1 shouldBe
          200
        calls.set(0)
      }
    // An annotation that is gone is no longer asked for.
    runUnsafe(server.tool(shardTool("query", annotated = false)))
    post(handler, call("query", 1, modernMeta), modern("query"))._1 shouldBe 200
  }
