package com.tjclp.fastmcp.server.router

import scala.concurrent.{ExecutionContext, Future}

import downstream.*
import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.server.transport.MessageLoop

/** MCP Apps (`io.modelcontextprotocol/ui`, SEP-1865, stable 2026-01-26) as the router writes it:
  * the UI resource, the tool's `_meta.ui`, the declaration, the client accessor, and the three
  * rules of the registration API (merge order, the reference check, the reserved identifier). The
  * registrations are in `downstream.AppsFixtures`, written with the root import. Requirement
  * numbers refer to `docs/apps-conformance.md`. Compiled into the JVM, Scala.js and Scala Native
  * test modules.
  */
class McpAppsSpec extends AsyncFunSuite:

  // See StdioLoggingSpec: ScalaTest's serial context does not run ZIO's completions on Scala.js.
  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def run[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

  import AppsContracts.*

  private val UiId = "io.modelcontextprotocol/ui"
  private val Mime = "text/html;profile=mcp-app"
  private val declaringUi = s"""{"extensions":{"$UiId":{"mimeTypes":["$Mime"]}}}"""

  private def initFrame(version: String, capabilities: String): String =
    s"""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"$version","capabilities":$capabilities,"clientInfo":{"name":"t","version":"1.0"}}}"""

  /** One request on a fresh legacy session: the replies to `initialize` and to the request. */
  private def legacy(
      r: McpRouter[Any],
      method: String,
      params: String = "",
      capabilities: String = "{}",
      version: String = "2025-11-25"
  ): ZIO[Any, Throwable, (String, String)] =
    for
      session <- Session.make(s"apps-$version-$method")
      init <- MessageLoop.handleFrame(r, session, initFrame(version, capabilities))
      reply <- MessageLoop.handleFrame(
        r,
        session,
        s"""{"jsonrpc":"2.0","id":2,"method":"$method","params":{$params}}"""
      )
    yield (init.getOrElse(""), reply.getOrElse(""))

  /** One 2026-07-28 request: the reply frame. */
  private def modern(
      r: McpRouter[Any],
      method: String,
      params: String = "",
      capabilities: String = "{}"
  ): ZIO[Any, Throwable, String] =
    val own = if params.isEmpty then "" else params + ","
    Session
      .make(s"apps-modern-$method")
      .flatMap(
        MessageLoop.handleFrame(
          r,
          _,
          s"""{"jsonrpc":"2.0","id":3,"method":"$method","params":{$own"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":$capabilities}}}"""
        )
      )
      .map(_.getOrElse(""))

  private def json(text: String): Json =
    text.fromJson[Json].fold(error => fail(s"not JSON <$text>: $error"), identity)

  private def at(node: Json, path: String*): Json =
    path.foldLeft(node)((n, key) => n.asObject.flatMap(_.get(key)).getOrElse(Json.Null))

  private def entry(reply: String, list: String, key: String, value: String): Json =
    at(json(reply), "result", list).asArray
      .flatMap(_.find(item => at(item, key) == Json.Str(value)))
      .getOrElse(fail(s"no $list entry with $key=$value in $reply"))

  private def entries(reply: String, list: String, key: String): List[Json] =
    at(json(reply), "result", list).asArray.map(_.toList.map(at(_, key))).getOrElse(Nil)

  /** `node` with the members of every object sorted: equal for equal JSON values. */
  private def canonical(node: Json): Json = node match
    case Json.Obj(fields) => Json.Obj(fields.sortBy(_._1).map((k, v) => k -> canonical(v)))
    case Json.Arr(elements) => Json.Arr(elements.map(canonical))
    case other => other

  private def same(actual: Json, expected: String) =
    assert(canonical(actual) == canonical(json(expected)), actual.toJson)

  private def uiServer: ZIO[Any, Throwable, McpServer[Any]] =
    val server = McpServer("Apps", "0.1.0")
    (server.resource(dashboard) *> server.resource(bare) *> server.tool(weather) *>
      server.tool(refresh) *> server.tool(probe) *>
      ZIO.attempt(server.scanAnnotations[AppsAnnotated.type])).as(server)

  private def uiRouter: ZIO[Any, Throwable, McpRouter[Any]] = uiServer.flatMap(_.buildRouter)

  private val dashboardUi =
    """{"csp":{"connectDomains":["https://api.example.com","wss://live.example.com"],"resourceDomains":["https://cdn.example.com"]},"permissions":{"microphone":{},"clipboardWrite":{}},"domain":"weather.example-host.com","prefersBorder":true}"""

  // ---- the UI resource (R1 - R6) ----

  test("R1-R3: resources/list declares the ui:// resource with the MCP Apps MIME type") {
    run(uiRouter.flatMap(r => modern(r, "resources/list").zip(legacy(r, "resources/list")))).map {
      case (modernReply, (_, legacyReply)) =>
        for reply <- List(modernReply, legacyReply) do
          same(
            entry(reply, "resources", "uri", DashboardUri),
            s"""{"uri":"$DashboardUri","name":"weather_dashboard","description":"Interactive weather dashboard","mimeType":"$Mime"}"""
          )
          // The MIME type as it is on the wire, parameter included.
          assert(reply.contains(""""mimeType":"text/html;profile=mcp-app""""), reply)
        succeed
    }
  }

  test("R4-R5: resources/read returns the HTML as text with _meta.ui on the contents item") {
    val params = s""""uri":"$DashboardUri""""
    run(
      uiRouter.flatMap(r =>
        modern(r, "resources/read", params).zip(legacy(r, "resources/read", params))
      )
    ).map { case (modernReply, (_, legacyReply)) =>
      for reply <- List(modernReply, legacyReply) do
        val contents = at(json(reply), "result", "contents").asArray.map(_.toList).getOrElse(Nil)
        assert(contents.size == 1, reply)
        same(
          contents.head,
          s"""{"uri":"$DashboardUri","mimeType":"$Mime","text":${Html.toJson},"_meta":{"ui":$dashboardUi}}"""
        )
      succeed
    }
  }

  test("R5: the members of _meta.ui are written in the specification's order, unset ones left out") {
    assert(dashboard.definition.contentsMeta.map(_("ui").toJson).contains(dashboardUi))
    val csp = McpUiResourceCsp(frameDomains = List("https://f"), baseUriDomains = List("https://b"))
    assert(csp.toJson.toJson == """{"frameDomains":["https://f"],"baseUriDomains":["https://b"]}""")
    val all = McpUiResourcePermissions(true, true, true, true).toJson.toJson
    assert(all == """{"camera":{},"microphone":{},"geolocation":{},"clipboardWrite":{}}""")
    assert(McpUiResourceMeta(prefersBorder = Some(false)).toJson.toJson == """{"prefersBorder":false}""")
    assert(McpUiResourceMeta(csp = Some(McpUiResourceCsp())).toJson.toJson == """{"csp":{}}""")
  }

  test("R5: a UI resource that states no metadata has no _meta, and bytes are sent as blob") {
    val bytes = McpUiResource("ui://weather/bytes", "bytes")(Html.getBytes("UTF-8"))
    val server = McpServer("Apps", "0.1.0")
    run(
      for
        _ <- server.resource(bare) *> server.resource(bytes)
        r <- server.buildRouter
        text <- modern(r, "resources/read", """"uri":"ui://weather/bare"""")
        blob <- modern(r, "resources/read", """"uri":"ui://weather/bytes"""")
      yield (text, blob)
    ).map { (text, blob) =>
      assert(bare.definition.contentsMeta.isEmpty)
      same(
        at(json(text), "result", "contents").asArray.map(_.head).getOrElse(Json.Null),
        s"""{"uri":"ui://weather/bare","mimeType":"$Mime","text":${Html.toJson}}"""
      )
      val item = at(json(blob), "result", "contents").asArray.map(_.head).getOrElse(Json.Null)
      assert(at(item, "mimeType") == Json.Str(Mime), blob)
      assert(at(item, "blob") == Json.Str("PCFET0NUWVBFIGh0bWw+PGh0bWw+PGJvZHk+d2VhdGhlcjwvYm9keT48L2h0bWw+"), blob)
    }
  }

  test("R1: a UI resource URI must use the ui:// scheme") {
    for uri <- List("https://example.com/x", "ui:/x", "ui://", "") do
      assert(intercept[IllegalArgumentException](McpUiResource(uri, "x")).getMessage.contains("ui://"))
      assert(intercept[IllegalArgumentException](McpUiResource.withEnv[Any](uri, "x")).getMessage.contains("ui://"))
      assert(intercept[IllegalArgumentException](weather.withUi(uri)).getMessage.contains("ui://"))
    succeed
  }

  test("R6: an unlisted UI resource is absent from resources/list and still read") {
    val server = McpServer("Apps", "0.1.0")
    run(
      for
        _ <- server.tool(weather) *> server.resource(dashboard.unlisted)
        r <- server.buildRouter
        discover <- modern(r, "server/discover")
        list <- modern(r, "resources/list")
        read <- modern(r, "resources/read", s""""uri":"$DashboardUri"""")
      yield (discover, list, read)
    ).map { (discover, list, read) =>
      // The server still serves resources/read, so it still declares `resources`.
      assert(at(json(discover), "result", "capabilities", "resources") == Json.Obj(), discover)
      assert(at(json(list), "result", "resources") == Json.Arr(), list)
      assert(read.contains(""""prefersBorder":true"""), read)
      assert(dashboard.definition.listed && !dashboard.unlisted.definition.listed)
    }
  }

  // ---- the tool (R7 - R10) ----

  test("R7-R8: tools/list carries _meta.ui; visibility is written only when stated") {
    run(uiRouter.flatMap(r => modern(r, "tools/list").zip(legacy(r, "tools/list")))).map {
      case (modernReply, (_, legacyReply)) =>
        for reply <- List(modernReply, legacyReply) do
          same(
            at(entry(reply, "tools", "name", "get_weather"), "_meta"),
            s"""{"ui":{"resourceUri":"$DashboardUri"}}"""
          )
          same(
            at(entry(reply, "tools", "name", "refresh_dashboard"), "_meta"),
            s"""{"ui":{"resourceUri":"$DashboardUri","visibility":["app"]}}"""
          )
          same(
            at(entry(reply, "tools", "name", "annotated_ui"), "_meta"),
            """{"ui":{"resourceUri":"ui://annotated/view","visibility":["model","app"]}}"""
          )
          // The deprecated flat key is not written.
          assert(!reply.contains("ui/resourceUri"), reply)
        succeed
    }
  }

  test("R8: an app-only tool is still listed and callable: visibility is the host's to enforce") {
    val call = """"name":"refresh_dashboard","arguments":{"location":"Oslo"}"""
    run(uiRouter.flatMap(r => modern(r, "tools/list").zip(modern(r, "tools/call", call)))).map {
      (list, reply) =>
        assert(entries(list, "tools", "name").contains(Json.Str("refresh_dashboard")), list)
        assert(reply.contains("refreshed:Oslo"), reply)
    }
  }

  test("R7: a tool may state a visibility without a resource") {
    val meta = McpUiToolMeta(visibility = Some(List(McpUiVisibility.App, McpUiVisibility.App)))
    assert(meta.toJson.toJson == """{"visibility":["app"]}""")
    assert(refresh.withUi(meta).definition.meta.map(_("ui").toJson).contains("""{"visibility":["app"]}"""))
    val both = McpUiToolMeta(Some("ui://a/b"), Some(List(McpUiVisibility.Model, McpUiVisibility.App)))
    assert(both.toJson.toJson == """{"resourceUri":"ui://a/b","visibility":["model","app"]}""")
  }

  test("a session on a revision without Tool._meta sees the tool without its UI link") {
    run(uiRouter.flatMap(legacy(_, "tools/list", version = "2025-03-26"))).map { (_, reply) =>
      assert(entries(reply, "tools", "name").contains(Json.Str("get_weather")), reply)
      assert(!reply.contains("resourceUri"), reply)
    }
  }

  // ---- trap 1: withUi merges, withMeta / withContentsMeta replace ----

  private def ui(meta: Option[Map[String, Json]]): Option[String] = meta.flatMap(_.get("ui")).map(_.toJson)

  test("tool: withMeta then withUi keeps the meta; withUi then withMeta drops the ui member") {
    val plain = McpTool[WeatherArgs, String](name = "t")(_.location)
    val merged = plain.withMeta(owner).withUi(DashboardUri).definition.meta
    assert(merged.map(_.keySet).contains(Set("com.example/owner", "ui")))
    assert(merged.flatMap(_.get("com.example/owner")).contains(Json.Str("weather")))
    assert(ui(merged).contains(s"""{"resourceUri":"$DashboardUri"}"""))
    // The documented other order: `withMeta` replaces the whole `_meta`.
    assert(plain.withUi(DashboardUri).withMeta(owner).definition.meta.contains(owner))
  }

  test("tool: a second withUi replaces resourceUri and visibility and keeps other ui members") {
    val plain = McpTool[WeatherArgs, String](name = "t")(_.location)
    val twice = plain.withUi(DashboardUri, McpUiVisibility.App).withUi("ui://weather/bare")
    assert(ui(twice.definition.meta).contains("""{"resourceUri":"ui://weather/bare"}"""))
    val foreign = Map("ui" -> json("""{"com.example/x":1,"resourceUri":"ui://old/one"}"""))
    val kept = plain.withMeta(foreign).withUi(DashboardUri, McpUiVisibility.Model)
    assert(
      ui(kept.definition.meta).contains(
        s"""{"com.example/x":1,"resourceUri":"$DashboardUri","visibility":["model"]}"""
      )
    )
    // A `ui` value that is not an object is replaced.
    val odd = plain.withMeta(Map("ui" -> Json.Str("x"))).withUi(DashboardUri)
    assert(ui(odd.definition.meta).contains(s"""{"resourceUri":"$DashboardUri"}"""))
  }

  test("tool: McpTool.WithEnv merges the same way") {
    val env = McpTool[WeatherArgs, String, Any](name = "e")(_.location)
    val merged = env.withMeta(owner).withUi(DashboardUri, McpUiVisibility.Model).definition.meta
    assert(merged.map(_.keySet).contains(Set("com.example/owner", "ui")))
    assert(ui(merged).contains(s"""{"resourceUri":"$DashboardUri","visibility":["model"]}"""))
    assert(env.withUi(DashboardUri).withMeta(owner).definition.meta.contains(owner))
    assert(ui(env.withUi(McpUiToolMeta(Some(DashboardUri))).definition.meta).isDefined)
  }

  private val border = McpUiResourceMeta(prefersBorder = Some(true))

  test("resource: withContentsMeta then withUi keeps the meta; the other order drops ui") {
    val plain = McpStaticResource("ui://m/x", mimeType = Some(Mime))("<html></html>")
    val merged = plain.withContentsMeta(owner).withUi(border).definition.contentsMeta
    assert(merged.map(_.keySet).contains(Set("com.example/owner", "ui")))
    assert(ui(merged).contains("""{"prefersBorder":true}"""))
    assert(plain.withUi(border).withContentsMeta(owner).definition.contentsMeta.contains(owner))
    // The entry's own `_meta` is not touched by either.
    assert(plain.withMeta(owner).withUi(border).definition.meta.contains(owner))
    assert(plain.withUi(border).definition.meta.isEmpty)
    // A second withUi replaces the four members it owns and keeps the others.
    val foreign = Map("ui" -> json("""{"com.example/x":1,"domain":"old","prefersBorder":false}"""))
    val again = plain.withContentsMeta(foreign).withUi(border).definition.contentsMeta
    assert(ui(again).contains("""{"com.example/x":1,"prefersBorder":true}"""))
    // Nothing to state: no `ui` member, and no `_meta` where there was none.
    assert(plain.withUi(McpUiResourceMeta()).definition.contentsMeta.isEmpty)
    assert(plain.withUi(border).withUi(McpUiResourceMeta()).definition.contentsMeta.contains(Map.empty))
  }

  test("resource: McpStaticResource.WithEnv merges the same way, and McpUiResource.withEnv builds one") {
    val env = McpStaticResource.withEnv[Any]("ui://m/env", mimeType = Some(Mime))("<html></html>")
    val merged = env.withContentsMeta(owner).withUi(border).definition.contentsMeta
    assert(merged.map(_.keySet).contains(Set("com.example/owner", "ui")))
    assert(env.withUi(border).withContentsMeta(owner).definition.contentsMeta.contains(owner))
    assert(!env.unlisted.definition.listed)
    val built = McpUiResource.withEnv[Any]("ui://m/built", "built", ui = border).effect(ZIO.succeed(Html))
    assert(built.definition.mimeType.contains(Mime))
    assert(built.definition.name.contains("built"))
    assert(ui(built.definition.contentsMeta).contains("""{"prefersBorder":true}"""))
  }

  // ---- trap 2: the reference check runs when the router is built (R9) ----

  private def failure(server: McpServer[Any]): ZIO[Any, Throwable, String] =
    server.buildRouter.flip
      .orElseFail(new AssertionError("the router was built"))
      .map {
        case e: IllegalArgumentException => e.getMessage
        case other => s"unexpected failure: $other"
      }

  test("R9: a tool registered before its UI resource, and after it, both build") {
    val toolFirst = McpServer("Order", "0.1.0")
    val resourceFirst = McpServer("Order", "0.1.0")
    run(
      for
        _ <- toolFirst.tool(weather) *> toolFirst.resource(dashboard)
        _ <- resourceFirst.resource(dashboard) *> resourceFirst.tool(weather)
        a <- toolFirst.buildRouter.flatMap(modern(_, "tools/list"))
        b <- resourceFirst.buildRouter.flatMap(modern(_, "tools/list"))
      yield (a, b)
    ).map { (a, b) =>
      assert(a == b)
      assert(a.contains(s""""resourceUri":"$DashboardUri""""), a)
    }
  }

  test("R9: McpServerApp registers tools before resources, and builds") {
    run(
      for
        core <- AppsApp.buildCore
        server <- core match
          case s: McpServer[Any] @unchecked => ZIO.succeed(s)
          case other => ZIO.fail(new AssertionError(s"unexpected core: $other"))
        r <- server.buildRouter
        read <- modern(r, "resources/read", s""""uri":"$DashboardUri"""")
      yield read
    ).map(read => assert(read.contains(Mime), read))
  }

  test("R9: a dangling reference fails the build with the tool and the URI named") {
    val typed = McpServer("Dangling", "0.1.0")
    val annotated = McpServer("Dangling", "0.1.0")
    run(
      for
        _ <- typed.tool(weather) *> typed.tool(refresh)
        _ <- ZIO.attempt(annotated.scanAnnotations[AppsDanglingAnnotated.type])
        a <- failure(typed)
        b <- failure(annotated)
        core <- AppsDanglingApp.buildCore
        c <- core match
          case s: McpServer[Any] @unchecked => failure(s)
          case other => ZIO.fail(new AssertionError(s"unexpected core: $other"))
      yield (a, b, c)
    ).map { (a, b, c) =>
      assert(a.contains(s"tool 'get_weather': _meta.ui.resourceUri '$DashboardUri' names no resource"), a)
      assert(a.contains("tool 'refresh_dashboard'"), a)
      assert(b.contains("tool 'dangling_ui': _meta.ui.resourceUri 'ui://nowhere/view' names no resource"), b)
      assert(c.contains("tool 'get_weather'"), c)
    }
  }

  test("R9: registering the missing resource afterwards makes the same server build") {
    val server = McpServer("Late", "0.1.0")
    run(
      for
        _ <- server.tool(weather)
        before <- failure(server)
        _ <- server.resource(dashboard)
        after <- server.buildRouter.flatMap(modern(_, "tools/list"))
      yield (before, after)
    ).map { (before, after) =>
      assert(before.contains("names no resource"), before)
      assert(after.contains("get_weather"), after)
    }
  }

  test("R2, R9: a reference to a resource of another MIME type, scheme or JSON type is refused") {
    val plain = McpTool[WeatherArgs, String](name = "t")(_.location)
    def withRaw(value: String) = plain.withMeta(Map("ui" -> json(s"""{"resourceUri":$value}""")))
    val wrongMime = McpServer("Mime", "0.1.0")
    val wrongScheme = McpServer("Scheme", "0.1.0")
    val wrongType = McpServer("Type", "0.1.0")
    run(
      for
        _ <- wrongMime.resource(McpStaticResource("ui://m/plain")("text")) *>
          wrongMime.tool(withRaw("\"ui://m/plain\""))
        _ <- wrongScheme.resource(McpStaticResource("https://m/x")("text")) *>
          wrongScheme.tool(withRaw("\"https://m/x\""))
        _ <- wrongType.tool(withRaw("7"))
        a <- failure(wrongMime)
        b <- failure(wrongScheme)
        c <- failure(wrongType)
      yield (a, b, c)
    ).map { (a, b, c) =>
      assert(a.contains(s"must have the MIME type $Mime, not text/plain"), a)
      assert(b.contains("must use the ui:// scheme"), b)
      assert(c.contains("must be a string"), c)
    }
  }

  test("R9: a ui:// template that matches the reference satisfies it") {
    val template = McpTemplateResource[UiViewArgs](
      uriPattern = "ui://views/{view}",
      mimeType = Some(Mime),
      arguments = List(ResourceArgument("view", None))
    )(args => s"<html>${args.view}</html>")
    val server = McpServer("Template", "0.1.0")
    val tool = McpTool[WeatherArgs, String](name = "t")(_.location).withUi("ui://views/main")
    run(server.resource(template) *> server.tool(tool) *> server.buildRouter.as(succeed))
  }

  // ---- trap 3: the identifier is reserved; the declaration (R11) ----

  test("the identifier io.modelcontextprotocol/ui cannot be registered as an extension") {
    val server = McpServer("Reserved", "0.1.0")
    run(server.extension(McpExtension(UiId)).flip.orElseFail(new AssertionError("accepted")).map {
      case e: IllegalArgumentException => e.getMessage
      case other => s"unexpected failure: $other"
    }).map(m => assert(m == s"extension '$UiId' is built into fast-mcp-scala and cannot be registered"))
  }

  private def capabilities(r: McpRouter[Any]): ZIO[Any, Throwable, (Json, Json)] =
    modern(r, "server/discover").zip(legacy(r, "ping")).map { case (discover, (init, _)) =>
      (at(json(discover), "result", "capabilities"), at(json(init), "result", "capabilities"))
    }

  test("R11: a server with a UI resource declares the extension on both protocol paths") {
    val resourceOnly = McpServer("Declares", "0.1.0")
    run(
      for
        full <- uiRouter.flatMap(capabilities)
        _ <- resourceOnly.resource(bare)
        only <- resourceOnly.buildRouter.flatMap(capabilities)
      yield (full, only)
    ).map { (full, only) =>
      for caps <- List(full._1, full._2, only._1, only._2) do
        same(at(caps, "extensions"), s"""{"$UiId":{}}""")
      same(only._1, s"""{"extensions":{"$UiId":{}},"resources":{}}""")
    }
  }

  test("R11: the declaration sits next to a registered extension's") {
    val server = McpServer("Both", "0.1.0")
    run(
      server.resource(bare) *> server.extension(McpExtension("com.example/echo")) *>
        server.buildRouter.flatMap(capabilities)
    ).map { (discover, init) =>
      for caps <- List(discover, init) do
        same(at(caps, "extensions"), s"""{"$UiId":{},"com.example/echo":{}}""")
      succeed
    }
  }

  test("a server without UI declares nothing and sends what it always sent") {
    val server = McpServer("Plain", "0.1.0")
    val tool = McpTool[WeatherArgs, String](name = "plain", description = Some("p"))(_.location)
    // A `ui://` resource of another MIME type is an ordinary resource: 1.2.0 served it as such.
    val resource = McpStaticResource("ui://plain/text", name = Some("n"))("text")
    run(
      for
        _ <- server.tool(tool) *> server.resource(resource)
        r <- server.buildRouter
        caps <- capabilities(r)
        discover <- modern(r, "server/discover")
        resources <- modern(r, "resources/list")
        read <- modern(r, "resources/read", """"uri":"ui://plain/text"""")
      yield (caps, discover, resources, read)
    ).map { (caps, discover, resources, read) =>
      same(caps._1, """{"tools":{},"resources":{}}""")
      same(caps._2, """{"tools":{},"resources":{}}""")
      assert(!discover.contains("extensions"), discover)
      assert(
        resources.contains(
          """"resources":[{"uri":"ui://plain/text","name":"n","mimeType":"text/plain"}]"""
        ),
        resources
      )
      assert(
        read.contains(
          """"contents":[{"uri":"ui://plain/text","text":"text","mimeType":"text/plain"}]"""
        ),
        read
      )
    }
  }

  // ---- the client's side (R12 - R13) ----

  private val probeCall = """"name":"ui_probe","arguments":{"location":"x"}"""

  private val clients = List(
    ("declared with the MIME type", declaringUi, s"[$Mime]|true"),
    ("not declared", "{}", "undeclared|false"),
    ("declared with another type only", s"""{"extensions":{"$UiId":{"mimeTypes":["text/uri-list"]}}}""", "[text/uri-list]|false"),
    ("declared without mimeTypes", s"""{"extensions":{"$UiId":{}}}""", "[]|false"),
    ("mimeTypes that is not an array", s"""{"extensions":{"$UiId":{"mimeTypes":"text/html"}}}""", "[]|false"),
    ("entries that are not strings", s"""{"extensions":{"$UiId":{"mimeTypes":[1,"$Mime",null]}}}""", s"[$Mime]|true"),
    // SEP-3392: the stable extension has no revision, so a client that states one is not using it.
    ("declared at an unknown revision", s"""{"extensions":{"$UiId":{"revision":"2","mimeTypes":["$Mime"]}}}""", "undeclared|false")
  )

  for (label, capabilities, expected) <- clients do
    test(s"R12: clientUiMimeTypes / clientSupportsUi, client $label") {
      run(
        uiRouter.flatMap(r =>
          modern(r, "tools/call", probeCall, capabilities)
            .zip(legacy(r, "tools/call", probeCall, capabilities))
        )
      ).map { case (modernReply, (_, legacyReply)) =>
        assert(modernReply.contains(s""""text":"$expected""""), modernReply)
        assert(legacyReply.contains(s""""text":"$expected""""), legacyReply)
      }
    }

  test("R13: a UI tool answers a client without UI support with text, and both with content") {
    val call = """"name":"get_weather","arguments":{"location":"Oslo"}"""
    run(
      uiRouter.flatMap(r =>
        modern(r, "tools/call", call, declaringUi).zip(modern(r, "tools/call", call))
      )
    ).map { (withUi, without) =>
      assert(withUi.contains(""""content":[{"type":"text","text":"view:Oslo"}]"""), withUi)
      assert(without.contains(""""content":[{"type":"text","text":"text:Oslo"}]"""), without)
    }
  }

  test("the constants are the specification's") {
    assert(McpApps.ExtensionId == UiId)
    assert(McpApps.MimeType == Mime)
    assert(McpApps.UriScheme == "ui://")
    assert(McpUiVisibility.values.map(_.wire).toList == List("model", "app"))
  }

case class UiViewArgs(view: String)
