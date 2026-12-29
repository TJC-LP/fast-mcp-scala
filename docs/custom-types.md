# Customizing input and output types

← [README](../README.md) · see also [Architecture § The annotation path at compile time](./architecture.md#the-annotation-path-at-compile-time)

fast-mcp-scala derives both decoding and JSON Schema natively on JVM, Scala.js, and Scala Native.
There is no schema-library import at call sites.

## What derives automatically

Primitives, `java.time` values, Scala 3 enums, case classes (nested included), `Option`,
collections, and string-keyed maps work without per-type givens, on the annotation path *and* in
typed contracts.

- An enum field derives a string-enum JSON Schema (`{"type":"string","enum":[...]}`) and a
  string-based codec, at any nesting depth, including through `Option`, collections, and nested
  case classes.
- "Collections" means `List`, `Vector`, `Set`, `Seq`, `Array`, `Map[String, V]` and `Either` (as
  zio-json's `{"Left": ...}` / `{"Right": ...}` objects), each with derived element types; a
  parameter type the annotation path cannot derive is a compile error naming the parameter and the
  `given JsonDecoder[T]` / `McpInputCodec[T]` remedy.
- A hand-written `given JsonDecoder` / `JsonEncoder` for a type always wins over the derived one,
  custom naming and all. Derivation is macro-side and summon-first; the library never exports
  givens that could shadow yours.
- Result (`Out`) case classes of a typed contract need no hand-written `JsonEncoder`: `McpEncoder`
  falls back to `JsonEncoder[A]`, and case classes without any `JsonEncoder` in scope derive one
  automatically (Mirror-based, `NotGiven`-guarded). The result of an annotated method follows
  [its own rule](#results-of-annotated-methods).
- Enums with parameterized cases keep zio-json's wrapper-object encoding. Provide an
  `McpInputCodec` for a custom shape.
- Union types (`A | B`), literal types (`"asc" | "desc"`) and opaque types are **not** derived: the
  macro aborts with `Cannot derive an MCP JSON Schema for ...`. Supply a `given McpInputCodec[T]`
  (below) for such a field.
- Java enums (`java.util.concurrent.TimeUnit`, your own) derive like Scala 3 enums: a string-enum
  schema of the constant names and a codec that reads and writes exactly those names.
  `java.time.DayOfWeek` and `java.time.Month` advertise their names too (zio-json's decoders for
  the two also accept other letter cases, but input validation requires the listed spelling).
- Sealed-trait hierarchies (a `sealed trait` or `sealed abstract class` and its cases) derive as
  arguments since 1.1.0, as a parameter, as a field, and inside `Option`, a collection or a map:
  see [Sealed-trait hierarchies](#sealed-trait-hierarchies).
- A tuple on the input side is the object `{"_1": ..., "_2": ...}` its schema describes, wherever it
  appears: as a parameter, inside `Option`, a collection or a map, and as a field of a case class
  whose decoder is derived by the library. A `JsonDecoder` you define yourself for the tuple, or
  for the case class around it (`derives JsonDecoder` included), keeps zio-json's JSON-array shape
  and then contradicts the derived schema; give that type an `McpSchema` / `McpInputCodec`. On the
  output side a tuple is always written as a JSON array, while a derived `outputSchema` describes
  the object. Prefer case classes to tuples in results.
- A typed tool's `In` must be a case class or `Unit` (`McpTool[Unit, String]` for a tool without
  arguments; `Map[String, V]` and types with a user `McpSchema` also qualify) and
  `.withOutputSchema` needs a case-class (or `Unit`) `Out`: MCP `arguments` and `structuredContent`
  are always JSON objects, so a scalar, `Option`, collection, `Either` or enum root is a
  compile-time error naming the type and the fix.
- Typed results without `.withOutputSchema`: a bare Scala 3 enum `Out` (`McpTool[In, Color]`) is
  written as its case name, and `List[T]` / `Vector[T]` / `Seq[T]` / `Set[T]` of a type with a
  `JsonEncoder` as a JSON array. A list whose elements are themselves collections
  (`List[List[Int]]`) is ambiguous: wrap it in a case class. Write `Option.empty[T]` rather than
  `None` where the builder overloads would otherwise be ambiguous. When no encoder exists the
  compiler says `No McpEncoder[T] found` and lists the remedies.
- zio-json's field annotations decide the member names, in the schema as in the codec:
  `@jsonField("amount_usd")` on a field (a literal or a `final val`) and `@jsonMemberNames(SnakeCase)`
  on a case class (zio-json's own formats). An `outputSchema` leaves out a `@jsonExclude` field, which
  the encoder does not write. Two uses are compile-time errors, because the server could not check
  what the decoder reads: `@jsonAliases` on a field of an input type, and
  `@jsonMemberNames(CustomCase(f))`. Give such a type an `McpInputCodec`. Until 1.3.0 the schema
  ignored all of these.
- Derived schemas use the `format` keywords `date-time`, `date`, `time`, `duration`, `uuid` and
  `uri` for the matching `java.time` / `UUID` / `URI` types; validators running in strict mode
  (`ajv --strict`) need their formats plugin (`ajv-formats`) to accept them.

## Sealed-trait hierarchies

A sealed hierarchy is read and written in zio-json's shape, and the derived schema describes that
shape:

```scala 3 raw
sealed trait Shape
case class Circle(radius: Double) extends Shape
case class Rect(w: Double, h: Double = 1.0) extends Shape
case object Origin extends Shape

sealed trait Mode
case object Fast extends Mode
case object Slow extends Mode

case class DrawArgs(shape: Shape, mode: Mode)
// {"shape": {"Circle": {"radius": 1.5}}, "mode": "Fast"}
```

| Hierarchy | On the wire | Schema |
|---|---|---|
| Cases with fields, or mixed | `{"Circle": {"radius": 1.5}}`, `{"Origin": {}}` | `oneOf` of single-key wrapper objects |
| Case objects only | `"Fast"` | `{"type": "string", "enum": ["Fast", "Slow"]}` |
| `@jsonDiscriminator("type")` on the trait | `{"type": "Circle", "radius": 1.5}`, `{"type": "Origin"}` | `oneOf` of the cases' objects, the case name as a `const` |

- A case is called by its `@jsonHint("name")`, or else by its class name, passed through the
  hierarchy's `@jsonHintNames(SnakeCase)` format when it has one (`CamelCase`, `PascalCase`,
  `KebabCase` likewise; a `CustomCase(f)` function cannot be applied at compile time and is an
  error). The names in `@jsonDiscriminator` and `@jsonHint` may be literals or `final val`
  constants.
- A sealed trait nested in another one (`sealed trait Polygon extends Shape`) contributes its
  cases; there is no `"Polygon"` level on the wire.
- A case's fields derive like any case class: enums, nested case classes, defaults (a defaulted
  field is not `required`), other hierarchies.
- The decoder is derived where the hierarchy is used, unless you define one: a
  `given JsonDecoder[Shape]` of yours wins, and the derivation then does not look inside the
  hierarchy (a case may have a field no codec can be derived for). The same holds for a case class
  with a codec of its own. If the shape of your codec is not the one in the table, give the type
  an `McpSchema`, or make the instance an `McpInputCodec`, so that the advertised (and enforced)
  schema describes what it reads.
- A given `JsonCodecConfiguration` (`sumTypeHandling`, `sumTypeMapping`, `enumValuesAsStrings`):
  - does not reach a decoder the library derives, which always uses zio-json's defaults, as for
    case classes. Arguments have the shape in the table whatever configuration is in scope, and
    the input schema says so. Use the annotations to change the shape.
  - does reach an encoder the library derives for a result. Its settings are run-time values the
    schema derivation cannot read, so `.withOutputSchema` on a result with a sealed-hierarchy
    field is a compile-time error while such a configuration is in scope where the tool is
    declared. Use the annotations instead, or define the `JsonEncoder` and an `McpSchema` for the
    hierarchy.
  - a codec you derive yourself (`derives JsonDecoder`) under such a configuration has a shape the
    schema derivation does not see: give the type an `McpSchema` / `McpInputCodec`.
- On the result side, a field of an `Out` case class may be a sealed hierarchy, with the same
  shape and the same `outputSchema`. A bare sealed trait as `Out` needs a `JsonEncoder` of yours.
- Not derived, each with a compile-time error that names the remedy: a recursive hierarchy
  (`case class Node(children: List[Tree]) extends Tree`), a generic one (`sealed trait Box[T]`), a
  Scala 3 enum with parameterized cases, and a sealed trait as the `In` of a typed tool itself. Use
  an `McpInputCodec`.
- `@Param` on a field of a case is carried into the schema, as for every case class below the
  root argument (see "`@Param` at any depth" below).

## Results of annotated methods

What an annotated `@Tool` method returns reaches the client in one of three ways, decided from the
method's result type when the server is compiled (`A` for `ZIO[R, E, A]`, `Try[A]` and
`Either[Throwable, A]`):

1. **A `String`, a `Content`, a `List[Content]` or an `Array[Byte]`** is sent as it is: text, the
   content, or a base64 image block.
2. **A type with an encoder you defined** is encoded through it, exactly as `McpTool[In, T]`
   encodes its `Out` (since 1.1.0):
   - a `given zio.json.JsonEncoder[T]`, `derives JsonEncoder` or `derives JsonCodec`: the JSON
     text of the value, also for `List[T]`, `Vector[T]`, `Seq[T]`, `Set[T]`, `Option[T]` and
     `Map[String, T]`;
   - a `given McpEncoder[T]`, in the companion of `T` (a `private` or `protected` one does not
     count) or in scope where `scanAnnotations` is called: the content it builds.
3. **Anything else** is sent as `TextContent(value.toString)`.

```scala 3 raw
case class Item(name: String, qty: Int) derives JsonEncoder
case class Raw(name: String, qty: Int)

@Tool() def item(): Item = Item("x", 1)             // {"name":"x","qty":1}
@Tool() def items(): List[Item] = List(Item("x", 1)) // [{"name":"x","qty":1}]
@Tool() def raw(): Raw = Raw("x", 1)                 // Raw(x,1)
@Tool() def maybe(): Option[String] = Some("x")      // Some(x)
```

The third rule includes the types for which the library could derive an encoder by itself: a case
class without a `JsonEncoder`, `Option[String]`, `List[Int]`, `Unit` (sent as `()`), a Scala 3 enum
(its case name, which is also its `toString`). They are sent as 1.0 sent them, so that upgrading
does not change what an existing server puts on the wire. Add `derives JsonEncoder` to a case class
to opt in, return a `String` / `Content`, or use a typed `McpTool`.

A result type that nothing can encode is a compile-time warning at the method, because its
`toString` is rarely what a client should read: a plain class or a sealed trait without a
`JsonEncoder`, or a container whose element is one (`List[Handle]`, `Option[Handle]`). It names the
remedies; `-Wconf:msg=has no McpEncoder:s` silences it. Not warned about: a declared result type of
`Any` or `AnyRef`, the types of the paragraph above, and a container of those (`List[Raw]`,
`Option[Raw]`, `Map[String, Raw]`), which is sent as its `toString` like `Raw` itself.

The annotation path has no `outputSchema` and never sends `structuredContent`: that is
`McpTool[...].withOutputSchema`.

A user instance is recognised by where it is declared: an instance in a package of this library,
of zio-json or of the standard library is not one. That is why `List[String]` (zio-json's encoder)
keeps the third rule.

## What the server enforces

The `inputSchema` a tool advertises on `tools/list` is also **enforced on `tools/call`**: before a
handler (or an annotated method) runs, the arguments are checked against the schema, and a call
that does not conform is answered with an `isError` tool result naming the location and the
constraint — the same in-band answer an undecodable argument gets. The handler is not invoked. This
holds for derived schemas, `@Param(schema = ...)` fragments, `McpSchema` / `McpInputCodec` schemas
and `McpTool.withSchema`, on every transport, on the JVM, Scala.js and Scala Native.

A missing required argument is such a case. Both registration paths answer it with the same
`isError` result, `Invalid arguments for tool '<tool>': missing required property '<name>'`, and
not with a JSON-RPC `-32602`: the MCP specification (2026-07-28, *Tools* § *Error Handling*) keeps
protocol errors for unknown tools and malformed requests, and lists input validation errors under
tool execution errors, which are "reported in tool results with `isError: true`" so that the model
can correct the call. With enforcement off the decoder reports it instead, again with one message
on both paths: `Missing required argument '<name>'`.

The check is a built-in, dependency-free validator
(`com.tjclp.fastmcp.core.JsonSchemaValidator`) for a subset of JSON Schema:

| Enforced | Keywords |
|---|---|
| Any value | `type` (a name or a list), `enum`, `const` |
| Numbers | `minimum`, `maximum`, `exclusiveMinimum`, `exclusiveMaximum` |
| Strings | `minLength`, `maxLength` (Unicode code points) |
| Arrays | `items`, `prefixItems` (and array-form `items` with `additionalItems`), `minItems`, `maxItems` |
| Objects | `properties`, `required`, `additionalProperties` |
| Combinators | `allOf`, `anyOf`, `oneOf`, `not` |
| References | `$ref` to a location in the same schema (`#/$defs/...`, `#/definitions/...`, any JSON Pointer) |

Numbers are compared as the decimals the client wrote, and then as what the handler receives. A
number that satisfies `exclusiveMaximum: 1` as written but becomes `1.0` in a `Double` or `Float`
parameter is refused like any other violation, and so is one that rounds onto a constant ruled out
with `not`. On every kind of handler (tools, prompts, resource templates) a number, or a string read
as one, is refused when its `Double` or `Float` would be infinite, `NaN`, or zero although the number
is not. These two checks look inside case classes, tuples, `Option`, `Either`, arrays and standard
collections; a `Double` that a custom decoder wraps in a class of its own is not seen.

An object that has two members of the same name, anywhere in the arguments, is refused before
anything else is checked: the validator and the decoder could otherwise each look at another one.

**Not enforced — advertised only:**

- `pattern` and `patternProperties`. Matching a client-supplied string with a backtracking regular
  expression engine is not linear-time, so the server does not evaluate patterns. Check the string
  in the handler, or in an `McpInputCodec` decoder as in the example below. Do it without handing the
  client the same problem: bound the length first (`maxLength` is enforced), and do not match a
  client's string against an expression with a repeated group or alternation (`(a|b)*`, `(\w+,)+`).
  In `java.util.regex` those recurse once per repetition. The `StackOverflowError` that follows fails
  the call on the JVM and can end the process on Scala Native
  ([When a handler fails](./transports.md#when-a-handler-fails)).
- `format`, `multipleOf`, `uniqueItems`, `minProperties`, `maxProperties`, `propertyNames`,
  `contains` / `minContains` / `maxContains`, `dependentRequired` / `dependentSchemas` /
  `dependencies`, `if` / `then` / `else`, `unevaluatedProperties` / `unevaluatedItems`, the
  `content*` keywords, `$dynamicRef` / `$recursiveRef`.
- A `$ref` that is not local, does not resolve, or is recursive (it leads back to a schema that is
  still being resolved): that reference accepts any value.
- `additionalProperties` when `patternProperties` is also present.
- A supported keyword whose value has the wrong shape (`"maximum": "10"`).

Everything else (`description`, `title`, `default`, `examples`, vendor keywords) is an annotation.
A handler that relies on an unenforced constraint must check it itself. The derived schemas use two
unenforced keywords, and in both cases the decoder does the work: `format` on `java.time` / `UUID` /
`URI` types (the value is parsed) and `uniqueItems` on `Set` (duplicates collapse).

When it starts, the server logs one WARN for each tool (and each event type) whose `inputSchema`
declares something it does not enforce, naming the tool and the keywords. Once the handler or the
decoder does the check, acknowledge it by name:

```scala 3 raw
McpServerSettings(acknowledgedUnenforcedSchemas = Set("lookup"))
```

A tool with validation turned off is not reported. On stdio the warning goes to stderr, as all logs do.

Ask a server what it enforces:

```scala 3 raw
server.toolInputValidation
// Map(search -> ToolInputValidation(enforced = true, unenforced = List()),
//     lookup -> ToolInputValidation(enforced = true, unenforced = List(pattern)))
```

Turning it off:

```scala 3 raw
import com.tjclp.fastmcp.server.manager.ToolRegistrationOptions

// one tool: advertise the schema, do not enforce it
server.tool(myTool, ToolRegistrationOptions(validateInputSchema = false))

// the whole server (also the switch for McpServerApp: override `settings`)
McpServer("name", settings = McpServerSettings(validateToolInput = false))
```

With enforcement off a schema is documentation, and every handler must check what it relies on.

Because the advertised schema is now the contract, it has to describe what the tool really accepts:

- A call that omits a `required` member is rejected. A parameter or input field is `required`
  unless it is an `Option` or has a Scala default: a client may omit those, and the handler gets
  `None` or the default. `@Param(..., required = true)` puts an `Option` or defaulted member back
  in `required`. This applies to `@Tool` parameters, to the fields of a typed tool's `In`, and to
  case classes nested inside either.
- The default is applied by the derived decoder. If a type has a hand-written `JsonDecoder` that
  does not fill in the default, mark the field `@Param(..., required = true)` or give the type a
  `McpSchema` / `McpInputCodec`, so that the schema does not promise what the decoder refuses.
- An `outputSchema` (`.withOutputSchema`) is different: a field of `Out` with a default stays in
  `required`, because the encoder always writes it.
- A hand-written schema that is stricter than, or simply different from, what the decoder reads
  (a custom `JsonDecoder` for an enum with its own spelling, say) now rejects what the schema does
  not describe. Supply a matching `McpSchema` / `McpInputCodec`.
- `oneOf` means exactly one: alternatives that do not exclude each other (object alternatives
  without `required`, for instance) reject every value that matches two of them.
- A tool with no parameters derives `"additionalProperties": false`, so a call that sends
  arguments to it is rejected.
- A `@Param(schema = ...)` fragment on an `Option` parameter replaces the derived
  `anyOf [..., {"type":"null"}]` wrapper. An omitted argument is still fine; an explicit `null`
  conforms only if the fragment allows it (`"type": ["string", "null"]`).

Cost: a schema is compiled once at registration, and a call is a fixed number of walks over its
arguments with no regular expressions, no number expansion and no table keyed by client-chosen names.

## References inside a custom schema

A `McpSchema`, a `McpInputCodec` or a `@Param(schema = ...)` fragment is a document of its own. A
local `$ref` in it (`#`, `#/$defs/Name`, `#/definitions/Name`, any JSON Pointer) points into that
document, wherever the type ends up in the tool's schema. The advertised schema keeps the
definitions where you wrote them and carries the full path in the reference:

```scala 3 raw
given McpSchema[Filter] = McpSchema.instance(
  """{"$ref":"#/$defs/Name","$defs":{"Name":{"enum":["a","b"]}}}"""
)
// as the field `filter`: {"$ref":"#/properties/filter/$defs/Name","$defs":{...}}
```

Two types may therefore use one definition name with different content. A `$ref` that leads nowhere
in its document is a compile-time error in a `@Param` literal, and part of the startup warning
otherwise. Until 1.3.0 such references were left as written, pointed at the tool's root, and in most
cases enforced nothing.

## `McpInputCodec[T]`: one value, decoder plus schema

For a domain type whose wire representation differs from its Scala shape, define one
`McpInputCodec[T]`. It is simultaneously the zio-json decoder used inside request case classes and
the schema advertised to MCP clients:

```scala 3 raw
opaque type UserId = String

object UserId:
  extension (id: UserId) def value: String = id

  given McpInputCodec[UserId] = McpInputCodec.string(
    """{"type":"string","pattern":"^usr_[a-z0-9]+$"}"""
  ) { raw =>
    Either.cond(raw.startsWith("usr_"), raw, s"Invalid user id '$raw'")
  }

case class LookupArgs(id: UserId)
```

The `pattern` above tells clients what a valid id looks like, but the server does not evaluate
patterns ([What the server enforces](#what-the-server-enforces)): the decode function is what
rejects a bad id, so make it check everything the pattern promises. The call then fails as a tool
error (`isError`) that names the argument, on both registration paths:
`Failed to decode parameter 'id' from JSON: (Invalid user id 'nope'). Value: "nope"` (until 1.1.0
a typed contract named the tool there instead of the argument).

## Per-field override: `@Param(schema = ...)`

For a one-off field, `@Param(schema = Some("..."))` replaces that field's generated schema with a
raw JSON Schema fragment. The `description` and `examples` of the same `@Param` are added to the
fragment, unless the fragment states its own `description` / `examples`, which then win. This is
the right tool for enum constraints, length limits or numeric bounds that Scala types cannot
express, and the fragment is enforced on `tools/call` (a `pattern` or `format` in it is advertised
only — check those in the method). The literal is parsed when the server is compiled: one that is
not JSON, or not a JSON object (or `true` / `false`), is a compile-time error.

A fragment on a number that does not say which JSON types it admits keeps the derived one:
`{"minimum": 1}` on an `Int` is advertised as `{"type": "integer", "minimum": 1}`, on an
`Option[Int]` with `"type": ["integer", "null"]`. The same goes for the numbers inside a collection,
a map or a case class that a fragment describes with `items`, `additionalProperties` or
`properties`. Without a type the bound would hold for JSON numbers only, and the decoders of numbers
also read `"5000"`. A fragment that names its types, through `type`, `enum` / `const` values or an
alternative that does, is used as written: `"type": ["integer", "string"]` still admits the string.

The parameter below is advertised as
`{"type":"string","enum":["relevance","date"],"description":"Sort order"}`:

```scala 3 raw
@Param(
  description = "Sort order",
  schema = Some("""{"type": "string", "enum": ["relevance", "date"]}""")
)
sortBy: String
```

## `@Param` at any depth

`@Param` works the same on the fields of a case class at any depth below the root argument: one
reached through a `List`, `Vector`, `Set`, `Option`, map value, `Either` side or sealed-hierarchy
case, or nested in another case class. The field's property carries the `description`,
`examples` and `schema` fragment, and `required` follows the field's `@Param(required = ...)`
(otherwise the rules under "What the server enforces"). This holds for an `inputSchema` and an
`outputSchema`, on both registration paths. Until 1.2.0 the fields of a case class inside a
collection (and inside a map value, an `Either` or a sealed case) lost their `@Param` (GH #167).

```scala 3 raw
case class Line(@Param("Account to debit") debit: String, @Param("Decimal amount") amount: String)
case class PostIn(@Param("Lines to post") lines: List[Line])
// "lines": {"type":"array","description":"Lines to post","items":{"type":"object",
//   "properties":{"debit":{"type":"string","description":"Account to debit"}, ...}}}
```

A type with its own `McpSchema` / `McpInputCodec` is advertised exactly as that schema says: the
`@Param` annotations on its fields are not merged into it. A case of a `@jsonDiscriminator`
hierarchy with its own schema is advertised as that schema with the discriminator added: merged
into its `properties` and `required` when it is an object schema (so `additionalProperties: false`
still accepts the tag), combined through `allOf` otherwise.

`@Param(required = false)` on a field that is neither an `Option` nor defaulted is a compile-time
error at any depth, also where it used to be ignored (a `Set` element, a map value, an `Either`
side, a sealed case).

## Whole-tool override: `McpTool.withSchema`

An entire typed tool can opt out of derivation and supply its `inputSchema` explicitly. The schema
is enforced like a derived one, so it must describe what the `In` decoder accepts. The Bun HTTP
example does exactly this:
[`HttpServerJs.scala`](../fast-mcp-scala/js/src/com/tjclp/fastmcp/examples/HttpServerJs.scala).

```scala 3 raw
private val greetSchema = ToolInputSchema.unsafeFromJsonString(
  """{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}"""
)

private val greetTool = McpTool.withSchema[GreetArgs, GreetResult](
  name = "greet",
  inputSchema = greetSchema,
  description = Some("Say hello")
)(args => GreetResult(s"Hello, ${args.name}!"))
```

## Returning embedded resources

`EmbeddedResource` (re-exported by `com.tjclp.fastmcp`) wraps a `ResourceContents` payload whose
concrete types `TextResourceContents` / `BlobResourceContents` live in `com.tjclp.fastmcp.core.wire`
and are root-exported since 1.0.0 (the named import below is what the release candidates needed;
it stays valid). They replaced `EmbeddedResourceContent` in 0.5.0 — `mimeType` is `Option[String]`,
`text` / `blob` are plain `String`:

```scala 3 raw
import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.core.wire.{BlobResourceContents, TextResourceContents}

val memo: Content =
  EmbeddedResource(TextResourceContents("memo://today", "Ship it.", mimeType = Some("text/plain")))

val logo: Content =
  EmbeddedResource(BlobResourceContents("img://logo", base64Png, mimeType = Some("image/png")))
```

## `McpSchema[T]` for output-only nested types

For a nested type that only appears in results, `McpSchema[T]` provides the schema without
requiring a decoder.

## `McpDecoder[T]` for low-level input conversion

Implement `McpDecoder[T]` directly only for a low-level input conversion that does not need
automatic nested case-class derivation. Any `given JsonDecoder[T]` is lifted to an `McpDecoder[T]`
automatically on every platform.

## Migrating from Tapir `Schema` overrides

Tapir, ApiSpec, Circe, and Cats are no longer production dependencies since 1.0.0 (the RC1–RC3
prereleases still shipped them and required `sttp.tapir.generic.auto.*` for typed contracts).
Existing `sttp.tapir.Schema` overrides map onto the tools above:

| Before | After |
|---|---|
| `given Schema[T]` for a wire-shape change | `given McpInputCodec[T]` |
| `given Schema[T]` for an output-only type | `given McpSchema[T]` |
| `given Schema[T]` for a union- or literal-typed field | `given McpInputCodec[T]` |
| Per-field `.description` / constraint tweaks | `@Param(description = ..., schema = ...)` |
| Whole-tool hand-written schema | `McpTool.withSchema` |
