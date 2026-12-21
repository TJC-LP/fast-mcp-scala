package com.tjclp.fastmcp.surface

import scala.compiletime.testing.typeCheckErrors

import org.scalatest.funsuite.AnyFunSuite

import com.tjclp.fastmcp.{given, *}

/** Every `docs/extensions.md` snippet type-checks with the root import alone: the extension value,
  * the effectful and the declarative registration, the context accessors, and the environment
  * check on registration.
  */
class ExtensionsRootImportTest extends AnyFunSuite:

  private def assertCompiles(errors: List[scala.compiletime.testing.Error]): org.scalatest.Assertion =
    assert(errors == Nil, s"unexpected errors: ${errors.map(_.message).mkString("\n---\n")}")

  test("docs/extensions.md: the worked example needs only the root import") {
    assertCompiles(typeCheckErrors("""
      import zio.*
      import zio.json.*

      case class EchoParams(text: String) derives JsonCodec
      case class EchoResult(text: String) derives JsonCodec

      val echo: McpExtension[Any] = McpExtension("com.example/echo").requiringClient
        .method("com.example/echo") { (params: EchoParams, ctx: McpContext) =>
          ZIO.succeed(EchoResult(params.text))
        }

      val server = McpServer("ExtensionServer", "0.1.0")
      val program: ZIO[Any, Throwable, Unit] = server.extension(echo) *> server.runStdio()

      object ExampleServer extends McpServerApp[Stdio, ExampleServer.type]:
        override def extensions: List[McpExtension[Any]] = List(echo)
    """))
  }

  test("docs/extensions.md: settings, a revision and the context accessors") {
    assertCompiles(typeCheckErrors("""
      import zio.*
      import zio.json.ast.Json

      val ui = McpExtension("com.example/ui", Json.Obj("mimeTypes" -> Json.Arr(Json.Str("text/html"))))
        .withRevision("2")

      case class Args(q: String)
      val tool = McpTool[Args, String](name = "render").contextual { (args, ctx) =>
        val declared: Option[Json] = ctx.flatMap(_.clientExtension("com.example/ui"))
        val any: Boolean = ctx.exists(_.clientDeclaresExtension("com.example/ui"))
        val sameRevision: Boolean = ctx.exists(ui.enabledFor)
        val settings: Option[Json] = ctx.flatMap(ui.clientSettings)
        if sameRevision then "html" else "text"
      }
      val checked: Either[String, Unit] = McpExtension.validateId("com.example/ui")
    """))
  }

  test("an extension that needs an environment registers only on a server that provides it") {
    val setup = """
      import zio.*
      import zio.json.*
      trait Store
      case class P(text: String) derives JsonCodec
      val stored: McpExtension[Store] = McpExtension("com.example/store")
        .method("com.example/store/put")((p: P, _: McpContext) => ZIO.service[Store].as(p))
    """
    assertCompiles(typeCheckErrors(setup + """
      val typed = McpServer.typed[Store]("s")
      val ok = typed.extension(stored)
    """))
    val errors = typeCheckErrors(setup + """
      val plain = McpServer("s")
      val no = plain.extension(stored)
    """)
    assert(errors.nonEmpty, "an McpExtension[Store] registered on an McpServer[Any]")
  }
