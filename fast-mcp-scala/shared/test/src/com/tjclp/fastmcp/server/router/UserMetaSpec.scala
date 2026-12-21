package com.tjclp.fastmcp.server.router

import scala.concurrent.{ExecutionContext, Future}

import downstream.*
import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.server.transport.MessageLoop

/** `_meta` a server author states on a tool, a resource, a resource's contents and a tool result
  * (TJC-7018), on the annotation path and the typed-contract path, as the router writes it. The
  * registrations are in `downstream.UserMetaFixtures`, outside `com.tjclp.fastmcp`, with the root
  * import a user writes. Compiled into the JVM, Scala.js and Scala Native test modules.
  */
class UserMetaSpec extends AsyncFunSuite:

  // See StdioLoggingSpec: ScalaTest's serial context does not run ZIO's completions on Scala.js.
  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def run[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

  private def initFrame(version: String): String =
    s"""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"$version","capabilities":{},"clientInfo":{"name":"t","version":"1.0"}}}"""

  private val modernMeta =
    """"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}"""

  private val settings = McpServerSettings(exposeTemplatesEndpoint = true)

  private def plainRouter: ZIO[Any, Throwable, McpRouter[Any]] =
    val server = McpServer("Meta", "0.1.0", settings)
    ZIO.attempt(server.scanAnnotations[MetaPlainAnnotated.type]) *>
      MetaPlainContracts.register(server) *> server.buildRouter

  private def metaServer: ZIO[Any, Throwable, McpServer[Any]] =
    val server = McpServer("Meta", "0.1.0", settings)
    (ZIO.attempt(server.scanAnnotations[MetaAnnotated.type]) *> MetaContracts.register(server))
      .as(server)

  private def metaRouter: ZIO[Any, Throwable, McpRouter[Any]] = metaServer.flatMap(_.buildRouter)

  /** One request on a fresh legacy session that negotiated `version`: the reply frame. */
  private def legacy(
      r: McpRouter[Any],
      version: String,
      method: String,
      params: String
  ): ZIO[Any, Throwable, String] =
    for
      session <- Session.make(s"meta-$version-$method")
      _ <- MessageLoop.handleFrame(r, session, initFrame(version))
      reply <- MessageLoop.handleFrame(
        r,
        session,
        s"""{"jsonrpc":"2.0","id":2,"method":"$method","params":{$params}}"""
      )
    yield reply.getOrElse("")

  /** One 2026-07-28 request: the reply frame. */
  private def modern(r: McpRouter[Any], method: String, params: String): ZIO[Any, Throwable, String] =
    val own = if params.isEmpty then "" else params + ","
    for
      session <- Session.make(s"meta-modern-$method")
      reply <- MessageLoop.handleFrame(
        r,
        session,
        s"""{"jsonrpc":"2.0","id":3,"method":"$method","params":{$own$modernMeta}}"""
      )
    yield reply.getOrElse("")

  private def json(text: String): Json =
    text.fromJson[Json].fold(error => fail(s"not JSON <$text>: $error"), identity)

  private def at(node: Json, path: String*): Json =
    path.foldLeft(node)((n, key) => n.asObject.flatMap(_.get(key)).getOrElse(Json.Null))

  private def result(reply: String): Json = at(json(reply), "result")

  /** The entry of the array `list` of a result whose `key` is `value`. */
  private def entry(reply: String, list: String, key: String, value: String): Json =
    at(result(reply), list).asArray
      .flatMap(_.find(item => at(item, key) == Json.Str(value)))
      .getOrElse(fail(s"no $list entry with $key=$value in $reply"))

  /** A JSON object as a map, so that member order does not matter. */
  private def members(node: Json): Map[String, Json] =
    node.asObject.map(_.fields.toMap).getOrElse(fail(s"not an object: $node"))

  /** `node` with the members of every object sorted: equal for equal JSON values. */
  private def canonical(node: Json): Json = node match
    case Json.Obj(fields) => Json.Obj(fields.sortBy(_._1).map((k, v) => k -> canonical(v)))
    case Json.Arr(elements) => Json.Arr(elements.map(canonical))
    case other => other

  private def meta(text: String): Map[String, Json] = members(json(text))

  private val ownerMeta = meta(MetaAnnotated.Owner)
  private val serverInfoKey = "io.modelcontextprotocol/serverInfo"

  // ---- tools/list ----

  test("a 2026-07-28 tools/list carries the tool's _meta, on both paths") {
    run(metaRouter.flatMap(modern(_, "tools/list", ""))).map { reply =>
      def toolMeta(name: String) = at(entry(reply, "tools", "name", name), "_meta")
      assert(members(toolMeta("meta_annotated")) == ownerMeta)
      assert(members(toolMeta("meta_typed")) == meta("""{"com.example/owner":"typed"}"""))
      assert(members(toolMeta("meta_typed_env")) == meta("""{"com.example/owner":"env"}"""))
      // A tool that states none has no `_meta` member at all.
      assert(!members(entry(reply, "tools", "name", "meta_result")).contains("_meta"))
      assert(!members(entry(reply, "tools", "name", "meta_typed_result")).contains("_meta"))
    }
  }

  test("an empty meta map is written as an empty _meta object") {
    run(metaRouter.flatMap(modern(_, "tools/list", ""))).map { reply =>
      assert(at(entry(reply, "tools", "name", "meta_typed_empty"), "_meta") == Json.Obj())
    }
  }

  test("a 2025-03-26 session gets no Tool._meta; 2025-06-18 and 2025-11-25 sessions do") {
    run(
      for
        r <- metaRouter
        old <- legacy(r, "2025-03-26", "tools/list", "")
        june <- legacy(r, "2025-06-18", "tools/list", "")
        november <- legacy(r, "2025-11-25", "tools/list", "")
      yield (old, june, november)
    ).map { (old, june, november) =>
      val oldTools = at(result(old), "tools").asArray.map(_.toList).getOrElse(Nil)
      assert(oldTools.map(at(_, "name")).contains(Json.Str("meta_annotated")))
      assert(oldTools.forall(tool => !members(tool).contains("_meta")), old)
      assert(!old.contains("com.example/owner"), old)
      for reply <- List(june, november) do
        assert(members(at(entry(reply, "tools", "name", "meta_annotated"), "_meta")) == ownerMeta)
        assert(
          members(at(entry(reply, "tools", "name", "meta_typed"), "_meta")) ==
            meta("""{"com.example/owner":"typed"}""")
        )
      succeed
    }
  }

  // ---- resources/list, resources/templates/list ----

  private val listMeta = List(
    ("resources/list", "resources", "uri", "meta://static", """{"com.example/kind":"static"}"""),
    ("resources/list", "resources", "uri", "meta://positional", """{"p":1}"""),
    ("resources/list", "resources", "uri", "metac://static", """{"com.example/kind":"static"}"""),
    (
      "resources/list",
      "resources",
      "uri",
      "metac://env-static",
      """{"com.example/kind":"env-static"}"""
    ),
    (
      "resources/templates/list",
      "resourceTemplates",
      "uriTemplate",
      "meta://items/{id}",
      """{"com.example/kind":"template"}"""
    ),
    (
      "resources/templates/list",
      "resourceTemplates",
      "uriTemplate",
      "metac://items/{id}",
      """{"com.example/kind":"template"}"""
    ),
    (
      "resources/templates/list",
      "resourceTemplates",
      "uriTemplate",
      "metac://blobs/{id}",
      """{"com.example/kind":"env-template"}"""
    )
  )

  test("resources/list and resources/templates/list carry each entry's _meta, on both paths") {
    run(
      for
        r <- metaRouter
        replies <- ZIO.foreach(List("resources/list", "resources/templates/list")) { method =>
          legacy(r, "2025-11-25", method, "").zip(modern(r, method, "")).map(method -> _)
        }
      yield replies.toMap
    ).map { replies =>
      for (method, list, key, uri, expected) <- listMeta do
        val (old, current) = replies(method)
        for reply <- List(old, current) do
          assert(members(at(entry(reply, list, key, uri), "_meta")) == meta(expected), s"$uri: $reply")
      // `contentsMeta` alone puts nothing on the list entry.
      val (old, _) = replies("resources/list")
      assert(!members(entry(old, "resources", "uri", "meta://bytes")).contains("_meta"))
      assert(!old.contains("com.example/csp"), old)
    }
  }

  // ---- resources/read ----

  private val reads = List(
    // uri, body member, body, contents `_meta`
    ("meta://static", "text", "meta text", """{"com.example/csp":"strict"}"""),
    ("meta://bytes", "blob", "AQID", """{"com.example/csp":"bytes"}"""),
    ("meta://items/7", "text", "meta item 7", """{"com.example/csp":"item"}"""),
    ("meta://positional", "text", "positional", """{"c":2}"""),
    ("metac://static", "text", "typed meta text", """{"com.example/csp":"strict"}"""),
    ("metac://env-static", "blob", "BAU=", """{"com.example/csp":"env-bytes"}"""),
    ("metac://items/7", "text", "typed meta item 7", """{"com.example/csp":"item"}"""),
    ("metac://blobs/7", "blob", "Nw==", """{"com.example/csp":"blob"}""")
  )

  test("resources/read puts contentsMeta on the contents item: static and templated, text and binary") {
    run(
      for
        r <- metaRouter
        replies <- ZIO.foreach(reads) { (uri, _, _, _) =>
          val params = s""""uri":"$uri""""
          legacy(r, "2025-11-25", "resources/read", params)
            .zip(modern(r, "resources/read", params))
            .map(uri -> _)
        }
      yield replies.toMap
    ).map { replies =>
      for (uri, member, body, expected) <- reads do
        val (old, current) = replies(uri)
        for reply <- List(old, current) do
          val item = entry(reply, "contents", "uri", uri)
          assert(at(item, member) == Json.Str(body), reply)
          assert(members(at(item, "_meta")) == meta(expected), reply)
        // The item's `_meta` is not the result's: a legacy result has none, a 2026-07-28 result
        // has the server's own.
        assert(!members(result(old)).contains("_meta"), old)
        assert(members(at(result(current), "_meta")).keySet == Set(serverInfoKey), current)
      succeed
    }
  }

  // ---- tools/call ----

  test("a tool result's meta is the CallToolResult _meta: annotated method and typed contract") {
    val calls = List(
      ("meta_result", "result:x", """{"com.example/trace":"x"}"""),
      ("meta_typed_result", "built:x", """{"com.example/trace":"x"}""")
    )
    run(
      for
        r <- metaRouter
        replies <- ZIO.foreach(calls) { (name, _, _) =>
          val params = s""""name":"$name","arguments":{"q":"x"}"""
          legacy(r, "2025-11-25", "tools/call", params)
            .zip(modern(r, "tools/call", params))
            .map(name -> _)
        }
      yield replies.toMap
    ).map { replies =>
      for (name, text, expected) <- calls do
        val (old, current) = replies(name)
        for reply <- List(old, current) do
          assert(at(result(reply), "isError") == Json.Bool(false), reply)
          assert(reply.contains(s""""text":"$text""""), reply)
          // No `outputSchema`, so no `structuredContent`: the existing rule.
          assert(!members(result(reply)).contains("structuredContent"), reply)
        assert(members(at(result(old), "_meta")) == meta(expected), old)
        // On 2026-07-28 the server's own `_meta` member joins the tool's.
        val currentMeta = members(at(result(current), "_meta"))
        assert(currentMeta - serverInfoKey == meta(expected), current)
        assert(currentMeta.contains(serverInfoKey), current)
      succeed
    }
  }

  test("withOutputSchemaOf: result _meta and an outputSchema of the payload, which structuredContent matches") {
    val params = """"name":"meta_typed_schema","arguments":{"q":"x"}"""
    run(
      for
        r <- metaRouter
        listed <- modern(r, "tools/list", "")
        called <- modern(r, "tools/call", params)
      yield (listed, called)
    ).map { (listed, called) =>
      val schema = at(entry(listed, "tools", "name", "meta_typed_schema"), "outputSchema")
      // The payload's schema, not the wrapper's (`content` / `structured` / `meta`).
      assert(members(at(schema, "properties")).keySet == Set("q"), schema.toJson)
      assert(at(result(called), "structuredContent") == Json.Obj("q" -> Json.Str("x")))
      assert(members(at(result(called), "_meta")).get("com.example/trace") == Some(Json.Str("x")))
    }
  }

  test("resources/read goes through an overridden ResourceManager.readResourceWithMime") {
    val manager = new com.tjclp.fastmcp.server.manager.ResourceManager[Any]:
      override def readResourceWithMime(uri: String, context: Option[McpContext]) =
        super.readResourceWithMime(uri, context).map((mime, _) => (mime, "overridden"))
    val server = McpServer("Meta", "0.1.0", settings)
    run(
      for
        _ <- manager.addResource(
          "metao://static",
          () => ZIO.succeed("original"),
          ResourceDefinition(
            uri = "metao://static",
            name = Some("o"),
            description = None,
            contentsMeta = Some(Map("com.example/csp" -> Json.Str("strict")))
          )
        )
        router = RouterBuilder.build[Any](
          serverInfo = core.wire.Implementation(name = "Meta", version = "0.1.0"),
          instructions = None,
          toolManager = server.toolManager,
          promptManager = server.promptManager,
          resourceManager = manager,
          settings = settings
        )
        reply <- modern(router, "resources/read", """"uri":"metao://static"""")
      yield reply
    ).map { reply =>
      assert(reply.contains(""""text":"overridden""""), reply)
      assert(reply.contains("com.example/csp"), reply)
    }
  }

  test("McpTool[In, StructuredToolResult] passes the handler's result through: content, structured, meta") {
    run(
      for
        server <- metaServer
        out <- server.toolManager.callTool("meta_typed_result", Map("q" -> Json.Str("x")), None)
        plain <- server.toolManager.callTool("meta_typed", Map("q" -> Json.Str("x")), None)
      yield (out, plain)
    ).map { (out, plain) =>
      assert(out == MetaContracts.built("x"))
      assert(MetaContracts.built("x").structured.isDefined && MetaContracts.built("x").meta.isDefined)
      plain match
        case core.StructuredToolResult(content, _, None) =>
          assert(content == List(TextContent("typed:x")))
        case other => fail(s"unexpected result: $other")
    }
  }

  test("the tool, resource and result of a registration with meta are otherwise unchanged") {
    run(
      for
        r <- metaRouter
        tools <- legacy(r, "2025-11-25", "tools/list", "")
        called <- legacy(r, "2025-11-25", "tools/call", """"name":"meta_annotated","arguments":{"q":"x"}""")
      yield (tools, called)
    ).map { (tools, called) =>
      assert(
        canonical(entry(tools, "tools", "name", "meta_annotated")) == canonical(
          json(
            """{"name":"meta_annotated","inputSchema":{"type":"object","properties":{"q":{"type":"string"}},"required":["q"]},"description":"With meta","_meta":{"com.example/owner":"search","nested":{"n":[1,true,null]}}}"""
          )
        )
      )
      // The tool's `_meta` is not its results'.
      assert(
        called == """{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"annotated:x"}],"isError":false}}"""
      )
    }
  }

  // ---- absent meta: the wire is what it was before the fields existed ----
  // The legacy frames are the bytes 1.2.0 writes for these registrations, captured before the
  // change. A 2026-07-28 result is the same members plus the era's own (`resultType`, `ttlMs`,
  // `cacheScope`, the server's `_meta`), compared as JSON values.

  private val plainTools =
    """[{"name":"plain_annotated","inputSchema":{"type":"object","properties":{"q":{"type":"string"}},"required":["q"]},"description":"No meta"},{"name":"plain_typed","inputSchema":{"type":"object","properties":{"q":{"type":"string"}},"required":["q"]},"description":"No meta"}]"""

  private val plainResources =
    """[{"uri":"plain://bytes","name":"staticBytes","mimeType":"application/octet-stream"},{"uri":"plain://static","name":"plain-static"},{"uri":"plainc://static","name":"plainc-static","mimeType":"text/plain"}]"""

  private val plainTemplates =
    """[{"uriTemplate":"plain://items/{id}","name":"plain-item"},{"uriTemplate":"plainc://items/{id}","name":"plainc-item","mimeType":"text/plain"}]"""

  private val listEra = """"ttlMs":0,"cacheScope":"private","""
  private val modernEra =
    """"resultType":"complete","_meta":{"io.modelcontextprotocol/serverInfo":{"name":"Meta","version":"0.1.0"}}"""

  /** method, params, the result's members as 1.2.0 writes them, whether the result is cacheable. */
  private val pinned = List(
    ("tools/list", "", s""""tools":$plainTools""", true),
    ("resources/list", "", s""""resources":$plainResources""", true),
    ("resources/templates/list", "", s""""resourceTemplates":$plainTemplates""", true),
    (
      "resources/read",
      """"uri":"plain://static"""",
      """"contents":[{"uri":"plain://static","text":"plain text"}]""",
      true
    ),
    (
      "resources/read",
      """"uri":"plain://bytes"""",
      """"contents":[{"uri":"plain://bytes","blob":"AQID","mimeType":"application/octet-stream"}]""",
      true
    ),
    (
      "resources/read",
      """"uri":"plain://items/7"""",
      """"contents":[{"uri":"plain://items/7","text":"plain item 7"}]""",
      true
    ),
    (
      "resources/read",
      """"uri":"plainc://static"""",
      """"contents":[{"uri":"plainc://static","text":"typed text","mimeType":"text/plain"}]""",
      true
    ),
    (
      "resources/read",
      """"uri":"plainc://items/7"""",
      """"contents":[{"uri":"plainc://items/7","text":"typed item 7","mimeType":"text/plain"}]""",
      true
    ),
    (
      "tools/call",
      """"name":"plain_annotated","arguments":{"q":"x"}""",
      """"content":[{"type":"text","text":"plain:x"}],"isError":false""",
      false
    ),
    (
      "tools/call",
      """"name":"plain_typed","arguments":{"q":"x"}""",
      """"content":[{"type":"text","text":"typed:x"}],"isError":false""",
      false
    )
  )

  test("without meta every legacy frame is byte-identical to 1.2.0") {
    run(
      for
        r <- plainRouter
        replies <- ZIO.foreach(pinned)((method, params, _, _) => legacy(r, "2025-11-25", method, params))
      yield replies
    ).map { replies =>
      for ((method, params, body, _), reply) <- pinned.zip(replies) do
        assert(reply == s"""{"jsonrpc":"2.0","id":2,"result":{$body}}""", s"$method $params")
      succeed
    }
  }

  test("without meta every 2026-07-28 result is the JSON value 1.2.0 writes") {
    run(
      for
        r <- plainRouter
        replies <- ZIO.foreach(pinned)((method, params, _, _) => modern(r, method, params))
      yield replies
    ).map { replies =>
      for ((method, params, body, cacheable), reply) <- pinned.zip(replies) do
        val era = if cacheable then listEra + modernEra else modernEra
        assert(
          canonical(json(reply)) ==
            canonical(json(s"""{"jsonrpc":"2.0","id":3,"result":{$body,$era}}""")),
          s"$method $params: $reply"
        )
        assert(!reply.contains("null"), reply)
      succeed
    }
  }
