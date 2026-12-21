package com.tjclp.fastmcp
package macros

import scala.compiletime.testing.{typeCheckErrors, Error}

import org.scalatest.funsuite.AnyFunSuite
import zio.json.ast.Json

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.macros.MacroDxHarness.{assertSomeMessageContains, messages}
import com.tjclp.fastmcp.macros.RegistrationMacro.scanAnnotations
import com.tjclp.fastmcp.server.*
import com.tjclp.fastmcp.server.transport.JvmTransportBackend.given

object BadToolMetaNotJson:
  @Tool(meta = Some("not json {")) def t(x: String): String = x

object BadToolMetaNotObject:
  @Tool(meta = Some("[1, 2]")) def t(x: String): String = x

object BadToolMetaNonLiteral:
  val computed: String = "{}"
  @Tool(meta = Some(computed)) def t(x: String): String = x

object BadResourceMetaNotJson:
  @Resource("bad://a", meta = Some("{oops")) def r(): String = "r"

object BadResourceContentsMetaNotObject:
  @Resource("bad://b", contentsMeta = Some("\"text\"")) def r(): String = "r"

object BadResourceMetaPositional:
  @Resource("bad://c", None, None, None, Some("true"), Some("{}")) def r(): String = "r"

object BadResourceContentsMetaNonLiteral:
  val computed: Option[String] = Some("{}")
  @Resource("bad://d/{id}", contentsMeta = computed) def r(id: String): String = id

object GoodMetaConstants:
  final val ToolMeta = """{"a": 1}"""
  @Tool(name = Some("constant_meta"), meta = Some(ToolMeta)) def t(x: String): String = x
  @Tool(name = Some("no_meta"), meta = None) def u(x: String): String = x

/** The compile-time checks on `@Tool(meta)`, `@Resource(meta)` and `@Resource(contentsMeta)`
  * (TJC-7018): the literal has to be a JSON object, as `@Param(schema)` has to be a schema.
  */
class MetaAnnotationDiagnosticsTest extends AnyFunSuite:

  test("@Tool(meta) that is not JSON is a compile-time error") {
    val errs: List[Error] =
      typeCheckErrors("""McpServer("s").scanAnnotations[BadToolMetaNotJson.type]""")
    assertSomeMessageContains(errs, "@Tool(meta) is not valid JSON", "must be a JSON object")
    assert(errs.sizeIs == 1, messages(errs))
  }

  test("@Tool(meta) that is JSON but not an object is a compile-time error") {
    val errs: List[Error] =
      typeCheckErrors("""McpServer("s").scanAnnotations[BadToolMetaNotObject.type]""")
    assertSomeMessageContains(errs, "@Tool(meta) must be a JSON object", "a JSON array")
  }

  test("a non-literal @Tool(meta) gets the diagnostic of every other annotation argument") {
    val errs: List[Error] =
      typeCheckErrors("""McpServer("s").scanAnnotations[BadToolMetaNonLiteral.type]""")
    assertSomeMessageContains(errs, "@Tool(meta) must be a literal Option[String]", "computed")
  }

  test("@Resource(meta) and @Resource(contentsMeta) are checked the same way") {
    assertSomeMessageContains(
      typeCheckErrors("""McpServer("s").scanAnnotations[BadResourceMetaNotJson.type]"""),
      "@Resource(meta) is not valid JSON"
    )
    assertSomeMessageContains(
      typeCheckErrors("""McpServer("s").scanAnnotations[BadResourceContentsMetaNotObject.type]"""),
      "@Resource(contentsMeta) must be a JSON object",
      "a JSON string"
    )
    // Positional arguments are read too; unlike a schema, `true` is not a `_meta` value.
    assertSomeMessageContains(
      typeCheckErrors("""McpServer("s").scanAnnotations[BadResourceMetaPositional.type]"""),
      "@Resource(meta) must be a JSON object",
      "a JSON boolean"
    )
    assertSomeMessageContains(
      typeCheckErrors(
        """McpServer("s").scanAnnotations[BadResourceContentsMetaNonLiteral.type]"""
      ),
      "@Resource(contentsMeta) must be a literal Option[String]"
    )
  }

  test("a `final val` constant and None are accepted") {
    val server = McpServer("meta-constants")
    val _ = server.scanAnnotations[GoodMetaConstants.type]
    assert(
      server.toolManager.getToolDefinition("constant_meta").flatMap(_.meta) ==
        Some(Map("a" -> Json.Num(1)))
    )
    assert(server.toolManager.getToolDefinition("no_meta").exists(_.meta.isEmpty))
  }

  test("withOutputSchema on a tool that returns StructuredToolResult is a compile-time error") {
    val errs: List[Error] = typeCheckErrors(
      """McpTool[downstream.MetaArgs, com.tjclp.fastmcp.core.StructuredToolResult](name = "t")(a =>
           zio.ZIO.succeed(downstream.MetaContracts.built(a.q))
         ).withOutputSchema"""
    )
    assertSomeMessageContains(errs, "returns StructuredToolResult", "withOutputSchemaOf[A]")
  }

  test("metaLiteralProblem: only an object passes, everything else is named") {
    assert(MacroUtils.metaLiteralProblem("@Tool(meta)", """{"a":{"b":[1]}}""").isEmpty)
    assert(MacroUtils.metaLiteralProblem("@Tool(meta)", "{}").isEmpty)
    for (literal, kind) <- List(
        "true" -> "a JSON boolean",
        "\"s\"" -> "a JSON string",
        "1" -> "a JSON number",
        "[]" -> "a JSON array",
        "null" -> "null"
      )
    do
      assert(
        MacroUtils.metaLiteralProblem("@Tool(meta)", literal).exists(_.endsWith(s"is $kind.")),
        literal
      )
    assert(MacroUtils.metaLiteralProblem("@Tool(meta)", "{").exists(_.contains("not valid JSON")))
  }

  test("metaFromLiteral reads the object the expansion embeds") {
    assert(MacroUtils.metaFromLiteral("""{"a": "b"}""") == Map("a" -> Json.Str("b")))
    assertThrows[IllegalStateException](MacroUtils.metaFromLiteral("[]"))
  }
