package com.tjclp.fastmcp
package macros

import scala.compiletime.testing.{typeCheckErrors, Error}

import org.scalatest.funsuite.AnyFunSuite
import zio.json.*

import com.tjclp.fastmcp.{given, *}
import com.tjclp.fastmcp.macros.MacroDxHarness.{assertSomeMessageContains, messages}

case class NpnBad(@Param(description = "x", required = false) x: Int) derives JsonCodec
case class NpnMapArgs(byKey: Map[String, NpnBad]) derives JsonCodec
case class NpnSetArgs(set: Set[NpnBad]) derives JsonCodec

sealed trait NpnSealed derives JsonCodec
case class NpnCase(@Param(description = "y", required = false) y: Int) extends NpnSealed
case class NpnSealedArgs(sealedField: NpnSealed) derives JsonCodec

case class NpnFine(@Param(description = "z", required = false) z: Int = 0) derives JsonCodec
case class NpnFineArgs(byKey: Map[String, NpnFine]) derives JsonCodec

/** GH #167: `@Param` is read at every depth, so `required = false` on a field that is neither an
  * `Option` nor defaulted is refused there too. Until 1.2.0 a `Set` element, a map value, an
  * `Either` side or a sealed case was never read, and the annotation was ignored.
  */
class NestedParamNegativeTest extends AnyFunSuite:

  test("required = false on a non-Option, non-defaulted field of a map value is refused") {
    val errs: List[Error] = typeCheckErrors("""McpTool[NpnMapArgs, String]("m")(_ => "ok")""")
    assertSomeMessageContains(errs, "marked as required=false", "'x'", "NpnBad")
  }

  test("required = false on a non-Option, non-defaulted field of a Set element is refused") {
    val errs: List[Error] = typeCheckErrors("""McpTool[NpnSetArgs, String]("s")(_ => "ok")""")
    assertSomeMessageContains(errs, "marked as required=false", "'x'", "NpnBad")
  }

  test("required = false on a non-Option, non-defaulted field of a sealed case is refused") {
    val errs: List[Error] = typeCheckErrors("""McpTool[NpnSealedArgs, String]("c")(_ => "ok")""")
    assertSomeMessageContains(errs, "marked as required=false", "'y'", "NpnCase")
  }

  test("control: required = false on a defaulted field of a map value compiles") {
    val errs: List[Error] = typeCheckErrors("""McpTool[NpnFineArgs, String]("f")(_ => "ok")""")
    assert(errs.isEmpty, messages(errs))
  }
