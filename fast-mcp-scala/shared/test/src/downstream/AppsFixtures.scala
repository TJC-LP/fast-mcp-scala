package downstream

import zio.json.ast.Json

import com.tjclp.fastmcp.{*, given}

case class WeatherArgs(location: String)

/** An MCP Apps server as a user writes it, with the root import only: a UI resource, a tool that
  * points at it, an app-only tool, and a tool that reports what its client declared.
  */
object AppsContracts:

  final val DashboardUri = "ui://weather/dashboard"
  final val Html = "<!DOCTYPE html><html><body>weather</body></html>"

  val dashboard: McpStaticResource =
    McpUiResource(
      uri = DashboardUri,
      name = "weather_dashboard",
      description = Some("Interactive weather dashboard"),
      ui = McpUiResourceMeta(
        csp = Some(
          McpUiResourceCsp(
            connectDomains = List("https://api.example.com", "wss://live.example.com"),
            resourceDomains = List("https://cdn.example.com")
          )
        ),
        permissions = Some(McpUiResourcePermissions(microphone = true, clipboardWrite = true)),
        domain = Some("weather.example-host.com"),
        prefersBorder = Some(true)
      )
    )(Html)

  /** A UI resource that states no metadata. */
  val bare: McpStaticResource = McpUiResource("ui://weather/bare", "bare")(Html)

  /** Text for a client that renders no UI, as the specification asks. */
  val weather: McpTool[WeatherArgs, String] =
    McpTool[WeatherArgs, String](name = "get_weather", description = Some("Weather"))
      .contextual { (args, ctx) =>
        if ctx.exists(_.clientSupportsUi) then s"view:${args.location}"
        else s"text:${args.location}"
      }
      .withUi(DashboardUri)

  val refresh: McpTool[WeatherArgs, String] =
    McpTool[WeatherArgs, String](name = "refresh_dashboard")(a => s"refreshed:${a.location}")
      .withUi(DashboardUri, McpUiVisibility.App)

  val probe: McpTool[WeatherArgs, String] =
    McpTool[WeatherArgs, String](name = "ui_probe").contextual { (_, ctx) =>
      val types = ctx.flatMap(_.clientUiMimeTypes).fold("undeclared")(_.mkString("[", ",", "]"))
      s"$types|${ctx.exists(_.clientSupportsUi)}"
    }

  val owner: Map[String, Json] = Map("com.example/owner" -> Json.Str("weather"))

/** The annotation path: `_meta` written by hand, as `@Tool(meta = ...)` takes it. */
object AppsAnnotated:

  @Tool(
    name = Some("annotated_ui"),
    meta = Some("""{"ui": {"resourceUri": "ui://annotated/view", "visibility": ["model", "app"]}}""")
  )
  def tool(q: String): String = s"annotated:$q"

  @Resource(
    "ui://annotated/view",
    name = Some("annotated-view"),
    mimeType = Some("text/html;profile=mcp-app"),
    contentsMeta = Some("""{"ui": {"prefersBorder": false}}""")
  )
  def view(): String = "<!DOCTYPE html><html><body>annotated</body></html>"

/** An annotated tool that points at a resource nobody registers. */
object AppsDanglingAnnotated:

  @Tool(name = Some("dangling_ui"), meta = Some("""{"ui": {"resourceUri": "ui://nowhere/view"}}"""))
  def tool(q: String): String = q

/** `McpServerApp.buildCore` registers `tools` before `staticResources`. */
object AppsApp extends McpServerApp[Stdio, AppsApp.type]:
  override def tools: List[McpTool[?, ?]] = List(AppsContracts.weather)
  override def staticResources: List[McpStaticResource] = List(AppsContracts.dashboard.unlisted)

/** The same app with the resource left out. */
object AppsDanglingApp extends McpServerApp[Stdio, AppsDanglingApp.type]:
  override def tools: List[McpTool[?, ?]] = List(AppsContracts.weather)
