# GraalVM native-image

fast-mcp-scala servers compile to self-contained native binaries with GraalVM `native-image` —
instant startup, no JVM in the deployment container (the motivating case: MCP servers on
Databricks Apps). Tracking issue: [#66](https://github.com/TJC-LP/fast-mcp-scala/issues/66).

| Transport | Status |
|---|---|
| **stdio** (`McpServerApp[Stdio]`, `runStdio()`) | ✅ Supported, CI-gated (`.github/workflows/native.yml`), **zero hand-written reachability metadata** |
| **HTTP** (`McpServerApp[Http]`, `runHttp()`) | ✅ Supported, CI-gated: the official MCP conformance suite runs against the native binary (identical results to the JVM in both `active` and `2026` modes) |

## Why zero metadata works

The library's registration and schema machinery is compile-time (Scala 3 macros, zio-json inline
derivation); the generated runtime code only constructs `zio-json` AST values and uses no
reflection. ZIO ships its own native-image metadata in its jar. The
`native-smoke.sh` CI gate is the rot protection — if a future dependency bump introduces a
reflection need, the smoke goes red on the PR that introduces it, and only then does a
`META-INF/native-image/com.tjclp/fast-mcp-scala_3/reachability-metadata.json` entry get added.

## Building a stdio server (downstream recipe, Mill)

In `build.mill`, after the usual `package build` and `import mill._` / `import mill.scalalib._`
lines:

```scala
object server extends ScalaModule with mill.javalib.NativeImageModule {
  def scalaVersion = "3.9.0"
  def mainClass = Some("com.example.MyServer")

  def mvnDeps = Seq(
    // stdio-only: exclude the HTTP stack. netty arrives only through zio-http, so this single
    // exclusion sheds both — see "The stdio/HTTP split" below
    mvn"com.tjclp::fast-mcp-scala:1.3.0"
      .exclude("dev.zio" -> "zio-http_3")
  )

  // GraalVM provisioned by Mill via the coursier JVM index — no GRAALVM_HOME, no setup-graalvm.
  override def jvmVersion = Task { "graalvm-community:25.0.2" }

  override def nativeImageOptions = Task {
    // Always call super — the default wires resource inclusion and config directories.
    super.nativeImageOptions() ++ Seq("--no-fallback")
  }
}
```

`./mill server.nativeImage` → `out/server/nativeImage.dest/native-executable` (~35 MB for a
small annotated server). Point Claude Desktop (or any MCP client) straight at it:

```json
{ "mcpServers": { "my-server": { "command": "/path/to/native-executable" } } }
```

## The stdio/HTTP split

Since the transport-seam split (TJC-2114), `runStdio()` has no reachable call path into the HTTP
stack: `serveHttp` lives on the separate `HttpTransportBackend` trait, `runHttp()` takes it as a
`using` parameter, and the `TransportRunner[Http]` given is conditional. Closed-world analysis
therefore drops zio-http and netty from stdio-only binaries entirely.

**Stdio-only builds must also exclude the HTTP stack from the dependency: `dev.zio:zio-http_3`**
(as in the recipe above; sbt:
`("com.tjclp" %% "fast-mcp-scala" % "1.3.0").exclude("dev.zio", "zio-http_3")`). netty reaches
`fast-mcp-scala_3` only through zio-http — 3.11.4 declares netty 4.2.17.Final, and the JVM
artifact declares no `io.netty` dependency of its own, only an `import`-scoped
`io.netty:netty-bom` entry, which adds no dependency — so excluding zio-http removes every netty
jar with it. The two-exclusion form `.exclude("dev.zio" -> "zio-http_3", "io.netty" -> "*")` is
also valid: the second exclusion matches nothing in the published tree today, so it is harmless,
and it keeps the recipe correct should a future release ever have to declare netty directly again
(as the tree did briefly before 1.0.0 to override zio-http 3.4.0's netty 4.2.3.Final; see
[DEPENDENCY_POLICY.md](../DEPENDENCY_POLICY.md)). Shedding netty is not just size hygiene:
netty's own in-jar reflect-config unconditionally registers methods whose signatures mention
netty buffer types, forcing them reachable, and netty's `--initialize-at-build-time=io.netty`
directive then allocates a native `MemorySegment` in `EmptyByteBuf.<clinit>` on JDK 25 — failing
the build with "Detected a native MemorySegment in the image heap". With the exclusion in place,
none of that metadata is on the image classpath — and Mill's GraalVM-reachability-metadata-repo
integration can stay at its defaults, so any OTHER dependency you add keeps its repo metadata.
(HTTP builds keep netty and counter the stale-repo problem with a scoped override — see the HTTP
section below.)

The in-repo proof: `fast-mcp-scala.nativeSmoke.stdio` builds `examples.AnnotatedServer` with
the same classpath shape — it filters the `netty-*` and `zio-http*` jars from
`nativeImageClasspath`, the moduleDeps stand-in for the dependency exclusion (a module
dependency cannot carry an exclusion) — and `scripts/native-smoke.sh` asserts both the full MCP
handshake and that the binary contains no `io.netty` / `zio.http` strings. That filter proves the
transport seam, not the published recipe; the recipe is checked against the published POM instead:
`cs resolve com.tjclp:fast-mcp-scala_3:<version> --exclude dev.zio:zio-http_3 | grep -c io.netty`
must print `0` (it does for 1.0.0: nothing but zio-http brings netty in).

## Notes and troubleshooting

- **Signal handling**: ZIO's `sun.misc.Signal` hooks are unavailable in a native image; ZIO logs
  a warning and falls back to no-op signal handling (fiber dumps are affected, serving is not).
  GraalVM 25 installs the SIGINT/SIGTERM exit handlers for executables by default, so a
  long-running HTTP server binary terminates cleanly without extra flags (`--install-exit-handlers`
  is deprecated there and only needed on older GraalVM releases). A stdio image — like a plain JVM
  stdio server — acts on those signals while stdin is still open: since 1.1.0 stdin is read on a
  dedicated daemon thread, so the exit handlers no longer wait for a blocked `System.in.read`
  (through 1.0.x `Ctrl-C`, `timeout` and `docker stop` stalled until stdin closed).
  `scripts/native-smoke.sh` gates it: SIGTERM with stdin open must end the binary within 5 s.
- **stderr noise on start**: on JDK 25 the image prints four
  `sun.misc.Unsafe::objectFieldOffset ... scala.runtime.LazyVals$` warnings to stderr on every
  start (a plain JVM prints them too; Scala Native prints nothing). stdout stays clean, so MCP
  hosts are unaffected. The run-time flag that silences a JVM
  (`--sun-misc-unsafe-memory-access=allow`, see [platforms.md](./platforms.md#jvm-notes)) does
  nothing when given to the binary. Give it to the image builder instead: add
  `"-J--sun-misc-unsafe-memory-access=allow"` to `nativeImageOptions`, and the binary starts with
  an empty stderr (checked with GraalVM CE 25.0.2 on a stdio image). `native-image` rejects the
  flag without the `-J` prefix.
- **`MissingRegistrationError` at runtime**: a dependency started using reflection. Reproduce on
  the JVM under the tracing agent (below), and add only the missing entries.
- **Linker errors on self-hosted runners**: `native-image` needs a C toolchain (`gcc`,
  `zlib1g-dev` on Debian/Ubuntu; preinstalled on GitHub-hosted runners).
- **Build memory**: a stdio image builds in well under 4 GB (about 2.7 GB peak RSS for a small
  annotated server); an HTTP image with netty peaks above 6 GB — use an 8 GB runner, or pass
  `-J-Xmx6g` in `nativeImageOptions` to cap the builder if it OOMs on a constrained runner.

## Regenerating / auditing reachability metadata

The library currently ships **no** metadata because none is needed — verified continuously by
CI. To re-audit (e.g. after a major dependency bump):

1. Build with diagnostics: add `--exact-reachability-metadata` to `nativeImageOptions`, run the
   binary with `-XX:MissingRegistrationReportingMode=Warn`, and exercise it
   (`scripts/native-smoke.sh <binary>`); every near-miss is reported. Treat the output as
   advisory — never bake `--exact-reachability-metadata` into CI (it turns benign try/catch
   `Class.forName` probes inside the JDK into hard errors).
2. If something genuinely needs registration, capture it with the agent, driving the JVM with
   the same smoke requests:

   ```bash
   GRAAL_JAVA="$(./mill show fast-mcp-scala.nativeSmoke.stdio.javaHome | ... )/bin/java"
   CP="$(./mill show fast-mcp-scala.jvm.runClasspath | ...)"
   NATIVE_SMOKE_CMD="$GRAAL_JAVA -agentlib:native-image-agent=config-output-dir=/tmp/ni-config \
     -cp '$CP' com.tjclp.fastmcp.examples.AnnotatedServer" ./scripts/native-smoke.sh
   ```

3. Hand-distill the delta (never wholesale-copy the agent output — it over-captures) into
   `fast-mcp-scala/jvm/resources/META-INF/native-image/com.tjclp/fast-mcp-scala_3/reachability-metadata.json`
   (the modern single-file format). Mill's default `resources` ships it inside the published jar,
   so downstream builds stay zero-config.

## Building an HTTP server

HTTP native images keep zio-http/netty; relative to the stdio recipe they need one netty-scoped
build override and three extra flags (same `build.mill` preamble as above):

```scala
object server extends ScalaModule with mill.javalib.NativeImageModule {
  def scalaVersion = "3.9.0"
  def mainClass = Some("com.example.MyHttpServer")
  def mvnDeps = Seq(mvn"com.tjclp::fast-mcp-scala:1.3.0")   // zio-http stays

  override def jvmVersion = Task { "graalvm-community:25.0.2" }

  // The GraalVM metadata repo marks netty `override: true` with stale 4.1.x-era configs that
  // predate netty 4.2's module renames; with the latest-config fallback off, untested netty
  // versions get no repo config and keep their own (correct) in-jar metadata, while every other
  // dependency keeps Mill's default repo-metadata behavior.
  override def nativeUseLatestConfigWhenVersionIsUntested = Task { false }

  override def nativeImageOptions = Task {
    super.nativeImageOptions() ++ Seq(
      "--no-fallback",
      // netty-codec-http ships a blanket `--initialize-at-build-time=io.netty`, which is
      // incompatible with GraalVM on JDK 25 (buffer/handler <clinit>s allocate native memory via
      // the FFM CleanerJava25 and bake response objects into the image heap). Equal specificity +
      // later rule wins, so this re-defaults the whole netty tree to run-time init; netty's own
      // class-specific run-time entries are unaffected.
      "--initialize-at-run-time=io.netty",
      // netty's JDK-25 direct-buffer cleaner allocates via Arena.ofShared at runtime; without
      // this, cleaner allocations throw and kill event-loop threads (and SIGTERM shutdown hangs).
      "-H:+UnlockExperimentalVMOptions",
      "-H:+SharedArenaSupport"
    )
  }
}
```

Runtime behavior baked into `JvmHttpBackend`:

- **Netty channel type**: `AUTO` (epoll/kqueue) on a normal JVM, **`NIO` inside a native image**
  (detected via the `org.graalvm.nativeimage.imagecode` property — `AUTO`'s runtime transport
  probing is exactly what closed-world analysis can't tolerate). Override with
  `-Dfastmcp.http.channelType=nio|epoll|kqueue|auto` if you know what you're doing.
- **Container binding**: the default host is `127.0.0.1`; set
  `McpServerSettings(host = "0.0.0.0")` for containerized deployments (Databricks Apps included).
  On a non-loopback bind the automatic Host/Origin guard covers connections on loopback only (a
  proxy in the same container included, which then needs `allowedHosts`), and startup logs a
  warning until you set `allowedHosts` to the name clients reach the server by (or acknowledge it
  with `dnsRebindingProtection = false` behind an authenticating proxy that does the check) — see
  [transports.md](./transports.md#host--origin-validation).

The in-repo proof: `fast-mcp-scala.nativeSmoke.http` builds the conformance server, and
`scripts/conformance.sh native [port] [active|2026|skills]` runs the **official MCP conformance suite**
against the native binary, held to the unchanged (empty) JVM baseline. CI runs the active suite,
enforces scenario-level JVM/native parity on the 2026 requirements run, runs the three Skills
extension scenarios (`skills`), requires a clean server
log (no `UnsupportedFeatureError`), and requires the binary to exit within 15s of SIGTERM — on
every PR.

## Netty-free HTTP images (opt-in, not yet CI-verified)

The JVM's default `HttpTransportBackend` is ZIO HTTP on Netty, which is why the HTTP image above
needs the netty-specific flags. Since TJC-2223 (#81) the JVM can also serve streamable HTTP with
`JvmSocketHttpBackend` — the same `java.net.ServerSocket` server that is the Scala Native HTTP
backend, rendering the same shared `StreamableHttpHandler`. Opt in by importing its given by name
(a differently-named given of your own loses to the root import inside an object — see
[transports.md](./transports.md#the-socket-backend)) and exclude `dev.zio::zio-http` from the
dependency:

```scala
import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.server.transport.JvmSocketHttpBackend.httpInstance

object MyServer extends McpServerApp[Http, MyServer.type]: ...
```

With zio-http excluded, none of the netty flags (`--initialize-at-run-time=io.netty`,
`SharedArenaSupport`, the channel-type pin) apply — the image is the stdio recipe plus blocking
sockets. This path is exercised by the JVM and Scala Native test suites but does not yet have its
own native-image smoke job; treat it as a follow-up before relying on it in an image.
