package downstream

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.{*, given}

// GH #167: `@Param` on the fields of a case class nested below the root argument.

case class NpLine(
    @Param("Account to debit") debit: String,
    @Param(description = "Decimal amount", examples = List("12.50")) amount: String,
    @Param(description = "Free-text memo", required = false) memo: String = ""
) derives JsonCodec

case class NpPost(@Param("Lines to post") lines: List[NpLine]) derives JsonCodec

case class NpBatch(@Param("Nested batch") inner: NpPost) derives JsonCodec

@jsonDiscriminator("kind") sealed trait NpTagged derives JsonCodec
case class NpDebit(@Param("Debit account") account: String) extends NpTagged

sealed trait NpWrapped derives JsonCodec
case class NpCredit(@Param("Credit account") account: String) extends NpWrapped

case class NpLeaf(
    @Param(
      description = "Currency code",
      schema = Some("""{"type":"string","enum":["USD","EUR"]}""")
    ) currency: String,
    @Param(description = "Always sent", required = true) note: Option[String]
) derives JsonCodec

case class NpShapes(
    vector: Vector[NpLine],
    set: Set[NpLine],
    maybe: Option[NpLine],
    maybeMany: Option[List[NpLine]],
    byKey: Map[String, NpLine],
    either: Either[NpLine, NpLeaf],
    tagged: NpTagged,
    wrapped: NpWrapped,
    deep: NpBatch
) derives JsonCodec

/** A user-written schema is advertised as written: the `@Param` below is not merged into it. */
case class NpCustom(@Param("not merged") code: String) derives JsonCodec
object NpCustom:
  val schema = """{"type":"object","properties":{"code":{"type":"string"}},"required":["code"]}"""
  given McpSchema[NpCustom] = McpSchema.instance(schema)

@jsonDiscriminator("kind") sealed trait NpCustomTagged derives JsonCodec
case class NpOwnSchema(@Param(description = "not merged", required = false) code: String)
    extends NpCustomTagged
object NpOwnSchema:
  val schema =
    """{"type":"object","properties":{"code":{"type":"string"}},"required":["code"],"additionalProperties":false}"""
  given McpSchema[NpOwnSchema] = McpSchema.instance(schema)
case class NpAnySchema(count: Int) extends NpCustomTagged
object NpAnySchema:
  val schema = """{"anyOf":[{"type":"object","properties":{"count":{"type":"integer"}}}]}"""
  given McpSchema[NpAnySchema] = McpSchema.instance(schema)
case class NpHoldsTagged(tagged: NpCustomTagged) derives JsonCodec

case class NpHoldsCustom(@Param("The custom value") custom: NpCustom) derives JsonCodec

case class NpOut(@Param("Posted lines") posted: List[NpLine]) derives JsonCodec

object NpAnnotated:

  @Tool(name = Some("post"))
  def post(@Param("Lines to post") lines: List[NpLine]): String = lines.size.toString

  @Tool(name = Some("shapes"))
  def shapes(@Param("All shapes") shapes: NpShapes): String = shapes.toString

/** `@Param` metadata reaches a case class at any depth below the root argument, through every
  * container the schema derivation knows, on both registration paths and in both directions.
  * Compiled into the JVM, Scala.js and Scala Native test modules.
  */
class NestedParamMetadataSpec extends AsyncFunSuite:

  // See StdioLoggingSpec: ScalaTest's serial context does not run ZIO's completions on Scala.js.
  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def run[A](effect: Task[A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

  private def json(text: String): Json =
    text.fromJson[Json].fold(error => fail(s"bad test JSON <$text>: $error"), identity)

  private def definition(server: McpServer[Any], tool: String) =
    server.toolManager.getToolDefinition(tool).getOrElse(fail(s"tool '$tool' is not registered"))

  private def inputSchema(server: McpServer[Any], tool: String): Json =
    json(definition(server, tool).inputSchema.toJsonString)

  private def at(schema: Json, path: String*): Json =
    path.foldLeft(schema)((node, key) => node.asObject.flatMap(_.get(key)).getOrElse(Json.Null))

  private def branch(node: Json, index: Int): Json =
    node.asArray.flatMap(_.lift(index)).getOrElse(Json.Null)

  private def strings(node: Json): List[String] =
    node.asArray.map(_.toList.flatMap(_.asString)).getOrElse(Nil)

  /** The problems with an `NpLine` object schema that should carry every `@Param`. */
  private def lineProblems(line: Json, where: String): List[String] =
    List(
      at(line, "properties", "debit", "description") -> Json.Str("Account to debit"),
      at(line, "properties", "amount", "description") -> Json.Str("Decimal amount"),
      at(line, "properties", "amount", "examples") -> Json.Arr(Json.Str("12.50")),
      at(line, "properties", "memo", "description") -> Json.Str("Free-text memo"),
      at(line, "required") -> Json.Arr(Json.Str("debit"), Json.Str("amount"))
    ).collect { case (actual, expected) if actual != expected =>
      s"$where: expected $expected, got $actual in $line"
    }

  test("the issue's repro: a List of case classes keeps its fields' @Param (typed contract)") {
    val server = McpServer("nested-typed")
    run(server.tool(McpTool[NpPost, String]("post")(_ => ZIO.succeed("ok")))).map { _ =>
      val lines = at(inputSchema(server, "post"), "properties", "lines")
      val problems = lineProblems(at(lines, "items"), "lines.items")
      assert(at(lines, "description") == Json.Str("Lines to post") && problems.isEmpty, problems)
    }
  }

  test("the issue's repro on the annotation path") {
    val server = McpServer("nested-annotated")
    val _ = server.scanAnnotations[NpAnnotated.type]
    val lines = at(inputSchema(server, "post"), "properties", "lines")
    val problems = lineProblems(at(lines, "items"), "lines.items")
    Future.successful(
      assert(at(lines, "description") == Json.Str("Lines to post") && problems.isEmpty, problems)
    )
  }

  /** The problems with the `NpShapes` properties, every one of which should carry `@Param`. */
  private def shapesProblems(props: Json): List[String] =
    val deep = at(props, "deep", "properties", "inner")
    val tagged = branch(at(props, "tagged", "oneOf"), 0)
    val wrapped = at(branch(at(props, "wrapped", "oneOf"), 0), "properties", "NpCredit")
    val leaf = at(branch(at(props, "either", "oneOf"), 1), "properties", "Right")
    lineProblems(at(props, "vector", "items"), "vector") ++
      lineProblems(at(props, "set", "items"), "set") ++
      lineProblems(branch(at(props, "maybe", "anyOf"), 0), "maybe") ++
      lineProblems(at(branch(at(props, "maybeMany", "anyOf"), 0), "items"), "maybeMany") ++
      lineProblems(at(props, "byKey", "additionalProperties"), "byKey") ++
      lineProblems(at(branch(at(props, "either", "oneOf"), 0), "properties", "Left"), "Left") ++
      lineProblems(at(deep, "properties", "lines", "items"), "deep") ++
      List(
        at(deep, "description") -> Json.Str("Nested batch"),
        at(tagged, "properties", "account", "description") -> Json.Str("Debit account"),
        at(tagged, "required") -> Json.Arr(Json.Str("kind"), Json.Str("account")),
        at(wrapped, "properties", "account", "description") -> Json.Str("Credit account"),
        // A `schema` fragment replaces the derived property and keeps the description.
        at(leaf, "properties", "currency") ->
          json("""{"type":"string","enum":["USD","EUR"],"description":"Currency code"}"""),
        at(leaf, "properties", "note", "description") -> Json.Str("Always sent"),
        // An explicit `required = true` puts an `Option` field into `required`.
        at(leaf, "required") -> Json.Arr(Json.Str("currency"), Json.Str("note"))
      ).collect { case (actual, expected) if actual != expected =>
        s"expected $expected, got $actual"
      }

  test("every container, a sealed hierarchy and two levels of nesting carry the metadata") {
    val server = McpServer("nested-shapes")
    run(server.tool(McpTool[NpShapes, String]("shapes")(_ => ZIO.succeed("ok")))).map { _ =>
      val problems = shapesProblems(at(inputSchema(server, "shapes"), "properties"))
      assert(problems.isEmpty, problems.mkString("\n"))
    }
  }

  test("the same shapes as an annotated method's parameter") {
    val server = McpServer("nested-shapes-annotated")
    val _ = server.scanAnnotations[NpAnnotated.type]
    val shapes = at(inputSchema(server, "shapes"), "properties", "shapes")
    val problems = shapesProblems(at(shapes, "properties"))
    Future.successful(
      assert(at(shapes, "description") == Json.Str("All shapes") && problems.isEmpty, problems)
    )
  }

  test("a type with its own McpSchema is advertised as written, at the root and nested") {
    val server = McpServer("nested-custom")
    val program =
      server.tool(McpTool[NpCustom, String]("root")(_ => ZIO.succeed("ok"))) *>
        server.tool(McpTool[NpHoldsCustom, String]("held")(_ => ZIO.succeed("ok")))
    run(program).map { _ =>
      val custom = json(NpCustom.schema)
      val held = at(inputSchema(server, "held"), "properties", "custom")
      val withDescription =
        Json.Obj(custom.asObject.get.fields :+ ("description" -> Json.Str("The custom value")))
      assert(inputSchema(server, "root") == custom && held == withDescription, held)
    }
  }

  test("a discriminated sealed case with its own McpSchema keeps it, with the tag added") {
    val server = McpServer("nested-custom-tagged")
    def call(args: String) =
      val fields = json(args).asObject.map(_.fields.toMap).getOrElse(Map.empty)
      server.toolManager.callTool("tagged", fields, None).either.map(_.isRight)
    val program =
      for
        _ <- server.tool(McpTool[NpHoldsTagged, String]("tagged")(_ => ZIO.succeed("ok")))
        closed <- call("""{"tagged":{"kind":"NpOwnSchema","code":"x"}}""")
        extra <- call("""{"tagged":{"kind":"NpOwnSchema","code":"x","other":1}}""")
        any <- call("""{"tagged":{"kind":"NpAnySchema","count":2}}""")
      yield (closed, extra, any)
    run(program).map { (closed, extra, any) =>
      val variants = at(inputSchema(server, "tagged"), "properties", "tagged", "oneOf")
      // An object schema: the tag is merged in, so a closed schema accepts it.
      val merged = json(
        """{"type":"object","properties":{"code":{"type":"string"},"kind":{"const":"NpOwnSchema"}},""" +
          """"additionalProperties":false,"required":["code","kind"]}"""
      )
      // Any other schema: combined with the tag through allOf.
      val combined = json(
        s"""{"allOf":[${NpAnySchema.schema},""" +
          """{"type":"object","properties":{"kind":{"const":"NpAnySchema"}},"required":["kind"]}]}"""
      )
      assert(
        branch(variants, 0) == merged && branch(variants, 1) == combined &&
          closed && !extra && any,
        s"$variants closed=$closed extra=$extra any=$any"
      )
    }
  }

  test("an outputSchema carries nested @Param too; an explicit required = false holds there") {
    val server = McpServer("nested-output")
    val tool = McpTool[NpPost, NpOut]("post-out")(in => ZIO.succeed(NpOut(in.lines))).withOutputSchema
    run(server.tool(tool)).map { _ =>
      val out = definition(server, "post-out").outputSchema
        .map(schema => json(schema.toJson))
        .getOrElse(fail("no outputSchema"))
      val posted = at(out, "properties", "posted")
      val problems = lineProblems(at(posted, "items"), "posted.items")
      assert(at(posted, "description") == Json.Str("Posted lines") && problems.isEmpty, problems)
    }
  }
