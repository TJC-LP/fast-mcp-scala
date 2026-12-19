# Platforms: JVM, Scala.js on Bun, Scala Native

← [README](../README.md) · see also [Transports](./transports.md) · [Architecture](./architecture.md) · [GraalVM native image](./native-image.md)

fast-mcp-scala is a single native MCP implementation. The entire protocol layer (JSON-RPC
envelope, wire types, router, built-in handlers, middleware, the Tasks state machine) lives in
`shared/`; each platform contributes only a transport backend. The
[architecture diagram](./architecture.md#one-native-core-one-platform-seam) shows the seam.
Capabilities are derived from the registered handler map, so a server can never advertise what it
cannot serve. `McpServerApp[T, Self]` is the declarative entry point on every target; typed
contracts compile and mount unchanged on all three.

## Parity matrix

| Capability | JVM | Scala.js (Bun-first) | Scala Native (experimental) |
|---|---|---|---|
| `McpServerApp[T, Self]` sugar trait | ✅ | ✅ | ✅ |
| `@Tool` / `@Resource` / `@Prompt` + `scanAnnotations[T]` | ✅ | ✅ | ✅ |
| Typed contracts (`McpTool`, `McpPrompt`, `McpStaticResource`, `McpTemplateResource`) | ✅ | ✅ | ✅ |
| `ToolSchemaProvider[A]` auto-derivation from `@Param` | ✅ native macro | ✅ native macro | ✅ native macro |
| `ToHandlerEffect[F]` — plain values / ZIO / Either / Try | ✅ | ✅ | ✅ |
| Stdio transport | ✅ | ✅ (Node stdio) | ✅ (LLVM binary) |
| Streamable HTTP, MCP 2026-07-28 (stateless POST + request-scoped SSE) | ✅ (ZIO HTTP; opt-in socket server) | ✅ (`Bun.serve`) | ✅ (built-in socket server)¹ |
| Legacy HTTP adapter (initialize, `Mcp-Session-Id`, GET stream, DELETE) | ✅ | ✅ (GET answers 405; per-request SSE covers server→client) | ✅¹ |
| Tasks extension (bearer handles) | ✅ | ✅ | ✅ |
| Skills extension (`skills/list`, `skills/get`, `resources/directory/read`, skill files as resources) | ✅ | ✅ | ✅ (tested over stdio; HTTP serves it through the same shared handler) |
| `SkillDirectoryLoader` (publish an on-disk skill directory) | ✅ | — (in-memory skills and providers) | — (in-memory skills and providers) |
| SHA-256 for skill digests | `MessageDigest` | portable FIPS 180-4 (`core.skills.Sha256`) | portable FIPS 180-4 |
| Custom decoders (`given JsonDecoder[T] → McpDecoder[T]`) | ✅ | ✅ (same shared zio-json path) | ✅ same |
| Standalone binary | GraalVM native image (stdio + HTTP) | — | LLVM binary via Scala Native |

¹ zio-http is not published for Scala Native (upstream support is 4.x-milestoned), so the
platform's `HttpTransportBackend` is `NativeHttpBackend`: a built-in HTTP/1.1 + SSE server over
`java.net.ServerSocket` that renders the same shared `StreamableHttpHandler` as the JVM. It is new
in 1.1.0, plaintext only, and **experimental**: `NativeHttpBackend` is marked
`@experimental`, so `McpServerApp[Http]` / `runHttp()` on Scala Native compile only with the
`-experimental` compiler flag (`//> using options -experimental` in scala-cli,
`scalacOptions += "-experimental"` in sbt or Mill) or inside a definition that is itself
`@experimental`. Stdio programs are unaffected. Read
[the socket backend](./transports.md#the-socket-backend) before deploying it, in particular the
Scala Native allocator defect for payloads of 8 KiB and up. The same server is the JVM's
opt-in netty-free backend (`JvmSocketHttpBackend`).

Node and Deno parity for the HTTP listener is a follow-up; only the `Bun.serve(...)` entry point is
Bun-specific today.

## JVM notes

JDK 17 or newer (CI tests 17, 21 and 25). On JDK 24+ the HTTP transport's netty prints
`WARNING: A restricted method in java.lang.System has been called` once at startup (native-transport
probing); it is harmless, and `--enable-native-access=ALL-UNNAMED` silences it. Both go to stderr
and never touch the stdio protocol channel.

The second warning comes from the Scala 3.9.0 standard library, on every transport. On JDK 24 and
newer (seen on 25.0.2) each start prints four lines:

```
WARNING: A terminally deprecated method in sun.misc.Unsafe has been called
WARNING: sun.misc.Unsafe::objectFieldOffset has been called by scala.runtime.LazyVals$ (file:.../scala-library-3.9.0.jar)
WARNING: Please consider reporting this to the maintainers of class scala.runtime.LazyVals$
WARNING: sun.misc.Unsafe::objectFieldOffset will be removed in a future release
```

They are harmless, but an MCP host that keeps a per-server log collects them on every launch.
`--sun-misc-unsafe-memory-access=allow` silences them:

```bash
java --sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED -cp ... com.example.MyServer
scala-cli run --java-opt --sun-misc-unsafe-memory-access=allow MyServer.scala
```

Pass that flag only where the JDK is 23 or newer: JDK 21 does not know it and refuses to start
(`Unrecognized option`). JDK 17 and 21 accept `--enable-native-access`. Setting either flag through
`JAVA_TOOL_OPTIONS` trades the warning for a `Picked up JAVA_TOOL_OPTIONS: ...` line on stderr.
Bun, Node and Scala Native print nothing. For a GraalVM image see
[native-image.md](./native-image.md#notes-and-troubleshooting).

## Scala.js on Bun

What the Scala.js target gives you:

- The same native MCP **server runtime** on Bun: stdio (`runStdio`, Node stdin) and modern
  stateless Streamable HTTP (`runHttp`, `Bun.serve`), plus the version-selected legacy session
  adapter. The Bun listener runs with `development: false`, an `error` callback, `idleTimeout: 0`
  (Bun's 10 s default would close a quiet SSE response before a slow tool replies) and a first-party
  `catchAllCause` boundary (`NODE_ENV` is not security-relevant); `startStatefulHttp()` /
  `startStatelessHttp()` return a `BunHttpHandle` (call `.stop()`), and idle-session eviction plus
  the `maxSessions` cap run on every entry.
- The same built-in enforcement of each tool's advertised `inputSchema` on `tools/call` as on the
  JVM and Scala Native (a dependency-free validator in `shared/`, on by default; see
  [custom-types.md § What the server enforces](./custom-types.md#what-the-server-enforces)).
- The shared `McpContext`: client info and capabilities, request and trace metadata, progress and
  logging, and MRTR-backed Roots, Sampling, and Elicitation, identical on JVM and JS.
- Typed contracts derive their input schemas on Scala.js as well, with no schema-library import.

### Quickstart on Bun

```scala 3 raw
//> using scala 3.9.0
//> using platform scala-js
//> using jsVersion 1.23.0
//> using jsModuleKind es
//> using dep com.tjclp::fast-mcp-scala::1.2.0

import com.tjclp.fastmcp.{*, given}

object HelloBun extends McpServerApp[Stdio, HelloBun.type]:
  @Tool(name = Some("add"), description = Some("Add two numbers"), readOnlyHint = Some(true))
  def add(@Param("First operand") a: Int, @Param("Second operand") b: Int): Int = a + b
```

Same shape as the JVM: the `McpServerApp` trait picks up the shared `McpServerCoreFactory` given
and builds the one shared `McpServer` over the Bun `TransportBackend`. Note the double `::` before
the version, which selects the platform artifact (`fast-mcp-scala_sjs1_3`).

Package it to an ES module and run it on Bun:

```bash
scala-cli --power package --js --js-version 1.23.0 HelloBun.scala -o hello.mjs -f
bun run hello.mjs
```

(`-f` overwrites an existing bundle on rebuilds; without it the second run stops with "already
exists".)

Scala 3.9 emits Scala.js IR 1.22, so the linker must be 1.22 or newer; `fast-mcp-scala_sjs1_3`
releases after 1.2.0 are built with Scala.js 1.23 and need a 1.23 linker, which also links the
older releases. scala-cli 1.14 applies the
`//> using jsVersion` directive to compilation but not to the `package --js` linker, which is why
the command repeats `--js-version 1.23.0`. Point Claude Desktop or the MCP Inspector at
`bun run hello.mjs` exactly as you would a JVM command.

### In this repository

`./mill fast-mcp-scala.js.fastLinkJS` links the js module to
`out/fast-mcp-scala/js/fastLinkJS.dest/main.js`. That bundle is an ES module that currently
exports only the conformance server's `startConformance` entry point (this is what
`scripts/conformance.sh js` imports); it has no module initializer, so running it directly starts
nothing. Runnable entry points for the examples are on the [roadmap](../ROADMAP.md). Until then,
run the examples on Bun with the scala-cli recipe above. See
[`HelloWorld.scala`](../fast-mcp-scala/shared/src/com/tjclp/fastmcp/examples/HelloWorld.scala)
(shared across platforms) and
[`HttpServerJs.scala`](../fast-mcp-scala/js/src/com/tjclp/fastmcp/examples/HttpServerJs.scala)
(Bun HTTP with `McpTool.withSchema`) for the reference sources.

## Scala Native (experimental)

The same shared core compiles to a standalone LLVM binary: no JVM, no JS runtime (about 21 MB in a
debug link, single-digit-second link times). The artifact is `fast-mcp-scala_native0.5_3`, first
published with 1.0.0.

```scala 3 raw
//> using scala 3.9.0
//> using platform native
//> using nativeVersion 0.5.12
//> using dep com.tjclp::fast-mcp-scala::1.2.0

import com.tjclp.fastmcp.{*, given}

object HelloNative extends McpServerApp[Stdio, HelloNative.type]:
  @Tool(name = Some("add"), description = Some("Add two numbers"), readOnlyHint = Some(true))
  def add(@Param("First operand") a: Int, @Param("Second operand") b: Int): Int = a + b
```

`scala-cli --power package HelloNative.scala -o hello-native -f` produces the binary (`package` and
`-o` are power-mode features, as in the Bun recipe above); clang/LLVM ≥ 17 must be installed.

In this repository, `./mill fast-mcp-scala.scalaNative.nativeLink` builds the `AnnotatedServer`
demo binary and `scripts/native-smoke.sh <binary>` drives it through the full MCP handshake, the
same script that gates the GraalVM images. Its assertions are bound to the `AnnotatedServer`
fixture (`add`, `calculator`, `hello_prompt`, `static://welcome`): against your own binary only the
first three exchanges — initialize, `tools/list`, `tools/call` — are meaningful, and the later
asserts fail by design. The script also feeds stdin through a named FIFO, and Node and Bun never
observe EOF on a FIFO (`process.stdin` emits no `end` when the FIFO's writer closes — Bun 1.4.1, 1.5.0 and
Node 26 alike), so its final exit-on-EOF assertion fails for a Scala.js bundle too: grade a Bun or
Node bundle on the `--- stdout ---` dump, or feed it through an anonymous pipe
(`printf '...' | bun run hello.mjs`), where every runtime exits 0 on EOF — which is what MCP hosts,
which spawn servers over pipes, see.

Caveats (experimental):

- HTTP is the built-in socket server (see the matrix footnote): plaintext HTTP/1.1, one thread
  per connection, 256 concurrent connections by default;
- HTTP requires the `-experimental` compiler flag (see the matrix footnote), because Scala Native
  0.5.12 can abort the process when several threads allocate objects of 8 KiB or more at the same
  time: its large-object allocator hands a racing thread a null pointer
  ([scala-native#4916](https://github.com/scala-native/scala-native/issues/4916), fixed upstream
  but not yet in a release). The HTTP request path itself stays below that size, but concurrent
  requests or replies of 8 KiB and up do reach it — see
  [the socket backend](./transports.md#the-socket-backend);
- under sustained HTTP load on Scala Native 0.5.12, resident memory grows slowly (roughly 10 to 30
  bytes per request) and is not reclaimed; both this and the allocator defect are fixed on Scala
  Native's main branch — details and measurements in
  [the socket backend](./transports.md#the-socket-backend);
- request fibers are not listed in `Fiber.roots` / fiber dumps on this platform (registering them
  costs a `WeakReference` each, which Scala Native does not reclaim at request rates);
- session and task ids come from `/dev/urandom` (Unix only);
- ZIO's signal handlers and shutdown hooks are no-ops on Scala Native, so SIGINT and SIGTERM end
  the process by the OS default action: at once, without interrupting handlers or running their
  finalizers. End of stdin is the orderly shutdown — the frames already read are answered first
  (see [the stdio lifecycle](./transports.md#stdio)).

## GraalVM native image (JVM)

JVM servers also compile to self-contained native binaries with GraalVM `native-image`: stdio
servers with zero hand-written reachability metadata, HTTP servers with a four-flag recipe, both
CI-gated. Recipes, flags, and the metadata audit loop are in [native-image.md](./native-image.md).

## How platform parity is verified

`ci.yml` builds and tests the JVM and Scala.js modules on JDK 17, 21, and 25 and runs the Scala
Native test suite (which includes the socket server's wire tests, shared with the JVM), links
the demo binary, and smokes it over stdio. `conformance.yml` runs the official MCP conformance
harness against the JVM, Bun and Scala Native HTTP servers in both modes on every PR:
the active suite at **73/73** checks (31 scenarios, 2025-11-25 wire, zero expected failures) and
the 2026-07-28 requirements run at **37/37** scored scenarios (harness pinned and lock-frozen under
`conformance/`); `native.yml` runs both against the GraalVM HTTP image — the 2026-07-28 run as a
parity diff against the JVM — and smokes the GraalVM stdio image. Details in
[spec-coverage.md](./spec-coverage.md).
