package downstream

import zio.*
import zio.json.ast.Json

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.core.StructuredToolResult

case class MetaArgs(q: String)

/** What `MetaContracts.built` puts in `structured`. */
case class MetaPayload(q: String)
case class MetaItem(id: String)

/** Registrations that state no `_meta`: what they put on the wire is pinned byte for byte by
  * `UserMetaSpec`.
  */
object MetaPlainAnnotated:

  @Tool(name = Some("plain_annotated"), description = Some("No meta"))
  def plain(q: String): String = s"plain:$q"

  @Resource("plain://static", name = Some("plain-static"))
  def staticText(): String = "plain text"

  @Resource("plain://bytes", mimeType = Some("application/octet-stream"))
  def staticBytes(): Array[Byte] = Array[Byte](1, 2, 3)

  @Resource("plain://items/{id}", name = Some("plain-item"))
  def item(id: String): String = s"plain item $id"

object MetaPlainContracts:

  val tool: McpTool[MetaArgs, String] =
    McpTool[MetaArgs, String](name = "plain_typed", description = Some("No meta"))(a =>
      s"typed:${a.q}"
    )

  val static: McpStaticResource =
    McpStaticResource(uri = "plainc://static", name = Some("plainc-static"))("typed text")

  val template: McpTemplateResource[MetaItem] =
    McpTemplateResource[MetaItem](
      uriPattern = "plainc://items/{id}",
      name = Some("plainc-item"),
      arguments = List(ResourceArgument("id", None))
    )(item => s"typed item ${item.id}")

  def register(server: McpServer[Any]): Task[Unit] =
    (server.tool(tool) *> server.resource(static) *> server.resource(template)).unit

/** The annotation path with `_meta`: literals, as `@Param(schema = ...)` takes them. */
object MetaAnnotated:

  final val Owner = """{"com.example/owner": "search", "nested": {"n": [1, true, null]}}"""

  @Tool(name = Some("meta_annotated"), description = Some("With meta"), meta = Some(Owner))
  def tool(q: String): String = s"annotated:$q"

  @Tool(name = Some("meta_result"))
  def result(q: String): StructuredToolResult =
    StructuredToolResult(
      List(TextContent(s"result:$q")),
      None,
      Some(Map("com.example/trace" -> Json.Str(q)))
    )

  @Resource(
    "meta://static",
    meta = Some("""{"com.example/kind": "static"}"""),
    contentsMeta = Some("""{"com.example/csp": "strict"}""")
  )
  def staticText(): String = "meta text"

  @Resource(
    "meta://bytes",
    mimeType = Some("application/octet-stream"),
    contentsMeta = Some("""{"com.example/csp": "bytes"}""")
  )
  def staticBytes(): Array[Byte] = Array[Byte](1, 2, 3)

  @Resource(
    "meta://items/{id}",
    meta = Some("""{"com.example/kind": "template"}"""),
    contentsMeta = Some("""{"com.example/csp": "item"}""")
  )
  def item(id: String): String = s"meta item $id"

  // Positional: `meta` and `contentsMeta` follow `mimeType`.
  @Resource("meta://positional", None, None, None, Some("""{"p": 1}"""), Some("""{"c": 2}"""))
  def positional(): String = "positional"

/** The typed-contract path with `_meta`, in the plain and the environment-aware forms. */
object MetaContracts:

  private def str(pairs: (String, String)*): Map[String, Json] =
    pairs.map((key, value) => key -> Json.Str(value)).toMap

  val tool: McpTool[MetaArgs, String] =
    McpTool[MetaArgs, String](name = "meta_typed")(a => s"typed:${a.q}")
      .withMeta(str("com.example/owner" -> "typed"))

  val envTool: McpTool.WithEnv[MetaArgs, String, Any] =
    McpTool[MetaArgs, String, Any](name = "meta_typed_env")(a => s"env:${a.q}")
      .withMeta(str("com.example/owner" -> "env"))

  val emptyMeta: McpTool[MetaArgs, String] =
    McpTool[MetaArgs, String](name = "meta_typed_empty")(a => a.q).withMeta(Map.empty)

  /** What the handler of [[resultTool]] returns for `q`. */
  def built(q: String): StructuredToolResult =
    StructuredToolResult(
      List(TextContent(s"built:$q")),
      Some(Json.Obj("q" -> Json.Str(q))),
      Some(str("com.example/trace" -> q))
    )

  val resultTool: McpTool[MetaArgs, StructuredToolResult] =
    McpTool[MetaArgs, StructuredToolResult](name = "meta_typed_result")(a => built(a.q))

  /** Result `_meta` and an `outputSchema` together: the schema is the payload's. */
  val schemaResultTool: McpTool[MetaArgs, StructuredToolResult] =
    McpTool[MetaArgs, StructuredToolResult](name = "meta_typed_schema")(a => built(a.q))
      .withOutputSchemaOf[MetaPayload]

  val static: McpStaticResource =
    McpStaticResource(uri = "metac://static")("typed meta text")
      .withMeta(str("com.example/kind" -> "static"))
      .withContentsMeta(str("com.example/csp" -> "strict"))

  val envStatic: McpStaticResource.WithEnv[Any] =
    McpStaticResource
      .withEnv[Any](uri = "metac://env-static")(Array[Byte](4, 5))
      .withMeta(str("com.example/kind" -> "env-static"))
      .withContentsMeta(str("com.example/csp" -> "env-bytes"))

  val template: McpTemplateResource[MetaItem] =
    McpTemplateResource[MetaItem](
      uriPattern = "metac://items/{id}",
      arguments = List(ResourceArgument("id", None))
    )(item => s"typed meta item ${item.id}")
      .withMeta(str("com.example/kind" -> "template"))
      .withContentsMeta(str("com.example/csp" -> "item"))

  val envTemplate: McpTemplateResource.WithEnv[MetaItem, Any] =
    McpTemplateResource[MetaItem, Any](
      "metac://blobs/{id}",
      List(ResourceArgument("id", None))
    )(item => item.id.getBytes("UTF-8"))
      .withMeta(str("com.example/kind" -> "env-template"))
      .withContentsMeta(str("com.example/csp" -> "blob"))

  def register(server: McpServer[Any]): Task[Unit] =
    (server.tool(tool) *> server.tool(envTool) *> server.tool(emptyMeta) *>
      server.tool(resultTool) *> server.tool(schemaResultTool) *> server.resource(static) *> server.resource(envStatic) *>
      server.resource(template) *> server.resource(envTemplate)).unit
