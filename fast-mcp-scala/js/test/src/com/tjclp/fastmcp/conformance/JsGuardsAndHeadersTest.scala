package com.tjclp.fastmcp
package conformance

import scala.concurrent.{ExecutionContext, Future, Promise as SPromise}
import scala.scalajs.js

import org.scalatest.Assertion
import org.scalatest.flatspec.AsyncFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.json.*

import com.tjclp.fastmcp.server.transport.{
  BunHttpHandle,
  HostGuard,
  HttpRequestGuards,
  startStatefulHttp
}

/** The Host/Origin guard, the request path, the routing headers and `sessionPrincipal` on
  * `Bun.serve`, with raw sockets where `fetch` would repair the request (TJC-9390). The JVM and
  * Scala Native twins are `SocketHttpBackendTest`, `JvmHttpHostGuardWireTest`, `LoopbackBindTest`,
  * `RoutingHeadersHandlerTest` and `SessionPrincipalHandlerTest`.
  */
class JsGuardsAndHeadersTest extends AsyncFlatSpec with Matchers:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def runZio[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

  case class ShardArgs(shard: Int)
  given JsonDecoder[ShardArgs] = DeriveJsonDecoder.gen[ShardArgs]

  private def shardTool(name: String, annotated: Boolean): McpTool[ShardArgs, String] =
    val annotation = if annotated then ""","x-mcp-header":"Shard"""" else ""
    McpTool.withSchema[ShardArgs, String](
      name,
      ToolInputSchema.unsafeFromJsonString(
        s"""{"type":"object","properties":{"shard":{"type":"integer"$annotation}},"required":["shard"]}"""
      )
    )(args => s"shard ${args.shard}")

  /** A listener on a port the system picks. */
  private def withServer(settings: McpServerSettings)(
      body: (server.McpServer[Any], BunHttpHandle) => Future[Assertion]
  ): Future[Assertion] =
    val built = server.McpServer("JsGuards", "0.1.0", settings.copy(port = 0))
    val tools = built.tool(shardTool("query", annotated = true)) *>
      built.tool(shardTool("admin", annotated = false))
    runZio(tools).flatMap { _ =>
      val handle = built.startStatefulHttp()
      body(built, handle).andThen { case _ => handle.stop() }
    }

  private final case class Reply(status: Int, head: String, body: String):
    def header(name: String): Option[String] =
      head.linesIterator.collectFirst {
        case line if line.toLowerCase.startsWith(s"${name.toLowerCase}:") =>
          line.substring(name.length + 1).trim
      }

  /** Send `lines` as they are, with `Connection: close`, and read until the server closes. */
  private def raw(port: Int, start: String, headers: List[String], body: String = ""): Future[Reply] =
    val done = SPromise[Reply]()
    val socket =
      js.Dynamic.global.process.getBuiltinModule("node:net").connect(port, "127.0.0.1")
    var received = ""
    socket.setEncoding("utf8")
    socket.on("data", (chunk: String) => received += chunk)
    socket.on("error", (e: js.Any) => { val _ = done.tryFailure(new RuntimeException(s"$e")) })
    socket.on(
      "close",
      (_: js.Any) =>
        val split = received.indexOf("\r\n\r\n")
        val _ =
          if split < 0 then done.tryFailure(new RuntimeException(s"no reply: '$received'"))
          else
            done.trySuccess(
              Reply(
                received.substring(9, 12).toInt,
                received.substring(0, split),
                received.substring(split + 4)
              )
            )
    )
    val length = if body.isEmpty then Nil else List(s"Content-Length: ${body.length}")
    val _ = socket.write(
      (start :: headers ++ length ++ List("Connection: close")).mkString("\r\n") + "\r\n\r\n" + body
    )
    done.future

  private val json =
    List("Content-Type: application/json", "Accept: application/json, text/event-stream")

  private val list = """{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""

  private def post(
      port: Int,
      body: String,
      headers: List[String] = Nil,
      host: String = "localhost",
      target: String = "/mcp"
  ): Future[Reply] =
    raw(port, s"POST $target HTTP/1.1", s"Host: $host" :: json ++ headers, body)

  private def inTurn[A](items: List[A])(check: A => Future[Assertion]): Future[Assertion] =
    items.foldLeft(Future.successful(succeed): Future[Assertion]) { (before, item) =>
      before.flatMap(_ => check(item))
    }

  // --- the path and `Host` (finding 16) ---------------------------------------------------------

  /** Guard modes in which no `Host` name is compared, for a client on loopback. */
  private val unchecked = List(
    McpServerSettings(dnsRebindingProtection = false),
    McpServerSettings(host = "0.0.0.0", dnsRebindingProtection = false),
    McpServerSettings(
      host = "0.0.0.0",
      allowedOrigins = Some(Set("https://app.example.com"))
    )
  ).map(
    _.copy(
      stateless = true,
      httpRoutes = List(HttpRoute.get("/health")(_ => ZIO.succeed(HttpRouteResponse.text("up"))))
    )
  )

  "a Host that is not one host[:port] (Bun)" should
    "never decide the path: refused in every guard mode, before the path is looked at" in {
      val hosts = List(
        "a/mcp?", "a/mcp#", "a/mcp", "a\\mcp?", "u@a", "a b", "a/health?", "a,b", "a:99999", "a:", "::1", ""
      )
      inTurn(unchecked) { settings =>
        withServer(settings) { (_, handle) =>
          inTurn(for host <- hosts; target <- List("/other", "/mcp", "/health") yield host -> target) {
            (host, target) =>
              for
                posted <- post(handle.port, list, host = host, target = target)
                got <- raw(handle.port, s"GET $target HTTP/1.1", List(s"Host: $host"))
              yield withClue(s"Host '$host', $target, $settings: ") {
                posted.status shouldBe 400
                posted.body should not include "tools"
                got.status shouldBe 400
                got.body should not include "up"
              }
          }.flatMap { _ =>
            // Bun builds no absolute URL for these; the query must not supply one.
            inTurn(List("a|b", "a<b")) { host =>
              post(handle.port, list, host = host, target = "/other?u=http://x/mcp").map { reply =>
                withClue(s"Host '$host': ")(reply.status shouldBe 400)
              }
            }
          }.flatMap(_ => post(handle.port, list, host = "mcp.example.com").map(_.status shouldBe 200))
        }
      }
    }

  it should "be 403 where Host names are checked" in {
    withServer(McpServerSettings(stateless = true)) { (_, handle) =>
      inTurn(List("a/mcp?", "localhost/mcp?", "localhost:99999", "")) { host =>
        post(handle.port, list, host = host, target = "/other").map { reply =>
          withClue(s"Host '$host': ")(reply.status shouldBe 403)
        }
      }
    }
  }

  "the request target (Bun)" should "reach the endpoint in exactly the documented spellings" in {
    val endpoint = List(
      "/mcp", "/mcp?x=1", "/mcp?x#y", "/./mcp", "/%2e/mcp", "/%2E/mcp", "/a/../mcp", "/a/%2e%2e/mcp",
      "/a/.%2e/mcp", "/a/%2E./mcp", "/a\\..\\mcp", "http://other.example/mcp", "HTTP://other:1/mcp",
      "https://other/mcp", "http://other/./mcp"
    )
    val elsewhere = List(
      "/mcp#x", "/mcp#", "/mcp/", "/mcp/.", "/mcp/..", "//mcp", "/x/..//mcp", "/%6dcp", "/mcp%23",
      "/mcp%3f", "/mcp%00", "/mcp;x", "/mcp\\", "/other?/mcp", "/other#/mcp", "http://other/x?/mcp"
    )
    withServer(McpServerSettings(stateless = true)) { (_, handle) =>
      inTurn(endpoint) { target =>
        post(handle.port, list, target = target).map { reply =>
          withClue(s"$target: ")(reply.status shouldBe 200)
        }
      }.flatMap { _ =>
        inTurn(elsewhere) { target =>
          post(handle.port, list, target = target).map { reply =>
            withClue(s"$target: ")(reply.status shouldBe 404)
          }
        }
      }
    }
  }

  // --- `Host` absent, and connections on loopback (findings 36 and 41) --------------------------

  "a request without Host (Bun)" should "be refused on every method and route" in {
    val settings = unchecked.head.copy(dnsRebindingProtection = true)
    withServer(settings) { (_, handle) =>
      inTurn(List("GET /mcp", "DELETE /mcp", "GET /health", "PUT /mcp", "POST /mcp")) { start =>
        for
          // Bun itself answers HTTP/1.1 without `Host`; HTTP/1.0 reaches the guard.
          http11 <- raw(handle.port, s"$start HTTP/1.1", Nil)
          http10 <- raw(handle.port, s"$start HTTP/1.0", Nil)
        yield withClue(s"$start: ") {
          http11.status shouldBe 400
          http10.status shouldBe 403
        }
      }
    }
  }

  "a wildcard bind (Bun)" should "hold a connection on loopback to the loopback names" in {
    val wildcard = McpServerSettings(host = "0.0.0.0", stateless = true)
    withServer(wildcard) { (_, handle) =>
      for
        local <- post(handle.port, list, host = s"localhost:${handle.port}")
        foreign <- post(handle.port, list, host = "evil.example.com")
        origin <- post(handle.port, list, List("Origin: http://evil.example.com"))
        gone <- raw(handle.port, "DELETE /mcp HTTP/1.1", List("Host: evil.example.com"))
      yield
        local.status shouldBe 200
        foreign.status shouldBe 403
        origin.status shouldBe 403
        gone.status shouldBe 403
    }.flatMap { _ =>
      withServer(wildcard.copy(allowedHosts = Some(Set("mcp.example.com")))) { (_, handle) =>
        post(handle.port, list, host = "mcp.example.com").map(_.status shouldBe 200)
      }
    }.flatMap { _ =>
      withServer(wildcard.copy(dnsRebindingProtection = false)) { (_, handle) =>
        post(handle.port, list, host = "evil.example.com").map(_.status shouldBe 200)
      }
    }
  }

  // --- bind addresses (finding 35) --------------------------------------------------------------

  "a host Bun binds to loopback" should "be guarded, or refused at startup" in {
    val bun = js.Dynamic.global.Bun
    val hosts = List(
      "127.0.0.1", "::1", "[::1]", "::ffff:127.0.0.1", "::ffff:7f00:1", "0:0:0:0:0:ffff:127.0.0.1",
      "127.1", "127.0.1", "2130706433", "0x7f.1", "0x7f000001", "0177.0.0.1", "", "0", "0.0.0.0", "::"
    )
    for host <- hosts do
      withClue(s"host = '$host': ") {
        val fetch: js.Function0[js.Any] = () => js.undefined
        val loopback = scala.util.Try {
          val listener = bun.serve(js.Dynamic.literal(port = 0, hostname = host, fetch = fetch))
          val address = listener.address.address.asInstanceOf[String]
          listener.stop(true)
          HostGuard.isLoopbackAddress(address)
        }.toOption
        val settings = McpServerSettings(host = host)
        val guarded = settings.hostGuardPolicy.mode == HostGuard.Mode.AutomaticLoopback
        if loopback.contains(true) then
          (guarded || HttpRequestGuards.validateSettings(settings).isLeft) shouldBe true
        if guarded then loopback should not be Some(false)
      }
    succeed
  }

  // --- routing headers (findings 37 and 48) -----------------------------------------------------

  private def call(tool: String, shard: Int, meta: String = ""): String =
    s"""{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"$tool","arguments":{"shard":$shard}$meta}}"""

  private val init =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"t","version":"1.0"}}}"""

  private def open(port: Int, headers: List[String] = Nil): Future[String] =
    for
      reply <- post(port, init, headers)
      sid = reply.header("mcp-session-id").getOrElse(fail(s"no session: $reply"))
      ready <- post(
        port,
        """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
        s"Mcp-Session-Id: $sid" :: headers
      )
    yield
      ready.status shouldBe 202
      sid

  for stateless <- List(false, true) do
    s"a legacy POST (Bun, stateless = $stateless)" should
      "be refused when a routing header disagrees with its body, and served otherwise" in {
        withServer(McpServerSettings(stateless = stateless)) { (_, handle) =>
          val refused = List(
            call("admin", 1) -> List("Mcp-Method: tools/list"),
            call("admin", 1) -> List("Mcp-Method: tools/call", "Mcp-Name: query"),
            call("admin", 1) -> List("MCP-Protocol-Version: 2025-11-25", "Mcp-Name: query"),
            call("query", 7) -> List("Mcp-Param-Shard: 8"),
            call("query", 7) -> List("Mcp-Name: query", "Mcp-Name: admin"),
            list.replace("2,", "5,") -> List("Mcp-Name: query")
          )
          val served = List(
            Nil,
            List("Mcp-Method: tools/call", "Mcp-Name: query", "Mcp-Param-Shard: 7"),
            List("Mcp-Name: query")
          )
          for
            session <-
              if stateless then Future.successful(Nil)
              else open(handle.port).map(sid => List(s"Mcp-Session-Id: $sid"))
            _ <- inTurn(refused) { (body, headers) =>
              post(handle.port, body, session ++ headers).map { reply =>
                withClue(s"$headers: ") {
                  reply.status shouldBe 400
                  reply.body should include(""""code":-32020""")
                  reply.body should include(""""id":5""")
                }
              }
            }
            checked <- inTurn(served) { headers =>
              post(handle.port, call("query", 7), session ++ headers).map { reply =>
                withClue(s"$headers: ") {
                  reply.status shouldBe 200
                  reply.body should include("shard 7")
                }
              }
            }
          yield checked
        }
      }

  "a tool registered while the server runs (Bun)" should "have its header rules checked" in {
    val meta =
      ""","_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}"""
    def modern(tool: String, extra: String*) =
      List("MCP-Protocol-Version: 2026-07-28", "Mcp-Method: tools/call", s"Mcp-Name: $tool") ++ extra
    withServer(McpServerSettings()) { (built, handle) =>
      for
        _ <- runZio(
          built.tool(shardTool("late", annotated = true)) *>
            built.tool(shardTool("admin", annotated = true))
        )
        checked <- inTurn(List("late", "admin")) { tool =>
          for
            missing <- post(handle.port, call(tool, 1, meta), modern(tool))
            other <- post(handle.port, call(tool, 1, meta), modern(tool, "Mcp-Param-Shard: 2"))
            exponent <- post(handle.port, call(tool, 1, meta), modern(tool, "Mcp-Param-Shard: 1e0"))
            right <- post(handle.port, call(tool, 1, meta), modern(tool, "Mcp-Param-Shard: 1"))
          yield withClue(s"$tool: ") {
            List(missing, other, exponent).map(_.status).distinct shouldBe List(400)
            right.status shouldBe 200
          }
        }
      yield checked
    }
  }

  // --- sessionPrincipal (finding 45) ------------------------------------------------------------

  "sessionPrincipal (Bun)" should "answer another caller as it answers an unknown session id" in {
    val settings = McpServerSettings(
      contextHeaders = Set("x-user", "x-token"),
      sessionPrincipal = Some(ctx =>
        ctx.header("x-user") match
          case Some("fails") => ZIO.fail(new RuntimeException("secret-lookup-failure"))
          case Some("throws") => throw new RuntimeException("secret-lookup-failure")
          case user => ZIO.succeed(user)
      )
    )
    withServer(settings) { (_, handle) =>
      def as(user: String, sid: String, body: String) =
        post(handle.port, body, List(s"X-User: $user", s"Mcp-Session-Id: $sid"))
      val frames = List(
        list,
        """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":9}}""",
        """{"jsonrpc":"2.0","id":"srv-1","result":{}}""",
        init
      )
      for
        sid <- open(handle.port, List("X-User: ada", "X-Token: t1"))
        _ <- inTurn(for user <- List("bob", "", "fails", "throws"); body <- frames yield user -> body) {
          (user, body) =>
            for
              foreign <- as(user, sid, body)
              unknown <- as(user, "nope", body)
            yield withClue(s"$user $body: ") {
              foreign.status shouldBe 404
              foreign.body.replace(sid, "ID") shouldBe unknown.body.replace("nope", "ID")
              foreign.body should not include "secret"
            }
        }
        foreignEnd <- raw(
          handle.port,
          "DELETE /mcp HTTP/1.1",
          List("Host: localhost", "X-User: bob", s"Mcp-Session-Id: $sid")
        )
        owner <- post(
          handle.port,
          list,
          List("X-User: ada", "X-Token: t2", s"Mcp-Session-Id: $sid")
        )
        unnamed <- post(handle.port, init)
        failed <- post(handle.port, init, List("X-User: fails"))
        end <- raw(
          handle.port,
          "DELETE /mcp HTTP/1.1",
          List("Host: localhost", "X-User: ada", s"Mcp-Session-Id: $sid")
        )
      yield
        foreignEnd.status shouldBe 404
        owner.status shouldBe 200
        owner.body should include("query")
        List(unnamed, failed).foreach { reply =>
          reply.status shouldBe 403
          reply.header("mcp-session-id") shouldBe None
          reply.body should not include "secret"
        }
        end.status shouldBe 200
    }
  }
