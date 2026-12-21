package com.tjclp.fastmcp.surface

import scala.compiletime.testing.typeCheckErrors

import org.scalatest.funsuite.AnyFunSuite

import com.tjclp.fastmcp.{given, *}

/** Every `docs/apps.md` snippet type-checks with the root import alone. */
class AppsRootImportTest extends AnyFunSuite:

  private def assertCompiles(errors: List[scala.compiletime.testing.Error]): org.scalatest.Assertion =
    assert(errors == Nil, s"unexpected errors: ${errors.map(_.message).mkString("\n---\n")}")

  test("docs/apps.md: a UI resource, a tool that points at it, the fallback and the app") {
    assertCompiles(typeCheckErrors("""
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

      val refresh = McpTool[WeatherArgs, String](name = "refresh_dashboard")(_.location)
        .withUi("ui://weather/dashboard", McpUiVisibility.App)

      val server = McpServer("WeatherServer", "0.1.0")
      val program: ZIO[Any, Throwable, Unit] =
        server.tool(weather) *> server.tool(refresh) *> server.resource(dashboard) *>
          server.runStdio()

      object WeatherApp extends McpServerApp[Stdio, WeatherApp.type]:
        override def tools: List[McpTool[?, ?]] = List(weather, refresh)
        override def staticResources: List[McpStaticResource] = List(dashboard.unlisted)
    """))
  }

  test("docs/apps.md: merge order, the typed metadata values and the client's declaration") {
    assertCompiles(typeCheckErrors("""
      import zio.*
      import zio.json.ast.Json

      case class Args(q: String)
      val owner = Map("com.example/owner" -> (Json.Str("search"): Json))
      val tool = McpTool[Args, String](name = "t")(_.q)
        .withMeta(owner)
        .withUi("ui://search/view")
      val appOnly = tool.withUi(McpUiToolMeta(visibility = Some(List(McpUiVisibility.App))))
      val env = McpTool[Args, String, Any](name = "e")(_.q).withUi("ui://search/view", McpUiVisibility.Model)

      val view = McpStaticResource("ui://search/view", mimeType = Some(McpApps.MimeType))("<html></html>")
        .withContentsMeta(owner)
        .withUi(McpUiResourceMeta(domain = Some("search.example-host.com")))
        .unlisted
      val loaded = McpUiResource.withEnv[Any]("ui://search/loaded", "loaded").effect(ZIO.succeed("<html></html>"))

      val probe = McpTool[Args, String](name = "probe").contextual { (_, ctx) =>
        val types: Option[List[String]] = ctx.flatMap(_.clientUiMimeTypes)
        val html: Boolean = ctx.exists(_.clientSupportsUi)
        val id: String = McpApps.ExtensionId
        s"$types $html $id"
      }
    """))
  }

  test("an McpUiResource with an environment does not register on a server without it") {
    val errors = typeCheckErrors("""
      import zio.*
      trait Store
      val view = McpUiResource.withEnv[Store]("ui://s/v", "v").effect(ZIO.service[Store].as("<html></html>"))
      val server = McpServer("S", "0.1.0")
      val bad = server.resource(view)
    """)
    assert(errors.nonEmpty)
  }
