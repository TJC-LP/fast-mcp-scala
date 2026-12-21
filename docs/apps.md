# MCP Apps (`io.modelcontextprotocol/ui`)

← [README](../README.md) · see also [Extensions](./extensions.md) · [Conformance and test matrix](./apps-conformance.md) · [Spec coverage](./spec-coverage.md)

[MCP Apps](https://github.com/modelcontextprotocol/ext-apps) (SEP-1865) lets a server deliver an
interactive view for a tool: an HTML document the host renders in a sandboxed iframe next to the
tool's result. fast-mcp-scala implements the server side of the stable revision, 2026-01-26, on the
JVM, Scala.js/Bun and Scala Native, over stdio and HTTP, on MCP 2026-07-28 and on legacy sessions.

A server has three things to do, and the extension adds no JSON-RPC method to it:

1. serve the view as a resource with a `ui://` URI and the MIME type `text/html;profile=mcp-app`;
2. point a tool at it with `_meta.ui.resourceUri` on the tool's `tools/list` entry;
3. keep answering in text, for a client that renders no views.

Everything else belongs to the host: fetching the resource, the sandbox, the Content Security
Policy, the `ui/*` messages between the view and the host, and hiding app-only tools from the model.

## A worked example

```scala 3 raw
import com.tjclp.fastmcp.{*, given}
import zio.*

val dashboard: McpStaticResource =
  McpUiResource(
    uri = "ui://weather/dashboard",
    name = "weather_dashboard",
    description = Some("Interactive weather dashboard"),
    ui = McpUiResourceMeta(
      csp = Some(
        McpUiResourceCsp(
          connectDomains = List("https://api.example.com"),
          resourceDomains = List("https://cdn.example.com")
        )
      ),
      permissions = Some(McpUiResourcePermissions(clipboardWrite = true)),
      prefersBorder = Some(true)
    )
  )("<!DOCTYPE html><html>...</html>")

case class WeatherArgs(location: String)

val weather = McpTool[WeatherArgs, String](name = "get_weather").contextual { (args, ctx) =>
  if ctx.exists(_.clientSupportsUi) then s"Weather for ${args.location}"
  else s"Weather for ${args.location}: sunny, 22 C"
}.withUi("ui://weather/dashboard")

// Callable by the view only: a host hides it from the model.
val refresh = McpTool[WeatherArgs, String](name = "refresh_dashboard")(_.location)
  .withUi("ui://weather/dashboard", McpUiVisibility.App)

// Effectful registration, in any order. It registers on evaluation: sequence it.
val server = McpServer("WeatherServer", "0.1.0")
val program: ZIO[Any, Throwable, Unit] =
  server.tool(weather) *> server.tool(refresh) *> server.resource(dashboard) *>
    server.runStdio()

// Or declaratively:
object WeatherApp extends McpServerApp[Stdio, WeatherApp.type]:
  override def tools: List[McpTool[?, ?]] = List(weather, refresh)
  override def staticResources: List[McpStaticResource] = List(dashboard.unlisted)
```

The tool entries on `tools/list`:

```json
{ "name": "get_weather", "inputSchema": { "...": "..." },
  "_meta": { "ui": { "resourceUri": "ui://weather/dashboard" } } }
{ "name": "refresh_dashboard", "inputSchema": { "...": "..." },
  "_meta": { "ui": { "resourceUri": "ui://weather/dashboard", "visibility": ["app"] } } }
```

The entry on `resources/list`, and what `resources/read` returns for it:

```json
{ "uri": "ui://weather/dashboard", "name": "weather_dashboard",
  "description": "Interactive weather dashboard", "mimeType": "text/html;profile=mcp-app" }
```

```json
{ "contents": [ {
    "uri": "ui://weather/dashboard",
    "mimeType": "text/html;profile=mcp-app",
    "text": "<!DOCTYPE html><html>...</html>",
    "_meta": { "ui": {
      "csp": { "connectDomains": ["https://api.example.com"], "resourceDomains": ["https://cdn.example.com"] },
      "permissions": { "clipboardWrite": {} },
      "prefersBorder": true } } } ] }
```

And the server's capabilities, in `server/discover` and in the legacy `initialize` result:

```json
{ "capabilities": { "tools": {}, "resources": {}, "extensions": { "io.modelcontextprotocol/ui": {} } } }
```

A runnable server is in
[`examples/AppsServer.scala`](../fast-mcp-scala/shared/src/com/tjclp/fastmcp/examples/AppsServer.scala)
(`./mill fast-mcp-scala.jvm.runMain com.tjclp.fastmcp.examples.AppsServer`).

## UI resources

`McpUiResource(uri, name, description = None, ui = McpUiResourceMeta())(html)` returns an ordinary
`McpStaticResource`: register it with `server.resource` or list it in
`McpServerApp.staticResources`. It sets the MIME type and writes `ui` as `_meta.ui` of the contents
item. A `uri` that does not start with `ui://` throws `IllegalArgumentException`.

The body is a `String`, sent as `text`, or an `Array[Byte]`, sent as base64 in `blob`; the
specification allows both. It is evaluated on every read. `.effect(...)` takes a `ZIO`, an `Either`
or a `Try`, and `McpUiResource.withEnv[R]` builds a resource whose effect needs a ZIO environment.
The server does not check that the document is valid HTML5.

| `McpUiResourceMeta` | Written as | Meaning |
| --- | --- | --- |
| `csp: Option[McpUiResourceCsp]` | `csp` | The origins the view needs. `connectDomains` (fetch, XHR, WebSocket), `resourceDomains` (images, scripts, styles, fonts, media), `frameDomains` (nested iframes), `baseUriDomains`. An empty list is left out. `None` makes the host apply its restrictive default. |
| `permissions: Option[McpUiResourcePermissions]` | `permissions` | `camera`, `microphone`, `geolocation`, `clipboardWrite`; a requested one is written as `{}`. A host may refuse: the view should detect the feature. |
| `domain: Option[String]` | `domain` | A dedicated sandbox origin. Its format is defined by each host; read the host's documentation. |
| `prefersBorder: Option[Boolean]` | `prefersBorder` | Whether the host draws a border and background. `None` lets the host decide. |

A member that is `None` is not written, and a resource that sets nothing has no `_meta` at all.

**Where the metadata goes.** The stable revision has hosts read `_meta.ui` from the contents item of
`resources/read`, so that is where `ui` is written. It is not copied to the `resources/list` entry.
To put it there as well, for a host that reviews resources at connection time, add
`.withMeta(Map("ui" -> meta.toJson))`.

**Unlisted.** "Servers MAY omit UI-only resources from `resources/list`", because hosts find a view
through the tool that names it. `.unlisted` does that: the resource is absent from `resources/list`
and `resources/read` serves it as before. It is `ResourceDefinition.listed = false`, and works for
any static resource or template, not only UI resources.

**By hand.** `McpStaticResource.withUi(meta)` sets `_meta.ui` on a resource you built yourself; it
leaves the URI and the MIME type alone. On the annotation path the three parts are written out:

```scala 3 raw
@Resource(
  "ui://weather/dashboard",
  name = Some("weather_dashboard"),
  mimeType = Some("text/html;profile=mcp-app"),
  contentsMeta = Some("""{"ui": {"prefersBorder": true}}""")
)
def dashboard(): String = "<!DOCTYPE html><html>...</html>"
```

## Tools

`.withUi(resourceUri, visibility*)` on `McpTool` and `McpTool.WithEnv` writes `_meta.ui` on the
tool's `tools/list` entry. `visibility` is optional: with none, the member is left out and a host
reads `["model", "app"]`.

| `visibility` | A host |
| --- | --- |
| omitted, or `McpUiVisibility.Model, McpUiVisibility.App` | shows the tool to the model and lets the view call it |
| `McpUiVisibility.App` | hides the tool from the model; the view calls it (a refresh button, a form) |
| `McpUiVisibility.Model` | shows the tool to the model and refuses calls from the view |

The server does not enforce visibility. It lists every tool and answers every `tools/call`: the
specification gives both rules to the host, which is the only party that knows whether a call comes
from the model or from a view.

`.withUi(McpUiToolMeta(...))` takes the whole value, for a tool that states a `visibility` and no
resource. A `resourceUri` that does not start with `ui://` throws `IllegalArgumentException`.

The annotation path has no parameter for this; `@Tool(meta = ...)` carries it:

```scala 3 raw
@Tool(
  name = Some("get_weather"),
  meta = Some("""{"ui": {"resourceUri": "ui://weather/dashboard"}}""")
)
def getWeather(location: String): String = s"Weather for $location: sunny, 22 C"
```

`Tool._meta` exists from protocol revision 2025-06-18. A session that negotiated an older revision
gets the tool without `_meta`, so without its link to the view, and a plain tool is what it sees.

### `withUi` merges, `withMeta` replaces

`withUi` adds a `ui` member to the `_meta` the tool already has. `withMeta` replaces the whole
`_meta`. So the order matters:

```scala 3 raw
tool.withMeta(owner).withUi("ui://search/view")   // _meta has both the owner key and ui
tool.withUi("ui://search/view").withMeta(owner)   // _meta is `owner`: the ui member is gone
```

Call `withMeta` first. The same holds for a resource: `withUi` merges into the contents `_meta`,
`withContentsMeta` replaces it.

A second `withUi` replaces the members it owns (`resourceUri` and `visibility` on a tool; `csp`,
`permissions`, `domain` and `prefersBorder` on a resource) and keeps any other member of an existing
`ui` object. That is how a member this library has no field for is added: put it in `ui` with
`withMeta`, then call `withUi`.

### The resource must exist

"Resource MUST exist on the server." Registration is effectful and has no fixed order (`McpServerApp`
registers tools before resources), so the check runs once, when the server builds its router at
`runStdio()` / `runHttp()`. It fails startup with an `IllegalArgumentException` that names the tool
and the URI when a tool's `_meta.ui.resourceUri`:

- is not a string, or does not use the `ui://` scheme;
- names nothing the server serves: no static resource has that URI and no template matches it;
- names a resource whose MIME type is not `text/html;profile=mcp-app`.

It reads the tool's `_meta`, so a link written with `withMeta` or `@Tool(meta = ...)` is checked
like one written with `withUi`. A router built directly with `RouterBuilder.build` is not checked.

## Text fallback

A client that supports MCP Apps declares the extension with the content types it renders:

```json
{ "extensions": { "io.modelcontextprotocol/ui": { "mimeTypes": ["text/html;profile=mcp-app"] } } }
```

It is in the request's capabilities on 2026-07-28 and in the `initialize` request on a legacy
session. Any handler with an `McpContext` reads it:

| Member | Value |
| --- | --- |
| `ctx.clientSupportsUi` | `true` when the client declared the extension with `text/html;profile=mcp-app` among its `mimeTypes` |
| `ctx.clientUiMimeTypes` | `None` when the client did not declare the extension; otherwise its `mimeTypes`, `Some(Nil)` when it sent none |

"Tools MUST return meaningful content array even when UI is available", and "Servers SHOULD provide
text-only fallback behavior for all UI-enabled tools": return text in every case, and use
`clientSupportsUi` to decide how much of it. A common split is a short summary in `content` and the
view's data in `structuredContent` (`.withOutputSchema`), which a host passes to the view and does
not add to the model's context.

The extension has no `revision` (SEP-3392), so a client that declares one is using something this
server does not know and both members treat it as not declared; this is the rule of
`McpExtension.enabledFor` ([extensions.md](./extensions.md#revisions)).

The tool list is the same for every client: `_meta.ui` is written whether or not the client declared
the extension, and a client that does not know it ignores `_meta`.

## The declaration

The server declares `"io.modelcontextprotocol/ui": {}` under `capabilities.extensions` when it has a
UI resource (a static `ui://` resource with the MCP Apps MIME type) or a tool with
`_meta.ui.resourceUri`, on both protocol paths. A server with neither declares nothing, and sends
what it sent before this extension was supported.

The Apps specification itself only defines the client's declaration. The server's follows the MCP
extensions overview, which has servers "advertise extension support in the `server/discover`
response" and shows this identifier with an empty settings object. There is no setting to turn it
on without a UI resource or off with one.

The identifier is reserved: `server.extension(McpExtension("io.modelcontextprotocol/ui"))` is
refused, like the identifiers of Tasks and Skills.

## What is not implemented

- **Draft features.** `entrypoints` on a tool, `availableDisplayModes` / `preferredDisplayMode` on a
  resource and the draft's "metadata on either or both" precedence rule are not in the stable
  revision and have no typed field. `withMeta` can carry them.
- **The deprecated flat key** `_meta["ui/resourceUri"]` is not written; the specification removes it
  before GA. A host that still needs it: `.withMeta(Map("ui/resourceUri" -> Json.Str(uri)))` before
  `.withUi(uri)`.
- **Per-client tool lists.** The specification lets a server register different tools for clients
  with and without UI support. A server here has one tool list; branch inside the handler.
- **`notifications/resources/list_changed`** is not emitted by this library for any resource.
- **The host side** (rendering, the sandbox proxy, `ui/*` messages) is out of scope: this is a
  server library.
