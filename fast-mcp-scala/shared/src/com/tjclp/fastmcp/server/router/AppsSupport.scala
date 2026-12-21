package com.tjclp.fastmcp.server.router

import zio.json.ast.Json

import com.tjclp.fastmcp.core.{McpApps, ResourceDefinition, ToolDefinition}
import com.tjclp.fastmcp.jsonrpc.JsonFields
import com.tjclp.fastmcp.server.manager.ResourceManager

/** The server side of MCP Apps (`io.modelcontextprotocol/ui`, SEP-1865) that is not a registration:
  * when the extension is declared, and the check that a tool's `_meta.ui.resourceUri` names a
  * resource the server serves. Both read the definitions, so a tool or a resource that states its
  * `_meta` by hand (`withMeta`, `@Tool(meta = ...)`, `@Resource(...)`) is treated like one built
  * with `withUi` / `McpUiResource`.
  */
private[fastmcp] object AppsSupport:

  /** A resource a host can render: a static `ui://` resource with the MCP Apps MIME type. */
  def isUiResource(definition: ResourceDefinition): Boolean =
    !definition.isTemplate && McpApps.isUiUri(definition.uri) &&
      definition.mimeType.contains(McpApps.MimeType)

  /** The `_meta.ui.resourceUri` member of a tool, whatever its JSON type. */
  private def resourceUriOf(tool: ToolDefinition): Option[Json] =
    tool.meta
      .flatMap(_.get(McpApps.MetaKey))
      .flatMap(JsonFields.get(_, "resourceUri"))

  /** `capabilities.extensions["io.modelcontextprotocol/ui"] = {}` when the server has a UI resource
    * or a tool that names one; nothing otherwise.
    */
  def declaration(
      tools: List[ToolDefinition],
      resources: List[ResourceDefinition]
  ): List[(String, Json)] =
    if resources.exists(isUiResource) || tools.exists(resourceUriOf(_).isDefined) then
      List(McpApps.ExtensionId -> Json.Obj())
    else Nil

  /** What is wrong with the tools' `_meta.ui.resourceUri` values, one line per tool: not a string,
    * not a `ui://` URI, a URI nothing on this server serves, or a resource whose declared MIME type
    * is not `text/html;profile=mcp-app`. Empty when every reference resolves.
    */
  def referenceProblems[R](
      tools: List[ToolDefinition],
      resources: ResourceManager[R]
  ): List[String] =
    tools.sortBy(_.name).flatMap { tool =>
      resourceUriOf(tool).flatMap {
        case Json.Str(uri) if !McpApps.isUiUri(uri) =>
          Some(s"tool '${tool.name}': _meta.ui.resourceUri '$uri' must use the ui:// scheme")
        case Json.Str(uri) =>
          // The resolution order of `ResourceManager.readResourceWithMime`: a static resource or
          // a mounted source (`getResourceDefinition`), else a template that matches.
          val declaredMime: Option[Option[String]] =
            resources
              .getResourceDefinition(uri)
              .map(_.mimeType)
              .orElse(resources.findMatchingTemplate(uri).map(_._2.mimeType))
          declaredMime match
            case None =>
              Some(
                s"tool '${tool.name}': _meta.ui.resourceUri '$uri' names no resource of this " +
                  "server (MCP Apps: \"Resource MUST exist on the server\"); register it, for " +
                  "example with McpUiResource"
              )
            case Some(mime) if !mime.contains(McpApps.MimeType) =>
              Some(
                s"tool '${tool.name}': the resource '$uri' must have the MIME type " +
                  s"${McpApps.MimeType}, not ${mime.getOrElse("none")}"
              )
            case Some(_) => None
        case other =>
          Some(s"tool '${tool.name}': _meta.ui.resourceUri must be a string, not ${other.toString}")
      }
    }
