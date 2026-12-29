package com.tjclp.fastmcp.core

import scala.annotation.implicitNotFound
import scala.annotation.targetName
import scala.reflect.ClassTag

import zio.*
import zio.json.*
import zio.json.internal.RetractReader

import com.tjclp.fastmcp.server.McpContext

/** Platform-neutral low-level decode context used by [[McpDecoder]] implementations.
  *
  * One shared implementation serves both platforms (`DefaultDecodeContext`, zio-json backed).
  *
  * Most users never touch this — it's the bridge that lets `McpDecoder[T]` implementations convert
  * raw JSON-RPC argument values into typed Scala values.
  */
trait McpDecodeContext:
  def convertValue[T: ClassTag](name: String, rawValue: Any): T
  def parseJsonArray(name: String, rawJson: String): List[Any]
  def parseJsonObject(name: String, rawJson: String): Map[String, Any]
  def writeValueAsString(value: Any): String

/** Public typed decoder used by the shared contract layer to translate incoming MCP arguments into
  * a case-class shape.
  *
  * Most users get one of these for free: the shared zio-json derivation (`McpDecoders`) produces an
  * `McpDecoder[T]` for any type with a `given JsonDecoder[T]`. Implement manually only when the
  * default derivation can't express your wire format.
  *
  * @tparam T
  *   the target Scala type produced from the decoded argument
  */
@implicitNotFound(
  "No McpDecoder[${T}] found: MCP arguments are decoded into ${T} through an McpDecoder. " +
    "Case classes (with primitive, java.time, Scala 3 enum, sealed-trait, Option, collection and " +
    "nested case-class fields) and Unit derive one automatically, and any given zio.json.JsonDecoder[${T}] " +
    "is lifted. For another type, define a given zio.json.JsonDecoder[${T}], a given " +
    "McpInputCodec[${T}] (decoder + schema), or a given McpDecoder[${T}]. If the compiler adds an " +
    "\"I found: ...\" note below, it names the field type that has no JsonDecoder"
)
trait McpDecoder[T]:
  def decode(name: String, rawValue: Any, context: McpDecodeContext): T

  def contramap[U](f: U => Any): McpDecoder[T] =
    val self = this
    new McpDecoder[T]:
      def decode(name: String, rawValue: Any, context: McpDecodeContext): T =
        val transformed =
          try f(rawValue.asInstanceOf[U])
          catch case _: ClassCastException => rawValue
        self.decode(name, transformed, context)

object McpDecoder:
  def apply[T](using decoder: McpDecoder[T]): McpDecoder[T] = decoder

  def instance[T](f: (String, Any, McpDecodeContext) => T): McpDecoder[T] =
    new McpDecoder[T]:
      def decode(name: String, rawValue: Any, context: McpDecodeContext): T =
        f(name, rawValue, context)

  /** `McpTool[Unit, Out]`: a tool without arguments. Nothing is read from the arguments object; the
    * derived `inputSchema` for `Unit` is the empty object with `additionalProperties: false`, so a
    * call that sends arguments is refused by input validation before this runs.
    *
    * Defined here, in the companion, and not among the exported givens: it is found only when no
    * `McpDecoder[Unit]` is in lexical scope, so a decoder a user already defined (the 1.0.x
    * workaround) keeps winning and never becomes ambiguous with this one.
    */
  given unitDecoder: McpDecoder[Unit] with
    def decode(name: String, rawValue: Any, context: McpDecodeContext): Unit = ()

/** Public typed result encoder used by mounted tool contracts.
  *
  * Any type with a given `JsonEncoder[A]` (from `zio-json`) gets an `McpEncoder[A]` for free via
  * the low-priority fallback, serializing to a single `TextContent`. Supply your own `McpEncoder`
  * when you want structured `Content` output — e.g., returning `ImageContent`, `EmbeddedResource`,
  * or a custom multi-content composition.
  *
  * @tparam A
  *   contravariant in the source type; supply a narrower encoder to get broader coverage
  */
@implicitNotFound(
  "No McpEncoder[${A}] found: a tool result of type ${A} is turned into MCP content through an " +
    "McpEncoder. String, numbers, Boolean, Unit, Content, case classes, Scala 3 enums, and List / " +
    "Vector / Seq / Set / Option of a type with a zio.json.JsonEncoder have one. For another type, " +
    "define a given zio.json.JsonEncoder[${A}] (the result is sent as JSON text) or a given " +
    "McpEncoder[${A}] (you choose the content), or return a String / Content instead"
)
trait McpEncoder[-A]:
  def encode(value: A): List[Content]

  /** Structured (JSON AST) form of the result, feeding `CallToolResult.structuredContent`. `None`
    * by default; the zio-json fallback overrides it with the value's AST. Only reaches the wire
    * when the tool declares an `outputSchema` (see `WireMapping.toolResultToWire`).
    */
  def encodeStructured(value: A): Option[zio.json.ast.Json] = None

  def contramap[B](f: B => A): McpEncoder[B] =
    val self = this
    new McpEncoder[B]:
      def encode(value: B): List[Content] =
        self.encode(f(value))
      override def encodeStructured(value: B): Option[zio.json.ast.Json] =
        self.encodeStructured(f(value))

/** A tool handler result carrying both renderings: `content` always (text fallback included), and
  * `structured` when the encoder can produce a JSON AST. Produced at typed-contract mount time —
  * where `Out` is still known — and consumed by `WireMapping.toolResultToWire`.
  */
final case class StructuredToolResult(
    content: List[Content],
    structured: Option[zio.json.ast.Json],
    // The result's `_meta`, emitted as `CallToolResult._meta`.
    meta: Option[Map[String, zio.json.ast.Json]] = None
):

  // Binary compatibility with 1.0.0 to 1.2.0: the 2-field constructor. `meta` takes its default.
  private[fastmcp] def this(content: List[Content], structured: Option[zio.json.ast.Json]) =
    this(content, structured, None)

  // Binary compatibility with 1.0.0 to 1.2.0: the 2-field `copy`. `meta` keeps its value.
  private[fastmcp] def copy(
      content: List[Content],
      structured: Option[zio.json.ast.Json]
  ): StructuredToolResult =
    new StructuredToolResult(content, structured, meta)

object StructuredToolResult:

  // Binary compatibility with 1.0.0 to 1.2.0: the 2-field `apply`, which code expanded by the 1.1
  // and 1.2 `@Tool` macro calls for a result with a user-defined encoder.
  private[fastmcp] def apply(
      content: List[Content],
      structured: Option[zio.json.ast.Json]
  ): StructuredToolResult =
    new StructuredToolResult(content, structured, None)

  // An explicit companion does not get the synthetic one's `toString`.
  override def toString: String = "StructuredToolResult"

/** Fallbacks that are found through the implicit scope of `McpEncoder` only: they are NOT part of
  * `export McpEncoder.given` (see `Exports.scala`), so they are consulted after everything a call
  * site imports or defines, and a user's `given McpEncoder[E]` in the companion of `E` is preferred
  * to them (it is the more specific instance).
  */
trait McpEncoderImplicitScopeOnly:

  /** A bare Scala 3 enum result (`McpTool[In, Color]`) with no `JsonEncoder` in scope: derived
    * through [[com.tjclp.fastmcp.macros.ZioJsonEnumDerivation]], like an enum FIELD of a result
    * case class. An enum of parameterless cases is written as its case name (`"RED"`), the same
    * string the derived input decoder reads and the derived schema enumerates; an enum with
    * parameterized cases keeps zio-json's wrapper-object encoding.
    *
    * The bound keeps the given to Scala 3 enums: other types with a `Mirror.SumOf` (`Option`,
    * `Either`, sealed traits, Java enums) are not eligible. `NotGiven` makes it disjoint from the
    * `JsonEncoder`-based given, so a hand-written `JsonEncoder` always wins.
    */
  inline given derivedZioJsonEnumEncoder[A <: scala.reflect.Enum](using
      m: scala.deriving.Mirror.SumOf[A],
      ev: scala.util.NotGiven[JsonEncoder[A]]
  ): McpEncoder[A] =
    McpEncoder.fromJsonEncoder(
      com.tjclp.fastmcp.macros.ZioJsonEnumDerivation.deriveEncoder[A](using m)
    )

trait McpEncoderLowPriority extends McpEncoderImplicitScopeOnly:

  given [A](using encoder: JsonEncoder[A]): McpEncoder[A] with

    def encode(value: A): List[Content] =
      List(TextContent(value.toJson))

    override def encodeStructured(value: A): Option[zio.json.ast.Json] =
      value.toJsonAST.toOption

  /** `List[A]` results. Needed because `McpEncoder` is contravariant: resolving
    * `McpEncoder[List[A]]` through the given above leaves its type argument free to be any
    * supertype of `List[A]`, and zio-json offers an encoder for several of them (`List`, `Seq`,
    * `LinearSeq`), which is an ambiguity. This instance names the type, so it is preferred. The
    * result is a JSON array in a single `TextContent`, like `Seq[A]`. `List[Content]` keeps its own
    * instance (content is passed through, not serialized).
    *
    * An alias given with a declared type on purpose: `export McpEncoder.given` turns every given
    * into a forwarder, and the compiler compares a forwarder of a `given ... with` instance by its
    * implementation class, which is unrelated to every other instance. Only an alias given is
    * compared by the `McpEncoder[List[A]]` it implements, and so ranks above the generic instance.
    *
    * The element type is found from a lower bound as well, so an element that is itself a
    * collection (`List[List[Int]]`) stays ambiguous: wrap such a result in a case class.
    */
  given listJsonEncoder[A](using encoder: JsonEncoder[A]): McpEncoder[List[A]] =
    McpEncoder.fromJsonEncoder(JsonEncoder.list[A](using encoder))

  /** `Vector[A]` results; see [[listJsonEncoder]]. */
  given vectorJsonEncoder[A](using encoder: JsonEncoder[A]): McpEncoder[Vector[A]] =
    McpEncoder.fromJsonEncoder(JsonEncoder.vector[A](using encoder))

  /** Mirror fallback for case classes with NO `JsonEncoder` anywhere in scope.
    *
    * The `NotGiven` guard makes eligibility DISJOINT from the `JsonEncoder`-based given above —
    * `export McpEncoder.given` flattens trait-layer priorities (the #64 lesson), so disjointness,
    * not layering, is what prevents ambiguity. Every call site with an explicit `given
    * JsonEncoder[Out]` is untouched (`NotGiven` fails there and the given above applies).
    * Derivation goes through [[com.tjclp.fastmcp.macros.ZioJsonEnumDerivation]], so `Out` case
    * classes with Scala 3 enum or nested case-class fields encode zero-boilerplate (GH #78).
    */
  inline given derivedZioJsonEncoder[A](using
      m: scala.deriving.Mirror.ProductOf[A],
      ev: scala.util.NotGiven[JsonEncoder[A]]
  ): McpEncoder[A] =
    val jsonEncoder = com.tjclp.fastmcp.macros.ZioJsonEnumDerivation.deriveEncoder[A](using m)
    new McpEncoder[A]:
      def encode(value: A): List[Content] =
        List(TextContent(jsonEncoder.encodeJson(value, None).toString))
      override def encodeStructured(value: A): Option[zio.json.ast.Json] =
        jsonEncoder.toJsonAST(value).toOption

object McpEncoder extends McpEncoderLowPriority:
  def apply[A](using encoder: McpEncoder[A]): McpEncoder[A] = encoder

  /** The encoder a `JsonEncoder` gives: the compact JSON text in one `TextContent`, and the JSON
    * AST as the structured form. Public because the inline enum given splices a call to it into
    * user code.
    */
  def fromJsonEncoder[A](encoder: JsonEncoder[A]): McpEncoder[A] =
    new McpEncoder[A]:
      def encode(value: A): List[Content] =
        List(TextContent(encoder.encodeJson(value, None).toString))
      override def encodeStructured(value: A): Option[zio.json.ast.Json] =
        encoder.toJsonAST(value).toOption

  def instance[A](f: A => List[Content]): McpEncoder[A] =
    new McpEncoder[A]:
      def encode(value: A): List[Content] =
        f(value)

  given McpEncoder[String] with

    def encode(value: String): List[Content] =
      List(TextContent(value))

  given McpEncoder[Int] with

    def encode(value: Int): List[Content] =
      List(TextContent(value.toString))

  given McpEncoder[Long] with

    def encode(value: Long): List[Content] =
      List(TextContent(value.toString))

  given McpEncoder[Double] with

    def encode(value: Double): List[Content] =
      List(TextContent(value.toString))

  given McpEncoder[Float] with

    def encode(value: Float): List[Content] =
      List(TextContent(value.toString))

  given McpEncoder[Boolean] with

    def encode(value: Boolean): List[Content] =
      List(TextContent(value.toString))

  given McpEncoder[Unit] with

    def encode(value: Unit): List[Content] =
      Nil

    /** `Unit` derives the empty-object `outputSchema`; `{}` is the conforming structured form (the
      * spec requires a `structuredContent` whenever `outputSchema` is declared).
      */
    override def encodeStructured(value: Unit): Option[zio.json.ast.Json] =
      Some(zio.json.ast.Json.Obj())

  /** A handler that builds its own result: `McpTool[In, StructuredToolResult]` keeps `content`,
    * `structured` and `meta` as the handler returns them (the mount passes the value through
    * instead of encoding it; this instance is what lets the contract be written). An alias given so
    * that, exported, it outranks the derived case-class instance (see [[listJsonEncoder]]).
    */
  given structuredToolResultEncoder: McpEncoder[StructuredToolResult] =
    new McpEncoder[StructuredToolResult]:
      def encode(value: StructuredToolResult): List[Content] = value.content
      override def encodeStructured(value: StructuredToolResult): Option[zio.json.ast.Json] =
        value.structured

  given McpEncoder[Content] with

    def encode(value: Content): List[Content] =
      List(value)

  given McpEncoder[List[Content]] with

    def encode(value: List[Content]): List[Content] =
      value

  given McpEncoder[Seq[Content]] with

    def encode(value: Seq[Content]): List[Content] =
      value.toList

trait McpCodec[A] extends McpDecoder[A] with McpEncoder[A]

object McpCodec:
  def apply[A](using codec: McpCodec[A]): McpCodec[A] = codec

/** Platform hook for deriving a tool input schema from a typed request.
  *
  * Both platforms supply a native Scala 3 macro instance for primitives, products, sums,
  * collections, and singleton enums, honoring `@Param` metadata on fields. `McpTool.apply` picks it
  * up implicitly.
  */
trait ToolSchemaProvider[A]:
  def inputSchema: ToolInputSchema

object ToolSchemaProvider:
  def apply[A](using provider: ToolSchemaProvider[A]): ToolSchemaProvider[A] = provider

  def instance[A](schema: ToolInputSchema): ToolSchemaProvider[A] =
    new ToolSchemaProvider[A]:
      val inputSchema: ToolInputSchema = schema

/** Custom JSON Schema for a nested domain type whose wire shape cannot be inferred.
  *
  * Wherever the type appears in a tool's input, this schema becomes part of the advertised
  * `inputSchema` and is ENFORCED on `tools/call` before the handler runs: a value that does not
  * conform is rejected, and so is a value the type's decoder would have accepted but the schema
  * does not describe. Keep the schema and the decoder in agreement (or use [[McpInputCodec]], which
  * holds both). A local `$ref` points into this schema, wherever the type is embedded. Enforcement
  * covers the keyword subset documented on [[JsonSchemaValidator]]; `pattern`, `format`,
  * `multipleOf` and `uniqueItems` among others are advertised only, so a constraint expressed with
  * them must be checked by the decoder or the handler. In an `outputSchema` the schema is
  * descriptive: results are not validated.
  */
trait McpSchema[A]:
  def jsonSchema: String

object McpSchema:
  def apply[A](using schema: McpSchema[A]): McpSchema[A] = schema

  def instance[A](jsonSchemaValue: String): McpSchema[A] =
    new McpSchema[A]:
      val jsonSchema: String = jsonSchemaValue

/** One-stop customization for an MCP input type's zio-json decoder and advertised schema.
  *
  * Ordinary Scala types need no instance. Use this for a domain type whose wire representation is
  * not visible from its Scala shape; the same given participates in zio-json case-class derivation
  * and native MCP schema derivation, avoiding separate decoder and schema givens.
  *
  * Both halves are applied to a `tools/call`: the schema first (the server rejects a value that
  * does not conform before the handler runs — see [[McpSchema]] for what is enforced), then the
  * decoder. A constraint the validator does not enforce — a `pattern` or a `format` in particular —
  * holds only if the DECODER checks it, so return `Left` from the decode function for anything the
  * schema merely advertises.
  */
trait McpInputCodec[A] extends McpSchema[A] with JsonDecoder[A]

object McpInputCodec:
  def apply[A](using codec: McpInputCodec[A]): McpInputCodec[A] = codec

  def fromJsonDecoder[A](jsonSchemaValue: String)(
      decoder: JsonDecoder[A]
  ): McpInputCodec[A] =
    new McpInputCodec[A]:
      val jsonSchema: String = jsonSchemaValue

      def unsafeDecode(trace: List[JsonError], in: RetractReader): A =
        decoder.unsafeDecode(trace, in)

      override def unsafeDecodeMissing(trace: List[JsonError]): A =
        decoder.unsafeDecodeMissing(trace)

  def string[A](jsonSchemaValue: String)(
      decode: String => Either[String, A]
  ): McpInputCodec[A] =
    fromJsonDecoder(jsonSchemaValue)(JsonDecoder.string.mapOrFail(decode))

/** Output-schema twin of [[ToolSchemaProvider]]: derives the `outputSchema` a tool advertises on
  * `tools/list` from its `Out` type (same native macro, both platforms). Opt-in via
  * `McpTool#withOutputSchema` — a tool that declares an output schema also emits conforming
  * `structuredContent` on every call (spec MUST).
  */
trait ToolOutputSchemaProvider[A]:
  def outputSchema: wire.ToolOutputSchema

object ToolOutputSchemaProvider:
  def apply[A](using provider: ToolOutputSchemaProvider[A]): ToolOutputSchemaProvider[A] = provider

  def instance[A](schema: wire.ToolOutputSchema): ToolOutputSchemaProvider[A] =
    new ToolOutputSchemaProvider[A]:
      val outputSchema: wire.ToolOutputSchema = schema

/** Witness that a handler result type coerces into `String | Array[Byte]` — the MCP resource body
  * shape. Users rarely see this: built-in givens cover `String` and `Array[Byte]`. Useful for the
  * resource factories to accept a pure `String`-returning lambda without forcing a union-type
  * annotation.
  */
trait AsResourceBody[-A]:
  def coerce(a: A): String | Array[Byte]

object AsResourceBody:

  given AsResourceBody[String] with
    def coerce(a: String): String | Array[Byte] = a

  given AsResourceBody[Array[Byte]] with
    def coerce(a: Array[Byte]): String | Array[Byte] = a

  given AsResourceBody[String | Array[Byte]] with
    def coerce(a: String | Array[Byte]): String | Array[Byte] = a

/** Typeclass that lifts an effect-shaped `F[A]` into `ZIO[R, Throwable, A]`.
  *
  * Used by the typed-contract factories so a handler lambda can return a `ZIO`, `Either[Throwable,
  * _]`, or `Try` without the caller wrapping it. Pure-value handlers bypass this typeclass via a
  * dedicated overload — they don't need an effect witness. Users wanting another effect system
  * (e.g. `cats.effect.IO`) supply their own given.
  *
  * `R` is the lifted effect's ZIO environment. The `ZIO[R, E, *]` given carries `R` through; pure /
  * `Either` / `Try` givens lift into `ZIO[Any, ...]`, which by ZIO's contravariance is a subtype of
  * `ZIO[R, ...]` for any `R`.
  */
trait ToHandlerEffect[F[_], R]:
  def lift[A](fa: => F[A]): ZIO[R, Throwable, A]

object ToHandlerEffect:

  given [R, R0 >: R, E <: Throwable]: ToHandlerEffect[[A] =>> ZIO[R0, E, A], R] with
    def lift[A](fa: => ZIO[R0, E, A]): ZIO[R, Throwable, A] = fa

  given [R]: ToHandlerEffect[[A] =>> Either[Throwable, A], R] with
    def lift[A](fa: => Either[Throwable, A]): ZIO[R, Throwable, A] = ZIO.fromEither(fa)

  given [R]: ToHandlerEffect[scala.util.Try, R] with
    def lift[A](fa: => scala.util.Try[A]): ZIO[R, Throwable, A] = ZIO.fromTry(fa)

/** Public resource template argument metadata. */
case class ResourceArgument(
    name: String,
    description: Option[String],
    required: Boolean = true
)

/** Public resource definition metadata. */
case class ResourceDefinition(
    uri: String,
    name: Option[String],
    description: Option[String],
    mimeType: Option[String] = Some("text/plain"),
    isTemplate: Boolean = false,
    arguments: Option[List[ResourceArgument]] = None,
    // `_meta` of the resource's entry on `resources/list` / `resources/templates/list`.
    meta: Option[Map[String, zio.json.ast.Json]] = None,
    // `_meta` of every contents item `resources/read` returns for the resource or template.
    contentsMeta: Option[Map[String, zio.json.ast.Json]] = None,
    // Whether the resource appears on `resources/list` (a template: `resources/templates/list`).
    // `false` leaves it out of the list and readable: `resources/read` resolves it as before.
    listed: Boolean = true
):

  // Binary compatibility with 1.0.0 to 1.2.0: the 6-field constructor. The later fields take their
  // defaults.
  private[fastmcp] def this(
      uri: String,
      name: Option[String],
      description: Option[String],
      mimeType: Option[String],
      isTemplate: Boolean,
      arguments: Option[List[ResourceArgument]]
  ) =
    this(uri, name, description, mimeType, isTemplate, arguments, None, None, true)

  // Binary compatibility with 1.0.0 to 1.2.0: the 6-field `copy`. The later fields keep their
  // values.
  private[fastmcp] def copy(
      uri: String,
      name: Option[String],
      description: Option[String],
      mimeType: Option[String],
      isTemplate: Boolean,
      arguments: Option[List[ResourceArgument]]
  ): ResourceDefinition =
    new ResourceDefinition(
      uri,
      name,
      description,
      mimeType,
      isTemplate,
      arguments,
      meta,
      contentsMeta,
      listed
    )

object ResourceDefinition:

  // Binary compatibility with 1.0.0 to 1.2.0: the 6-field `apply`, which code expanded by the 1.x
  // `@Resource` macro calls.
  private[fastmcp] def apply(
      uri: String,
      name: Option[String],
      description: Option[String],
      mimeType: Option[String],
      isTemplate: Boolean,
      arguments: Option[List[ResourceArgument]]
  ): ResourceDefinition =
    new ResourceDefinition(
      uri,
      name,
      description,
      mimeType,
      isTemplate,
      arguments,
      None,
      None,
      true
    )

  // An explicit companion does not get the synthetic one's `toString`.
  override def toString: String = "ResourceDefinition"

/** Shared typed contract for an MCP tool.
  *
  * A first-class, macro-free value pairing an MCP `ToolDefinition` (name, schema, annotations) with
  * a typed handler. Compiles on JVM and Scala.js so definitions can be shared across a
  * cross-platform module.
  *
  * Construct via the companion's `apply` / `contextual` factories — both accept any effect shape
  * with a given [[ToHandlerEffect]] (plain value, ZIO, Either[Throwable, _], Try, or a
  * user-supplied one). The input schema is derived automatically from a [[ToolSchemaProvider]]
  * unless the caller passes `inputSchema = Some(...)` to override.
  *
  * @tparam In
  *   the typed request argument (decoded from the JSON-RPC `arguments` object)
  * @tparam Out
  *   the typed handler result (encoded to `Content` via `McpEncoder`)
  */
final case class McpTool[In, Out] private (
    definition: ToolDefinition,
    handler: (In, Option[McpContext]) => ZIO[Any, Throwable, Out],
    private[fastmcp] val decoder: McpDecoder[In],
    private[fastmcp] val encoder: McpEncoder[Out],
    private[fastmcp] val deferTask: Boolean
):

  /** Opt this tool into experimental MCP Tasks. Without this call the tool defaults to
    * [[TaskSupport.Forbidden]] — clients invoking it with `params.task` get a `-32601` error. Has
    * no effect unless [[com.tjclp.fastmcp.server.TaskSettings.enabled]] is true server-side.
    */
  def withTaskSupport(value: TaskSupport): McpTool[In, Out] =
    copy(definition = definition.copy(taskSupport = Some(value)))

  /** Start every call of this tool as an ordinary request and create its task only where the
    * handler calls [[com.tjclp.fastmcp.server.McpContext.continueAsTask]] (SEP-2663, "Composition
    * with Multi Round-Trip Requests").
    *
    * Without this, a tool whose task support is `Optional` or `Required` becomes a task before its
    * handler runs, so whatever it asks its client is asked from inside the task (status
    * `input_required`, `tasks/get` / `tasks/update`). With it, the handler first runs on the
    * request: what it asks before `continueAsTask` ends the request with an `input_required` result
    * and the client retries with `inputResponses` (MRTR), and no task exists until the hand-off. A
    * handler that returns without calling `continueAsTask` answers the request with an ordinary
    * result.
    *
    * It changes when the task is created, not whether one may be: combine it with
    * [[withTaskSupport]]. It has no effect on a tool whose task support is `Forbidden`, on a server
    * with tasks off, or for a 2025-11-25 client, which asks for a task per call (`params.task`) and
    * has no MRTR.
    */
  def withDeferredTask: McpTool[In, Out] = copy(deferTask = true)

  /** Advertise a derived `outputSchema` on `tools/list` and emit conforming `structuredContent` on
    * every call (the spec requires the two together). Needs an `Out` the schema macro can derive —
    * the same native path as input schemas — and an encoder with a structured form (any zio-json
    * `JsonEncoder` qualifies).
    */
  def withOutputSchema(using provider: ToolOutputSchemaProvider[Out]): McpTool[In, Out] =
    copy(definition = definition.copy(outputSchema = Some(provider.outputSchema)))

  /** Advertise the derived `outputSchema` of `A` for a handler whose `Out` is not the payload type:
    * a tool that returns a [[StructuredToolResult]] to set the result's `_meta` puts an encoded `A`
    * in `structured`, and this is the schema that payload conforms to. The handler is responsible
    * for that; [[withOutputSchema]] is refused for such a tool because it would describe the
    * wrapper.
    */
  def withOutputSchemaOf[A](using provider: ToolOutputSchemaProvider[A]): McpTool[In, Out] =
    copy(definition = definition.copy(outputSchema = Some(provider.outputSchema)))

  /** Set the tool's `_meta`, written on its `tools/list` entry for protocol revisions from
    * 2025-06-18 (older revisions have no `Tool._meta`). Replaces any meta set before, the `ui`
    * member of an earlier [[withUi]] included: call `withMeta` first and `withUi` after it.
    */
  def withMeta(meta: Map[String, zio.json.ast.Json]): McpTool[In, Out] =
    copy(definition = definition.copy(meta = Some(meta)))

  /** Link this tool to a UI resource (MCP Apps, `io.modelcontextprotocol/ui`): `_meta.ui` on its
    * `tools/list` entry becomes `{"resourceUri": ..., "visibility": [...]}`. No `visibility` leaves
    * the member out, which a host reads as `["model", "app"]`.
    *
    * It merges: every other key of the tool's `_meta` is kept, and so is any other member of an
    * existing `ui` object; `resourceUri` and `visibility` are replaced. A later [[withMeta]]
    * replaces the whole `_meta`, `ui` included.
    *
    * `resourceUri` must use the `ui://` scheme (`IllegalArgumentException` otherwise), and the
    * resource must be registered on the server by the time it runs: `runStdio()` / `runHttp()` fail
    * for a tool that points at nothing. Register it with [[McpUiResource]].
    */
  def withUi(resourceUri: String, visibility: McpUiVisibility*): McpTool[In, Out] =
    withUi(McpUiToolMeta(Some(resourceUri), Option.when(visibility.nonEmpty)(visibility.toList)))

  /** [[withUi]] from the whole `_meta.ui` value, e.g. a tool that states only a `visibility`. */
  def withUi(ui: McpUiToolMeta): McpTool[In, Out] =
    copy(definition =
      definition.copy(meta = McpApps.mergeUi(definition.meta, ui.toJson, McpApps.ToolMetaKeys))
    )

object McpTool:

  /** Environment-aware typed tool contract. Use `McpTool[In, Out, R](...)` to construct one; the
    * nested type keeps the original `McpTool[In, Out]` arity source-compatible for no-environment
    * handlers and type annotations.
    */
  final case class WithEnv[In, Out, R] private[McpTool] (
      definition: ToolDefinition,
      handler: (In, Option[McpContext]) => ZIO[R, Throwable, Out],
      private[fastmcp] val decoder: McpDecoder[In],
      private[fastmcp] val encoder: McpEncoder[Out],
      private[fastmcp] val deferTask: Boolean
  ):

    /** Opt this tool into experimental MCP Tasks. */
    def withTaskSupport(value: TaskSupport): WithEnv[In, Out, R] =
      copy(definition = definition.copy(taskSupport = Some(value)))

    /** Create the task only where the handler calls
      * [[com.tjclp.fastmcp.server.McpContext.continueAsTask]] (see [[McpTool.withDeferredTask]]).
      */
    def withDeferredTask: WithEnv[In, Out, R] = copy(deferTask = true)

    /** Advertise a derived `outputSchema` and emit conforming `structuredContent` (see
      * [[McpTool.withOutputSchema]]).
      */
    def withOutputSchema(using provider: ToolOutputSchemaProvider[Out]): WithEnv[In, Out, R] =
      copy(definition = definition.copy(outputSchema = Some(provider.outputSchema)))

    /** Advertise the derived `outputSchema` of `A` (see [[McpTool.withOutputSchemaOf]]). */
    def withOutputSchemaOf[A](using provider: ToolOutputSchemaProvider[A]): WithEnv[In, Out, R] =
      copy(definition = definition.copy(outputSchema = Some(provider.outputSchema)))

    /** Set the tool's `_meta` on its `tools/list` entry (see [[McpTool.withMeta]]). Replaces any
      * meta set before, the `ui` member of an earlier [[withUi]] included.
      */
    def withMeta(meta: Map[String, zio.json.ast.Json]): WithEnv[In, Out, R] =
      copy(definition = definition.copy(meta = Some(meta)))

    /** Link this tool to a UI resource: merges `ui` into the tool's `_meta` (see
      * [[McpTool.withUi]]).
      */
    def withUi(resourceUri: String, visibility: McpUiVisibility*): WithEnv[In, Out, R] =
      withUi(McpUiToolMeta(Some(resourceUri), Option.when(visibility.nonEmpty)(visibility.toList)))

    /** [[withUi]] from the whole `_meta.ui` value. */
    def withUi(ui: McpUiToolMeta): WithEnv[In, Out, R] =
      copy(definition =
        definition.copy(meta = McpApps.mergeUi(definition.meta, ui.toJson, McpApps.ToolMetaKeys))
      )

  /** Builder produced by [[apply]] — holds the `ToolDefinition` and captures `In`/`Out` so the
    * handler call site can infer the effect type `F` from the lambda's return.
    */
  final class Builder[In, Out] private[McpTool] (
      definition: ToolDefinition
  )(using decoder: McpDecoder[In], encoder: McpEncoder[Out]):

    /** Attach a pure handler `In => Out`. */
    def apply(handler: In => Out): McpTool[In, Out] =
      new McpTool(definition, (in, _) => ZIO.attempt(handler(in)), decoder, encoder, false)

    /** Attach an effectful handler `In => F[Out]` for any `F` with a given [[ToHandlerEffect]]. */
    def apply[F[_]](handler: In => F[Out])(using
        effect: ToHandlerEffect[F, Any]
    ): McpTool[In, Out] =
      new McpTool(definition, (in, _) => effect.lift(handler(in)), decoder, encoder, false)

    /** Attach a pure contextual handler that sees the optional [[McpContext]]. */
    def contextual(handler: (In, Option[McpContext]) => Out): McpTool[In, Out] =
      new McpTool(definition, (in, ctx) => ZIO.attempt(handler(in, ctx)), decoder, encoder, false)

    /** Attach an effectful contextual handler. */
    def contextual[F[_]](
        handler: (In, Option[McpContext]) => F[Out]
    )(using effect: ToHandlerEffect[F, Any]): McpTool[In, Out] =
      new McpTool(definition, (in, ctx) => effect.lift(handler(in, ctx)), decoder, encoder, false)

  /** Environment-aware builder produced by the three-type-argument factory. */
  final class EnvBuilder[In, Out, R] private[McpTool] (
      definition: ToolDefinition
  )(using decoder: McpDecoder[In], encoder: McpEncoder[Out]):

    /** Attach a pure handler `In => Out`. */
    def apply(handler: In => Out): WithEnv[In, Out, R] =
      new WithEnv(definition, (in, _) => ZIO.attempt(handler(in)), decoder, encoder, false)

    /** Attach an effectful handler `In => F[Out]` for any `F` with a given [[ToHandlerEffect]]. */
    def apply[F[_]](handler: In => F[Out])(using
        effect: ToHandlerEffect[F, R]
    ): WithEnv[In, Out, R] =
      new WithEnv(definition, (in, _) => effect.lift(handler(in)), decoder, encoder, false)

    /** Attach a pure contextual handler that sees the optional [[McpContext]]. */
    def contextual(handler: (In, Option[McpContext]) => Out): WithEnv[In, Out, R] =
      new WithEnv(definition, (in, ctx) => ZIO.attempt(handler(in, ctx)), decoder, encoder, false)

    /** Attach an effectful contextual handler. */
    def contextual[F[_]](
        handler: (In, Option[McpContext]) => F[Out]
    )(using effect: ToHandlerEffect[F, R]): WithEnv[In, Out, R] =
      new WithEnv(definition, (in, ctx) => effect.lift(handler(in, ctx)), decoder, encoder, false)

  /** Primary factory. Returns a [[Builder]]; apply it with your handler lambda:
    *
    * {{{
    *   McpTool[AddArgs, Int](name = "add") { args =>
    *     args.a + args.b       // plain value
    *   }
    *
    *   McpTool[AddArgs, Int](name = "add") { args =>
    *     ZIO.succeed(args.a + args.b)   // ZIO
    *   }
    *
    *   // Layer-dependent handler — supply R explicitly:
    *   McpTool[AddArgs, Int, Client](name = "add") { args =>
    *     ZIO.serviceWithZIO[Client](_.do(args))
    *   }
    * }}}
    *
    * The input schema is derived from a summoned [[ToolSchemaProvider]]. Use the [[withSchema]]
    * sibling to supply a hand-written `ToolInputSchema` instead.
    */
  def apply[In, Out](
      name: String,
      description: Option[String] = None,
      annotations: Option[ToolAnnotations] = None
  )(using
      schemaProvider: ToolSchemaProvider[In],
      decoder: McpDecoder[In],
      encoder: McpEncoder[Out]
  ): Builder[In, Out] =
    new Builder(
      ToolDefinition(
        name = name,
        description = description,
        inputSchema = schemaProvider.inputSchema,
        annotations = annotations
      )
    )

  /** Environment-aware factory. Use this form when the handler depends on services supplied via
    * `server.runHttp().provide(...)`.
    */
  @targetName("applyWithEnvName")
  def apply[In, Out, R](name: String)(using
      schemaProvider: ToolSchemaProvider[In],
      decoder: McpDecoder[In],
      encoder: McpEncoder[Out]
  ): EnvBuilder[In, Out, R] =
    apply[In, Out, R](name, None, None)

  /** Environment-aware factory with a description. */
  @targetName("applyWithEnvDescription")
  def apply[In, Out, R](name: String, description: Option[String])(using
      schemaProvider: ToolSchemaProvider[In],
      decoder: McpDecoder[In],
      encoder: McpEncoder[Out]
  ): EnvBuilder[In, Out, R] =
    apply[In, Out, R](name, description, None)

  /** Environment-aware factory with complete metadata. */
  @targetName("applyWithEnvFull")
  def apply[In, Out, R](
      name: String,
      description: Option[String],
      annotations: Option[ToolAnnotations]
  )(using
      schemaProvider: ToolSchemaProvider[In],
      decoder: McpDecoder[In],
      encoder: McpEncoder[Out]
  ): EnvBuilder[In, Out, R] =
    new EnvBuilder(
      ToolDefinition(
        name = name,
        description = description,
        inputSchema = schemaProvider.inputSchema,
        annotations = annotations
      )
    )

  /** Factory that skips the `ToolSchemaProvider` summoning and uses a hand-written JSON schema.
    *
    * The schema is advertised on `tools/list` AND enforced on `tools/call`: arguments that do not
    * conform are rejected with an `isError` result before the handler runs (register the tool with
    * `ToolRegistrationOptions(validateInputSchema = false)`, or set
    * `McpServerSettings(validateToolInput = false)`, to advertise without enforcing). Enforcement
    * covers the keyword subset documented on [[JsonSchemaValidator]]; `pattern`, `format`,
    * `multipleOf` and `uniqueItems` among others are NOT evaluated, so the handler must check
    * whatever it relies on from those. `McpServer.toolInputValidation` reports, per tool, whether
    * enforcement is on and which declared keywords it skips. The schema must describe what the `In`
    * decoder accepts: a value the decoder would take but the schema does not allow is rejected.
    */
  def withSchema[In, Out](
      name: String,
      inputSchema: ToolInputSchema,
      description: Option[String] = None,
      annotations: Option[ToolAnnotations] = None
  )(using decoder: McpDecoder[In], encoder: McpEncoder[Out]): Builder[In, Out] =
    new Builder(
      ToolDefinition(
        name = name,
        description = description,
        inputSchema = inputSchema,
        annotations = annotations
      )
    )

  /** Environment-aware factory that skips schema derivation and uses a hand-written JSON schema. */
  @targetName("withSchemaWithEnvName")
  def withSchema[In, Out, R](
      name: String,
      inputSchema: ToolInputSchema
  )(using decoder: McpDecoder[In], encoder: McpEncoder[Out]): EnvBuilder[In, Out, R] =
    withSchema[In, Out, R](name, inputSchema, None, None)

  /** Environment-aware schema factory with a description. */
  @targetName("withSchemaWithEnvDescription")
  def withSchema[In, Out, R](
      name: String,
      inputSchema: ToolInputSchema,
      description: Option[String]
  )(using decoder: McpDecoder[In], encoder: McpEncoder[Out]): EnvBuilder[In, Out, R] =
    withSchema[In, Out, R](name, inputSchema, description, None)

  /** Environment-aware schema factory with complete metadata. */
  @targetName("withSchemaWithEnvFull")
  def withSchema[In, Out, R](
      name: String,
      inputSchema: ToolInputSchema,
      description: Option[String],
      annotations: Option[ToolAnnotations]
  )(using decoder: McpDecoder[In], encoder: McpEncoder[Out]): EnvBuilder[In, Out, R] =
    new EnvBuilder(
      ToolDefinition(
        name = name,
        description = description,
        inputSchema = inputSchema,
        annotations = annotations
      )
    )

  /** Internal constructor used by the annotation macros — skips schema provider summoning since the
    * macro builds the schema directly from the method signature.
    */
  private[fastmcp] def unsafeFromDefinition[In, Out](
      definition: ToolDefinition
  )(handler: (In, Option[McpContext]) => ZIO[Any, Throwable, Out])(using
      decoder: McpDecoder[In],
      encoder: McpEncoder[Out]
  ): McpTool[In, Out] =
    new McpTool(definition, handler, decoder, encoder, false)

  /** Internal environment-aware constructor used by macros. */
  @targetName("unsafeFromDefinitionWithEnv")
  private[fastmcp] def unsafeFromDefinition[In, Out, R](
      definition: ToolDefinition
  )(handler: (In, Option[McpContext]) => ZIO[R, Throwable, Out])(using
      decoder: McpDecoder[In],
      encoder: McpEncoder[Out]
  ): WithEnv[In, Out, R] =
    new WithEnv(definition, handler, decoder, encoder, false)

/** Shared typed contract for an MCP prompt.
  *
  * Pairs a `PromptDefinition` with a handler that turns the typed argument into the list of
  * `Message`s the prompt should emit. Prompts do not carry a `ToolInputSchema` — MCP prompts use a
  * simple `arguments` list (name + description + required) that you supply explicitly.
  *
  * @tparam In
  *   typed argument shape — must have an implicit `McpDecoder[In]` at mount time
  */
final case class McpPrompt[In] private (
    definition: PromptDefinition,
    handler: (In, Option[McpContext]) => ZIO[Any, Throwable, List[Message]],
    private[fastmcp] val decoder: McpDecoder[In]
)

object McpPrompt:

  /** Environment-aware typed prompt contract. */
  final case class WithEnv[In, R] private[McpPrompt] (
      definition: PromptDefinition,
      handler: (In, Option[McpContext]) => ZIO[R, Throwable, List[Message]],
      private[fastmcp] val decoder: McpDecoder[In]
  )

  private def normalizeArguments(arguments: List[PromptArgument]): Option[List[PromptArgument]] =
    Option.when(arguments.nonEmpty)(arguments)

  /** Builder produced by [[apply]] — carries the `PromptDefinition` so the handler call site can
    * infer the effect type `F` from the lambda's return.
    */
  final class Builder[In] private[McpPrompt] (
      definition: PromptDefinition
  )(using decoder: McpDecoder[In]):

    /** Attach a pure handler `In => List[Message]`. */
    def apply(handler: In => List[Message]): McpPrompt[In] =
      new McpPrompt(definition, (in, _) => ZIO.attempt(handler(in)), decoder)

    /** Attach an effectful handler `In => F[List[Message]]`. */
    def apply[F[_]](
        handler: In => F[List[Message]]
    )(using effect: ToHandlerEffect[F, Any]): McpPrompt[In] =
      new McpPrompt(definition, (in, _) => effect.lift(handler(in)), decoder)

    /** Attach a pure contextual handler that sees the optional [[McpContext]]. */
    def contextual(handler: (In, Option[McpContext]) => List[Message]): McpPrompt[In] =
      new McpPrompt(definition, (in, ctx) => ZIO.attempt(handler(in, ctx)), decoder)

    /** Attach an effectful contextual handler. */
    def contextual[F[_]](
        handler: (In, Option[McpContext]) => F[List[Message]]
    )(using effect: ToHandlerEffect[F, Any]): McpPrompt[In] =
      new McpPrompt(definition, (in, ctx) => effect.lift(handler(in, ctx)), decoder)

  /** Environment-aware builder produced by the two-type-argument factory. */
  final class EnvBuilder[In, R] private[McpPrompt] (
      definition: PromptDefinition
  )(using decoder: McpDecoder[In]):

    /** Attach a pure handler `In => List[Message]`. */
    def apply(handler: In => List[Message]): WithEnv[In, R] =
      new WithEnv(definition, (in, _) => ZIO.attempt(handler(in)), decoder)

    /** Attach an effectful handler `In => F[List[Message]]`. */
    def apply[F[_]](
        handler: In => F[List[Message]]
    )(using effect: ToHandlerEffect[F, R]): WithEnv[In, R] =
      new WithEnv(definition, (in, _) => effect.lift(handler(in)), decoder)

    /** Attach a pure contextual handler that sees the optional [[McpContext]]. */
    def contextual(handler: (In, Option[McpContext]) => List[Message]): WithEnv[In, R] =
      new WithEnv(definition, (in, ctx) => ZIO.attempt(handler(in, ctx)), decoder)

    /** Attach an effectful contextual handler. */
    def contextual[F[_]](
        handler: (In, Option[McpContext]) => F[List[Message]]
    )(using effect: ToHandlerEffect[F, R]): WithEnv[In, R] =
      new WithEnv(definition, (in, ctx) => effect.lift(handler(in, ctx)), decoder)

  /** Primary factory. Apply the returned [[Builder]] with your handler lambda. */
  def apply[In](
      name: String,
      description: Option[String] = None,
      arguments: List[PromptArgument] = Nil
  )(using decoder: McpDecoder[In]): Builder[In] =
    new Builder(PromptDefinition(name, description, normalizeArguments(arguments)))

  /** Environment-aware factory. */
  @targetName("applyWithEnvName")
  def apply[In, R](name: String)(using decoder: McpDecoder[In]): EnvBuilder[In, R] =
    apply[In, R](name, None, Nil)

  /** Environment-aware factory with a description. */
  @targetName("applyWithEnvDescription")
  def apply[In, R](
      name: String,
      description: Option[String]
  )(using decoder: McpDecoder[In]): EnvBuilder[In, R] =
    apply[In, R](name, description, Nil)

  /** Environment-aware factory with arguments. */
  @targetName("applyWithEnvArguments")
  def apply[In, R](
      name: String,
      arguments: List[PromptArgument]
  )(using decoder: McpDecoder[In]): EnvBuilder[In, R] =
    apply[In, R](name, None, arguments)

  /** Environment-aware factory with complete metadata. */
  @targetName("applyWithEnvFull")
  def apply[In, R](
      name: String,
      description: Option[String],
      arguments: List[PromptArgument]
  )(using decoder: McpDecoder[In]): EnvBuilder[In, R] =
    new EnvBuilder(PromptDefinition(name, description, normalizeArguments(arguments)))

/** Shared typed contract for a static (non-templated) MCP resource.
  *
  * Use this when the URI has no `{placeholders}`. The handler produces either text (`String`) or
  * binary (`Array[Byte]`) content on each read.
  */
final case class McpStaticResource private (
    definition: ResourceDefinition,
    handler: () => ZIO[Any, Throwable, String | Array[Byte]]
):

  /** Set the `_meta` of the resource's entry on `resources/list`. Replaces any meta set before. */
  def withMeta(meta: Map[String, zio.json.ast.Json]): McpStaticResource =
    copy(definition = definition.copy(meta = Some(meta)))

  /** Set the `_meta` of every contents item `resources/read` returns for this resource. Replaces
    * any contents meta set before, the `ui` member of an earlier [[withUi]] included: call
    * `withContentsMeta` first and `withUi` after it.
    */
  def withContentsMeta(meta: Map[String, zio.json.ast.Json]): McpStaticResource =
    copy(definition = definition.copy(contentsMeta = Some(meta)))

  /** Set the MCP Apps metadata of this resource: `_meta.ui` (`csp`, `permissions`, `domain`,
    * `prefersBorder`) on the contents item `resources/read` returns, where a host reads it.
    *
    * It merges: every other key of the contents `_meta` is kept, and so is any other member of an
    * existing `ui` object; the four members above are replaced. A later [[withContentsMeta]]
    * replaces the whole contents `_meta`, `ui` included. It does not change the URI or the MIME
    * type: build a UI resource with [[McpUiResource]].
    */
  def withUi(ui: McpUiResourceMeta): McpStaticResource =
    copy(definition =
      definition.copy(contentsMeta =
        McpApps.mergeUi(definition.contentsMeta, ui.toJson, McpApps.ResourceMetaKeys)
      )
    )

  /** Leave this resource out of `resources/list`; `resources/read` still serves it. MCP Apps lets a
    * server omit a UI-only resource from the list, because hosts find it through the tool that
    * names it.
    */
  def unlisted: McpStaticResource = copy(definition = definition.copy(listed = false))

object McpStaticResource:

  /** Environment-aware typed static resource contract. */
  final case class WithEnv[R] private[McpStaticResource] (
      definition: ResourceDefinition,
      handler: () => ZIO[R, Throwable, String | Array[Byte]]
  ):

    /** Set the `_meta` of the resource's entry on `resources/list`. Replaces any meta set before.
      */
    def withMeta(meta: Map[String, zio.json.ast.Json]): WithEnv[R] =
      copy(definition = definition.copy(meta = Some(meta)))

    /** Set the `_meta` of every contents item `resources/read` returns for this resource. Replaces
      * any contents meta set before, the `ui` member of an earlier [[withUi]] included.
      */
    def withContentsMeta(meta: Map[String, zio.json.ast.Json]): WithEnv[R] =
      copy(definition = definition.copy(contentsMeta = Some(meta)))

    /** Set the MCP Apps metadata of this resource: merges `ui` into the contents `_meta` (see
      * [[McpStaticResource.withUi]]).
      */
    def withUi(ui: McpUiResourceMeta): WithEnv[R] =
      copy(definition =
        definition.copy(contentsMeta =
          McpApps.mergeUi(definition.contentsMeta, ui.toJson, McpApps.ResourceMetaKeys)
        )
      )

    /** Leave this resource out of `resources/list`; `resources/read` still serves it. */
    def unlisted: WithEnv[R] = copy(definition = definition.copy(listed = false))

  /** Builder produced by [[apply]] — carries the `ResourceDefinition`; apply it with your body. */
  final class Builder private[McpStaticResource] (definition: ResourceDefinition):

    /** Attach a pure handler returning text or binary. The [[AsResourceBody]] typeclass witnesses
      * the body shape so the same `apply(...)` call works for both `String` and `Array[Byte]`.
      */
    def apply[A](handler: => A)(using body: AsResourceBody[A]): McpStaticResource =
      new McpStaticResource(definition, () => ZIO.attempt(body.coerce(handler)))

    /** Attach an effectful handler returning any `F[A]` (ZIO, Either, Try, ...) whose `A` coerces
      * into a resource body.
      */
    def effect[F[_], A](
        handler: => F[A]
    )(using effect: ToHandlerEffect[F, Any], body: AsResourceBody[A]): McpStaticResource =
      new McpStaticResource(definition, () => effect.lift(handler).map(body.coerce))

  /** Environment-aware builder. */
  final class EnvBuilder[R] private[McpStaticResource] (definition: ResourceDefinition):

    /** Attach a pure handler returning text or binary. */
    def apply[A](handler: => A)(using body: AsResourceBody[A]): WithEnv[R] =
      new WithEnv(definition, () => ZIO.attempt(body.coerce(handler)))

    /** Attach an effectful handler returning any `F[A]` whose `A` coerces into a resource body. */
    def effect[F[_], A](
        handler: => F[A]
    )(using effect: ToHandlerEffect[F, R], body: AsResourceBody[A]): WithEnv[R] =
      new WithEnv(definition, () => effect.lift(handler).map(body.coerce))

  /** Primary factory. Apply the returned [[Builder]] with your handler block. */
  def apply(
      uri: String,
      name: Option[String] = None,
      description: Option[String] = None,
      mimeType: Option[String] = Some("text/plain")
  ): Builder =
    new Builder(
      ResourceDefinition(
        uri = uri,
        name = name,
        description = description,
        mimeType = mimeType,
        isTemplate = false,
        arguments = None
      )
    )

  /** Environment-aware factory. */
  def withEnv[R](
      uri: String,
      name: Option[String] = None,
      description: Option[String] = None,
      mimeType: Option[String] = Some("text/plain")
  ): EnvBuilder[R] =
    new EnvBuilder(
      ResourceDefinition(
        uri = uri,
        name = name,
        description = description,
        mimeType = mimeType,
        isTemplate = false,
        arguments = None
      )
    )

/** Shared typed contract for a templated MCP resource (URI with `{placeholders}`).
  *
  * Placeholders in the URI pattern are matched against fields on the `In` argument shape and
  * decoded via `McpDecoder[In]` before the handler runs.
  *
  * @tparam In
  *   typed argument shape carrying the URI placeholder values
  */
final case class McpTemplateResource[In] private (
    definition: ResourceDefinition,
    handler: In => ZIO[Any, Throwable, String | Array[Byte]],
    private[fastmcp] val decoder: McpDecoder[In]
):

  /** Set the `_meta` of the resource's entry on `resources/templates/list`. Replaces any meta set
    * before.
    */
  def withMeta(meta: Map[String, zio.json.ast.Json]): McpTemplateResource[In] =
    copy(definition = definition.copy(meta = Some(meta)))

  /** Set the `_meta` of every contents item `resources/read` returns for this resource. Replaces
    * any contents meta set before.
    */
  def withContentsMeta(meta: Map[String, zio.json.ast.Json]): McpTemplateResource[In] =
    copy(definition = definition.copy(contentsMeta = Some(meta)))

object McpTemplateResource:

  /** Environment-aware typed template resource contract. */
  final case class WithEnv[In, R] private[McpTemplateResource] (
      definition: ResourceDefinition,
      handler: In => ZIO[R, Throwable, String | Array[Byte]],
      private[fastmcp] val decoder: McpDecoder[In]
  ):

    /** Set the `_meta` of the resource's entry on `resources/templates/list`. Replaces any meta set
      * before.
      */
    def withMeta(meta: Map[String, zio.json.ast.Json]): WithEnv[In, R] =
      copy(definition = definition.copy(meta = Some(meta)))

    /** Set the `_meta` of every contents item `resources/read` returns for this resource. Replaces
      * any contents meta set before.
      */
    def withContentsMeta(meta: Map[String, zio.json.ast.Json]): WithEnv[In, R] =
      copy(definition = definition.copy(contentsMeta = Some(meta)))

  private def normalizeArguments(
      arguments: List[ResourceArgument]
  ): Option[List[ResourceArgument]] =
    Option.when(arguments.nonEmpty)(arguments)

  /** Builder produced by [[apply]] — carries the `ResourceDefinition`; apply it with your body. */
  final class Builder[In] private[McpTemplateResource] (
      definition: ResourceDefinition
  )(using decoder: McpDecoder[In]):

    /** Attach a pure handler `In => A` (text or binary). */
    def apply[A](handler: In => A)(using body: AsResourceBody[A]): McpTemplateResource[In] =
      new McpTemplateResource(definition, in => ZIO.attempt(body.coerce(handler(in))), decoder)

    /** Attach an effectful handler `In => F[A]` (ZIO, Either, Try, ...). */
    def effect[F[_], A](
        handler: In => F[A]
    )(using
        effect: ToHandlerEffect[F, Any],
        body: AsResourceBody[A]
    ): McpTemplateResource[In] =
      new McpTemplateResource(
        definition,
        in => effect.lift(handler(in)).map(body.coerce),
        decoder
      )

  /** Environment-aware builder produced by the two-type-argument factory. */
  final class EnvBuilder[In, R] private[McpTemplateResource] (
      definition: ResourceDefinition
  )(using decoder: McpDecoder[In]):

    /** Attach a pure handler `In => A` (text or binary). */
    def apply[A](handler: In => A)(using body: AsResourceBody[A]): WithEnv[In, R] =
      new WithEnv(definition, in => ZIO.attempt(body.coerce(handler(in))), decoder)

    /** Attach an effectful handler `In => F[A]` (ZIO, Either, Try, ...). */
    def effect[F[_], A](
        handler: In => F[A]
    )(using effect: ToHandlerEffect[F, R], body: AsResourceBody[A]): WithEnv[In, R] =
      new WithEnv(
        definition,
        in => effect.lift(handler(in)).map(body.coerce),
        decoder
      )

  /** Primary factory. Apply the returned [[Builder]] with your handler lambda. */
  def apply[In](
      uriPattern: String,
      name: Option[String] = None,
      description: Option[String] = None,
      mimeType: Option[String] = Some("text/plain"),
      arguments: List[ResourceArgument] = Nil
  )(using decoder: McpDecoder[In]): Builder[In] =
    new Builder(
      ResourceDefinition(
        uri = uriPattern,
        name = name,
        description = description,
        mimeType = mimeType,
        isTemplate = true,
        arguments = normalizeArguments(arguments)
      )
    )

  /** Environment-aware factory. */
  @targetName("applyWithEnvUri")
  def apply[In, R](uriPattern: String)(using decoder: McpDecoder[In]): EnvBuilder[In, R] =
    apply[In, R](uriPattern, None, None, Some("text/plain"), Nil)

  /** Environment-aware factory with arguments. */
  @targetName("applyWithEnvArguments")
  def apply[In, R](
      uriPattern: String,
      arguments: List[ResourceArgument]
  )(using decoder: McpDecoder[In]): EnvBuilder[In, R] =
    apply[In, R](uriPattern, None, None, Some("text/plain"), arguments)

  /** Environment-aware factory with description and arguments. */
  @targetName("applyWithEnvDescriptionArguments")
  def apply[In, R](
      uriPattern: String,
      description: Option[String],
      arguments: List[ResourceArgument]
  )(using decoder: McpDecoder[In]): EnvBuilder[In, R] =
    apply[In, R](uriPattern, None, description, Some("text/plain"), arguments)

  /** Environment-aware factory with complete metadata. */
  @targetName("applyWithEnvFull")
  def apply[In, R](
      uriPattern: String,
      name: Option[String],
      description: Option[String],
      mimeType: Option[String],
      arguments: List[ResourceArgument]
  )(using decoder: McpDecoder[In]): EnvBuilder[In, R] =
    new EnvBuilder(
      ResourceDefinition(
        uri = uriPattern,
        name = name,
        description = description,
        mimeType = mimeType,
        isTemplate = true,
        arguments = normalizeArguments(arguments)
      )
    )
