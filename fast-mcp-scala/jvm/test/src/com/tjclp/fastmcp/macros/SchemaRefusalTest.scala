package com.tjclp.fastmcp
package macros

import scala.compiletime.testing.{typeCheckErrors, Error}

import org.scalatest.funsuite.AnyFunSuite
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.EmbeddedSchema
import com.tjclp.fastmcp.macros.MacroDxHarness.{assertSomeMessageContains, messages}
import com.tjclp.fastmcp.{given, *}

case class SrAliased(@jsonAliases("n") @Param("N", schema = Some("""{"maximum":10}""")) count: Int)
case class SrHoldsAliased(many: List[SrAliased])
@jsonMemberNames(CustomCase(_.toUpperCase)) case class SrCustomNames(count: Int)
case class SrDangling(
    @Param("x", schema = Some("""{"$ref":"#/$defs/Missing"}""")) x: String
)
case class SrOther(
    @Param("x", schema = Some("""{"$ref":"https://example.com/s.json#/x"}""")) x: String
)
case class SrNone()

object SrAliasedTool:
  @Tool def t(args: SrAliased): String = args.toString

object SrDanglingTool:
  @Tool def t(@Param("x", schema = Some("""{"$ref":"#/properties/y"}""")) x: String): String = x

/** TJC-9386: what the schema macros refuse, because the advertised schema could not describe what the
  * decoder reads, or would refer to nothing.
  */
class SchemaRefusalTest extends AnyFunSuite:

  test("13: @jsonAliases on an input field is refused at every depth and on both paths") {
    val root: List[Error] = typeCheckErrors("""McpTool[SrAliased, String]("a")(_ => "ok")""")
    assertSomeMessageContains(root, "@jsonAliases", "'count'", "McpInputCodec")
    val nested: List[Error] = typeCheckErrors("""McpTool[SrHoldsAliased, String]("a")(_ => "ok")""")
    assertSomeMessageContains(nested, "@jsonAliases", "'count'")
    val annotated: List[Error] =
      typeCheckErrors("""McpServer("a").scanAnnotations[SrAliasedTool.type]""")
    assertSomeMessageContains(annotated, "@jsonAliases", "'count'")
  }

  test("13: the encoder ignores aliases, so an output type may have them") {
    val errors: List[Error] = typeCheckErrors(
      """McpTool[SrNone, SrAliased]("a")(_ => SrAliased(1)).withOutputSchema"""
    )
    assert(errors.isEmpty, messages(errors))
  }

  test("13: a @jsonMemberNames function that cannot run at compile time is refused") {
    val errors: List[Error] = typeCheckErrors("""McpTool[SrCustomNames, String]("a")(_ => "ok")""")
    assertSomeMessageContains(errors, "@jsonMemberNames", "@jsonField", "McpInputCodec")
  }

  test("29: a local $ref of a @Param(schema) literal must resolve in the literal") {
    val field: List[Error] = typeCheckErrors("""McpTool[SrDangling, String]("a")(_ => "ok")""")
    assertSomeMessageContains(field, "@Param(schema)", "#/$defs/Missing")
    val parameter: List[Error] =
      typeCheckErrors("""McpServer("a").scanAnnotations[SrDanglingTool.type]""")
    assertSomeMessageContains(parameter, "@Param(schema)", "#/properties/y")
    val remote: List[Error] = typeCheckErrors("""McpTool[SrOther, String]("a")(_ => "ok")""")
    assert(remote.isEmpty, messages(remote))
  }

  private def json(text: String): Json = text.fromJson[Json].fold(e => fail(e), identity)

  test("29: references are rewritten to where the document ended up; data and names are not") {
    val document = json(
      """{"$id":"https://example.com/s","properties":{"$ref":{"$ref":"#/$defs/A"},"b":{"$ref":"#"}},
        |"const":{"$ref":"#/$defs/A"},"items":{"$ref":"other.json#/x"},"$defs":{"A":true}}""".stripMargin
    )
    val whole = Json.Obj("anyOf" -> Json.Arr(Json.Obj("properties" -> Json.Obj("a/b ~%é" -> EmbeddedSchema.mark(document)))))
    val resolved = EmbeddedSchema.resolve(whole)
    val at = "#/anyOf/0/properties/a~1b%20~0%25%C3%A9"
    val expected = json(
      s"""{"properties":{"$$ref":{"$$ref":"$at/$$defs/A"},"b":{"$$ref":"$at"}},
         |"const":{"$$ref":"#/$$defs/A"},"items":{"$$ref":"other.json#/x"},"$$defs":{"A":true}}""".stripMargin
    )
    assert(EmbeddedSchema.locate(resolved, at).contains(expected))
    assert(EmbeddedSchema.locate(resolved, s"$at/$$defs/A").contains(Json.Bool(true)))
    // At the root of the tool's schema nothing moves.
    assert(EmbeddedSchema.resolve(EmbeddedSchema.mark(document)) == document)
  }
