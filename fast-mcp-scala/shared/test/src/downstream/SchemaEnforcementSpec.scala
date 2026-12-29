package downstream

import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.{*, given}

// TJC-9386: the value a handler receives is the value the advertised schema was checked against.

/** What the handlers below were called with. */
object SeReceived:
  private val calls = new AtomicReference[List[Any]](Nil)

  def apply(value: Any): String =
    val _ = calls.updateAndGet(value :: _)
    "ok"

  def drain(): List[Any] = calls.getAndSet(Nil)

// ---- numbers that become a Double or a Float ----

case class SeFloats(
    @Param("p", schema = Some("""{"type":"number","exclusiveMinimum":0,"exclusiveMaximum":1}"""))
    double: Option[Double] = None,
    @Param("p", schema = Some("""{"type":"number","exclusiveMinimum":0,"exclusiveMaximum":1}"""))
    float: Option[Float] = None,
    @Param("p", schema = Some("""{"type":"number","exclusiveMinimum":0,"exclusiveMaximum":1}"""))
    decimal: Option[BigDecimal] = None,
    @Param("p", schema = Some("""{"type":"number","not":{"const":0.5}}""")) not: Option[Double] = None,
    @Param("p", schema = Some("""{"type":"number","maximum":0.1}""")) upTo: Option[Double] = None,
    free: Option[Double] = None,
    count: Option[Int] = None,
    byKey: Map[String, Double] = Map.empty
)
case class SeFloatsNested(inner: List[SeFloats])

object SeFloatTools:
  private final val Open = """{"type":"number","exclusiveMinimum":0,"exclusiveMaximum":1}"""

  @Tool(name = Some("double"))
  def double(@Param("p", schema = Some(Open)) value: Double): String = SeReceived(value)

  @Tool(name = Some("float"))
  def float(@Param("p", schema = Some(Open)) value: Float): String = SeReceived(value)

  @Tool(name = Some("nested"))
  def nested(args: SeFloatsNested): String = SeReceived(args)

  @Prompt(name = Some("ratio"))
  def ratio(value: Double): String = SeReceived(value)

  @Resource("se://ratio/{value}")
  def ratioOf(value: Double): String = SeReceived(value)

// ---- repeated member names ----

object SeRepeatedTools:
  private final val NotAdmin = """{"type":"object","not":{"properties":{"role":{"const":"admin"}},"required":["role"]}}"""
  private final val OneShape =
    """{"type":"object","oneOf":[{"properties":{"role":{"const":"admin"}},"required":["role"]},{"properties":{"role":{"type":"string"}},"required":["role"]}]}"""

  case class User(role: String)

  @Tool(name = Some("raw"))
  def raw(@Param("u", schema = Some(NotAdmin)) user: Json): String = SeReceived(user)

  @Tool(name = Some("map"))
  def map(@Param("u", schema = Some(NotAdmin)) user: Map[String, String]): String = SeReceived(user)

  @Tool(name = Some("product"))
  def product(@Param("u", schema = Some(NotAdmin)) user: User): String = SeReceived(user)

  @Tool(name = Some("oneof"))
  def oneof(@Param("u", schema = Some(OneShape)) user: Map[String, String]): String = SeReceived(user)

  @Tool(name = Some("deep"))
  def deep(items: List[Map[String, Json]]): String = SeReceived(items)

// ---- zio-json field names ----

object SeNames:
  final val Amount = "amount_usd"

case class SeRenamed(
    @jsonField(SeNames.Amount)
    @Param("Amount", schema = Some("""{"type":"integer","minimum":1,"maximum":10}""")) amount: Int,
    @jsonField("the_note") @Param(description = "Note", required = true) note: Option[String]
)

@jsonMemberNames(SnakeCase)
case class SeSnake(
    @Param("Size", schema = Some("""{"type":"integer","maximum":10}""")) pageSize: Int = 1,
    @jsonField("Verbatim") someFlag: Boolean = false
)

case class SeOut(@jsonField("the_total") total: Int, @jsonExclude secret: String = "s")

object SeNamedTools:
  @Tool(name = Some("renamed"))
  def renamed(args: SeRenamed): String = SeReceived(args)

  @Tool(name = Some("snake"))
  def snake(args: List[SeSnake]): String = SeReceived(args)

// ---- fragments without a type ----

case class SeUntypedField(
    @Param("n", schema = Some("""{"minimum":1,"maximum":10}""")) size: Long,
    @Param("n", schema = Some("""{"minimum":1,"maximum":10}""")) maybe: Option[Int] = None
)

object SeUntypedTools:
  private final val Bounds = """{"minimum":1,"maximum":10}"""

  @Tool(name = Some("int"))
  def int(@Param("n", schema = Some(Bounds)) value: Int): String = SeReceived(value)

  @Tool(name = Some("double"))
  def double(@Param("n", schema = Some(Bounds)) value: Double): String = SeReceived(value)

  @Tool(name = Some("decimal"))
  def decimal(@Param("n", schema = Some(Bounds)) value: BigDecimal): String = SeReceived(value)

  @Tool(name = Some("option"))
  def option(@Param("n", schema = Some(Bounds)) value: Option[Int]): String = SeReceived(value)

  @Tool(name = Some("items"))
  def items(
      @Param("n", schema = Some("""{"type":"array","items":{"minimum":1,"maximum":10}}""")) value: List[Int]
  ): String = SeReceived(value)

  @Tool(name = Some("values"))
  def values(
      @Param("n", schema = Some("""{"additionalProperties":{"minimum":1,"maximum":10}}""")) value: Map[String, Int]
  ): String = SeReceived(value)

  @Tool(name = Some("field"))
  def field(value: SeUntypedField): String = SeReceived(value)

  @Tool(name = Some("ref"))
  def ref(
      @Param("n", schema = Some("""{"$ref":"#/$defs/n","$defs":{"n":{"minimum":1,"maximum":10}}}""")) value: Int
  ): String = SeReceived(value)

  @Tool(name = Some("anyof"))
  def anyof(
      @Param("n", schema = Some("""{"anyOf":[{"minimum":1,"maximum":10},{"const":0}]}""")) value: Int
  ): String = SeReceived(value)

  @Tool(name = Some("union"))
  def union(
      @Param("n", schema = Some("""{"type":["integer","string"],"minimum":1}""")) value: Int
  ): String = SeReceived(value)

  @Tool(name = Some("mixed"))
  def mixed(
      @Param("n", schema = Some("""{"anyOf":[{"type":"string","maxLength":1},{"minimum":1,"maximum":10}]}""")) value: Int
  ): String = SeReceived(value)

  @Tool(name = Some("enumerated"))
  def enumerated(@Param("n", schema = Some("""{"enum":["1","2",3]}""")) value: Int): String =
    SeReceived(value)

// ---- local references in embedded schemas ----

/** `Name` is defined in every schema below, each time with another content. */
case class SeFilter(field: String) derives JsonCodec
object SeFilter:
  given McpSchema[SeFilter] = McpSchema.instance(
    """{"type":"object","properties":{"field":{"$ref":"#/$defs/Name"}},"required":["field"],"$defs":{"Name":{"enum":["a","b"]}}}"""
  )

case class SeOrder(field: String)
object SeOrder:
  given McpInputCodec[SeOrder] = McpInputCodec.fromJsonDecoder(
    """{"type":"object","properties":{"field":{"$ref":"#/definitions/Name"}},"required":["field"],"definitions":{"Name":{"enum":["c"]}}}"""
  )(DeriveJsonDecoder.gen[SeOrder])

/** Points at a sibling property and, through `#`, at the document itself. */
case class SeTree(name: String, alias: Option[String] = None, child: Option[Json] = None)
    derives JsonCodec
object SeTree:
  given McpSchema[SeTree] = McpSchema.instance(
    """{"type":"object","properties":{"name":{"type":"string","maxLength":2},"alias":{"$ref":"#/properties/name"},"child":{"$ref":"#"}},"required":["name"]}"""
  )

@jsonDiscriminator("kind") sealed trait SeTagged
case class SeByFilter(field: String) extends SeTagged derives JsonCodec
object SeByFilter:
  given McpSchema[SeByFilter] = SeFilterLike
  private def SeFilterLike: McpSchema[SeByFilter] = McpSchema.instance(McpSchema[SeFilter].jsonSchema)

case class SeRefs(
    filter: Option[SeFilter] = None,
    order: Option[SeOrder] = None,
    many: List[SeFilter] = Nil,
    byKey: Map[String, SeOrder] = Map.empty,
    tagged: Option[SeTagged] = None,
    tree: Option[SeTree] = None,
    @jsonField("odd key/~%é") odd: Option[SeFilter] = None,
    @Param(
      "f",
      schema = Some("""{"$ref":"#/$defs/Name","$defs":{"Name":{"type":"string","enum":["d"]}}}""")
    ) fragment: String = "d"
)

object SeRefTools:
  @Tool(name = Some("filter"))
  def filter(@Param("A filter") filter: SeFilter): String = SeReceived(filter)

  @Tool(name = Some("refs"))
  def refs(args: SeRefs): String = SeReceived(args)

  @Tool(name = Some("fragment"))
  def fragment(
      @Param(
        "f",
        schema = Some("""{"$ref":"#/$defs/Name","$defs":{"Name":{"type":"string","enum":["d"]}}}""")
      ) value: String
  ): String = SeReceived(value)

// ---- limits ----

final class SeEmbedded(val size: Int)
object SeEmbedded:
  given McpDecoder[SeEmbedded] with
    def decode(name: String, rawValue: Any, context: McpDecodeContext): SeEmbedded =
      rawValue match
        case Json.Str(text) => new SeEmbedded(context.parseJsonObject(name, text).size)
        case text: String => new SeEmbedded(context.parseJsonObject(name, text).size)
        case other => throw new IllegalArgumentException(s"unexpected ${other.getClass}")
  given McpSchema[SeEmbedded] = McpSchema.instance("""{"type":"string"}""")

object SeLimitTools:
  @Tool(name = Some("number"))
  def number(@Param("n", schema = Some("""{"type":["number","string"]}""")) value: BigDecimal): String =
    SeReceived(value)

  @Tool(name = Some("embedded"))
  def embedded(value: SeEmbedded): String = SeReceived(value)

  @Prompt(name = Some("number"))
  def numberPrompt(value: BigDecimal): String = SeReceived(value)

  @Resource("se://number/{value}")
  def numberResource(value: BigDecimal): String = SeReceived(value)

/** Runs on the JVM, Scala.js and Scala Native: the validator and the decoders meet on numbers, and
  * the three platforms do not have the same `Float` and `Double`.
  */
class SchemaEnforcementSpec extends AsyncFunSuite:

  // See StdioLoggingSpec: ScalaTest's serial context does not run ZIO's completions on Scala.js.
  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def run[A](effect: Task[A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

  private def json(text: String): Json =
    text.fromJson[Json].fold(error => fail(s"bad test JSON <$text>: $error"), identity)

  private def fields(text: String): Map[String, Json] =
    json(text).asObject.map(_.fields.toMap).getOrElse(Map.empty)

  /** The outcome of one call and what the handler was called with. */
  private def call(
      server: McpServer[Any],
      tool: String,
      arguments: String
  ): Task[(Either[String, Any], List[Any])] =
    ZIO.succeed(SeReceived.drain()) *>
      server.toolManager
        .callTool(tool, fields(arguments), None)
        .mapError(error => String.valueOf(error.getMessage))
        .either
        .map(outcome => (outcome, SeReceived.drain()))

  /** Problems with calls that must not reach the handler. */
  private def refused(server: McpServer[Any], calls: (String, String)*): Task[List[String]] =
    ZIO
      .foreach(calls.toList) { (tool, arguments) =>
        call(server, tool, arguments).map { (outcome, received) =>
          Option.when(outcome.isRight || received.nonEmpty)(s"$tool $arguments ran: $received")
        }
      }
      .map(_.flatten)

  private def accepted(server: McpServer[Any], calls: (String, String)*): Task[List[String]] =
    ZIO
      .foreach(calls.toList) { (tool, arguments) =>
        call(server, tool, arguments).map { (outcome, received) =>
          Option.when(outcome.isLeft || received.length != 1)(s"$tool $arguments: $outcome")
        }
      }
      .map(_.flatten)

  private def holds(problems: Task[List[String]]*): Future[org.scalatest.Assertion] =
    run(ZIO.foreach(problems.toList)(identity)).map(all =>
      assert(all.flatten.isEmpty, all.flatten.mkString("\n"))
    )

  /** Half an ulp of 1 is about 1.1e-16 in a Double and 6e-8 in a Float. */
  private val NearOne = "0.99999999999999999999"
  private val NearOneFloat = "0.99999999"

  test("07: a number that rounds onto an excluded bound is refused") {
    val server = McpServer("se-floats")
    val _ = server.scanAnnotations[SeFloatTools.type]
    holds(
      server.tool(McpTool[SeFloats, String]("typed")(in => ZIO.succeed(SeReceived(in)))).as(Nil),
      refused(
        server,
        "double" -> s"""{"value":$NearOne}""",
        "double" -> """{"value":1e-400}""",
        "float" -> s"""{"value":$NearOneFloat}""",
        "float" -> """{"value":1e-50}""",
        "nested" -> s"""{"args":{"inner":[{"double":$NearOne}]}}""",
        "nested" -> s"""{"args":{"inner":[{"float":$NearOneFloat}]}}""",
        "typed" -> s"""{"double":$NearOne}""",
        "typed" -> s"""{"float":$NearOneFloat}""",
        "typed" -> """{"not":0.50000000000000000001}""",
        // A sibling that keeps the exact value does not vouch for the one that does not.
        "typed" -> s"""{"decimal":$NearOne,"double":$NearOne}""",
        "typed" -> s"""{"double":$NearOneFloat,"float":$NearOneFloat}"""
      ),
      accepted(
        server,
        "double" -> s"""{"value":$NearOneFloat}""",
        "double" -> """{"value":1e-50}""",
        "float" -> """{"value":0.5}""",
        "typed" -> s"""{"decimal":$NearOne}""",
        "typed" -> s"""{"free":$NearOne}""",
        "typed" -> s"""{"double":$NearOneFloat,"count":1}""",
        "typed" -> """{"upTo":0.1,"not":0.25}"""
      )
    )
  }

  test("07: the refusal names the location and the constraint") {
    val server = McpServer("se-floats-message")
    val _ = server.scanAnnotations[SeFloatTools.type]
    run(call(server, "double", s"""{"value":$NearOne}""")).map { (outcome, _) =>
      assert(outcome == Left("Invalid arguments for tool 'double': 'value' must be < 1"))
    }
  }

  test("07: a number outside the range of the target type is refused, on every kind of handler") {
    val server =
      McpServer("se-range", settings = McpServerSettings(validateToolInput = false))
    val _ = server.scanAnnotations[SeFloatTools.type]
    def prompt(value: String) =
      server.promptManager.getPrompt("ratio", Map("value" -> Json.Str(value)), None).either
    def resource(value: String) = server.resourceManager.readResource(s"se://ratio/$value", None).either
    holds(
      server.tool(McpTool[SeFloats, String]("typed")(in => ZIO.succeed(SeReceived(in)))).as(Nil),
      refused(
        server,
        "double" -> """{"value":1e400}""",
        "double" -> """{"value":-1e400}""",
        "double" -> """{"value":1e-400}""",
        "double" -> """{"value":"1e400"}""",
        "double" -> """{"value":"NaN"}""",
        "float" -> """{"value":1e39}""",
        "float" -> """{"value":1e-50}""",
        "typed" -> """{"free":1e400}""",
        "typed" -> """{"byKey":{"1e400":1e400}}""",
        "typed" -> """{"decimal":1e400,"free":1e400}"""
      ),
      accepted(
        server,
        "double" -> """{"value":1e39}""",
        "double" -> """{"value":0.0e-400}""",
        "typed" -> """{"decimal":1e400}""",
        "typed" -> """{"free":1e-50,"count":0}""",
        "typed" -> """{"free":1.7976931348623157e308}"""
      ),
      ZIO.foreach(List("1e400", "1e-400", "Infinity", "NaN", "9" * 310)) { value =>
        (ZIO.succeed(SeReceived.drain()) *> prompt(value) <*> resource(value)).map((p, r) =>
          val received = SeReceived.drain()
          Option.when(p.isRight || r.isRight || received.nonEmpty)(s"$value: $p $r $received")
        )
      }.map(_.flatten),
      (prompt("0.25") <*> resource("0.25")).map((p, r) =>
        List(p, r).collect { case Left(error) => s"0.25: $error" }
      )
    )
  }

  test("08: an object that repeats a member name never reaches a handler") {
    val server = McpServer("se-repeated")
    val _ = server.scanAnnotations[SeRepeatedTools.type]
    val both = List(
      """{"role":"admin","role":"user"}""",
      """{"role":"user","role":"admin"}"""
    )
    val calls =
      for
        tool <- List("raw", "map", "product", "oneof")
        user <- both
      yield tool -> s"""{"user":$user}"""
    holds(
      refused(server, calls*),
      refused(
        server,
        "deep" -> """{"items":[{"a":{"b":[{"x":1,"y":2,"x":1}]}}]}""",
        "deep" -> (1 to 40).map(i => s""""k$i":0""").mkString("""{"items":[{""", ",", ""","k7":1}]}""")
      ),
      accepted(
        server,
        "raw" -> """{"user":{"role":"user"}}""",
        "map" -> """{"user":{"role":"user","a":"b"}}""",
        "deep" -> """{"items":[{"a":1},{"a":1}]}"""
      ),
      call(server, "raw", s"""{"user":${both.head}}""").map { (outcome, _) =>
        List(outcome).collect { case Left(message) if message.contains("role") => message }
      }
    )
  }

  test("13: a renamed field is described, and enforced, under the name the decoder reads") {
    val server = McpServer("se-named")
    val _ = server.scanAnnotations[SeNamedTools.type]
    holds(
      server.tool(McpTool[SeRenamed, String]("typed")(in => ZIO.succeed(SeReceived(in)))).as(Nil),
      refused(
        server,
        "renamed" -> """{"args":{"amount_usd":11,"the_note":"n"}}""",
        "renamed" -> """{"args":{"amount":5,"amount_usd":11,"the_note":"n"}}""",
        "renamed" -> """{"args":{"amount_usd":5}}""",
        "typed" -> """{"amount_usd":11,"the_note":"n"}""",
        "snake" -> """{"args":[{"page_size":11}]}"""
      ),
      accepted(
        server,
        "renamed" -> """{"args":{"amount_usd":5,"the_note":"n"}}""",
        "typed" -> """{"amount_usd":5,"the_note":"n"}""",
        "snake" -> """{"args":[{"page_size":5,"Verbatim":true}]}"""
      )
    )
  }

  test("13: an outputSchema names the members the encoder writes") {
    val server = McpServer("se-out")
    val tool = McpTool[SeNoArgs, SeOut]("out")(_ => ZIO.succeed(SeOut(1))).withOutputSchema
    run(server.tool(tool)).map { _ =>
      val schema = server.toolManager.getToolDefinition("out").flatMap(_.outputSchema).map(_.toJson)
      val expected =
        """{"type":"object","properties":{"the_total":{"type":"integer"}},"required":["the_total"]}"""
      assert(schema.map(json) == Some(json(expected)))
    }
  }

  test("22: a fragment without a type keeps the type of the number it describes") {
    val server = McpServer("se-untyped")
    val _ = server.scanAnnotations[SeUntypedTools.type]
    val scalars = List("int", "double", "decimal", "option", "ref", "anyof")
    holds(
      server.tool(McpTool[SeUntypedField, String]("typed")(in => ZIO.succeed(SeReceived(in)))).as(Nil),
      refused(server, scalars.map(_ -> """{"value":"5000"}""")*),
      refused(server, scalars.map(_ -> """{"value":5000}""")*),
      refused(
        server,
        "items" -> """{"value":["5000"]}""",
        "values" -> """{"value":{"a":"5000"}}""",
        "field" -> """{"value":{"size":"5000"}}""",
        "field" -> """{"value":{"size":5,"maybe":"5000"}}""",
        "typed" -> """{"size":"5000"}""",
        "mixed" -> """{"value":"5000"}"""
      ),
      accepted(server, scalars.map(_ -> """{"value":5}""")*),
      accepted(
        server,
        "option" -> """{"value":null}""",
        "option" -> "{}",
        "anyof" -> """{"value":0}""",
        "items" -> """{"value":[5]}""",
        "values" -> """{"value":{"a":5}}""",
        "typed" -> """{"size":5,"maybe":5}""",
        // A fragment that admits strings on purpose keeps its meaning.
        "union" -> """{"value":"5000"}""",
        "mixed" -> """{"value":"5"}""",
        "mixed" -> """{"value":10}""",
        "enumerated" -> """{"value":"1"}"""
      )
    )
  }

  test("29: a local $ref of an embedded schema keeps its meaning wherever the schema is embedded") {
    val server = McpServer("se-refs")
    val _ = server.scanAnnotations[SeRefTools.type]
    def typed(members: String) = List("typed" -> s"{$members}", "refs" -> s"""{"args":{$members}}""")
    val bad = List(
      """"filter":{"field":"c"}""",
      """"order":{"field":"a"}""",
      """"many":[{"field":"a"},{"field":"c"}]""",
      """"byKey":{"k":{"field":"a"}}""",
      """"tagged":{"kind":"SeByFilter","field":"c"}""",
      """"tree":{"name":"a","alias":"too long"}""",
      """"tree":{"name":"a","child":{"name":"too long"}}""",
      """"odd key/~%é":{"field":"c"}""",
      """"fragment":"a""""
    )
    val good = List(
      """"filter":{"field":"a"},"order":{"field":"c"},"fragment":"d"""",
      """"many":[{"field":"a"},{"field":"b"}],"byKey":{"k":{"field":"c"}}""",
      """"tagged":{"kind":"SeByFilter","field":"b"}""",
      """"tree":{"name":"a","alias":"b","child":{"name":"c"}}""",
      """"odd key/~%é":{"field":"b"}"""
    )
    holds(
      server.tool(McpTool[SeRefs, String]("typed")(in => ZIO.succeed(SeReceived(in)))).as(Nil),
      server.tool(McpTool[SeFilter, String]("root")(in => ZIO.succeed(SeReceived(in)))).as(Nil),
      refused(server, bad.flatMap(typed)*),
      refused(
        server,
        "root" -> """{"field":"c"}""",
        "filter" -> """{"filter":{"field":"c"}}""",
        "fragment" -> """{"value":"a"}"""
      ),
      accepted(server, good.flatMap(typed)*),
      accepted(
        server,
        "root" -> """{"field":"a"}""",
        "filter" -> """{"filter":{"field":"a"}}""",
        "fragment" -> """{"value":"d"}"""
      ),
      ZIO.succeed(
        server.toolInputValidation.toList.flatMap { (tool, report) =>
          // The self-reference of `SeTree` is recursive: it is followed once.
          report.unenforced.filterNot(_.endsWith("(recursive)")).map(gap => s"$tool: $gap")
        }
      )
    )
  }

  test("06: annotated handlers decode under the server's own limits") {
    val limits = LimitSettings(maxNumberDigits = 5, maxNumberExponent = 5, maxObjectFields = 2)
    val server = McpServer("se-limits", settings = McpServerSettings(limits = limits))
    val _ = server.scanAnnotations[SeLimitTools.type]
    val document = """{\"a\":1,\"b\":2,\"c\":3}"""
    def prompt(value: String) =
      server.promptManager
        .getPrompt("number", Map("value" -> Json.Str(value)), None)
        .mapError(_.getMessage)
        .either
    def resource(value: String) =
      server.resourceManager
        .readResource(s"se://number/$value", None)
        .mapError(error => Option(error.getCause).getOrElse(error).getMessage)
        .either
    def naming(limit: String, outcome: Either[String, Any]): List[String] =
      val received = SeReceived.drain()
      if outcome.left.exists(_.contains(limit)) && received.isEmpty then Nil
      else List(s"expected a refusal naming $limit, got $outcome, received $received")
    holds(
      call(server, "number", """{"value":"1234567"}""")
        .map((outcome, _) => naming("limits.maxNumberDigits (5)", outcome)),
      call(server, "embedded", s"""{"value":"$document"}""")
        .map((outcome, _) => naming("limits.maxObjectFields (2)", outcome)),
      prompt("1e20").map(naming("limits.maxNumberExponent (5)", _)),
      resource("1234567").map(naming("limits.maxNumberDigits (5)", _)),
      accepted(server, "number" -> """{"value":"12345"}""")
    )
  }

case class SeNoArgs()
