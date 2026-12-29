# CLAUDE.md - fast-mcp-scala Development Guide

## Project Overview

fast-mcp-scala is a high-level Scala 3 library for building Model Context Protocol (MCP) servers. It provides two registration paths:

1. **Annotation-driven** (`@Tool`, `@Resource`, `@Prompt` + `scanAnnotations`) — zero-boilerplate on JVM, Scala.js/Bun, and Scala Native
2. **Typed contracts** (`McpTool`, `McpPrompt`, `McpStaticResource`, `McpTemplateResource`) — explicit, first-class values, all three platforms

Both paths converge on the same `McpServer` trait and support `@Param` metadata on parameters/fields.

Three platforms: **JVM** (stdio + HTTP), **Scala.js/Bun** (stdio + HTTP), and **Scala Native** (stdio + HTTP, EXPERIMENTAL — published as `fast-mcp-scala_native0.5_3`; zio-http has no Native artifacts, so HTTP there is the built-in socket server, `NativeHttpBackend`, which is `@experimental`: a Native HTTP program needs `-experimental`, stdio does not).

## Build System

**Build tool**: Mill 1.1.8 (configured in `.mill-version`)
**Scala**: 3.9.0 (LTS)
**Plugins**: mill-bun-plugin 0.4.0 (Scala.js + Bun integration; explicit `scalaJSVersion`, managed Bun 1.5.0, frozen `js/bun.lock`)

### Common Commands

If the native Mill launcher cannot reach Maven Central through a TLS-intercepting proxy, run with
`MILL_VERSION=1.1.8-jvm` (the JVM launcher honours `JAVA_TOOL_OPTIONS`/the system truststore).

```bash
# Aggregates (JVM + Scala.js + Scala Native)
./mill fast-mcp-scala.compile                       # Compile all platforms
./mill fast-mcp-scala.test                          # All tests, all three platforms
./mill fast-mcp-scala.reformat                      # Auto-format every Scala source
./mill fast-mcp-scala.checkFormat                   # Scalafmt check (CI uses this)

# Single-platform
./mill fast-mcp-scala.jvm.test                      # JVM tests only
./mill fast-mcp-scala.js.test                       # Scala.js conformance tests only (Bun)
./mill fast-mcp-scala.js.bunLock                    # Regenerate js/bun.lock after changing bunDevDeps
./mill fast-mcp-scala.scalaNative.test              # Scala Native tests (links a native binary)
./mill fast-mcp-scala.scalaNative.nativeLink        # Standalone LLVM binary of AnnotatedServer
./mill fast-mcp-scala.jvm.test.testOnly com.tjclp.fastmcp.macros.ToolProcessorTest   # class selectors go through testOnly
./mill fast-mcp-scala.jvm.coverage                  # JVM tests on scoverage-instrumented classes (not part of `test`)
./mill fast-mcp-scala.jvm.scoverage.htmlReport      # then render: out/fast-mcp-scala/jvm/scoverage/htmlReport.dest (also xmlReport, consoleReport)
# testOnly ignores a selector that matches no class and still reports SUCCESS: check the
# "Total number of tests run" line. A file with chained `package a` / `package b.c` clauses has
# the FQCN a.b.c.<Class>.

# Publish
./mill fast-mcp-scala.jvm.publishLocal              # Publish JVM artifact to ~/.ivy2/local
./mill fast-mcp-scala.js.publishLocal               # Publish Scala.js artifact to ~/.ivy2/local
./mill -i __.publishLocal                           # Publish all three artifacts
```

## Project Structure

```
fast-mcp-scala/
├── build.mill                 # Versions, compiler flags, shared module traits
├── .mill-version              # Mill version (1.1.8)
├── fast-mcp-scala/
│   ├── package.mill           # The platform modules (jvm/js/scalaNative) + aggregates
│   ├── shared/test/src/       # Tests compiled into all three test modules (async ScalaTest only)
│   ├── shared/src/            # Platform-independent code (all 3 platforms) — the native MCP core
│   │   └── com/tjclp/fastmcp/
│   │       ├── core/
│   │       │   ├── Annotations.scala    # @Tool, @Param, @Resource, @Prompt
│   │       │   ├── Types.scala          # ToolDefinition, Content, ToolInputSchema, etc.
│   │       │   ├── Contracts.scala      # McpTool, McpPrompt, McpDecoder, McpEncoder
│   │       │   ├── Protocol.scala       # protocol versions + JSON-RPC error codes
│   │       │   ├── Tasks.scala          # Tasks extension (2026-07-28) + legacy task wire types
│   │       │   ├── Apps.scala           # MCP Apps (io.modelcontextprotocol/ui): McpUiResource, _meta.ui types
│   │       │   └── wire/                # 2026-07-28 wire shapes + compatibility-adapter shapes
│   │       ├── jsonrpc/                 # JSON-RPC 2.0 envelope + McpError
│   │       ├── codec/                   # DefaultDecodeContext + McpDecoders (zio-json)
│   │       │   └── JsonLimits.scala     # linear frame pre-scan (frame/depth/object/array/value-count/number bounds)
│   │       ├── macros/                  # scanAnnotations, @Tool/@Resource/@Prompt processors,
│   │       │                            #   JsonSchemaMacro + MacroUtils (schema derivation)
│   │       ├── runtime/                 # RefResolver
│   │       ├── examples/                # cross-platform examples (HelloWorld, AnnotatedServer,
│   │       │                            #   ContractServer, ContextEchoServer, AppsServer, EventsServer,
│   │       │                            #   ConformanceServer)
│   │       └── server/
│   │           ├── McpServer.scala      # THE server class (all platforms)
│   │           ├── McpServerCore.scala  # abstract API the macros target
│   │           ├── McpContext.scala     # request context incl. server→client requests
│   │           ├── McpServerSettings.scala
│   │           ├── manager/             # Tool/Prompt/Resource/Task managers
│   │           │   └── ResourceTemplatePattern.scala  # regex-free, linear-time URI template matcher
│   │           ├── router/              # McpRouter, Builtins, Session, middleware,
│   │           │                        #   ListenerRegistry + ChangeHub (change notifications)
│   │           └── transport/           # TransportBackend seam, StdioLoop, MessageLoop, HostGuard,
│   │                                    #   BoundedLines (bounded stdio lines), HttpRequestGuards (HTTP gates)
│   ├── jvm/
│   │   ├── src/               # JVM-specific code
│   │   │   └── com/tjclp/fastmcp/
│   │   │       ├── server/transport/        # JvmTransportBackend (stdio) + JvmHttpBackend (netty)
│   │   │       ├── server/skills/           # SkillDirectoryLoader (filesystem → McpSkill, JVM only)
│   │   │       └── examples/                # JVM-only: HttpServer, TaskManagerServer,
│   │   │                                    #   SkillsHttpServer, SkillDirectoryServer
│   │   └── test/src/          # JVM test sources
│   ├── js/                    # Scala.js code (Bun-first runtime)
│   │   ├── src/               # JsTransportBackend (Bun.serve + Node stdio), facades, examples
│   │   └── test/src/          # Conformance, HTTP, codec, contract surface tests
│   ├── jvm-native/            # Compiled by BOTH jvm and scalaNative: the socket HTTP server
│   │   ├── src/               # SocketHttpBackend, http/SocketHttpServer (HTTP/1.1 + SSE), http/Http1
│   │   └── test/src/          # Wire tests run on the JVM and inside the Native test binary
│   └── native/                # Scala Native code (EXPERIMENTAL)
│       ├── src/               # NativeTransportBackend (System.in/out + /dev/urandom)
│       └── test/src/          # Surface, contract, and stdio-lifecycle canaries
```

## Key Concepts

### Annotation Path (all platforms)

```scala
import com.tjclp.fastmcp.{*, given}
import zio.*

object MyServer extends ZIOAppDefault:
  @Tool(name = Some("add"), description = Some("Add two numbers"))
  def add(@Param("First number") a: Int, @Param("Second number") b: Int): Int = a + b

  override def run =
    for
      server <- ZIO.succeed(McpServer("MyServer"))
      _ <- ZIO.attempt(server.scanAnnotations[MyServer.type])
      _ <- server.runStdio()
    yield ()
```

#### ZIO environment-aware handlers

Annotated methods may also return `ZIO[R, E, A]` with `R ≠ Any`. Construct the server with the
matching environment type (`McpServer.typed[R]("name")`) and provide the layer at the server
boundary via `.provide(...)`:

```scala
import com.tjclp.fastmcp.{*, given}
import zio.*

object MyServer extends ZIOAppDefault:
  @Tool() def fetch(): ZIO[zio.http.Client, Throwable, String] =
    ZIO.serviceWithZIO[zio.http.Client] { client =>
      client.batched(zio.http.Request.get("https://example.com")).flatMap(_.body.asString)
    }

  override def run =
    for
      server <- ZIO.succeed(McpServer.typed[zio.http.Client]("MyServer"))
      _ <- ZIO.attempt(server.scanAnnotations[MyServer.type])
      _ <- server.runHttp().provide(zio.http.Client.default)
    yield ()
```

If a method's required `R` isn't satisfied by the server's type, the macro emits a compile-time
error pointing at the mismatched handler.

### Typed Contract Path (cross-platform)

```scala
import com.tjclp.fastmcp.{*, given}
import zio.*

case class AddArgs(@Param("First number") a: Int, @Param("Second number") b: Int)

val addTool = McpTool[AddArgs, Int](
  name = "add",
  description = Some("Add two numbers")
) { args => ZIO.succeed(args.a + args.b) }

// Mount — `tool` returns a ZIO that registers on evaluation; sequence it, never discard it
// (a bare `server.tool(addTool)` statement registers nothing):
server.tool(addTool) *> server.runStdio()
```

`.withOutputSchema` (given a `JsonEncoder` for `Out`) additionally advertises a derived
`outputSchema` on `tools/list` and emits conforming `structuredContent` on every call.

### When to Use Which

| | Annotations | Typed Contracts |
|---|---|---|
| Platform | JVM + Scala.js + Scala Native | JVM + Scala.js + Scala Native |
| Boilerplate | Zero (macro-driven) | Minimal (case class + builder) |
| Schema | Auto from method signature | Auto from case class via `ToolSchemaProvider` on every platform |
| `@Param` | On method parameters | On case class fields |
| Composability | Methods on an object | First-class values |
| Best for | Quick servers, prototyping | Libraries, cross-platform, production |

### Annotations

- `@Tool` - Marks a method as an MCP tool. Supports behavioral hints:
  - `title`, `readOnlyHint`, `destructiveHint`, `idempotentHint`, `openWorldHint`, `returnDirect`
  - `taskSupport: Option[String]` — opt into experimental MCP Tasks polling: `"forbidden"` (default), `"optional"`, or `"required"`. See "Tasks" section below.
  - `meta: Option[String]` — the tool's `_meta` as a JSON-object string literal (validated at compile time like `@Param(schema)`); `@Resource` has `meta` (list entry) and `contentsMeta` (each `resources/read` contents item)
- `@Resource` - Marks a method as an MCP resource (static or templated)
- `@Prompt` - Marks a method as an MCP prompt
- `@Param` - Describes parameters/fields with metadata:
  - `description: String` - Parameter description
  - `examples: List[String]` - Example values (JSON Schema `examples` array)
  - `required: Boolean` - Override required status
  - `schema: Option[String]` - Custom JSON Schema override

### Typed Contracts

- `McpTool[In, Out]` / `McpTool[In, Out, R](...)` - Typed tool with auto-schema derivation; supply `R` explicitly for layer-aware handlers.
- `McpPrompt[In]` / `McpPrompt[In, R](...)` - Typed prompt with manual argument metadata
- `McpStaticResource` / `McpStaticResource.withEnv[R]` - Typed static resource
- `McpTemplateResource[In]` / `McpTemplateResource[In, R](...)` - Typed resource template
- `_meta` (TJC-7018): `McpTool#withMeta`, `withMeta` / `withContentsMeta` on `McpStaticResource` / `McpTemplateResource` (and every `WithEnv` form), backed by `ToolDefinition.meta`, `ResourceDefinition.meta` / `contentsMeta` and `StructuredToolResult.meta` (→ `CallToolResult._meta`; `McpTool[In, StructuredToolResult]` is passed through by `McpServerCore.structuredResult`; its `outputSchema` comes from `.withOutputSchemaOf[A]`, `.withOutputSchema` is a compile error there). `resources/read` still reads through the overridable `ResourceManager.readResourceWithMime`; the contents meta is `contentsMetaOf`. `Tool._meta` is projected from 2025-06-18 (`WireMapping.toolForVersion`); resource and result meta are not projected; absent meta writes nothing. The annotation literals are parsed at run time by `MacroUtils.metaFromLiteral`, a link target of expanded code. README § "`_meta` on tools, resources and results"
- `completion/complete`: `server.completion(handler)` on an `McpServer`, or `override def completion: Option[CompletionHandler[Any]]` on an `McpServerApp` (1.1.0; `CompletionHandler` is root-exported). The `completions` capability is advertised only when a provider is registered
- zio-json field annotations in schemas (`JsonSchemaMacro.wireName`): `@jsonField` / `@jsonMemberNames` followed, `@jsonExclude` dropped from output schemas, `@jsonAliases` on input and `CustomCase` refused at compile time; a typeless `@Param(schema)` on a number keeps the derived `type` (`MacroUtils.keepNumericTypes`)
- `McpDecoder[T]` / `McpEncoder[A]` - Platform-neutral codecs
- Failures of author code go through `server/HandlerFailure` (`guarded`, `log`, `forReply`): fixed text to the client, the exception once in the log at WARN, never arguments. `McpError.isForClient` says what is sent as it is (`McpError`, `McpErrorCarrier`, the library's `ArgumentError`s). Tools send the exception's message unless `McpServerSettings(maskToolErrors = true)`. On the JVM `TransportBackend.containingStackOverflow` (`zio.internal.fastmcp.StackOverflowContainment`, installed by `runStdio` / `runHttp`) turns a `StackOverflowError` into a defect of its fiber; it uses `private[zio]` members, so check `StackOverflowProcessTest` when ZIO is bumped. Reference: `docs/transports.md` § "When a handler fails"
- Several templates matching one URI: most specific first (`ResourceTemplatePattern.bySpecificity`), ties in registration order; one entry per placeholder shape
- `ToolSchemaProvider[A]` - Auto-derives `inputSchema` from `@Param`-annotated case classes on both JVM and JS
- `@Param` on a case-class field is applied where its property is derived (`JsonSchemaMacro.productMembers` → `MacroUtils.fieldParamMetadata`), so it holds at every depth: inside collections, `Option`, map values, `Either` sides and sealed cases, input and output (GH #167, `NestedParamMetadataSpec`). A type with its own `McpSchema` / `McpInputCodec` gets no `@Param` merged in. `MacroUtils.injectSchemaMetadata` / `SchemaMetadataNode` stay for code expanded by 1.1.x
- The advertised `inputSchema` is **enforced on `tools/call`** (both registration paths, all platforms): `ToolManager.callTool` validates arguments with the dependency-free `core/JsonSchemaValidator` before the handler and fails with `ToolArgumentError` (an `isError` result on the wire). Subset: `type`, `enum`, `const`, numeric/length/item bounds, `properties`, `required`, `additionalProperties`, `items`/`prefixItems`, `allOf`/`anyOf`/`oneOf`/`not`, local non-recursive `$ref`; `pattern`, `format`, `multipleOf`, `uniqueItems` and friends are NOT evaluated. Off switches: `McpServerSettings(validateToolInput = false)`, per tool `ToolRegistrationOptions(validateInputSchema = false)`; `server.toolInputValidation` reports the effective state; one startup WARN per tool (and event type) names what is not enforced (`McpServerSettings.acknowledgedUnenforcedSchemas` silences by name; logged in `buildRouterWithTasksOn`, never at registration, because stdout is the wire on stdio). Numbers are also judged as the `Double` / `Float` the handler receives (`core/FloatNarrowing`: the validator marks a number that rounds onto a schema constant, `DefaultDecodeContext.decodeRaw` applies the verdict to the decoded value; out-of-range numbers are refused on every kind of handler); objects with repeated member names are refused before validation (`JsonLimits.repeatsMember`). Embedded schemas keep the meaning of their local `$ref`s (`core/EmbeddedSchema`: marked where inserted, resolved when the document is complete). `McpContext.elicit` checks accepted answers with the same validator. Reference: `docs/custom-types.md` § "What the server enforces"
- `McpEncoder` falls back to `JsonEncoder[A]` → `TextContent(a.toJson)` via ZIO JSON; case classes without any `JsonEncoder` derive one automatically (Mirror-based, `NotGiven`-guarded)
- Scala 3 enums and nested case classes in `In`/`Out` need no user-supplied givens (GH #78): schemas render string enums, codecs derive string-based; user-defined instances always win (macro-side summon-first, never exported givens). Machinery: `shared/.../macros/EnumTypeCollector.scala` + `ZioJsonEnumDerivation.scala`
- Since 1.1.0 (GH #116): `McpTool[Unit, Out]` (`given McpDecoder[Unit]`); a bare Scala 3 enum `Out` (encoder in the implicit scope of `McpEncoder`, deliberately NOT exported, so a companion instance wins) and `List[A]` / `Vector[A]` `Out` (alias givens: an exported `given ... with` is compared by its implementation class and cannot outrank the generic instance); Java enums derive a string-enum schema + by-name codec (constants from the declared fields, never `Symbol.children`, whose order depends on the compilation run); an input tuple is the `{"_1","_2"}` object everywhere the decoder is derived; `@implicitNotFound` on `McpEncoder` / `McpDecoder`
- Annotation path, since 1.1.0 (GH #116): `McpContext` is injected by TYPE (any parameter name) on `@Tool` and `@Prompt`, a compile error on `@Resource`; `@Param(schema)` merges `description` / `examples` into the fragment and a malformed literal aborts; a Scaladoc fallback description is its first paragraph (`MacroUtils.cookDocstring`); an invalid `@Resource` template aborts at compile time; method-level aborts are positioned at the method (`AnnotationProcessorBase.methodPosition`)

- Since 1.1.0 (GH #119): sealed-trait hierarchies derive as arguments on both paths (`EnumTypeCollector.collectDerivable` plants `gen` locals for monomorphic sealed types; `JsonSchemaMacro.sumSchema` mirrors zio-json: leaf cases, wrapper-object `oneOf`, string enum for case objects only, `@jsonDiscriminator` / `@jsonHintNames` / `@jsonHint` honoured, literal or `final val`; the derived DECODER ignores a given `JsonCodecConfiguration` (`gen(using mirror)` is bound to the default) while the derived ENCODER follows it, so an `outputSchema` of a hierarchy under a non-default configuration is refused; a case class or hierarchy with a summonable codec is a leaf of `collectDerivable`; recursive and generic hierarchies still need `McpInputCodec`). An annotated `@Tool` result is encoded through `McpEncoder` only when the instance is USER-DEFINED (`macros/ResultEncoderResolution`: a user `McpEncoder` in scope or a non-private one in the companion, or a user `JsonEncoder`, also inside zio-json containers; "user" = declared outside `com.tjclp.fastmcp`, `zio.json`, `scala`, `java`, so tests of it live in package `downstream`); every other result keeps the 1.0 `toString` rendering (`ResultRenderingTest` pins it), and a type nothing can encode (also as the element of a stdlib container; NOT a container of a library-derivable case class) is an expansion-time warning. Reference: `docs/custom-types.md` § "Sealed-trait hierarchies", § "Results of annotated methods"

### Transports

- **Stdio** (`runStdio()`) — stdin/stdout, used by MCP clients. stdout is the wire: the stdio runner routes ZIO's default logger to stderr (`McpServerApp[Stdio]` via `TransportRunner.bootstrap`; `runStdio()` swaps ZIO's stock stdout logger when still installed — `shared/.../transport/StdioLogging.scala`), and `StdioLoop.writeLine` emits each frame in ONE `PrintStream` call so a foreign `println` can never split it. Custom logger: `override val bootstrap = ...` (a `val`, not a `def`). One lifecycle contract on all three platforms (`StdioLoop` for JVM + Native, `JsTransportBackend.wireStdin` for Bun; GH #113): at stdin EOF every frame already read is answered before `runStdio()` returns, bounded by `stdioDrainTimeout` (5 s, then in-flight handlers are interrupted; task bodies are not waited for; pending server→client requests fail at once via `Session.closeInbound`); a final line without `\n` is a frame; `initialize` is dispatched in line (`MessageLoop.isOrderedStdioFrame`), every other frame in its own tracked fiber; interruption interrupts in-flight handlers without draining. The JVM reads `System.in` on a daemon thread behind a bounded queue (`JvmTransportBackend.interruptibleBytes`) so SIGTERM/SIGINT work while stdin is open; never use `gracefulShutdownTimeout` for that (its expiry warning goes to stdout)
- **HTTP** (`runHttp()`) — MCP 2026-07-28 is stateless: one JSON-RPC message per `POST /mcp`, answered with JSON or a request-scoped SSE stream; no sessions, GET stream, or DELETE on the modern path. Older protocol versions are routed to the legacy initialize/session/GET/DELETE adapter, which is on by default; `stateless = true` disables only that adapter's session store. Binds `127.0.0.1` by default (set `host = "0.0.0.0"` for containers); idle legacy sessions evict after `sessionIdleTimeout`; the DNS-rebinding guard is automatic on loopback, `allowedHosts` states its names; on another bind with no allow-list a connection that arrives on loopback is held to the loopback names (`HttpRequest.onLoopback`: the local address on the socket backend, the peer `127.0.0.1` / `::1` on zio-http and Bun, `HostGuard.isLoopbackPeer`), a request without `Host` is refused wherever names are checked, and `HostGuard.ambiguousBind` values fail startup (`Origin` is matched as a full origin against the request `Host`; `allowedOrigins` extends the allow-list; IPv6 entries are bracketed, `[::1]`); `httpEndpoint` is an exact path match on every backend (no `/mcp/`, query string ignored; an unroutable value fails startup), every method meets the Host/Origin guard before it is judged, and a method the endpoint does not serve is 405 with `Allow` (`HttpRequestGuards.pathMatches` / `nonPostGate` — there is no CORS handling); a legacy GET/DELETE without `mcp-session-id` (or with an empty one) is 400; `Accept` is parsed per RFC 9110 (`q=0` honoured) and a 2026-07-28 POST has one 406 shape (`-32020`); all POSTs require `Content-Type: application/json` (415 otherwise); `maxRequestBodyBytes` (1 MiB) and `maxSessions` (`Some(1000)`) bound request size and the legacy session store; `limits: LimitSettings` bounds every inbound frame on every transport (frame size 4 MiB / depth 64 / object width 1024 / array length 4096 / 65536 values / number digits and exponent 512 → `-32700`; URI length 8192 / subscriptions 1024 → `-32602`; since 1.4.0 `maxIdChars` 512 for string ids and progress tokens, checked in `MessageLoop.parseFrame` and `McpRouter`, and `maxRetainedValues` / `maxRetainedChars` for `ClientRetention`); on Bun `startStatefulHttp()`/`startStatelessHttp()` return `BunHttpHandle`; a POST reply is shaped by its first frame (final reply → fixed-length `HttpReply.SseComplete`, otherwise a stream; both protocol paths); `keepAliveInterval` enables SSE heartbeats (a silent reply opens on the first one; a 2026-07-28 status-mapped error after that is in-band); `connections: ConnectionSettings` (since 1.4.0) bounds a connection that makes no progress on every backend (idle 60 s, request read 60 s + 1 s per 4 KiB → 408, stalled write 30 s), the ceiling (256 socket, 4096 zio-http, none on Bun) and one peer's share of it with event streams (`StreamSlots`, ¾, 503 before anything runs) — a slow handler or quiet stream is never cut; zio-http's part is `NettyConnections` (handlers added through our own `ChannelFactory` and `zio.http.netty.server.manual`, never `Server.Config.idleTimeout`, which is a read timeout that cuts slow calls), Bun's is `BunConnection` (`server.timeout` per step; needs `highWaterMark: 0`), and vanished clients are found by TCP keepalive after 2 minutes (`TcpKeepAlive`; do NOT replace it with default heartbeats: unacknowledged data stops keepalive probes); `sseRetryInterval` (opt-in, legacy adapter only) makes every legacy SSE body begin with `retry: <ms>` — `HttpReply.Sse.opening` for a stream (written by `SseFrame.encode` ahead of the frames and the heartbeat on every backend, never through zio-http's `ServerSentEvent`, which would add an empty `data:` line), the first line of the one event for a fixed-length reply; no event ids, priming event or `Last-Event-ID` resumption exist (removed in 2026-07-28; a priming `id` without replay would mislead clients); `contextHeaders` allow-lists request headers for `McpContext.header`/`headers` (per request via the `RequestHeaders` FiberRef, joined duplicates, empty on stdio, never logged) and `McpContext.protocolSessionId` is `Some` only for a durable legacy session; `sessionPrincipal` ties a legacy session to the caller named at `initialize` (`SessionCaller`, checked before `Session.touch` on every method); routing headers on a legacy POST must agree with the body when present (`HttpHeaderValidation.validateLegacy`); on Bun `pathOf` reads `req.url` only after `Host` was found well formed; `httpRoutes: List[HttpRoute]` (`HttpRoute.get("/health")(req => UIO[HttpRouteResponse])`, `server/HttpRoute.scala`) serves plain `GET` routes next to the endpoint on every backend — exact path, never the endpoint (startup refuses), Host/Origin guard first (403), `HEAD` runs the same handler and gets the `GET`'s head with no body (`HttpReply.Body.headOnly`), other methods 405 `Allow: GET, HEAD`, no request body, no other gate, a dying handler is the fixed 500 (`HttpRequestGuards.routeFor` / `routeGate`, rendered as `HttpReply.Body`). Full reference: `docs/transports.md`
- **Socket HTTP backend** (`jvm-native/`) — `SocketHttpServer`: one thread per connection (ZIO's blocking executor) doing plain blocking I/O, entering ZIO only through `Runtime.unsafe.runOrFork` to run `StreamableHttpHandler`. The Scala Native HTTP backend (`NativeHttpBackend`, marked `@experimental` — the 0.5.12 defects that introduced it (scala-native#4916, weak-ref leak) are fixed in 0.5.13/0.5.14, but keep the annotation until the backend is production-ready (TLS or a documented proxy story, orderly SIGTERM shutdown, a long Linux soak and fault-injection testing); never add `-experimental` to the library's own scalacOptions: annotate the few native definitions that use it instead); JVM opt-in via the NAMED import `import com.tjclp.fastmcp.server.transport.JvmSocketHttpBackend.httpInstance` (a differently-named top-level given silently loses to the root import inside objects). Scala Native pitfalls it works around, do not regress them: no per-request `WeakReference` (request fibers run with `RuntimeFlag.FiberRoots` off, `McpRouter` uses `forkDaemon` — SN 0.5.12 did not reclaim weak refs at request rates; not re-measured with these workarounds removed), and no allocation of 8 KiB or more on the request path (SN ≤ 0.5.12's large-object allocator aborted the process when threads raced on it; buffers start at 4 KiB, and `ZStream.fromIterable` is avoided for single elements because it allocates a 4096-slot builder). Details: `docs/transports.md` "The socket backend"

### Skills (`io.modelcontextprotocol/skills`, SEP-2640)

Serves [Agent Skills](https://agentskills.io/specification) over MCP: `skills/list`, `skills/get`,
the optional `resources/directory/read`, and every skill file as an ordinary resource. Implemented in
`shared/` (extension page `ext-skills` `specification/beta/skills.mdx`, commit `1556add7`, blob `9c71c420`); full reference `docs/skills.md`,
pinned revisions + requirement-to-test matrix `docs/skills-conformance.md`.

```scala
import com.tjclp.fastmcp.{*, given}

object ExampleServer extends McpServerApp[Stdio, ExampleServer.type]:
  override val skills = List(
    McpSkill.fromMarkdown(              // validates up front; throws SkillError.Exception
      skillPath = "acme/reconcile-positions",  // final segment MUST equal frontmatter.name
      markdown = skillMarkdown,         // exact SKILL.md text — digests describe these bytes
      files = Map("references/rules.md" -> SkillFile.text(rules), "assets/x.bin" -> SkillFile.binary(bytes)),
      emptyDirectories = Set("templates/drafts")
    )
  )
```

Effectful: `server.skills(list)` (one atomic batch) / `server.skill(s)` / `server.removeSkills(roots)` /
`server.skillProvider(p)` — ZIOs that register on evaluation, sequence them. `McpSkill.parse` is the
`Either` form; `.unlisted` hides a skill from `skills/list`/`resources/list` while `skills/get` and
`resources/read` still resolve it; `parent.nestedSkill("dir")` derives a nested skill's own entry.

Rules the implementation enforces: registering a skill/provider declares the extension
(`SkillSettings(enabled = true)` declares an empty catalog); `directoryRead: true` only when every
provider supports it; a declaring server always declares `resources`; URIs are literal (`SkillUri`:
no percent-decoding, segment-aware containment, lowercase scheme/authority); digests are SHA-256 of
raw bytes (`TransportBackend.sha256`: `MessageDigest` on JVM, portable FIPS 180-4 elsewhere);
per-skill limits default to the spec's 512 entries / 16 MiB (`SkillSettings`); publication is atomic
and conflicts (same URI different bytes, file vs directory, nested mismatch, provider overlap, static
resource / template collision) fail the whole batch; `skills/get`/directory misses are `-32602`,
undeclared methods `-32601`; 2026-07-28 results carry `resultType`/`ttlMs`/`cacheScope`, legacy
sessions don't. `SkillDirectoryLoader` (JVM) refuses symlinks and special files. Host-side helpers:
`SkillVerifier`, `HeldEntry` (identity = host label + uri). The server never executes, installs or
approves anything — see "Host responsibilities" in `docs/skills.md`.

### Extensions (`McpExtension`, SEP-2133)

A public registry for extensions beside the built-in Tasks and Skills: `McpExtension("com.example/echo")`
(id validated: `vendor-prefix/name`, `_meta`-key rules, prefix mandatory) + `.method(name)((p: P, ctx: McpContext) => ZIO[R, Throwable, A])`
(zio-json `JsonDecoder[P]` / `JsonEncoder[A]`) + `.withSettings` / `.withRevision` / `.requiringClient`;
registered with `server.extension(ext)` (an effect: sequence it) or `McpServerApp.extensions`, before
the server runs. The value lives in `server/McpExtension.scala` (contravariant in `R`, private
constructor, builders: a new field costs no forwarders); everything shared with Tasks and Skills is in
`server/router/ExtensionSupport.scala` (declaration, `declared` / `enabled`, `missingClientExtension`,
`registrationProblem`, the request-handler wrapper). Extension methods are ordinary `requestHandlers`
entries, so dispatch, `completeResult`, middleware, cancellation, hooks and the HTTP `Mcp-Method` /
`hasModernMethod` checks need nothing extension-specific. Rules: declarations join Skills in
`capabilities.extensions` on both eras (`McpRouter.deriveCapabilities` 5-argument overload; none
registered = the old value, pinned by literals in `McpExtensionSpec`); `requiringClient` gates
2026-07-28 requests only (`-32021`, first thing in the handler), legacy sessions are not gated, as for
Tasks; the revision rule is `Option[String]` equality (SEP-3392) and applies to registered extensions
only — Tasks stays presence-only (`TaskMiddleware.declaresTasks`), changing that is a wire change;
`McpContext.clientExtension(id)` is the raw declaration, `ext.enabledFor(ctx)` the revision-aware
check; registration refuses duplicate ids, `ExtensionSupport.BuiltinIds`, and any name in
`BuiltinMethods` (the full static set, since `deriveCapabilities` reads the wired names). Extensions
reach the router through `RouterBuilder.buildOn` only: the public `build` is used as a 12-argument
function value by `SourceCompatibilityTest`, so it takes no new parameter. Reference: `docs/extensions.md`.

### MCP Apps (`io.modelcontextprotocol/ui`, SEP-1865)

Server side of the STABLE revision 2026-01-26 (`ext-apps` commit `28501ce9`, blob `43fef209`; draft
fields such as `entrypoints` and display modes stay out). No JSON-RPC method, no settings: a view is
a static `ui://` resource with MIME `text/html;profile=mcp-app` and `_meta.ui` (`csp`, `permissions`,
`domain`, `prefersBorder`) on the `resources/read` contents item ONLY; a tool links to it with
`_meta.ui = {resourceUri, visibility}`. API in `core/Apps.scala` (root-exported): `McpApps`
(constants), `McpUiResource(uri, name, description, ui)(html)` → an ordinary `McpStaticResource`,
`McpUiResourceMeta` / `McpUiResourceCsp` / `McpUiResourcePermissions` / `McpUiToolMeta` /
`McpUiVisibility`; `McpTool#withUi` and `McpStaticResource#withUi` (+ `WithEnv`);
`McpStaticResource#unlisted` (`ResourceDefinition.listed = false`, filtered in
`Builtins.resourcesList` / `resourcesTemplatesList`, never in `listDefinitions()`, which decides
`hasResources`); `McpContext.clientUiMimeTypes` / `clientSupportsUi`. Rules, do not regress:
`withUi` MERGES (`McpApps.mergeUi`: other `_meta` keys and other `ui` members kept, owned members
replaced) while `withMeta` / `withContentsMeta` REPLACE, so `withUi` goes last; "Resource MUST
exist" is checked in `McpServer.buildRouterWithTasksOn` (`AppsSupport.referenceProblems`, a typed
`IllegalArgumentException` at `runStdio()` / `runHttp()`), not at registration, because
registration order is free (`McpServerApp` registers tools first) — it reads `ToolDefinition.meta`,
so `withMeta` and `@Tool(meta = ...)` (the annotation route; there is no `@Tool(ui = ...)`) are
checked too; the extension is declared as `{}` on both eras only when a UI resource or a UI tool
exists (`AppsSupport.declaration` in `RouterBuilder.buildOn`; the Apps page defines only the
client's declaration, the server's follows the extensions overview), and its id is in
`ExtensionSupport.BuiltinIds`; visibility is never enforced by the server (host duty); the
deprecated flat `ui/resourceUri` key is not written. Reference: `docs/apps.md`, pins + matrix
`docs/apps-conformance.md`.

### Events (`io.modelcontextprotocol/events`, SEP-3415, Beta)

Poll (TJC-7022), push (TJC-7023) and webhook (TJC-7024) delivery; `ext-events@537c03d0`, blob
`a9550a57`. `McpEvent[Args, Payload, R]` (`core/Events.scala`, final class + builders, root-exported)
gets a source with `.poll(start)(fetch)`: `start` answers a null cursor ("from now", never events),
`fetch` an `EventPoll`. Payloads go through `EventPayloadEncoder` (`JsonEncoder` or derived), never
`McpEncoder`, whose structured form is optional. `server.event(e)` / `McpServerApp.events` → `EventRegistry`
(`server/router/EventsSupport.scala`: registration checks, `events/list` pages of 100 with
`SkillCursor`, `events/poll`), read at each request. Rules, do not regress: 2026-07-28 only
(declared through `toModernCapabilities(..., events)`, never in `initialize`; `events/*` are in
`McpRouter.modernOnlyMethods`), declared only with an event type registered; arguments are always
validated against `inputSchema`; a batch larger than `maxEvents` is `-32603`, never cut (its cursor
is the position after all of it); events older than `maxAgeMs` are dropped with `truncated: true`;
`HttpHeaderValidation` applies the `tools/call` header rules to the `events/*` methods that name an
event. The id and all five method names are reserved in `ExtensionSupport`.

Push (`server/router/EventStreams.scala`): `.push(open)` (an `EventFeed` of `EventUpdate`s in a `Scope`)
or `.pushFromPoll(every)` (the server polls the event's own source per stream). The handler fiber is the
only writer; a puller, a heartbeat timer and an EOF watcher only put wake-ups in a one-element mailbox,
which the handler never abandons mid-take, so no update is lost to a timeout race. Rules: `active`
first; `open` failing = error reply, no stream; sources run with `runWithoutSink` (their log / progress
must not ride the stream); a cursor is never ahead of what was delivered (an event without one repeats
the last); `McpError` with `-32602` / `-32023` / `-32024` / `-32026` = `terminated`, any other failure =
`error` and the stream closes; HTTP waits for room up to one heartbeat when `sinkBacklog` reaches
`limits.maxOutboundMessages`, then closes; time is the `ServerClock`. Streams have caps of their own
(`EventSettings`, `-32025`), admitted by a second `ListenerRegistry`. `EventSettings.listChanged` declares
`listChanged` and publishes `Topic.EventsList` through `ChangeHub` (2026-07-28 only).

Webhooks (`server/webhook/`, `WebhookSettings`, `WebhookStore`), off unless `EventSettings.webhooks` is
set: `WebhookSubscriptions` is the engine (`McpServer.servingWebhooks` starts and stops it around
`runStdio` / `runHttp`; on Bun `startHttpHandleOn`), `WebhookSubscription` one subscription,
`WebhookSender` one request, `WebhookTransport` the platform's HTTPS client (`SSLSocket`, `node:https`,
libcurl; `given webhookInstance`, root-exported). Rules: the address is checked for EVERY request and
that address is connected to (never hand the host to a client that resolves by itself), no redirects, no
proxy, certificate checked against the host; the source is opened before the endpoint is contacted, and
again at each refresh (`permitted`); errors to the client carry a category, never a response, an address
or a store's message; background fibers run with the server's `FiberRefs` (`detached`), never a
request's; a subscription is never closed from one of its own fibers (`endLater`), and is charged to
`SubscriptionQuota` (count and estimated bytes) until its `terminated` notice is over; verifications are
counted by `VerificationLedger`, per principal and per address connected to, never per host name; an
endpoint's reply goes through `JsonLimits.preScan` before the parser; the Native transport
is reached only through `WebhookSettings`, so other programs do not link libcurl. Reference:
`docs/events.md`, pins + matrix `docs/events-conformance.md`.

### Tasks (experimental, off by default)

MCP Tasks are the official **`io.modelcontextprotocol/tasks` extension** (MCP 2026-07-28). A client declares the extension in its per-request capabilities; the server may return a flat `resultType: "task"` bearer handle, and the client polls `tasks/get`, cancels with `tasks/cancel`, and uses `tasks/update` only when a task waits for input. `tasks/list` and `tasks/result` belong to the 2025-11-25 compatibility adapter and are rejected (`-32601`) on modern requests; a 2025-11-25 `params.task` on a modern `tools/call` is ignored (SEP-2663: never an opt-in, never an error). Modern `tasks/get|update|cancel` need the extension in the request's capabilities (`-32021` without it), take `Mcp-Name: <taskId>` over HTTP (`-32020`), and `tasks/cancel` / `tasks/update` are acknowledgements (an error only for an unknown id). Full reference: `docs/tasks.md`.

**Enable per server**:

```scala
import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.server.TaskSettings   // optional since 1.0.0 (root-exported); the release candidates need it

val server = McpServer(
  name = "my-server",
  settings = McpServerSettings(tasks = TaskSettings(enabled = true))
)
```

**Opt in per tool** (annotation):

```scala
@Tool(name = Some("expensive-op"), taskSupport = Some("optional"))
def expensiveOp(@Param("input") x: String): String = ???
```

**Opt in per tool** (typed contract):

```scala
import com.tjclp.fastmcp.core.TaskSupport   // optional since 1.0.0 (root-exported); the release candidates need it

val tool = McpTool[Args, Result](name = "expensive-op")(args => work(args))
  .withTaskSupport(TaskSupport.Optional)
```

`taskSupport` values: `"forbidden"` (default — always synchronous), `"optional"` (may return a task when the client supports the extension), `"required"` (requires task augmentation: a modern client without the tasks extension gets `-32021`; a bare legacy `tools/call` without `params.task` gets `-32601`). `tools/list` is projected per revision (`WireMapping.toolForVersion`, `ToolsListProjectionSpec`): `annotations` from 2025-03-26, `title`/`outputSchema`/`_meta` from 2025-06-18, `icons` from 2025-11-25, `execution.taskSupport` on 2025-11-25 only (not on 2026-07-28); the legacy stateless adapter, which has no `initialize`, takes the revision from the request's `mcp-protocol-version` header (`ModernHttpValidation.legacyRequestVersion`, 2025-03-26 when absent; `LegacyStatelessRevisionTest`, `JsStatelessRevisionTest`).

**Transport policy** (all platforms):

- Tasks dispatch is native **router middleware** (no transport-layer special-casing).
- Modern **bearer tasks work on every transport**, including stateless HTTP and stdio; possession
  of an id grants access, so authorization belongs in front of the endpoint. Bearer tasks are
  invisible to legacy protocol sessions (and vice versa).
- The **legacy task surface** (`params.task`, `tasks/get|list|cancel|result`) works on any
  transport whose session outlives a single request (legacy streamable HTTP, stdio). On the
  **stateless legacy adapter** all clients share one session identity, so legacy task requests
  there are rejected with `-32601`.
- `tasks/cancel` interrupts the task and waits at most `TaskSettings.cancelGraceMs` (1 s, on the
  `ServerClock`) for its body. A synchronous body sees the interrupt only when it returns: after
  the grace the task is recorded `cancelled` (result promise failed with `TaskCancelledError`,
  legacy status notification sent) and `recordTerminal` drops whatever the body returns later.
  Bodies are never lifted with `attemptBlockingInterrupt` (JVM-only semantics). Tests:
  `TaskCancelGraceSpec` (all platforms), `TaskCancelGraceRouterTest`.
- Task ids come from the platform CSPRNG (`/dev/urandom` on Scala Native); a task that outlives
  its TTL is interrupted (not orphaned); terminal results stay pollable until the TTL sweeps them
  or, after a 30 s grace, the owner/pool stored-entry cap evicts the oldest completed task.
- Store bounds: per-owner running/stored caps (`maxConcurrentPerSession` 64 / `maxStoredPerOwner`
  256), per-pool (legacy vs bearer) running/stored ceilings (`maxConcurrentTotal` 1024 /
  `maxStoredTotal` 4096) with grace-aware, self-first oldest-stale eviction (`-32003` when nothing
  is evictable); one lazily started sweeper fiber per server on the monotonic clock; `create` is
  interruption-atomic; `Session.terminate` (DELETE, idle and session-cap eviction) interrupts
  in-flight requests and releases the session's tasks. Bearer tasks are bucketed per client by
  `TaskSettings.ownerKey` (`TaskOwnerKey.Transport` = peer address on every HTTP backend; keyless
  requests share one anonymous bucket; `TaskOwnerKey.CustomWithHeaders` reads a `contextHeaders`
  header behind an authenticating proxy). Legacy tasks follow the same key in their own pool
  (`TaskScope.legacy`; no key = the peer, then the session), while visibility and `releaseScope`
  stay per session.
- Byte bounds (estimated heap bytes, `manager/RetainedBytes.scala`): a running task is charged the
  request it keeps (`maxRequestBytes` 2 MiB, `-32602` beyond), a terminal entry its result
  (`maxResultBytes` 8 MiB, else the task ends `failed`) and holds neither its fiber nor the
  request; a body that outlives its entry keeps the request's charge until its fiber ends
  (`TaskStore.lingering`, on cancel, TTL, session release and shutdown); `maxBytesPerOwner`
  16 MiB / `maxBytesTotal` 128 MiB per pool evict stale results in the stored-cap order, else `-32003` (create) or a discarded result (finish). The sweeper fiber runs
  with the manager's own `FiberRefs`, never a request's.
- A 2026-07-28 bearer task body emits no log or progress notification on any transport
  (`TaskHandoff.inBearerTask`; the extension does not support them on tasks). Legacy tasks do.
- Out-of-request messages (`Session.outbound`: legacy task status, a legacy task body's log/progress) are
  bounded by `limits.maxOutboundMessages` (256): stdio back-pressures (`Session.makeDrained`),
  legacy JVM HTTP sessions drop the oldest (`makeProtocolSession`), sessions with no reader — Bun
  HTTP, 2026-07-28 HTTP requests, legacy stateless (`makeRequestScoped`) — buffer nothing.
- `input_required` (modern bearer tasks only): a tool that asks its client for input from inside a
  task (`ctx.elicit` / `createMessage` / `listRoots` / `sendRequest`) parks the task; `tasks/get`
  shows `inputRequests`, `tasks/update` delivers `inputResponses` (subsets accepted, keys that are
  not outstanding ignored), and the task re-runs the tool with everything gathered so far — the
  MRTR replay, driven by the store (`TaskMiddleware.runWithInput`, `TaskManager.createInteractive`
  / `offerInput`). Requests and responses are charged to `maxRequestBytes` and the byte budgets; a
  key is asked once per task.
- MRTR first, then a task (SEP-2663 "Composition with Multi Round-Trip Requests", typed contracts
  only): `McpTool.withDeferredTask` starts every call as an ordinary request, so questions are
  `input_required` results on the request and no task exists; `McpContext.continueAsTask` is the
  hand-off. It is a replay: on the request the call fails with a private signal
  (`McpError.taskHandoff`), `TaskMiddleware` creates the task, and the task re-runs the handler
  with the request's `inputResponses`, where the call returns `true` (`router/TaskHandoff.scala`,
  one `FiberRef`). The flag is on the contract and in `ToolManager.isTaskDeferred`, not in
  `ToolDefinition` or `@Tool` (public shapes, binary compatibility); it is ignored on legacy
  sessions.
- `notifications/tasks/status` is emitted on legacy (2025-11-25) sessions only, when a task's
  entry becomes terminal (`completed` / `failed` / `cancelled`); a running task removed by its TTL
  or with its session emits none. Never for modern bearer tasks, which are polled via `tasks/get`
  or followed with `notifications/tasks` on a `subscriptions/listen` stream that names their
  `taskIds` (1.3.0: `TaskManager.onStatusChanged` marks the task for its listeners; the notification
  is the `tasks/get` snapshot read when it is written, so a stream never holds a result).

### Change notifications (off by default)

`notifications/tools|prompts|resources/list_changed` and `notifications/resources/updated`, since
1.3.0 (TJC-7021). Full reference: `docs/transports.md` § "Change notifications".

- **Opt-in**: `McpServerSettings(changeNotifications = ChangeNotificationSettings(tools, prompts,
  resources, resourceSubscriptions, maxListeners = 1024, maxListenersPerClient = 64,
  maxSubscribedChars = 64 KiB))`, `ChangeNotificationSettings.all`. A flag advertises its capability
  (`listChanged`, `resources.subscribe`, both eras), routes its list method even when the kind is
  empty at startup, makes registration publish (`McpServer.tool` / `prompt` / `resource` /
  `resourceTemplate`, and for `resources` also `skills` / `removeSkills` / `skillProvider`: the
  Skills extension defines no notification of its own), and lets `subscriptions/listen` acknowledge
  the filter. With everything off the capabilities are byte-identical to 1.2.0
  (`CapabilityBytesTest`, goldens recorded before the feature existed).
- **Publishers** (`UIO[Unit]`, never wait, never fail): `McpServer.notifyResourceUpdated(uri)`,
  `notifyToolsListChanged`, `notifyPromptsListChanged`, `notifyResourcesListChanged`; the same four
  on `McpContext`. The `McpServerCore` defaults log a warning.
- **Machinery** (`server/router/`): `ListenerRegistry` is generic (a `Topic(kind, key)`, counted
  `Listener`s opened by a streamed request, uncounted `attach`ed receivers; reusable by another
  streamed method) and `ChangeHub` is the MCP part, owned by `McpServer` and handed to every router
  it builds. `PendingTopics` holds a topic ONCE however often it is published: bounded by the
  receiver's own topics, nothing dropped.
- **2026-07-28**: `Builtins.subscriptionsListen` registers before it sends the acknowledgement
  (first message), then its own fiber forwards each pending topic with the request id in
  `_meta["io.modelcontextprotocol/subscriptionId"]`. Open/close are one `acquireReleaseWith`. Stdio
  back-pressures on `Session.outbound`; on HTTP the reply goes through a `ReplyChannel`
  (`server/router/ReplyChannel.scala`, every HTTP request in both eras: offers never wait, log and
  progress messages are shed at `limits.maxOutboundMessages` unread messages, nothing else is), so
  the handler reads `Session.sinkBacklog` and at the bound cuts the reply off
  (`Session.cutOffSink`: unread messages released, connection closed through
  `HttpReply.Sse.onCutOff` / `server.timeout` on Bun, no result). A task notification waits until
  the reply is taken (`awaitSinkTaken`). `-32003` at the listener caps, which count a listen
  acknowledged for nothing too; `ClientRetention` bounds what an open listen or `events/stream`
  request keeps (`-32602`).
- **Legacy**: attached at `notifications/initialized` (never before), only on a session with an
  out-of-request channel (`outboundCapacity > 0`: stdio, JVM / Native legacy HTTP); delivered with
  `Session.sendOutOfRequest`, never on a POST's reply. Detached by `Session.terminate` and
  `closeOutbound` (`onOutboundClosed`). A session without a channel (Bun HTTP, legacy stateless)
  gets no `listChanged` in `initialize`; `resources.subscribe` there only from the older
  `resourcesSubscribe`.
- **Not done**: no graceful-closure result at server shutdown; no removal API for tools, prompts
  or resources.

### Cross-Platform Architecture

The codebase is split into three sibling trees under `fast-mcp-scala/`:
- `shared/` — the entire native MCP core: annotations, wire types, JSON-RPC, ZIO JSON codecs, the router + built-in handlers + middleware, `McpServer[R]` + `McpServerCore`, typed contracts, and the `TransportBackend` seam
- `jvm/` — the JVM `TransportBackend` (`System.in`/`System.out`), the `HttpTransportBackend` (ZIO HTTP), and JVM-only examples
- `js/` — the Scala.js `TransportBackend` (`Bun.serve` + Node stdio), small JS facades, and the Bun HTTP example
- `jvm-native/` — the socket HTTP server (`java.net.ServerSocket`), compiled into both the JVM and Scala Native modules
- `native/` — the Scala Native `TransportBackend` and `NativeHttpBackend` (EXPERIMENTAL)

Every module reads exactly `shared/src/ + <platform>/src/` (the JVM and Scala Native modules also read `jvm-native/src/`). Nothing reaches across platform trees: the schema-derivation macros and every platform-pure example live in `shared/`, so `shared/src/` plus any one platform tree compiles on its own (the shared examples need that platform's `given TransportBackend`); `shared/` never reaches across platform trees.

### Native MCP core (no vendored SDK)

As of 0.5.0 there is **no wrapped SDK** — the MCP protocol layer is pure Scala 3 in `shared/`:
- `jsonrpc/` — `JsonRpcMessage` + `McpError` (the JSON-RPC 2.0 envelope)
- `core/wire/` + `core/Types.scala` — the 2026-07-28 wire types (plus compatibility-adapter shapes) with ZIO JSON codecs
- `server/router/` — `McpRouter`, `Builtins`, `Middleware`, `RouterBuilder`, `WireMapping`, Tasks
- `codec/` — `DefaultDecodeContext` + `McpDecoders` (one ZIO JSON decode path for both platforms)
- `server/transport/` — `TransportBackend` (the platform seam) + `MessageLoop` (limit checks → parse → dispatch → encode)

Each platform provides exactly one `given TransportBackend` (`JvmTransportBackend` / `JsTransportBackend` / `NativeTransportBackend`) and, where HTTP exists, an `HttpTransportBackend` (`JvmHttpBackend`; the JS backend provides both givens; `NativeHttpBackend` on Scala Native); everything else is shared — including the streamable-HTTP semantics, `server/transport/http/StreamableHttpHandler`, which the zio-http adapter and the socket server both render (Bun still has its own rendering). The TypeScript `@modelcontextprotocol/sdk` is used only as a test-time conformance client.

## Code Quality

### WartRemover

Configured in `build.mill` (v3.6.1):
- **Errors** (fail build): `Null`, `TryPartial`, `TripleQuestionMark`, `ArrayEquals`
- **Warnings**: `Var`, `Return`, `AsInstanceOf`, `IsInstanceOf`

### Formatting

Uses Scalafmt with config in `.scalafmt.conf`. Always run `./mill fast-mcp-scala.reformat` before committing.

## Testing

JVM tests in `fast-mcp-scala/jvm/test/src/`. Scala.js tests in `fast-mcp-scala/js/test/src/`.

No fixed sleeps in tests (CONTRIBUTING.md § "Tests and time"): server time goes through
`ServerClock` (`private[fastmcp]`, carried by `McpRouter.clock`); a test passes
`testkit.ManualClock` (`shared/test/src`) via `server.buildRouterOn(clock)` /
`TaskManager.makeUnsafe(..., clock)` / `Session.makeOn(clock, id)` / `startHttpHandleOn(server, clock)`
(Bun) and advances it, or waits on a condition with `testkit.Eventually` (ZIO) / `testkit.Await`
(blocking, JVM + Native).

Key test classes:
- `ToolProcessorTest` - Integration tests for @Tool processing
- `JsonSchemaMacroTest` - Schema generation tests
- `TypedContractsTest` - Typed contract mounting tests
- `JvmHttpTransportTest` - HTTP transport integration (sessions, 400s, 409, keepalive, eviction)
- `SocketHttpBackendTest` / `Http1ParserTest` / `StreamableHttpHandlerTest` (`jvm-native/test`, run on the JVM AND in the Scala Native test binary) - socket server wire contract, head parser, shared-handler contracts; `JvmSocketHttpOptInTest` / `JvmSocketHttpBackendSurfaceTest` - the by-name opt-in and the pitfall form
- `TaskHttpTransportTest` - the full MCP Tasks lifecycle over streamable HTTP
- `StdioLoopLifecycleTest` - stdin-EOF / interruption contracts for the stdio loop
- `StdioLifecycleContractTest` (`jvm-native/test`, JVM + Native) and `JsStdioLifecycleTest` (JS) - the stdio lifecycle contract (GH #113): EOF drain and its timeout, task bodies, the final frame without a newline, `initialize` ordering, interruption; ordered by promises, never by sleeps. `StdioProcessLifecycleTest` (JVM subprocess: replies owed at EOF, SIGTERM/SIGINT with stdin open, stdout holds only frames), `JvmStdinReaderTest` (the reader thread: interruption while blocked, back-pressure)
- `StdioLoggingSpec` (`shared/test/src`, compiled into all three test modules via `CrossPlatformTests` / `SharedTests`) - the stderr-logger swap on the logger set itself; a test there must be asynchronous (`AsyncFunSuite` on `ExecutionContext.global`) to run on Scala.js
- `StreamMemorySpec` (`shared/test/src`, all three platforms), `JvmHttpUnreadStreamTest` (zio-http, a real client that never reads), `JsUnreadStreamTest` (Bun) - the bounded reply channel, the 512-character bound on ids and progress tokens, early cancellations, budgets and caps of open streams, cut-off
- `HandlerFailureSpec` (`shared/test/src`, all three platforms) - what the client is told and what is logged when author code fails, on both eras; `StackOverflowProcessTest` (JVM subprocess on stdio, zio-http, socket: `StackOverflowApp`) - an overflow fails the call, `OutOfMemoryError` stays fatal; `JvmStdinDecodingTest` - malformed UTF-8 on stdin; `TemplatePrecedenceSpec` (all three platforms) - which of several matching templates serves a URI
- `JsonRpcEnvelopeTest` / `McpErrorMappingTest` - envelope discrimination + wire error codes
- `WireCodecRoundTripTest` - wire-type codec round-trips (2026-07-28 + legacy shapes)
- `StructuredOutputTest` - outputSchema + structuredContent + ServerHooks
- `ConformanceGapsTest` / `ParityFixesTest` - regression nets for closed spec gaps
- `ConformanceTest` (JS) - 17 cross-platform conformance tests against AnnotatedServer (real TS SDK client over stdio)
- `JsServerHttpTest` (JS) - Bun HTTP routing, session lifecycle, HostGuard coverage
- `JsonLimitsTest` / `JvmHttpLimitsTest` / `LimitsWiringTest` / `BoundedLinesTest` - input limits (frame/depth/width, HTTP 400 path, every `parseFrame` call site passes `router.limits`, bounded stdio lines)
- `JsonValueLimitsTest` / `ArgumentBoundsTest` (JVM), `ArgumentBoundsJsTest` (JS) - array-length, value-count and number-magnitude limits at the frame, in embedded JSON and in front of argument decoders (`BigInt` / `BigDecimal` / `Set` parameters)
- `UriTemplateMatcherTest` / `ResourceUriLimitTest` / `DecodePathTest` - linear-time template matcher, `maxUriChars` + `maxSubscriptionsPerSession`, guarded argument decoding
- `SseRetryHandlerTest` (JVM + Native, `jvm-native/test`), `JvmHttpSseRetryTest` (zio-http wire, byte equality with the default path), the `sseRetryInterval` case of `SocketHttpBackendTest` and the `sseRetryInterval (Bun)` block of `JsServerHttpTest` - the opt-in SSE `retry` field on the legacy adapter
- `ConnectionLimitsContract` (`SocketConnectionLimitsTest` on JVM + Native, `JvmHttpConnectionLimitsTest` / `JvmHttpNioConnectionLimitsTest` on zio-http) and `JsConnectionLimitsTest` (Bun; also the abort of stateless calls and `httpRoutes` handlers, and per-address stream caps) - `McpServerSettings.connections` on real sockets; `JvmKeepAliveTest` / `NativeKeepAliveTest` - the TCP keepalive options; `ConnectionSettingsSpec`
- `RequestContextHandlerTest` (JVM + Native, `jvm-native/test`) and the `contextHeaders (Bun)` block of `JsServerHttpTest` - allow-listed request headers, `protocolSessionId`, the modern reply opening on the first heartbeat
- `HttpRouteHandlerTest` (JVM + Native, `jvm-native/test`), the two `httpRoutes on the wire` tests of `SocketHttpBackendTest`, `JvmHttpRoutesTest` (zio-http, in memory and on a port), `JsHttpRoutesTest` (Bun) - `httpRoutes`: replies, exact paths, guard order, 405, the fixed 500, startup refusals, the endpoint unchanged
- `HostGuardTest` / `HostGuardPropertyTest` / `HttpRequestGuardsTest` / `HttpHeaderValidationTest` - full-origin guard truth table and its properties, POST gate order + settings invariants, `Accept` parsing, the method gate, header sentinel handling
- `RoutingHeadersHandlerTest` / `SessionPrincipalHandlerTest` / `LoopbackBindTest` (`jvm-native/test`, JVM + Native), `JvmHttpHostGuardWireTest` (JVM), `JsGuardsAndHeadersTest` (Bun, raw sockets) - legacy routing headers and tools registered at run time, `sessionPrincipal`, `host` spellings against the platform, connections on loopback of a wildcard bind, the request-target spellings that reach the endpoint on Bun
- `HttpParityHandlerTest` (`jvm-native/test`, JVM + Native) and `JsHttpParityTest` (JS) - the refusal shapes every HTTP backend shares (GH #114): exact endpoint path, 405 + `Allow` behind the Host/Origin guard, `mcp-session-id` 400/404, `Accept` `q=0`, the one modern 406, `-32022` `data.supported`, the WARN for a request that ends without a reply
- `TaskExtensionDispatchTest` (JVM), `TaskInputRequiredJsTest` (JS), `TaskInputRequiredNativeTest` (Native) - the 2026-07-28 Tasks extension at the router: `-32021` gate, ignored `params.task`, acknowledgement-only cancel/update, `input_required` (partial answers, several rounds, byte bounds)
- `TaskMrtrCompositionTest` (JVM), `TaskMrtrCompositionJsTest` (JS), `TaskMrtrCompositionNativeTest` (Native) - `withDeferredTask` + `continueAsTask`: `input_required` on the request with no task, the hand-off, `requestState` kept off the handle, a question after the hand-off, no hand-off, the capability gate, a store refusal, legacy sessions
- `TaskManagerSpec` / `TaskTransportGuardTest` / `LifecycleSoakTest` - task store bounds, sweeper hygiene, `Session.terminate`, interruption atomicity, per-client buckets
- `ChangeNotificationsSpec` (`shared/test/src`, all three platforms: capabilities per flag, the acknowledgement, delivery by filter and URI, registration publishing, `McpContext` publishers, coalescing, the slow-stream end, listener caps, cleanup on cancel / EOF / terminate, legacy sessions, `notifications/tasks`), `ChangeNotificationsHandlerTest` + `ChangeNotificationsStdioTest` + the "change notifications on the wire" case of `SocketHttpBackendTest` (`jvm-native/test`, JVM + Native), `JvmHttpChangeNotificationsTest` (zio-http), `JsChangeNotificationsTest` (Bun HTTP + stdio), `CapabilityBytesTest` (JVM: capabilities unchanged with the feature off)
- `TaskMemoryBoundsTest` / `RetainedBytesTest` / `SessionOutboundBoundTest` (JVM), `JsSessionOutboundTest` (JS) - task store byte budgets and what a terminal entry keeps reachable, the size estimator, the bounded out-of-request channel per transport
- `TaskOwnerAccountingSpec` / `InputRequestKeySpec` (`shared/test/src/.../server/router`, all three platforms) - whom a task is charged to (sessions of one peer, header keys, separate pools), and the SHA-256 input request keys
- `UserMetaSpec` (`shared/test/src`, all three platforms; fixtures in `downstream/UserMetaFixtures.scala`) and `MetaAnnotationDiagnosticsTest` (JVM) - user `_meta` on both registration paths at the router: `tools/list` per revision, resource and template list entries, `resources/read` contents (static / templated, text / binary), tool result meta, the frames without meta pinned to the 1.2.0 bytes; the compile-time errors of the annotation literals
- `MacroSchemaDxSpec` (`shared/test/src/downstream`, all three platforms) with `TypedCodecGapsTest` / `SchemaDecoderConsistencyTest` / `McpContextParameterTest` / `ParamSchemaAndDocTest` / `ResourceDxTest` / `DiagnosticsPolishTest` (JVM) - the GH #116 macro and schema DX rows: codecs for `Unit` / enum / `List` / tuple / Java enum, `McpContext` by type, `@Param(schema)` merge and validation, Scaladoc descriptions, template mime type and compile-time template validation, diagnostics wording and positions
- `AnnotatedResultEncodingSpec` / `SealedHierarchySpec` (`shared/test/src/downstream`, all three platforms) / `AdtArgumentDiagnosticsTest` / `ResultRenderingTest` (JVM) - annotated results through a user-defined encoder vs the pinned 1.0 rendering, sealed-trait arguments (schema, decoding, `@jsonDiscriminator` / `@jsonHint`), the hierarchies that still need a codec
- `OverloadBindingTest` / `OverloadNegativeTest` (JVM) and `OverloadBindingJsTest` (JS) - exact-overload binding, duplicate-registration and non-literal diagnostics
- `JsonSchemaValidatorTest` / `ToolInputValidationTest` (JVM), `ToolInputValidationJsTest` (JS), `ToolInputValidationNativeTest` (Native) - the `inputSchema` validator (keywords, unenforced reporting, cost bounds) and its enforcement on `tools/call` (both registration paths, wire shape, opt-outs)
- `SchemaEnforcementSpec` (`shared/test/src/downstream`) and `InputChecksSpec` (`shared/test/src/.../server`), all three platforms, `SchemaRefusalTest` (JVM) - TJC-9386: rounded and out-of-range numbers, repeated members, renamed fields, typeless fragments, embedded `$ref`s, annotated handlers under the server's limits, elicitation answers on all three paths, the unenforced-keyword WARN; the compile-time refusals
- `McpAppsSpec` (`shared/test/src`, all three platforms; fixtures `downstream/AppsFixtures.scala`) - MCP Apps: the UI resource and tool `_meta.ui` on the wire (both eras), unlisted, both merge orders of `withUi` / `withMeta`, the reference check (tool first, resource first, `McpServerApp`, dangling, wrong MIME), the reserved id, the declaration and its absence, `clientSupportsUi`; `AppsRootImportTest` (the `docs/apps.md` snippets), `AppsServerExampleTest`
- `EventsSpec` (`shared/test/src`, all three platforms) - the Events extension at the router: declaration, `events/list` paging, `events/poll` (cursors, `maxEvents`, `maxAgeMs`), errors, refused registrations; `EventStreamsSpec` (all three platforms, on `ManualClock`) - `events/stream`: messages, heartbeats, endings, gaps, `pushFromPoll`, caps, the unread backlog, `notifications/events/list_changed`; `EventsHttpHandlerTest` (`jvm-native/test`, JVM + Native) and `JsEventsHttpTest` (Bun) - `Mcp-Name` / `Mcp-Param-*`, a stream and its release when the client leaves; `EventsRootImportTest` (JVM) - the `docs/events.md` snippets
- `WebhookPartsSpec` / `WebhooksSpec` (`shared/test/src/.../server/webhook`, all three platforms: address ranges, URL parser, signature, watermark; the engine on `ManualClock` against a scripted endpoint), `WebhookTransportContract` (`JvmWebhookTransportTest`, `JsWebhookTransportTest`, `NativeWebhookTransportTest`: real TLS with `testkit.TestTls`; the Native one starts `python3`), `WebhookLifecycleTest` (JVM: `runHttp()` resumes and stops stored subscriptions)
- `McpExtensionSpec` (`shared/test/src`, all three platforms) - registered extensions: declaration in `server/discover` and `initialize`, dispatch on both paths, `-32601` when unregistered, the `-32021` gate, the revision rule, `McpContext.clientExtension` from a tool, registration refusals, unchanged capabilities with none registered (literals from before the registry); `ExtensionHttpHandlerTest` (`jvm-native/test`, JVM + Native) and `JsExtensionHttpTest` (Bun) - an extension method behind `Mcp-Method` on a 2026-07-28 POST, 400 for `-32021`, 404 unregistered; `ExtensionsRootImportTest` (JVM) - the `docs/extensions.md` snippets with the root import, the environment check
- `JsServerLimitsTest` / `FromJsonAstDecodeTest` (JS), `JsonLimitsNativeTest` (Native) - limits and decode path on the other platforms
- Skills extension: `SkillUriTest` / `Sha256AndUtf8Test` / `SkillFrontmatterReaderTest` / `SkillsWireCodecTest` / `McpSkillSnapshotTest` / `SkillVerifierTest` (core), `SkillRegistryTest` / `SkillsRouterTest` / `SkillDirectoryLoaderTest` (server), `SkillsStdioTranscriptTest` / `SkillsHttpTransportTest` (transports), `SkillsRootImportTest`, `SkillsServerExampleTest`; `SkillsConformanceTest` + `SkillsJsTest` (JS: TS SDK client over stdio, Bun stdio callbacks, Bun HTTP), `SkillsNativeTest` (Native stdio transcript)

## CI/CD

- **CI** (`.github/workflows/ci.yml`): Runs on PRs and main pushes, tests on the LTS JDKs 17, 21, 25; the `coverage` job runs `fast-mcp-scala.jvm.coverage` and uploads the scoverage HTML/XML reports as the `coverage-jvm` artifact (no threshold; `jvm.test` stays uninstrumented)
- **Conformance** (`.github/workflows/conformance.yml`): official `@modelcontextprotocol/conformance` harness (pinned in `conformance/package.json` + `conformance/bun.lock`, currently `0.2.0`; frozen install, needs Bun ≥ 1.4) against the JVM, Bun and Scala Native (`scripts/conformance.sh scala-native`, held to `baseline-jvm.yml`) servers in all three `scripts/conformance.sh` modes on every PR — the active suite, run with `--spec-version 2025-11-25` because harness 0.2.0 otherwise targets 2026-07-28 only (73/73 checks, 31 scenarios, all at the 2025-11-25 wire) with expected-failure baselines at `conformance/baseline-{jvm,js}.yml` kept EMPTY (any regression fails the gate), and the 2026-07-28 requirements run (37/37 scored scenarios; the only lane that sends 2026-07-28 requests; the 13 extension/pending scenarios are never scored by the harness — `ConformanceServer` enables tasks and carries their fixtures, 12 of the 13 pass on JVM, Bun and Scala Native and `tasks-status-notifications` is a stub in the harness that runs no check; `scripts/conformance.sh` fails the mode when one of them fails, when the harness's "Not scored for ..." summary is missing, or when a check is SKIPPED that its `EXPECTED_SKIPS` list does not name — the harness prints a skipped check as a pass), and the `skills` mode: the three Skills extension scenarios `sep-2640-skills-{enumeration,manifest,directory}` (32 + 6 + 7 checks, 2026-07-28 wire, one harness run per scenario; any FAILURE, WARNING or SKIPPED check fails; no baseline), which neither other mode includes. `ConformanceServer.register` mounts the `SkillsServer` example's catalog for them. `native.yml` runs all three against the GraalVM HTTP image (the 2026 run as a JVM-vs-native parity diff). Run locally via `scripts/conformance.sh {jvm|js|native|scala-native} [port] [active|2026|skills]`. The Antithesis workload (`antithesis/README.md`) runs one of the three modes against a node once faults stop.
- The harness is executed from `conformance/node_modules/.bin`. To bump: edit the version in `conformance/package.json`, run `"$(./mill --no-server show fast-mcp-scala.js.bunExecutable | tr -d '"')" install --cwd conformance`, remove `conformance/node_modules`, and review the `bun.lock` diff (it, not package.json, is what `--frozen-lockfile` enforces).
- **Binary compatibility** (`ci.yml` job `binary-compat`, also a release gate): `./mill fast-mcp-scala.mimaCheck` runs MiMa on the JVM jar against every release in `Versions.binaryCompatBaselines` and fails on any finding without a reasoned line in `.github/mima-exclusions`; old signatures stay as `private[fastmcp]` forwarders, proved at link time by `BinaryCompatibilityTest` (a client compiled against the released 1.0.1 jar, `fast-mcp-scala/compat/client`) — rules in `CONTRIBUTING.md`, "Binary compatibility".
- **Release** (`.github/workflows/release.yml`): Triggered by `v*` tags, publishes to Maven Central; `workflow_dispatch` with a `version` input is a maintainer-run dry run (tests + `publishLocal` of the three artifacts on the runner; the Sonatype step and the GitHub release run only on a tag push). Three jobs (verify → publish → github-release); no cache restore; every action is SHA-pinned; the Mill launcher distribution is verified against `.github/mill-dist.sha256` in every CI job — bumping `.mill-version` requires adding the new dists' SHA-256 lines there in the same PR (CI prints the exact line and the Maven Central `.sha1` cross-check recipe).
- **OSV** (`.github/workflows/osv.yml`): weekly + on PRs touching `build.mill`/`fast-mcp-scala/package.mill`, `scripts/osv-scan.sh` queries OSV.dev for the production classpath of the three published modules (`fast-mcp-scala.{jvm,js,scalaNative}.resolvedMvnDeps`) and fails on any advisory >= MODERATE or of unknown severity; accepted advisories go in `.github/osv-ignore`.
- **zizmor** (`.github/workflows/zizmor.yml`): static analysis of the workflows, the composite action and `dependabot.yml` on every PR and main push; zizmor 1.32.0 through `zizmorcore/zizmor-action` (SHA-pinned; hash-locked wheel), offline audits only, fails on medium/high. Low `self-repository` findings on `uses: ./.github/actions/setup-build` are below the threshold; the `uses: $/...` form is untried.
- `.github/dependabot.yml` keeps action SHA pins (workflows + `.github/actions/setup-build`) and the harness lock current (weekly, 7-day cooldown); a new composite action needs its own `directories` entry.

## Benchmarks

`bench/run.sh [jvm-netty|jvm-socket|bun|scala-native ...]` measures the HTTP backends with the
closed-loop Go load generator in `bench/mcpbench` against the `BenchServer` example
(`shared/.../examples/bench/`, launchers `BenchServerJvm` / `BenchServerJs` / `BenchServerNative`,
Native binary via `./mill fast-mcp-scala.scalaNative.benchLink`). `MODES`, `CONC`, `REPEATS`,
`DURATION`, `PAYLOAD` select the matrix; results are JSON lines under `bench/results/` (ignored)
and `bench/summarize.py after.jsonl [before.jsonl]` renders the tables. Nothing else may use the
CPU while it runs. Read `bench/README.md` before quoting a number: one machine, closed loop, tiny
calls measure overhead, quote the whole row with p99.

## Common Tasks

### Adding a New Feature

1. Platform-independent code goes in `shared/src/`
2. JVM-specific code stays in `jvm/src/`
3. Add tests in `jvm/test/src/`, `js/test/src/`, or `native/test/src/` (`jvm-native/test/src/` runs on JVM + Native, `shared/test/src/` on all three)
4. Run `./mill fast-mcp-scala.test` (runs all three platform aggregates)
5. Run `./mill fast-mcp-scala.checkFormat` (or `reformat`)

### Modifying Macros

Macros are in `fast-mcp-scala/shared/src/com/tjclp/fastmcp/macros/` (all three platforms compile
them). Incremental builds go stale after macro edits or file moves — expansion then fails with a
`NoClassDefFoundError` or a spurious `-Xcheck-macros` "Malformed tree". After changes:
```bash
rm -rf out/fast-mcp-scala && ./mill fast-mcp-scala.compile
```

### Testing Locally

```bash
./mill fast-mcp-scala.jvm.publishLocal
./mill fast-mcp-scala.js.publishLocal
./mill -i __.publishLocal
```

Then use the version printed by `./mill show fast-mcp-scala.jvm.publishVersion` (the `build.mill` default, a `-SNAPSHOT` during development). Contributor workflow, quality gates, and release steps: `CONTRIBUTING.md`.

## Dependencies

Key dependencies (versions in `build.mill`):
- Scala 3.9.0 LTS
- ZIO 2.1.26 - Effect system
- ZIO JSON 0.10.0 - JSON codecs (shared)
- scala-yaml 0.3.3 (`org.virtuslab`) - `SKILL.md` frontmatter for the Skills extension (JVM, Scala.js, Scala Native; event-level use, no transitive deps)
- ZIO HTTP 3.11.4 - HTTP transport (brings netty 4.2.17.Final transitively; the JVM module imports `io.netty:netty-bom` at `Versions.netty` but declares no `io.netty` dependency)
- Native Scala 3 macros - Compile-time JSON Schema derivation
- mill-bun-plugin 0.4.0 - Scala.js + Bun build integration (Scala.js 1.23.0 pinned via `Versions.scalaJs`)
- `@modelcontextprotocol/sdk` 1.29.0 - TS MCP SDK, pinned in the js module's `bunDevDeps` and frozen by the committed `fast-mcp-scala/js/bun.lock`; consumed only by the `js.test` conformance client (zero production `@JSImport`s, absent from the published bun manifest)
- WartRemover 3.6.1 - Code quality
- ScalaTest 3.2.19 - Testing
