package com.tjclp.fastmcp.core

import zio.json.ast.Json

/** MCP Apps (SEP-1865, extension `io.modelcontextprotocol/ui`, stable revision 2026-01-26): the
  * constants of the extension. A server delivers a UI as a `ui://` resource ([[McpUiResource]]) and
  * links a tool to it through the tool's `_meta.ui` ([[McpTool.withUi]]); the extension adds no
  * JSON-RPC method on the server. Guide: `docs/apps.md`.
  */
object McpApps:

  /** The extension identifier, declared under `capabilities.extensions`. */
  final val ExtensionId = "io.modelcontextprotocol/ui"

  /** The MIME type of a UI resource, the only one the stable revision defines. */
  final val MimeType = "text/html;profile=mcp-app"

  /** The URI scheme reserved for UI resources. */
  final val UriScheme = "ui://"

  /** The `_meta` key that holds the extension's metadata, on a tool and on a contents item. */
  final val MetaKey = "ui"

  /** Whether `uri` is a UI resource URI: it starts with `ui://` and names something. */
  def isUiUri(uri: String): Boolean = uri.startsWith(UriScheme) && uri.length > UriScheme.length

  private[fastmcp] val ToolMetaKeys: Set[String] = Set("resourceUri", "visibility")

  private[fastmcp] val ResourceMetaKeys: Set[String] =
    Set("csp", "permissions", "domain", "prefersBorder")

  private[fastmcp] def requireUiUri(uri: String, what: String): Unit =
    if !isUiUri(uri) then
      throw new IllegalArgumentException(
        s"$what '$uri' must use the $UriScheme scheme (MCP Apps: \"URI MUST start with `ui://` scheme\")"
      )

  /** `meta` with the `ui` member updated: the members named in `owned` are taken from `ui`, every
    * other member of an existing `ui` object and every other key of `meta` is kept. A `ui` object
    * that ends up empty is not written.
    */
  private[fastmcp] def mergeUi(
      meta: Option[Map[String, Json]],
      ui: Json.Obj,
      owned: Set[String]
  ): Option[Map[String, Json]] =
    val current = meta.getOrElse(Map.empty[String, Json])
    val kept = current.get(MetaKey) match
      case Some(Json.Obj(fields)) => fields.filterNot((name, _) => owned.contains(name))
      case _ => zio.Chunk.empty[(String, Json)]
    val merged = kept ++ ui.fields
    if merged.nonEmpty then Some(current + (MetaKey -> Json.Obj(merged)))
    else if current.contains(MetaKey) then Some(current - MetaKey)
    else meta

/** Who may call a tool (`_meta.ui.visibility`). Enforcing it is the host's duty: the server lists
  * and serves every tool whatever its visibility.
  */
enum McpUiVisibility(val wire: String):

  /** Visible to and callable by the agent. */
  case Model extends McpUiVisibility("model")

  /** Callable by the app (the view) of the same server. */
  case App extends McpUiVisibility("app")

/** A tool's `_meta.ui` (`McpUiToolMeta` in the specification).
  *
  * @param resourceUri
  *   the `ui://` resource the host renders the tool's results with. Anything else throws
  *   `IllegalArgumentException`.
  * @param visibility
  *   `None` leaves the member out, which a host reads as `["model", "app"]`.
  */
final case class McpUiToolMeta(
    resourceUri: Option[String] = None,
    visibility: Option[List[McpUiVisibility]] = None
):
  resourceUri.foreach(McpApps.requireUiUri(_, "ui.resourceUri"))

  /** The object written as `_meta.ui`: only the members that are set. */
  def toJson: Json.Obj =
    Json.Obj(
      zio.Chunk.fromIterable(
        resourceUri.map(uri => "resourceUri" -> (Json.Str(uri): Json)) ++
          visibility.map(v =>
            "visibility" -> (Json.Arr(
              zio.Chunk.fromIterable(v.distinct.map(x => Json.Str(x.wire)))
            ): Json)
          )
      )
    )

/** The origins a view needs (`McpUiResourceCsp`). An empty list is left out, which is what the
  * specification reads an empty list as: nothing allowed.
  *
  * @param connectDomains
  *   origins for network requests (`connect-src`)
  * @param resourceDomains
  *   origins for images, scripts, stylesheets, fonts and media
  * @param frameDomains
  *   origins for nested iframes (`frame-src`)
  * @param baseUriDomains
  *   allowed base URIs of the document (`base-uri`)
  */
final case class McpUiResourceCsp(
    connectDomains: List[String] = Nil,
    resourceDomains: List[String] = Nil,
    frameDomains: List[String] = Nil,
    baseUriDomains: List[String] = Nil
):

  def toJson: Json.Obj =
    def member(name: String, values: List[String]): Option[(String, Json)] =
      Option.when(values.nonEmpty)(
        name -> Json.Arr(zio.Chunk.fromIterable(values.map(Json.Str(_))))
      )
    Json.Obj(
      zio.Chunk.fromIterable(
        member("connectDomains", connectDomains) ++
          member("resourceDomains", resourceDomains) ++
          member("frameDomains", frameDomains) ++
          member("baseUriDomains", baseUriDomains)
      )
    )

/** The browser capabilities a view asks for (`_meta.ui.permissions`). A requested one is written as
  * an empty object, e.g. `"camera": {}`; a host may or may not grant it.
  */
final case class McpUiResourcePermissions(
    camera: Boolean = false,
    microphone: Boolean = false,
    geolocation: Boolean = false,
    clipboardWrite: Boolean = false
):

  def toJson: Json.Obj =
    def member(name: String, requested: Boolean): Option[(String, Json)] =
      Option.when(requested)(name -> Json.Obj())
    Json.Obj(
      zio.Chunk.fromIterable(
        member("camera", camera) ++
          member("microphone", microphone) ++
          member("geolocation", geolocation) ++
          member("clipboardWrite", clipboardWrite)
      )
    )

/** A UI resource's `_meta.ui` (`UIResourceMeta` in the specification), written on the contents item
  * `resources/read` returns.
  *
  * @param csp
  *   the origins the view needs; `None` makes the host apply its restrictive default
  * @param permissions
  *   the browser capabilities the view asks for
  * @param domain
  *   a dedicated sandbox origin; its format is defined by each host
  * @param prefersBorder
  *   whether the host should draw a border and background; `None` lets the host decide
  */
final case class McpUiResourceMeta(
    csp: Option[McpUiResourceCsp] = None,
    permissions: Option[McpUiResourcePermissions] = None,
    domain: Option[String] = None,
    prefersBorder: Option[Boolean] = None
):

  /** Whether nothing is set, in which case no `_meta.ui` is written. */
  def isEmpty: Boolean =
    csp.isEmpty && permissions.isEmpty && domain.isEmpty && prefersBorder.isEmpty

  /** The object written as `_meta.ui`: only the members that are set. */
  def toJson: Json.Obj =
    Json.Obj(
      zio.Chunk.fromIterable(
        csp.map(c => "csp" -> (c.toJson: Json)) ++
          permissions.map(p => "permissions" -> (p.toJson: Json)) ++
          domain.map(d => "domain" -> (Json.Str(d): Json)) ++
          prefersBorder.map(b => "prefersBorder" -> (Json.Bool(b): Json))
      )
    )

/** A UI resource of MCP Apps: a static resource with a `ui://` URI, the MIME type
  * `text/html;profile=mcp-app` and its `_meta.ui` on the contents item.
  *
  * {{{
  *   val dashboard: McpStaticResource =
  *     McpUiResource(
  *       uri = "ui://weather/dashboard",
  *       name = "weather_dashboard",
  *       ui = McpUiResourceMeta(
  *         csp = Some(McpUiResourceCsp(connectDomains = List("https://api.example.com"))),
  *         prefersBorder = Some(true)
  *       )
  *     )("<!DOCTYPE html><html>...</html>")
  *
  *   server.resource(dashboard)            // or McpServerApp.staticResources
  *   server.resource(dashboard.unlisted)   // readable, absent from resources/list
  * }}}
  *
  * The result is an ordinary [[McpStaticResource]], registered like any other. The body is the HTML
  * as a `String`, or its bytes (sent as `blob`). A URI that does not use the `ui://` scheme throws
  * `IllegalArgumentException`.
  */
object McpUiResource:

  /** Builder produced by [[apply]]: apply it with the HTML. */
  final class Builder private[McpUiResource] (
      inner: McpStaticResource.Builder,
      ui: McpUiResourceMeta
  ):

    /** The HTML document, as text or as bytes; evaluated on every read. */
    def apply[A](html: => A)(using body: AsResourceBody[A]): McpStaticResource =
      inner(html).withUi(ui)

    /** The HTML document from an effect (`ZIO`, `Either`, `Try`, ...). */
    def effect[F[_], A](
        html: => F[A]
    )(using effect: ToHandlerEffect[F, Any], body: AsResourceBody[A]): McpStaticResource =
      inner.effect(html).withUi(ui)

  /** Environment-aware builder produced by [[withEnv]]. */
  final class EnvBuilder[R] private[McpUiResource] (
      inner: McpStaticResource.EnvBuilder[R],
      ui: McpUiResourceMeta
  ):

    def apply[A](html: => A)(using body: AsResourceBody[A]): McpStaticResource.WithEnv[R] =
      inner(html).withUi(ui)

    def effect[F[_], A](
        html: => F[A]
    )(using effect: ToHandlerEffect[F, R], body: AsResourceBody[A]): McpStaticResource.WithEnv[R] =
      inner.effect(html).withUi(ui)

  def apply(
      uri: String,
      name: String,
      description: Option[String] = None,
      ui: McpUiResourceMeta = McpUiResourceMeta()
  ): Builder =
    McpApps.requireUiUri(uri, "UI resource URI")
    new Builder(McpStaticResource(uri, Some(name), description, Some(McpApps.MimeType)), ui)

  /** Environment-aware factory: the HTML comes from an effect that needs `R`. */
  def withEnv[R](
      uri: String,
      name: String,
      description: Option[String] = None,
      ui: McpUiResourceMeta = McpUiResourceMeta()
  ): EnvBuilder[R] =
    McpApps.requireUiUri(uri, "UI resource URI")
    new EnvBuilder(
      McpStaticResource.withEnv[R](uri, Some(name), description, Some(McpApps.MimeType)),
      ui
    )
