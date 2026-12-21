package com.tjclp.fastmcp.server

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.jsonrpc.McpError
import com.tjclp.fastmcp.server.router.{McpRouter, Session}
import com.tjclp.fastmcp.server.transport.MessageLoop

case class ExtEchoParams(text: Option[String] = None)

object ExtEchoParams:
  given JsonCodec[ExtEchoParams] = DeriveJsonCodec.gen[ExtEchoParams]

case class ExtEchoResult(text: String, enabled: Boolean)

object ExtEchoResult:
  given JsonCodec[ExtEchoResult] = DeriveJsonCodec.gen[ExtEchoResult]

case class ExtProbeArgs(id: String)

/** An `McpServerApp` that registers an extension through the `extensions` override. */
object ExtensionApp extends McpServerApp[Stdio, ExtensionApp.type]:

  override def extensions: List[McpExtension[Any]] = List(
    McpExtension("com.example/app").method("com.example/app/ping") {
      (_: ExtEchoParams, _: McpContext) => ZIO.succeed(ExtEchoResult("pong", enabled = false))
    }
  )

/** Registered extensions ([[McpExtension]], TJC-7019): the declaration under
  * `capabilities.extensions` in `server/discover` and in the legacy `initialize` result, method
  * dispatch on both protocol paths, the `-32021` gate and the SEP-3392 revision rule,
  * `McpContext.clientExtension`, and the registrations that are refused. Compiled into the JVM,
  * Scala.js and Scala Native test modules.
  */
class McpExtensionSpec extends AsyncFunSuite:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def run[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

  private val EchoId = "com.example/echo"
  private val EchoMethod = "com.example/echo"

  private def echoExtension(base: McpExtension[Any]): McpExtension[Any] =
    base.method(EchoMethod) { (params: ExtEchoParams, ctx: McpContext) =>
      ZIO.succeed(ExtEchoResult(params.text.getOrElse("(none)"), base.enabledFor(ctx)))
    }

  private val echo = echoExtension(McpExtension(EchoId))
  private val requiredEcho = echoExtension(McpExtension(EchoId).requiringClient)

  private val probe = McpTool[ExtProbeArgs, String](name = "probe").contextual { (args, ctx) =>
    val declared = ctx.flatMap(_.clientExtension(args.id))
    s"${declared.fold("absent")(_.toJson)}|${ctx.exists(_.clientDeclaresExtension(args.id))}"
  }

  private def initFrame(capabilities: String = "{}"): String =
    s"""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":$capabilities,"clientInfo":{"name":"t","version":"1.0"}}}"""

  /** A 2026-07-28 request: `params` is the members before `_meta`, each followed by a comma. */
  private def modern(method: String, params: String = "", capabilities: String = "{}"): String =
    s"""{"jsonrpc":"2.0","id":7,"method":"$method","params":{$params"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":$capabilities}}}"""

  private def legacy(method: String, params: Option[String] = None): String =
    s"""{"jsonrpc":"2.0","id":8,"method":"$method"${params.fold("")(p => s""","params":$p""")}}"""

  private def declaring(id: String, settings: String = "{}"): String =
    s"""{"extensions":{"$id":$settings}}"""

  private def routerOf(
      settings: McpServerSettings = McpServerSettings(),
      extensions: List[McpExtension[Any]] = Nil,
      withTool: Boolean = false
  ): ZIO[Any, Throwable, McpRouter[Any]] =
    val server = McpServer("Ext", "0.1.0", settings)
    ZIO.foreachDiscard(extensions)(server.extension(_)) *>
      ZIO.when(withTool)(server.tool(probe)) *> server.buildRouter

  /** One 2026-07-28 frame on a fresh session. */
  private def modernReply(router: McpRouter[Any], frame: String): UIO[String] =
    Session.make("ext-modern").flatMap(MessageLoop.handleFrame(router, _, frame)).map(_.getOrElse(""))

  /** `frames` on one legacy session that initialized with `capabilities`; the replies, init first.
    */
  private def legacyReplies(
      router: McpRouter[Any],
      capabilities: String,
      frames: String*
  ): UIO[List[String]] =
    for
      session <- Session.make("ext-legacy")
      init <- MessageLoop.handleFrame(router, session, initFrame(capabilities))
      rest <- ZIO.foreach(frames.toList)(MessageLoop.handleFrame(router, session, _))
    yield (init :: rest).map(_.getOrElse(""))

  /** The `"capabilities":{...}` member of `server/discover` and of `initialize`. */
  private def capabilities(router: McpRouter[Any]): UIO[(String, String)] =
    for
      discover <- modernReply(router, modern("server/discover"))
      init <- legacyReplies(router, "{}")
    yield (capabilitiesOf(discover), capabilitiesOf(init.head))

  private def capabilitiesOf(reply: String): String =
    val json = reply.fromJson[Json].toOption
    val caps = json
      .flatMap(_.asObject)
      .flatMap(_.get("result"))
      .flatMap(_.asObject)
      .flatMap(_.get("capabilities"))
    caps.fold(s"no capabilities in: $reply")(_.toJson)

  private val tasksOn = McpServerSettings(tasks = TaskSettings(enabled = true))
  private val skillsOn = McpServerSettings(skills = SkillSettings(enabled = true))

  private val everythingOn =
    McpServerSettings(tasks = TaskSettings(enabled = true), skills = SkillSettings(enabled = true))

  // --- capabilities ---------------------------------------------------------------------------

  // The literals were captured from the tree before extensions could be registered.
  private val unchanged = List(
    ("nothing registered", McpServerSettings(), false, "{}", "{}"),
    (
      "tasks and a tool",
      tasksOn,
      true,
      """{"tools":{},"extensions":{"io.modelcontextprotocol/tasks":{}}}""",
      """{"tools":{},"tasks":{"list":{},"cancel":{},"requests":{"tools":{"call":{}}}}}"""
    ),
    (
      "skills",
      skillsOn,
      false,
      """{"resources":{},"extensions":{"io.modelcontextprotocol/skills":{"directoryRead":true}}}""",
      """{"resources":{},"extensions":{"io.modelcontextprotocol/skills":{"directoryRead":true}}}"""
    ),
    (
      "tasks, skills and a tool",
      everythingOn,
      true,
      """{"resources":{},"tools":{},"extensions":{"io.modelcontextprotocol/skills":{"directoryRead":true},"io.modelcontextprotocol/tasks":{}}}""",
      """{"resources":{},"tools":{},"tasks":{"list":{},"cancel":{},"requests":{"tools":{"call":{}}}},"extensions":{"io.modelcontextprotocol/skills":{"directoryRead":true}}}"""
    )
  )

  for (label, settings, withTool, discover, init) <- unchanged do
    test(s"without a registered extension the capabilities are what they were: $label") {
      run(routerOf(settings, withTool = withTool).flatMap(capabilities)).map { (d, i) =>
        assert(d == discover)
        assert(i == init)
      }
    }

  test("a registered extension is declared in server/discover and in the initialize result") {
    val ext = McpExtension(EchoId, Json.Obj("mimeTypes" -> Json.Arr(Json.Str("text/html"))))
    run(routerOf(extensions = List(ext)).flatMap(capabilities)).map { (d, i) =>
      val expected = """{"extensions":{"com.example/echo":{"mimeTypes":["text/html"]}}}"""
      assert(d == expected)
      assert(i == expected)
    }
  }

  test("declarations sit next to Skills and Tasks; a revision is written as settings.revision") {
    val ext = McpExtension(EchoId, Json.Obj("flag" -> Json.Bool(true))).withRevision("2")
    run(routerOf(everythingOn, List(ext), withTool = true).flatMap(capabilities)).map { (d, i) =>
      val skills = """"io.modelcontextprotocol/skills":{"directoryRead":true}"""
      val mine = """"com.example/echo":{"flag":true,"revision":"2"}"""
      assert(d.contains(s""""extensions":{$skills,$mine,"io.modelcontextprotocol/tasks":{}}"""), d)
      assert(i.contains(s""""extensions":{$skills,$mine}"""), i)
    }
  }

  // --- dispatch -------------------------------------------------------------------------------

  test("a method is served on 2026-07-28 with the completed result shape") {
    run(
      routerOf(extensions = List(echo))
        .flatMap(modernReply(_, modern(EchoMethod, """"text":"hi",""")))
    ).map { reply =>
      assert(reply.contains(""""text":"hi""""), reply)
      assert(reply.contains(""""resultType":"complete""""), reply)
      assert(reply.contains(""""io.modelcontextprotocol/serverInfo""""), reply)
    }
  }

  test("a method is served on a legacy session with the legacy result shape") {
    run(
      routerOf(extensions = List(echo)).flatMap(
        legacyReplies(_, "{}", legacy(EchoMethod, Some("""{"text":"hi"}""")), legacy(EchoMethod))
      )
    ).map { replies =>
      assert(replies(1) == """{"jsonrpc":"2.0","id":8,"result":{"text":"hi","enabled":false}}""")
      // `params` absent: decoded as `{}`.
      assert(replies(2).contains(""""text":"(none)""""), replies(2))
    }
  }

  test("the method is -32601 on both paths when the extension is not registered") {
    run(
      for
        router <- routerOf()
        modernMiss <- modernReply(router, modern(EchoMethod, """"text":"hi","""))
        legacyMiss <- legacyReplies(router, "{}", legacy(EchoMethod, Some("""{"text":"hi"}""")))
      yield (modernMiss, legacyMiss(1))
    ).map { (modernMiss, legacyMiss) =>
      assert(modernMiss.contains("-32601"), modernMiss)
      assert(legacyMiss.contains("-32601"), legacyMiss)
    }
  }

  test("params that do not decode are -32602, and a handler's McpError is sent as it is") {
    val failing = McpExtension("com.example/fail").method("com.example/fail") {
      (_: ExtEchoParams, _: McpContext) =>
        ZIO.fail(McpError(-32050, "no such thing")): ZIO[Any, Throwable, ExtEchoResult]
    }
    run(
      for
        router <- routerOf(extensions = List(echo, failing))
        bad <- modernReply(router, modern(EchoMethod, """"text":5,"""))
        failed <- modernReply(router, modern("com.example/fail"))
      yield (bad, failed)
    ).map { (bad, failed) =>
      assert(bad.contains("-32602"), bad)
      assert(failed.contains(""""code":-32050,"message":"no such thing""""), failed)
    }
  }

  // --- the client capability gate ---------------------------------------------------------------

  test("required and undeclared on 2026-07-28 is -32021 naming the extension; declared is served") {
    run(
      for
        router <- routerOf(extensions = List(requiredEcho))
        refused <- modernReply(router, modern(EchoMethod, """"text":"hi","""))
        // The gate is first: params that would not decode get the same answer.
        refusedBad <- modernReply(router, modern(EchoMethod, """"text":5,"""))
        served <- modernReply(router, modern(EchoMethod, """"text":"hi",""", declaring(EchoId)))
      yield (refused, refusedBad, served)
    ).map { (refused, refusedBad, served) =>
      val data = """"data":{"requiredCapabilities":{"extensions":{"com.example/echo":{}}}}"""
      assert(refused.contains(""""code":-32021"""), refused)
      assert(refused.contains(data), refused)
      assert(refusedBad.contains(""""code":-32021"""), refusedBad)
      assert(served.contains(""""text":"hi","enabled":true"""), served)
    }
  }

  test("an extension that does not require the client is served without the declaration") {
    run(
      routerOf(extensions = List(echo))
        .flatMap(modernReply(_, modern(EchoMethod, """"text":"hi",""")))
    ).map(reply => assert(reply.contains(""""text":"hi","enabled":false"""), reply))
  }

  test("a legacy session is not gated; enabledFor reads its negotiated capabilities") {
    run(
      for
        router <- routerOf(extensions = List(requiredEcho))
        undeclared <- legacyReplies(router, "{}", legacy(EchoMethod, Some("""{"text":"a"}""")))
        declared <- legacyReplies(
          router,
          declaring(EchoId),
          legacy(EchoMethod, Some("""{"text":"b"}"""))
        )
      yield (undeclared(1), declared(1))
    ).map { (undeclared, declared) =>
      assert(undeclared.contains(""""text":"a","enabled":false"""), undeclared)
      assert(declared.contains(""""text":"b","enabled":true"""), declared)
    }
  }

  // --- SEP-3392 revisions -------------------------------------------------------------------------

  test("a client that declares another revision, or none, has not declared a revisioned extension") {
    val ext = echoExtension(McpExtension(EchoId).withRevision("2").requiringClient)
    def call(settings: String) =
      routerOf(extensions = List(ext))
        .flatMap(modernReply(_, modern(EchoMethod, "", declaring(EchoId, settings))))
    run(
      ZIO.foreach(List("""{"revision":"2"}""", """{"revision":"1"}""", "{}", """{"revision":2}"""))(
        call
      )
    ).map {
      case List(same, other, absent, notAString) =>
        assert(same.contains(""""enabled":true"""), same)
        for refused <- List(other, absent, notAString) do
          assert(refused.contains(""""code":-32021"""), refused)
          assert(
            refused.contains(""""extensions":{"com.example/echo":{"revision":"2"}}"""),
            refused
          )
        succeed
      case other => fail(s"unexpected replies: $other")
    }
  }

  test("a client that declares a revision has not declared an extension that has none") {
    def call(settings: String) =
      routerOf(extensions = List(requiredEcho))
        .flatMap(modernReply(_, modern(EchoMethod, "", declaring(EchoId, settings))))
    run(call("""{"revision":"1"}""").zip(call("""{"other":1}"""))).map { (revisioned, plain) =>
      assert(revisioned.contains(""""code":-32021"""), revisioned)
      assert(plain.contains(""""enabled":true"""), plain)
    }
  }

  // --- McpContext.clientExtension ---------------------------------------------------------------

  private val probeCall = """"name":"probe","arguments":{"id":"com.example/ui"},"""
  private val uiSettings = """{"mimeTypes":["text/html"]}"""

  test("a tool reads the client's extension settings on 2026-07-28") {
    run(
      for
        router <- routerOf(withTool = true)
        declared <- modernReply(
          router,
          modern("tools/call", probeCall, declaring("com.example/ui", uiSettings))
        )
        undeclared <- modernReply(router, modern("tools/call", probeCall))
      yield (declared, undeclared)
    ).map { (declared, undeclared) =>
      assert(declared.contains("""{\"mimeTypes\":[\"text/html\"]}|true"""), declared)
      assert(undeclared.contains("absent|false"), undeclared)
    }
  }

  test("a tool reads the client's extension settings on a legacy session") {
    val call = legacy("tools/call", Some(s"{${probeCall.stripSuffix(",")}}"))
    run(
      for
        router <- routerOf(withTool = true)
        declared <- legacyReplies(router, declaring("com.example/ui", uiSettings), call)
        undeclared <- legacyReplies(router, "{}", call)
      yield (declared(1), undeclared(1))
    ).map { (declared, undeclared) =>
      assert(declared.contains("""{\"mimeTypes\":[\"text/html\"]}|true"""), declared)
      assert(undeclared.contains("absent|false"), undeclared)
    }
  }

  // --- registration -----------------------------------------------------------------------------

  private def refusal(extensions: McpExtension[Any]*): Future[String] =
    val server = McpServer("Refusals", "0.1.0")
    run(
      ZIO
        .foreachDiscard(extensions)(server.extension(_))
        .flip
        .orElseFail(new AssertionError("the registration was accepted"))
        .map {
          case e: IllegalArgumentException => e.getMessage
          case other => s"unexpected failure: $other"
        }
    )

  private def withMethod(id: String, method: String): McpExtension[Any] =
    McpExtension(id).method(method) { (p: ExtEchoParams, _: McpContext) =>
      ZIO.succeed(ExtEchoResult(p.text.getOrElse(""), enabled = false))
    }

  test("registering refuses a duplicate identifier") {
    refusal(echo, McpExtension(EchoId)).map(m => assert(m.contains("already registered"), m))
  }

  test("registering refuses a method another extension has") {
    refusal(echo, withMethod("com.example/other", EchoMethod)).map { m =>
      assert(m.contains("belongs to extension 'com.example/echo'"), m)
    }
  }

  test("registering refuses a built-in method, wired on this server or not") {
    val builtins = List("tools/list", "tasks/get", "skills/list", "server/discover", "ping")
    Future
      .traverse(builtins)(method => refusal(withMethod("com.example/shadow", method)))
      .map(messages => assert(messages.forall(_.contains("is a built-in MCP method")), messages))
  }

  test("registering refuses the identifiers of the built-in Tasks and Skills extensions") {
    val ids = List("io.modelcontextprotocol/tasks", "io.modelcontextprotocol/skills")
    Future
      .traverse(ids)(id => refusal(McpExtension(id)))
      .map(messages => assert(messages.forall(_.contains("built into fast-mcp-scala")), messages))
  }

  test("a refused registration leaves the server as it was") {
    val server = McpServer("Kept", "0.1.0")
    run(
      for
        _ <- server.extension(echo)
        _ <- server.extension(withMethod("com.example/other", EchoMethod)).ignore
        router <- server.buildRouter
        caps <- capabilities(router)
      yield caps._1
    ).map(d => assert(d == """{"extensions":{"com.example/echo":{}}}"""))
  }

  test("identifiers are vendor-prefix/name; the io.modelcontextprotocol prefix is allowed") {
    val valid = List("com.example/echo", "io.modelcontextprotocol/apps", "a/b", "x-y.z9/n_a.m-e")
    val invalid = List(
      "",
      "echo",
      "/echo",
      "com.example/",
      "com..example/echo",
      "9com/echo",
      "com.example-/echo",
      "com.example/-echo",
      "com.example/echo/more",
      "com.example/ec ho",
      "com_example/echo"
    )
    assert(valid.forall(id => McpExtension.validateId(id).isRight))
    assert(invalid.forall(id => McpExtension.validateId(id).isLeft))
    assert(invalid.forall(id => Try(McpExtension(id)).isFailure))
    assert(McpExtension("io.modelcontextprotocol/apps").id == "io.modelcontextprotocol/apps")
  }

  test("a value refuses a bad method name, a repeated method and a revision inside settings") {
    val bad = List("", "has space", "notifications/x", "rpc.discover", "caf\u00e9")
    assert(bad.forall(name => Try(withMethod("com.example/x", name)).isFailure))
    assert(Try(withMethod(EchoId, "m").method("m") { (p: ExtEchoParams, _: McpContext) =>
      ZIO.succeed(p)
    }).isFailure)
    assert(Try(McpExtension(EchoId, Json.Obj("revision" -> Json.Str("1")))).isFailure)
    assert(Try(McpExtension(EchoId).withRevision("")).isFailure)
    val built = McpExtension(EchoId).withRevision("3").requiringClient
    assert(built.declaration.toJson == """{"revision":"3"}""" && built.clientRequired)
    assert(echo.methodNames == List(EchoMethod) && echo.declaration.toJson == "{}")
  }

  // --- McpServerApp -----------------------------------------------------------------------------

  test("McpServerApp.extensions registers through the same path") {
    run(
      for
        core <- ExtensionApp.buildCore
        server <- core match
          case s: McpServer[Any] @unchecked => ZIO.succeed(s)
          case other => ZIO.fail(new AssertionError(s"unexpected core: $other"))
        router <- server.buildRouter
        caps <- capabilities(router)
        reply <- modernReply(router, modern("com.example/app/ping"))
      yield (caps._1, reply)
    ).map { (caps, reply) =>
      assert(caps == """{"extensions":{"com.example/app":{}}}""")
      assert(reply.contains(""""text":"pong""""), reply)
    }
  }
