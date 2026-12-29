package com.tjclp.fastmcp.server.router

import java.util.Base64

import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.{
  Content,
  ImageContent,
  Message,
  PromptDefinition,
  ResourceDefinition,
  StructuredToolResult,
  TaskSupport,
  TextContent,
  ToolDefinition,
  ToolExecution
}
import com.tjclp.fastmcp.core.wire.*
import com.tjclp.fastmcp.jsonrpc.McpError

/** Pure functions mapping the user-facing registration types (held by the managers) into the
  * 2025-11-25 wire shapes the built-in handlers return. No effects, no platform specifics.
  */
object WireMapping:

  /** [[ToolDefinition]] → wire [[Tool]], with every field any revision has. `execution.taskSupport`
    * is set only when the server is task-enabled and the tool opts in (≠ Forbidden).
    * [[toolForVersion]] then keeps what the client's revision defines.
    */
  def toolToWire(d: ToolDefinition, tasksEnabled: Boolean): Tool =
    val exec =
      if tasksEnabled && d.effectiveTaskSupport != TaskSupport.Forbidden then
        Some(ToolExecution(Some(d.effectiveTaskSupport)))
      else None
    Tool(
      name = d.name,
      inputSchema = d.inputSchema,
      title = d.annotations.flatMap(_.title),
      description = d.description,
      outputSchema = d.outputSchema,
      annotations = d.annotations,
      execution = exec,
      _meta = d.meta
    )

  /** A `tools/list` entry as protocol revision `version` defines `Tool`: a field that revision does
    * not have is left out. The revisions that introduced (and, for one, removed) each optional
    * field, from the published schemas:
    *
    * | field                            | from       | until      |
    * |:---------------------------------|:-----------|:-----------|
    * | `annotations`                    | 2025-03-26 |            |
    * | `title`, `outputSchema`, `_meta` | 2025-06-18 |            |
    * | `icons`                          | 2025-11-25 |            |
    * | `execution`                      | 2025-11-25 | 2025-11-25 |
    *
    * `name`, `description` and `inputSchema` are in every revision. A 2025-03-26 client still gets
    * the display title: `annotations.title` has been there since `annotations` has. Revisions are
    * ISO dates, so they order as strings. A session that has no version (one driven without
    * `initialize`) is not projected; the legacy stateless adapter, which has no `initialize`, takes
    * the version from the request's `mcp-protocol-version` header.
    */
  def toolForVersion(tool: Tool, version: String): Tool =
    if version.isEmpty then tool
    else
      def since[A](revision: String, field: Option[A]): Option[A] =
        if version >= revision then field else None
      tool.copy(
        annotations = since("2025-03-26", tool.annotations),
        title = since("2025-06-18", tool.title),
        outputSchema = since("2025-06-18", tool.outputSchema),
        _meta = since("2025-06-18", tool._meta),
        icons = since("2025-11-25", tool.icons),
        execution = if version == "2025-11-25" then tool.execution else None
      )

  /** [[ResourceDefinition]] → wire [[Resource]] (static) — used for `resources/list`. */
  def resourceToWire(d: ResourceDefinition): Resource =
    Resource(
      uri = d.uri,
      name = d.name.getOrElse(d.uri),
      description = d.description,
      mimeType = d.mimeType,
      _meta = d.meta
    )

  /** [[ResourceDefinition]] → wire [[ResourceTemplate]] — used for `resources/templates/list`. */
  def templateToWire(d: ResourceDefinition): ResourceTemplate =
    ResourceTemplate(
      uriTemplate = d.uri,
      name = d.name.getOrElse(d.uri),
      description = d.description,
      mimeType = d.mimeType,
      _meta = d.meta
    )

  /** [[PromptDefinition]] → wire [[Prompt]] — used for `prompts/list`. */
  def promptToWire(d: PromptDefinition): Prompt =
    Prompt(name = d.name, description = d.description, arguments = d.arguments)

  /** Single construction point for every outbound `result` payload (called by the router when it
    * wraps a handler's JSON into a [[com.tjclp.fastmcp.jsonrpc.JsonRpcMessage.Success]]). A no-op
    * today; the 2026-07-28 revision requires `resultType: "complete"` on every result — inject it
    * here when the router grows multi-version support.
    */
  def completeResult(result: Json, serverInfo: Implementation, modern: Boolean): Json =
    if !modern then
      result match
        case Json.Obj(values) =>
          Json.Obj(values.filterNot((name, _) => name == "ttlMs" || name == "cacheScope")*)
        case other => other
    else
      val fields = result match
        case Json.Obj(values) => values.toMap
        case other => Map("value" -> other)
      val meta = fields.get("_meta") match
        case Some(Json.Obj(values)) => values.toMap
        case _ => Map.empty[String, Json]
      val serverInfoJson = serverInfo.toJsonAST.getOrElse(Json.Obj())
      Json.Obj(
        (fields ++ Map(
          "resultType" -> fields.getOrElse("resultType", Json.Str("complete")),
          "_meta" -> Json.Obj(
            (meta + ("io.modelcontextprotocol/serverInfo" -> serverInfoJson)).toList*
          )
        )).toList*
      )

  /** Convert a tool handler's untyped result into a [[CallToolResult]]. A typed contract arrives as
    * a [[StructuredToolResult]] carrying both renderings — its structured form is emitted as
    * `structuredContent` when (and only when) the tool declares an `outputSchema`, per spec; its
    * `meta` becomes the result's `_meta`. Untyped results keep the long-standing coercions: a
    * `String` becomes one `TextContent`, an `Array[Byte]` a base64 image, a `Content` /
    * `List[Content]` passes through, and anything else degrades to its `toString`. Tool *failures*
    * never reach here — those are mapped to `isError = true` separately at the dispatch boundary.
    */
  def toolResultToWire(result: Any, outputSchema: Option[ToolOutputSchema]): CallToolResult =
    result match
      case StructuredToolResult(content, structured, meta) =>
        CallToolResult(
          content = content,
          structuredContent = structured.filter(_ => outputSchema.isDefined),
          isError = Some(false),
          _meta = meta
        )
      case other =>
        val content: List[Content] = other match
          case s: String => List(TextContent(s))
          case bytes: Array[Byte] =>
            List(ImageContent(Base64.getEncoder.encodeToString(bytes), "application/octet-stream"))
          case c: Content => List(c)
          case lst: List[?] if lst.forall(_.isInstanceOf[Content]) =>
            lst.collect { case c: Content => c }
          case value => List(TextContent(value.toString))
        CallToolResult(content = content, isError = Some(false))

  /** Convert a tool *execution* failure into an error [[CallToolResult]] (`isError = true`) with
    * the message as text content. Per the MCP spec, a handler that throws surfaces as a tool result
    * with `isError = true`, not as a JSON-RPC protocol error.
    */
  def toolErrorToWire(error: Throwable): CallToolResult =
    toolErrorToWire(error, masked = false, fallback = "The tool failed")

  /** [[toolErrorToWire]] naming the tool where there is no message to send: the exception has none,
    * or `masked` is on (`McpServerSettings.maskToolErrors`) and it was not raised for the client.
    */
  private[fastmcp] def toolErrorToWire(
      tool: String,
      error: Throwable,
      masked: Boolean
  ): CallToolResult =
    toolErrorToWire(error, masked, s"Tool '$tool' failed")

  private def toolErrorToWire(
      error: Throwable,
      masked: Boolean,
      fallback: String
  ): CallToolResult =
    val message = Option(error.getMessage)
      .filter(_.nonEmpty && (!masked || McpError.isForClient(error)))
      // An exception built from its cause alone has the cause's class name as its message.
      .flatMap(text =>
        Option(error.getCause) match
          case Some(cause) if cause.toString == text => Option(cause.getMessage)
          case _ => Some(text)
      )
    CallToolResult(
      content = List(TextContent(message.getOrElse(fallback))),
      isError = Some(true)
    )

  /** Prompt handler result (`List[Message]`) → wire [[PromptMessage]] list. */
  def promptMessagesToWire(messages: List[Message]): List[PromptMessage] =
    messages.map(m => PromptMessage(role = m.role, content = m.content))

  /** Resource read result (`String | Array[Byte]`) → wire [[ResourceContents]]. Text stays text;
    * bytes become a base64 blob.
    */
  def resourceContentsToWire(
      uri: String,
      mimeType: Option[String],
      body: String | Array[Byte]
  ): ResourceContents =
    resourceContentsToWire(uri, mimeType, body, None)

  /** [[resourceContentsToWire]] with the contents item's `_meta` (a resource's `contentsMeta`). */
  def resourceContentsToWire(
      uri: String,
      mimeType: Option[String],
      body: String | Array[Byte],
      meta: Option[Map[String, Json]]
  ): ResourceContents =
    body match
      case s: String =>
        TextResourceContents(uri = uri, text = s, mimeType = mimeType, _meta = meta)
      case bytes: Array[Byte] =>
        BlobResourceContents(
          uri = uri,
          blob = Base64.getEncoder.encodeToString(bytes),
          mimeType = mimeType.orElse(Some("application/octet-stream")),
          _meta = meta
        )
