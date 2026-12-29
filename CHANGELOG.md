# Changelog

All notable changes to fast-mcp-scala will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- **Events extension, polling** (`io.modelcontextprotocol/events`, SEP-3415, Beta; TJC-7022).
  `McpEvent[Args, Payload](name, description).poll(start)(fetch)` describes an event type;
  `server.event(...)` or `McpServerApp.events` registers it. The server then declares the extension
  in `server/discover` and serves `events/list` and `events/poll` on MCP 2026-07-28, on the JVM,
  Scala.js/Bun and Scala Native. Over HTTP, `Mcp-Name` and `x-mcp-header` arguments are checked as
  for `tools/call`. See `docs/events.md`.
- **Events extension, push** (`events/stream`; TJC-7023). `McpEvent.push` serves a source that is told
  about events, `McpEvent.pushFromPoll(every)` offers push on top of a poll source. Heartbeats, gaps,
  errors and termination follow the extension, over stdio and HTTP on all three platforms.
  `McpServerSettings.events` (`EventSettings`) bounds the heartbeat interval and the number of open
  streams, and `listChanged` turns on `notifications/events/list_changed`
  (`McpServer.notifyEventsListChanged`, `McpContext.notifyEventsListChanged`).
- **Events extension, webhooks** (`events/subscribe`, `events/unsubscribe`; TJC-7024), off by default.
  `EventSettings(webhooks = Some(WebhookSettings(ctx => ...)))` turns them on and says who is calling;
  `McpEvent.webhookFromPoll(every)` or `.withWebhook` offers them for an event type. The server
  verifies the endpoint, signs per Standard Webhooks, retries, and connects to globally routable
  addresses only. A `WebhookStore` keeps subscriptions across restarts. On Scala Native a program that
  uses `WebhookSettings` links against libcurl (7.85 or newer).
- Settings for the limits that this release adds or that were fixed; the defaults are the same.
  `LimitSettings.maxIdChars` (512) for request ids and progress tokens, `maxRetainedValues` (256) and
  `maxRetainedChars` (16384) for what a legacy session or an open stream keeps of its client's request,
  `ConnectionSettings.tcpKeepAliveIdle` (60 s) for finding vanished clients, and
  `WebhookSettings.withVerificationLimits` (5 per caller, 10 per address and minute) (TJC-9411).
- `McpServerSettings.connections` (`ConnectionSettings`): idle, request-read and stalled-write
  timeouts, the connection ceiling and the share of it one client may hold with event streams, on
  every HTTP backend (TJC-9389). See `docs/transports.md`, "Connection limits".
- `McpContext.principal`: the caller as `WebhookSettings` identified it, in event sources.
- `McpError.notFound` (`-32023`), `forbidden` (`-32024`), `resourceExhausted` (`-32025`) and
  `unsupported` (`-32026`), and their `ErrorCodes`.
- `TaskOwnerKey.CustomWithHeaders`: a task owner key derived from an allow-listed request header.

### Security

All of these concern what reaches a handler (TJC-9386).

- Annotated `@Tool`, `@Prompt` and `@Resource` methods decode under the server's `limits`. They used
  the default limits, so a tighter `maxNumberDigits`, `maxNumberExponent` or bound on embedded JSON
  did not apply to them. Jars compiled against 1.0.0 to 1.3.0 need a recompile.
- A number that conforms to the schema as written and breaks it once rounded to a `Double` or `Float`
  parameter is refused. So is a number the type cannot hold (`1e400`, and `1e-400`, which became
  `0.0`), on tools, prompts and resource templates.
- Tool arguments in which an object repeats a member name, at any depth, are refused. The validator
  judged both members, the handler received one.
- Derived schemas follow zio-json's `@jsonField` and `@jsonMemberNames`, so a renamed field is
  checked under the name the decoder reads. An `outputSchema` leaves out `@jsonExclude` fields.
- A `@Param(schema)` fragment on a number that names no JSON type keeps the derived `type`:
  `{"minimum": 1}` no longer admits `"0"`.
- A local `$ref` in a `McpSchema`, `McpInputCodec` or `@Param(schema)` keeps its meaning where the
  schema is embedded. It pointed at the tool's root, where it usually found nothing and enforced
  nothing.
- The server warns at startup about each tool whose `inputSchema` declares constraints it does not
  enforce (`pattern`, `format`, a `$ref` that leads nowhere).
  `McpServerSettings.acknowledgedUnenforcedSchemas` silences it by name.
- `McpContext.elicit` returns an accepted answer only if it conforms to `requestedSchema`, and `elicit`
  and `elicitUrl` accept no action but `accept`, `decline` and `cancel`.

- **A `StackOverflowError` in a handler no longer ends the JVM server** (TJC-9387). A client that
  could make a tool, prompt, resource, completion, event source or extension recurse with the length
  of its input ended the process for everybody. The call now fails, on zio-http, the socket backend
  and stdio. An `OutOfMemoryError` stays fatal.
- **Malformed UTF-8 on stdin no longer ends the JVM stdio server** (TJC-9387). It is read as U+FFFD,
  as on Scala Native and Bun, and the frames around it are answered.
- **A defect in a handler is answered with a fixed text and logged** (TJC-9387). The `-32603` reply
  carried the exception's message, and nothing was logged. A handler that throws before it returns
  its effect, and a result encoder that throws, now fail like the effect itself, on both registration
  paths.
- **Failing prompts, completions, extension methods, event sources and settings callbacks no longer
  send the exception's message to the client** (TJC-9387). They answer with a fixed text, and the
  exception is logged.
- **A failing skill provider no longer sends its exception's message to the client** (TJC-9387), in
  `skills/list`, `skills/get` and `resources/directory/read`.
- **`McpServerSettings.maskToolErrors`** (TJC-9387) keeps the messages of tool exceptions from the
  client; it is off by default. In either case the exception is now logged, and its class name is no
  longer sent when it has no message.
- **Overlapping resource templates are resolved the same way every time, most specific first**
  (TJC-9387). Which of `repos://private/{name}` and `repos://{owner}/{name}` answered depended on hash
  order. A template that differs from a registered one only in placeholder names now replaces it.

- **Skill approvals** (TJC-9392): an entry that lists a file more than once has no
  `HeldEntry.approvalKey`, is never the `sameContentSet` as another, and verifies no file. A server
  could swap the two listings and have content loaded that the user never approved. `sameContentSet`
  is also false for an entry with another `uri` and for one `SkillVerifier.validateEntry` refuses.
- **Webhooks**, none of it in a release (TJC-9392): an endpoint's reply is checked for depth and
  size before it is parsed; on Scala Native a deeply nested one ended the process.
- Webhook verifications are limited per caller (5 a minute) and per address connected to (10 a
  minute), no longer per host name: names cost nothing, and one caller could use up a shared host's
  allowance. The record of them has a fixed maximum size.
- What webhook subscriptions keep of their requests is limited in bytes
  (`WebhookSettings.withMaxSubscriptionBytes`).
- An event that a webhook endpoint refuses no longer makes the server remember every later one that
  was accepted.
- The `terminated` message to a webhook endpoint ends with its last retry, and its subscription
  counts towards the limits until then. It could wait for ever.

- A string request id or progress token is at most 512 characters (`limits.maxIdChars`), on every
  transport and revision. A
  legacy session could be made to remember 64 cancelled ids of a megabyte each, and every message of
  a stream repeats the value. Remembered cancellations are now also dropped after 10 seconds
  (TJC-9388).
- Messages of an HTTP reply are encoded as they are written, not a whole backlog at once, on zio-http
  and the socket backend (TJC-9388).
- The unread messages of one HTTP request are bounded by `limits.maxOutboundMessages`: beyond it log
  and progress messages are dropped until the client reads. The queue was unbounded (TJC-9388).
- A `subscriptions/listen` or `events/stream` request whose client does not read is cut off: its
  unread messages are released and its connection is closed. Both stayed until the client left, while
  the slot that counted them was free again (TJC-9388).
- `tasks/update` for a finished task, or with unknown keys, no longer notifies the task's listeners,
  and a listener that does not read holds at most one task result (TJC-9388).
- Bun: every way a streamed reply ends now closes its queue, so a fiber the handler left behind stops
  at its next message instead of filling it (TJC-9388).
- A client that disconnects during `notifications/initialized` can no longer leave its legacy session
  in the change-notification registry for ever (TJC-9388).
- Every open `subscriptions/listen` counts towards `changeNotifications.maxListeners` and
  `maxListenersPerClient`, and `subscriptions/listen` and `events/stream` refuse a request with
  oversized metadata, which was kept for as long as the stream was open (TJC-9388).
- **A cancelled or expired task stays charged for its request while its body runs** (TJC-9391). The
  byte budgets of `TaskSettings` released the charge when the task ended, although a synchronous
  body still held the request, so a client could make the server keep several times the configured
  bytes. The charge now ends with the body, on `tasks/cancel`, TTL expiry, session release and
  shutdown.
- **Legacy task limits apply per client, not per session** (TJC-9391). One client could open many
  legacy sessions and fill the pool that all legacy clients share. The running, stored and byte
  limits now hold across all sessions of one peer address (or `TaskSettings.ownerKey`).
- **Task limits per user behind a proxy** (TJC-9391). `TaskOwnerKey.Custom` never saw the identity an
  authenticating proxy forwards, so users behind one could not be told apart.
  `TaskOwnerKey.CustomWithHeaders` can read the headers listed in `contextHeaders`. See
  `docs/tasks.md`, "Per-client limits behind a proxy".
- **Input request keys use SHA-256** (TJC-9391). The key that ties an answer to its question was a
  64-bit FNV-1a hash, for which two questions with the same key can be constructed; asked in
  parallel, one could receive the other's answer.
- Where the Host/Origin guard checks names, a request without `Host` is refused; it used to pass. The
  socket backend answers an HTTP/1.1 request without `Host` with 400 (TJC-9390).
- A listener on `0.0.0.0` or `::` with no allow-list holds connections that arrive on loopback to the
  loopback names, so a web page in a browser on the same machine cannot reach it by DNS rebinding
  (TJC-9390).
- A loopback `host` in an unusual spelling no longer runs without the guard: IPv4-mapped forms are
  recognised, a host name that resolves to loopback is covered, and an empty or ambiguous value is
  refused at startup (TJC-9390).
- Scala Native: a `host` that does not resolve, or a bracketed IPv6 literal (`[::1]`), no longer binds
  every interface. The first fails at startup, the second binds the address it names (TJC-9390).
- Bun: a `Host` that is not one `host[:port]` is refused before the request path is read, whatever
  the guard checks, and a target with a `#` is no longer the endpoint. The spellings that do reach
  the endpoint are documented (TJC-9390).
- An integer `Mcp-Param-*` header is accepted as `42` or `42.0` only. `+42`, `042`, `4.2e1` and other
  spellings of the same number, which a gateway may read differently, are a mismatch (TJC-9390).
- The `Mcp-Param-*` rules of a tool registered or replaced while the server runs are checked, also
  without `changeNotifications` (TJC-9390).
- A request in an older protocol version whose `Mcp-Method`, `Mcp-Name` or `Mcp-Param-*` header
  disagrees with its body is refused before dispatch. These headers were ignored there (TJC-9390).
- `McpServerSettings.sessionPrincipal` ties a legacy session to the caller that opened it. A session
  id is documented as the credential it is (TJC-9390).
- A client that vanishes without closing its connection loses it after two minutes on the socket
  backend and on zio-http, by TCP keepalive, and one peer address can no longer hold every connection
  with quiet event streams. A few hundred requests could occupy the socket backend until it was
  restarted (TJC-9389).
- zio-http closes a connection that is idle, whose request does not arrive or whose client does not
  read its reply, and admits a bounded number of them. No timeout or limit applied before. The
  documentation now says that it collects a request's body before the header checks run (TJC-9389).
- zio-http on the NIO transport (GraalVM native images, Windows) notices that the client of a quiet
  event stream has left. It kept the stream until its next message (TJC-9389).
- Bun closes a connection that is idle, whose request does not arrive or whose client does not read
  its reply. The runtime's own timeout was switched off for all of them (TJC-9389).
- Bun: a client that disconnects stops its legacy call on a server with `stateless = true` and its
  `httpRoutes` handler. Both ran on (TJC-9389).
- Bun: `events/stream` and `subscriptions/listen` count open streams per client address whatever other
  features are on. All clients shared one count, so one could use it up for everybody (TJC-9389).
- Socket backend: a request that stops arriving is answered 408 when its time is up. The wait lasted
  until `idleTimeout`, also when `requestReadTimeout` was shorter (TJC-9389).

### Compatibility

- **Calls that were accepted and are now refused** (`isError`, or an error reply for prompts and
  resources): repeated member names; numbers outside the range of a `Double` / `Float` parameter, and
  the strings `"NaN"` and `"Infinity"` read as one; numbers sent as strings to a numeric parameter
  whose `@Param(schema)` names no type. A malformed elicitation answer fails the `elicit` call
  (`-32603`).
- **Source that no longer compiles**: `@jsonAliases` on a field of an input type and
  `@jsonMemberNames(CustomCase(...))` on a derived type (define an `McpInputCodec`); a `@Param(schema)`
  with a local `$ref` whose target is not in the literal. A fragment can no longer refer to other
  parts of the tool's schema.
- **Advertised schemas that change**: members renamed by `@jsonField` / `@jsonMemberNames`, the added
  `type`, and rewritten `$ref`s, all described above.
- **What is derived at compile time needs a recompile**: the names from `@jsonField` and
  `@jsonMemberNames`, the refused annotations and the kept `$ref`s apply to schemas that this release
  expands, not to a jar compiled against 1.0.0 to 1.3.0.
- New WARN lines at startup. Tools with `java.time`, `UUID`, `URI` or `Set` parameters are among those
  reported, although their decoders do the check.
- Replies change where a handler fails with an exception that is not an `McpError`; the codes are the
  same. Prompts say `Error rendering prompt '<name>'` without the cause; completions, extension methods
  and event sources `Internal error`, `Invalid argument`, `Invalid params` or `Operation timed out`;
  skill providers `The skill provider failed`. `McpError.fromThrowable` returns these texts too. Fail
  with an `McpError` to tell the client something. A tool's defect (`ZIO.die`, a throw outside the
  effect) is now an `isError` result like any other tool failure, not a `-32603` error.
- Exceptions from handlers now appear in the server's log, as warnings with a stack trace.
- When several resource templates match a URI, another one than before may answer. See the README.
- `HeldEntry.approvalKey`, `HeldEntry.sameContentSet` and `SkillVerifier.verifyFile` fail closed on
  malformed entries, see Security. For an entry that `validateEntry` accepts nothing changes, except
  that a refreshed entry with another `uri` is not the same content set.
- **A reverse proxy or sidecar on the same machine in front of a `0.0.0.0` listener** needs
  `allowedHosts` with the public name it forwards; without it the proxy's requests are now 403. See
  `docs/upgrading.md`.
- A request without `Host` is 403 (400 for HTTP/1.1 on the socket backend) where it was served. HTTP/1.0
  health probes must send one.
- An empty `host`, or an IPv4 `host` that is not four decimal numbers (`127.1`, `0`), fails at startup
  unless `allowedHosts` is set or `dnsRebindingProtection = false`.
- Bun: a `Host` with an empty port (`example.com:`) is refused also when the guard is off.
- A legacy POST that repeats `Mcp-Method`, `Mcp-Name` or an `Mcp-Param-*` header, or whose header
  contradicts its body, is 400 with `-32020`.
- **HTTP connections are now closed when their client makes no progress**, on zio-http and Bun as
  already on the socket backend: after 60 seconds without a request, 60 seconds plus one per 4 KiB for
  a request to arrive, and 30 seconds of not reading a reply. Slow handlers and quiet streams are not
  affected. Clients that keep connections open longer reconnect; raise
  `McpServerSettings.connections` where they cannot.
- zio-http accepts at most 4096 connections at a time; more wait. On zio-http and the socket backend
  one peer address holds at most three quarters of the ceiling with event streams, and a further one is
  answered 503. Behind a reverse proxy all clients share one address: raise
  `connections.maxStreamsPerClient` there, and `connections.maxConnections` on zio-http.
- Bun sends a comment (`: ping`) every 60 seconds on an open event stream also when `keepAliveInterval`
  is unset.
- `JvmSocketHttpBackend` and `NativeHttpBackend` read their limits from
  `McpServerSettings.connections`; the defaults are the same. A backend built with `withSettings` keeps
  the ones given there.
- A request with a string id over 512 characters is answered `-32600` with a null id, and one with a
  `_meta.progressToken` over 512 characters `-32602`. A client response or cancellation with such an
  id is not matched to anything.
- A tool that reports more than `limits.maxOutboundMessages` (256) log or progress messages ahead of
  what its HTTP client reads loses the newest of them. Raise the limit to keep more. The final reply
  and server-to-client requests always arrive.
- A `subscriptions/listen` whose HTTP client stops reading ends with a closed connection, no longer
  with the graceful-closure result.
- `subscriptions/listen` on a server that publishes nothing is refused with `-32003` beyond 64 open
  requests per client address (1024 per server). Behind a reverse proxy all clients share one address:
  raise `maxListenersPerClient` there. A request that holds more than 256 JSON values or 16 KiB of
  text besides its filter is refused with `-32602`, as is a filter far beyond
  `limits.maxSubscriptionsPerSession` and `maxSubscribedChars`.
- Legacy (2025-11-25) tasks of all sessions from one peer address now share one owner allowance
  (`maxConcurrentPerSession`, `maxStoredPerOwner`, `maxBytesPerOwner`). Behind a reverse proxy that
  is all legacy clients together: set `TaskOwnerKey.CustomWithHeaders`. An existing
  `TaskOwnerKey.Custom` function is now called for legacy tasks too, and one that throws fails their
  creation.
- A create or a result can be refused (`-32003`) while cancelled bodies that have not returned hold
  the byte budget.
- The keys in `inputRequests` are longer (`input-<64 hex digits>-<n>`). A multi-round-trip exchange
  that was started on an older version and is retried on this one does not match its answers: the
  client is asked again.
- `TaskOwnerKey` has a third case, `CustomWithHeaders`; a `match` over it that must be exhaustive
  needs it.
- `McpExtension` can no longer register the identifier `io.modelcontextprotocol/events` or a method
  named `events/list`, `events/poll`, `events/stream`, `events/subscribe` or `events/unsubscribe`:
  the library owns them now.
- `McpServerSettings` gained five fields: `events`, `acknowledgedUnenforcedSchemas`,
  `maskToolErrors`, `sessionPrincipal` and `connections`. The 25-field constructor, `apply` and
  `copy` of 1.3.0 stay as hidden forwarders. Source code that uses `McpServerSettings.apply` as a
  function value, or matches all 25 fields in a pattern, needs the new fields.
- `McpServerApp` has a new member `events`. An application object that already defines a member of
  that name must rename it.

## [1.3.0] - 2026-12-21

### Compatibility

- Binary compatible with 1.0.0 to 1.2.0. `Skill` and `ReadResourceDirectoryResult` keep their
  3-field constructor, `apply` and `copy` as hidden forwarders.
- `McpServerSettings` gained a 25th field, `changeNotifications` (TJC-7021). The 24-field
  constructor, `apply` and `copy` of 1.1.0 to 1.2.0 stay as hidden forwarders, as does the
  14-parameter `Builtins` constructor. Source code that uses `McpServerSettings.apply` as a
  function value, or matches all 24 fields in a pattern, needs the new field; named and
  positional construction compile unchanged.
- **Change notifications are off by default, and a server that leaves them off advertises
  byte-identical capabilities** on `server/discover` and `initialize` (pinned by
  `CapabilityBytesTest`). Two things do change without any setting, both for clients that ask:
  on a server with **tasks enabled**, a `subscriptions/listen` request from a client that declares
  the Tasks extension and names `taskIds` is now acknowledged with the ids that name a task and
  receives `notifications/tasks` (1.0.0 to 1.2.0 acknowledged without them and sent nothing);
  and a server with the legacy **`resourcesSubscribe = true`** now has a publisher,
  `notifyResourceUpdated`, that reaches its `resources/subscribe` subscribers (nothing was ever
  sent before). Its capabilities are unchanged: `resources.subscribe` is still not advertised
  to 2026-07-28 clients unless `changeNotifications.resourceSubscriptions` is set.
- **Scala.js 1.22.0 → 1.23.0** (TJC-6972). Scala.js 1.23 is not forward binary compatible with
  1.22, and the published `fast-mcp-scala_sjs1_3` POM depends on `scalajs-library` at this
  version, so **Scala.js consumers of this release must link with Scala.js 1.23.0 or newer**
  (`def scalaJSVersion = "1.23.0"` in Mill, `//> using jsVersion 1.23.0` in scala-cli,
  `sbt-scalajs` 1.23.0 in sbt). A 1.23 linker still links 1.0.0–1.2.0, so the docs' snippets move
  to 1.23.0. The JVM artifact is unaffected.
- **Scala Native 0.5.12 → 0.5.14** (TJC-6972). The published `fast-mcp-scala_native0.5_3` POM
  depends on `nativelib`, `javalib`, `auxlib` and `scala3lib` at this version, so **Scala Native
  consumers of this release should link with Scala Native 0.5.14 or newer**
  (`def scalaNativeVersion = "0.5.14"` in Mill, `//> using nativeVersion 0.5.14` in scala-cli).
  0.5.14 needs LLVM/Clang 15 or newer (17+ recommended).
- Binary compatible with 1.0.0 - 1.2.0. `McpServerCore.extension` is a new member with a default
  implementation, so an implementation compiled against an earlier release still links; the
  default fails with an `UnsupportedOperationException` naming the implementation, and `McpServer`
  implements it. No public signature changed: `RouterBuilder.build` and `Builtins` are as they
  were.
- A server that registers no extension sends the same capabilities as before, byte for byte, and
  the Tasks and Skills declarations and the Tasks `-32021` are unchanged.
- Binary compatible with 1.0.0 to 1.2.0. `ToolDefinition`, `ResourceDefinition` and
  `StructuredToolResult` gained fields at the end, and `@Tool` / `@Resource` gained parameters at
  the end; the previous constructors, `apply` and `copy` remain as hidden forwarders, so code
  compiled against a release (macro expansions included) links unchanged.
- Source: a pattern that names every field of one of the three case classes needs one more
  position, e.g. `case StructuredToolResult(content, structured, _)`.
- A typed `McpTool` whose `Out` is `StructuredToolResult` is now passed through as the result,
  whatever `McpEncoder[StructuredToolResult]` is in scope. `.withOutputSchema` on such a tool is
  now a compile-time error (its derived schema described the wrapper, which is no longer what is
  sent); `.withOutputSchemaOf[A]` advertises the schema of the payload type `A` instead.
- Binary compatible with 1.0.0 to 1.2.0 (MCP Apps). `ResourceDefinition` gained a last field,
  `listed`; its 6-field constructor, `apply` and `copy` remain as the hidden forwarders listed
  above, and a pattern that names every field of it needs a position for `listed`. Everything
  else is new methods and new types.
- A server with no UI resource and no tool with `_meta.ui.resourceUri` declares nothing new and
  sends the same payloads as before, byte for byte.

### Fixed

- **Tasks: a 2026-07-28 task body no longer emits log or progress notifications.** The extension
  says `notifications/progress` and `notifications/message` "are not supported on tasks in
  general". Over stdio, 1.0.0 to 1.2.0 delivered what a bearer task's body sent with
  `McpContext.sendProgress` / `sendLogMessage` after the task handle was returned; over HTTP they
  were already discarded. Both calls are now no-ops inside such a body on every transport.
  **Behaviour change for stdio clients** that read those messages: poll `tasks/get` instead.
  2025-11-25 tasks and ordinary requests are unchanged.
- **Skills: `resources/directory/read` carries `ttlMs` and `cacheScope`.** The extension's page
  (ext-skills `specification/beta/skills.mdx`, since its 2026-10-15 revision) makes
  `ReadResourceDirectoryResult` a `CacheableResult`, so both fields are required on a 2026-07-28
  request. They take `SkillSettings.ttlMs` / `cacheScope`, as on `skills/list` and `skills/get`;
  a legacy session gets neither, like every other list. 1.1.0 to 1.2.0 sent neither field.
- **Scala Native HTTP no longer crashes under concurrent large payloads or leaks memory under
  sustained load** (TJC-6972), both runtime defects fixed in Scala Native 0.5.13: the
  large-object allocator race (scala-native#4916, fixed by #4935) and the unreclaimed
  weak references. Measured on the release-fast `BenchServerNative`, same code, macOS arm64:
  16 KiB requests and replies on 16 connections for 20 s crashed 0.5.12 in 10 of 10 runs (in
  `scalanative_GC_alloc_array`) and 0.5.14 in 0 of 10, with no request errors; under
  `GC_MAXIMUM_HEAP_SIZE=128m`, 0.5.12 ran out of heap after about 80 s while 0.5.14 served
  8.5 million 2026-07-28 requests over four minutes at a flat 139 MB resident.
  `NativeHttpBackend` stays `@experimental`; its message and the docs now give the reasons that
  remain (plaintext only, no orderly SIGTERM shutdown, no long-running or fault-injection testing on
  Scala Native) instead of the fixed defects.
- **Scala Native tests pin `test-interface` to the toolchain version.** scalatest brings
  `test-interface` 0.5.1, whose runner protocol no longer matches the 0.5.14 test runner (every
  run failed with an `EOFException` before its first test). Build only.

### Added

- **MCP Apps: the server side of `io.modelcontextprotocol/ui`** (SEP-1865, stable revision
  2026-01-26; TJC-7020). A tool can have an interactive view that a host renders in a sandboxed
  iframe. On the JVM, Bun and Scala Native, over stdio and HTTP, on both protocol paths. Guide:
  [docs/apps.md](docs/apps.md); pinned revision and requirement-to-test matrix:
  [docs/apps-conformance.md](docs/apps-conformance.md).
  - `McpUiResource(uri, name, description, ui)(html)` builds the view: an ordinary
    `McpStaticResource` with a `ui://` URI (anything else throws), the MIME type
    `text/html;profile=mcp-app`, and `_meta.ui` on the contents item `resources/read` returns.
    `McpUiResourceMeta` types that metadata: `csp` (`McpUiResourceCsp`), `permissions`
    (`McpUiResourcePermissions`), `domain`, `prefersBorder`. `McpUiResource.withEnv[R]` is the
    environment-aware form.
  - `McpTool#withUi(resourceUri, visibility*)`, also on `McpTool.WithEnv`, writes
    `_meta.ui.resourceUri` and, when given, `_meta.ui.visibility` (`McpUiVisibility.Model` /
    `App`) on the tool's `tools/list` entry; `withUi(McpUiToolMeta)` takes the whole value.
    `McpStaticResource#withUi(McpUiResourceMeta)` does the same for a resource built by hand.
    **`withUi` merges** into the `_meta` already set, where `withMeta` and `withContentsMeta`
    replace it: call `withUi` last. The annotation path uses `@Tool(meta = ...)` and
    `@Resource(mimeType = ..., contentsMeta = ...)`.
  - A tool whose `_meta.ui.resourceUri` names no resource of the server, a resource of another
    MIME type, or a URI outside `ui://` fails `runStdio()` / `runHttp()` with an
    `IllegalArgumentException` ("Resource MUST exist on the server"). The check runs when the
    router is built, so the tool and the resource may be registered in either order.
  - `McpContext.clientSupportsUi` and `clientUiMimeTypes` read the client's declaration
    (`mimeTypes`), so a tool can answer a client without views in text.
  - The server declares `"io.modelcontextprotocol/ui": {}` under `capabilities.extensions`, in
    `server/discover` and the legacy `initialize` result, when it has a UI resource or a tool
    with `_meta.ui.resourceUri`. The identifier cannot be registered with `server.extension`.
  - Not enforced by the server, by the specification's design: tool visibility, the sandbox and
    the Content Security Policy are the host's. Draft-only fields (`entrypoints`, display modes)
    and the deprecated flat `ui/resourceUri` key are not written.
  - Example: `examples/AppsServer.scala` (shared, all three platforms).
- **`McpStaticResource#unlisted`** (also on `WithEnv`) and **`ResourceDefinition.listed`**: a
  resource or template with `listed = false` is left out of `resources/list` /
  `resources/templates/list` and still served by `resources/read`. MCP Apps allows it for a view
  that hosts find through its tool.
- **Change publishers: `notifications/resources/updated` and the three `list_changed`
  notifications** (TJC-7021), on JVM, Scala.js/Bun and Scala Native. Until now nothing a server
  author could call published them: a 2026-07-28 client that opened `subscriptions/listen` was
  acknowledged with every filter declined and then heard nothing.
  - **API**, on `McpServer` (and with the same names on `McpContext`, for a handler that does not
    hold the server): `notifyResourceUpdated(uri)`, `notifyToolsListChanged`,
    `notifyPromptsListChanged`, `notifyResourcesListChanged`. Each is a `UIO[Unit]` that returns
    at once: it never waits for a client and cannot fail.
  - **Opt-in**: `McpServerSettings(changeNotifications = ChangeNotificationSettings(tools = true,
    prompts = true, resources = true, resourceSubscriptions = true))`, or
    `ChangeNotificationSettings.all`. A flag advertises its capability (`tools.listChanged`,
    `prompts.listChanged`, `resources.listChanged`, `resources.subscribe`), lets
    `subscriptions/listen` acknowledge that filter, and makes registration publish:
    `server.tool(...)`, `prompt(...)`, `resource(...)` / `resourceTemplate(...)` send their
    list-changed notification once they succeed. A list flag also declares its capability when
    nothing of that kind is registered at startup, so a server can start empty and register later.
  - **Skills**: the extension defines no notification of its own and skill files are resources,
    so with `resources = true` a change of the catalog (`skills`, `skill`, `removeSkills`,
    `skillProvider`) sends `notifications/resources/list_changed`.
  - **Delivery, 2026-07-28**: on each `subscriptions/listen` stream acknowledged for that kind
    (and, for a resource update, that URI), with the subscription id in `_meta`; over stdio and
    over HTTP on zio-http, the socket backend and Bun.
  - **Delivery, legacy sessions**: `resources/subscribe` subscribers get
    `notifications/resources/updated`; `list_changed` goes to stdio and, on the JVM and Scala
    Native HTTP backends, to the session's standalone GET stream, once the client has sent
    `notifications/initialized` and never on the reply of a POST. A legacy session on Bun HTTP
    or on the legacy stateless adapter has no channel for it: nothing is delivered and
    `listChanged` is not advertised there.
  - **`notifications/tasks`** (Tasks extension, optional there): a client that declares the
    extension and names `taskIds` in `subscriptions/listen` gets each task's status as it changes,
    as the `DetailedTask` `tasks/get` would return. `notifications/progress` and
    `notifications/message` are never sent on a listen stream.
  - **Bounds**: `changeNotifications.maxListeners` (1024 per server) and `maxListenersPerClient`
    (64; `-32003` beyond either); per request at most `limits.maxSubscriptionsPerSession` URIs or
    task ids and `maxSubscribedChars` (64 KiB) characters, the rest left out of the
    acknowledgement. A change is pending once per receiver however often it is published, so a
    slow client is told once about each thing that changed and nothing is buffered beyond its own
    filter. Stdio applies back-pressure; a 2026-07-28 HTTP client that has not read
    `limits.maxOutboundMessages` (256) messages has its subscription ended with the spec's
    graceful-closure result.
  - Not included: the graceful-closure result is not sent to open subscriptions at server
    shutdown, and there is still no API that removes a tool, a prompt or a resource.
  Reference: `docs/transports.md`, "Change notifications".

- **`Skill._meta`** (optional, same revision of the page): a `SkillProvider` can attach metadata
  to an entry; keys of the extension use the `io.modelcontextprotocol.skills/` prefix. Absent on
  the wire when unset.

- **A registry for MCP extensions: `McpExtension`** (SEP-2133). Until now the two extensions the
  library supports, Tasks and Skills, were wired in, and a server could not add one. An
  `McpExtension` holds an identifier (`vendor-prefix/name`, validated), the settings object
  declared under `capabilities.extensions[id]`, and request methods with typed params and results
  (zio-json codecs). `server.extension(ext)` registers it, as does the new
  `McpServerApp.extensions` override; the declaration then appears in `server/discover` and in
  the legacy `initialize` result, and the methods are served on both protocol paths, over stdio
  and HTTP, on the JVM, Bun and Scala Native. `.requiringClient` makes the extension's methods
  answer `-32021` to a 2026-07-28 request that does not declare it, in the shape Tasks uses.
  `.withRevision` states the extension's revision (SEP-3392): it is declared as
  `settings.revision`, and a client that declares another revision, or none, is treated as not
  having declared the extension. Registering refuses a duplicate identifier, a method that is a
  built-in or belongs to another extension, and the identifiers of Tasks and Skills. Guide:
  [docs/extensions.md](docs/extensions.md).
- **`McpContext.clientExtension(id)` and `clientDeclaresExtension(id)`**: the settings object the
  client declared for an extension, from the request's capabilities on 2026-07-28 and from the
  negotiated capabilities on a legacy session. Any handler can call them, a tool included.
- **`_meta` on tools, resources, resource contents and tool results** (TJC-7018). The wire types
  had the field; nothing a server author writes reached it.
  - Tools: `@Tool(meta = Some("""{...}"""))`, `McpTool#withMeta(Map[String, Json])` (also on
    `McpTool.WithEnv`) and `ToolDefinition.meta`. Written as `_meta` on the tool's `tools/list`
    entry for protocol revisions from 2025-06-18, the first whose `Tool` has the field; a session
    on an older revision gets the entry without it.
  - Resources: `@Resource(meta = ..., contentsMeta = ...)`, `withMeta` / `withContentsMeta` on
    `McpStaticResource`, `McpTemplateResource` and their `WithEnv` forms, and
    `ResourceDefinition.meta` / `contentsMeta`. `meta` is the `_meta` of the entry on
    `resources/list` or `resources/templates/list`; `contentsMeta` is the `_meta` of every contents
    item `resources/read` returns for that resource or template, text or binary. Resources served
    by a mounted source (skills) are unaffected. Resource `_meta` is not projected per revision.
  - Tool results: `StructuredToolResult.meta` becomes `CallToolResult._meta`. An annotated `@Tool`
    method returns a `StructuredToolResult`; so does a typed `McpTool[In, StructuredToolResult]`,
    which now has an `McpEncoder` and is sent as the handler built it (`content`, `structured`,
    `meta`). On a 2026-07-28 request the server's own `_meta` member is added next to the tool's.
  - The annotation arguments are JSON objects written as string literals, like
    `@Param(schema = ...)`: a literal that is not JSON or not a JSON object, and a non-literal
    argument, are compile-time errors.
  - `ResourceManager.readResourceWithMeta` returns the contents meta with the mime type and body;
    `WireMapping.resourceContentsToWire` has a 4-argument overload that takes it.
  - Where no meta is set, every payload is byte-identical to 1.2.0.

### Changed

- The Skills extension is pinned to `specification/beta/skills.mdx` (SEP-3392 classified it as
  Beta; identifier and wire are unchanged). Pins and the diff since the last one:
  `docs/skills-conformance.md`.
- Conformance harness `0.2.0` (was `0.2.0-alpha.12`). Its active suite now targets 2026-07-28
  unless told otherwise, so the `active` mode of `scripts/conformance.sh` passes
  `--spec-version 2025-11-25` and still runs the same 31 scenarios / 73 checks at the legacy wire.
- **mill-bun-plugin 0.3.1 → 0.4.0** (TJC-6972): the plugin-managed Bun that runs `js.test` and
  `scripts/conformance.sh` moves from 1.4.1 to 1.5.0. The plugin's TypeScript 7 changes do not
  apply (this build has no TypeScript modules); `js/bun.lock` and `conformance/bun.lock` are
  unchanged and still pass frozen installs. Build tooling only: nothing in the published
  artifacts changes apart from the Scala.js version above.

## [1.2.0] - 2026-12-11

### Fixed

- **`@Param` on the fields of a nested case class reaches the schema at every depth** (GH #167).
  A case class inside a `List`, `Vector`, `Set`, `Option[List[...]]`, map value, `Either` or
  sealed-hierarchy case lost its fields' descriptions, examples, `schema` fragments and
  `required` overrides; only the root argument and case classes nested directly (or in an
  `Option`) kept them. The usual batch-tool shape, `lines: List[Line]`, advertised `Line`'s
  fields bare. `@Param` is now applied where each property is derived, so the rule is the same
  at every depth, for `inputSchema` and `outputSchema`, on both registration paths.
  Two consequences: `@Param(required = false)` on a nested field that is neither an `Option` nor
  defaulted is now a compile-time error wherever it appears (it was silently ignored in a `Set`
  element, a map value, an `Either` side and a sealed case), and a case class with its own `McpSchema` / `McpInputCodec` no longer has
  its fields' `@Param` merged into that schema: a user-written schema is advertised as written. That now includes a case of a
  `@jsonDiscriminator` hierarchy with its own `McpSchema`, whose own schema was ignored until now:
  it is advertised as that schema with the discriminator added (merged into its `properties`
  and `required` when it is an object schema, so a closed one accepts the tag; through `allOf`
  otherwise).
  Binary compatible: code expanded by 1.1.x keeps calling `MacroUtils.injectSchemaMetadata`,
  which is unchanged.

## [1.1.1] - 2026-11-16

### Fixed

- **An `initialize` at the session cap could be answered 500 on the JVM** (a regression in
  1.1.0). When the legacy session store is full, the server picks a session to
  evict by sorting the stored sessions, least recently used first. The sort read each session's
  position at every comparison, and a request that used one of those sessions while the sort ran
  moved it: the JDK's sort then failed with `Comparison method violates its general contract!`
  and the `initialize` got the generic 500. The stores now sort a snapshot of the positions.
  It needed a full store (`maxSessions`, 1000 by default, and at least 32 sessions for the JDK
  to check) and traffic on the stored sessions at that moment; a client that retried got its
  session. Bun was not affected (one thread: nothing runs during the sort), and neither was Scala
  Native, whose merge sort does not check the comparator: there the worst outcome was an eviction
  that was not strictly the least recently used session. Found by Antithesis.

### Changed

- **The release is built on JDK 25** (it was JDK 21), and the JVM artifact is compiled with
  `-java-output-version 17`. The library still runs on JDK 17 and newer: the class files were
  already at the Java 17 level, and the compiler now also refuses any API that JDK 17 lacks,
  which until now only the JDK 17 CI job caught.

## [1.1.0] - 2026-11-14

The `1.0.2` patch line was not cut; 1.1.0 follows 1.0.1.

### Compatibility

- **1.1.0 is binary compatible with 1.0.0 and 1.0.1 for the published API of the JVM artifact**
  (TJC-5134). A jar compiled against 1.0.x links against 1.1.0 without being recompiled.
  - Every class that gained parameters keeps its old JVM signatures as forwarders:
    `McpServerSettings` (the 17-field constructor, `apply` and `copy` of 1.0.1, and the 16-field
    ones of 1.0.0, which 1.0.1 had dropped), `TaskSettings` (11 fields), `LimitSettings` (5),
    `new ToolManager()`, `DefaultDecodeContext(maxDepth, maxObjectFields)`, the 12-parameter
    `Builtins` constructor and the 11-parameter `RouterBuilder.build`. An old constructor or
    `apply` gives the fields added since their defaults. An old `copy` keeps them as they are in
    the value being copied. The default getters and the extractor positions of the old fields are
    unchanged, because new fields were only added at the end.
  - The forwarders are `private[fastmcp]`: present in the class files, not visible to source
    code. Code that is recompiled calls the current signatures, and no call becomes ambiguous.
  - `McpServerCore.skills`, `removeSkills`, `skillProvider` and `completion` have default
    implementations, so an implementation of the trait compiled against 1.0.x still loads. The
    default fails with an `UnsupportedOperationException` that names the implementation;
    `McpServer` implements all four.
  - How it is checked: `./mill fast-mcp-scala.mimaCheck` runs MiMa against both releases on every
    pull request and before a release, and fails on any finding that `.github/mima-exclusions`
    does not list with a reason. `BinaryCompatibilityTest` runs a program compiled against the
    released 1.0.1 jar, including a server whose annotation and contract macros 1.0.1 expanded,
    on the current classes. See "Binary compatibility" in `CONTRIBUTING.md`.
  - The Scala.js and Scala Native artifacts are built from the same sources and carry the same
    forwarders. No tool checks their linked form; the check covers the JVM artifact.
- **A 1.0.x jar links, and it gets the 1.1.0 defaults.** Everything listed below as on by default
  applies to it without a recompile: tool input validation, the new input limits, the Host /
  Origin guard on a loopback bind, and the task store's byte budgets.
- **Two things do need a recompile.** The first is rare: a type class a 1.0.x jar derived from
  the `Mirror` of `McpServerSettings`, `TaskSettings` or `LimitSettings` (a JSON codec for the
  settings, say) knows only the 1.0.x fields, and building a value through it fails. The second
  is the schema of a defaulted parameter. A tool's `inputSchema` is derived when the server is
  compiled. A server compiled against 1.0.x advertises a parameter or input field that has a
  Scala default as `required`, as 1.0.x did, and 1.1.0 enforces the advertised schema. A call
  that omits such an argument was served by 1.0.x (the default was applied) and is refused on
  1.1.0 with `missing required property`, until the server is recompiled against 1.1.0, which
  derives the argument as optional (TJC-5117 under *Changed*). A call that sends every argument
  is unaffected.

### Security

- **The socket HTTP backend parses requests strictly** (TJC-5087). It is the default on Scala
  Native and opt-in on the JVM, and it usually sits behind a reverse proxy, so a request the two
  could read differently is now refused instead of repaired. Each refusal is a `400` JSON-RPC
  transport error followed by `Connection: close`; nothing else on that connection is served.
  - Request head: every line ends in CRLF. A bare LF, a bare CR, NUL, any other control character
    except HTAB inside a field value, or DEL is refused as soon as it is read — also in the empty
    lines allowed before the request line. `LF LF` and `LF CRLF` no longer end a head.
  - Only SP and HTAB are removed around a field value (it used to be every character up to
    U+0020), so `Content-Length` / `Transfer-Encoding` values padded with control characters are
    refused rather than recognised. `Content-Length` is ASCII digits only.
  - Methods and field names are ASCII `tchar` only. The request line is
    `method SP target SP version` exactly: repeated, leading or trailing spaces and HTAB are refused.
  - Chunked request bodies: a chunk-size line is hex digits from its first byte (at most 7),
    optionally followed by chunk extensions, and ends in CRLF; chunk data is followed by exactly
    CRLF; trailer lines are field lines ending in CRLF. Padded sizes, a bare LF or CR anywhere in
    the framing, control characters in a chunk extension and trailer lines that are not field lines
    are refused. Well-formed chunked bodies, extensions and trailers decode as before.
- **A repeated routing header on a POST is refused** (TJC-5087): `MCP-Protocol-Version`,
  `Mcp-Method`, `Mcp-Name` and every `Mcp-Param-*` carry one value, and the header/body checks
  read one occurrence. A 2026-07-28 POST that carries any of them more than once is now answered
  `400` with the header-mismatch error (`-32020`), whatever the values and their order — also when
  the occurrences agree. Before, the zio-http and socket backends compared the first occurrence
  only. A repeated `MCP-Protocol-Version` is refused on every POST, so its first value cannot
  select the legacy path while a later one says `2026-07-28`. On Bun the runtime joins a repeated
  header into one value before the server sees it: a joined `MCP-Protocol-Version` was already
  refused there and now gets `-32020` instead of `-32022`, and the other headers are compared with
  the body as the joined value, as before. Requests that send each of these headers once are
  unaffected.
- **A request's resources are released even when its reply is never streamed** (TJC-5087): on the
  streamable-HTTP transport a request's dispatch and its message queue — and, for a legacy
  session, the GET stream slot — were released by the response stream's finalizer alone, which
  does nothing for a stream that is never started. A client that disconnected as the response
  head went out, or a request interrupted between the handler and the backend, left the dispatch
  running with nobody to answer, and left a session's GET slot taken: every later GET on that
  session was answered `409`, and the idle sweeper skipped it as if it still had a live stream.
  - A streamed reply now answers for those resources from the moment it exists. They are released
    when its stream ends or is interrupted, when the backend drops the reply without running it,
    or — failing both — 5 seconds after the reply was built if its stream has still not been
    started. A stream first run after that is empty.
  - On the zio-http backend a streamed reply is tied to the request's scope, so a connection that
    closes before the stream starts releases them at once. The socket backend releases a reply it
    cannot deliver through the same explicit hook; it used to run the stream already halted, which
    frees them only if the stream has registered its finalizers by then. Both are built on the
    shared handler, where the bound lives.
  - The handler is uninterruptible from the moment it forks a request's dispatch until it hands
    the reply back, except while it waits for the first frame; leaving that wait without a reply
    stops the dispatch.
  - A legacy session that leaves the store is always terminated: cap eviction at `maxSessions`,
    `DELETE` and the idle sweeper now remove and terminate in one uninterruptible step, so an
    `initialize` or `DELETE` whose client goes away mid-way cannot strand a session with its
    in-flight requests and tasks.
  - Bun: the same one-step eviction at the cap, and a client that had already gone when its
    request reached the dispatch (it left while the body was being read) now stops that dispatch.
    Bun has no GET stream, so it has no GET slot to release.
  - No new setting and no wire change for a reply that is delivered. Replies that are complete at
    their first frame are unaffected and gain no fiber or timer; a streamed reply carries one
    sleeping watchdog fiber until its stream's first pull.
- **The legacy session store is bounded in what each session holds, not only in how many there
  are.** Applies to the legacy (pre-2026-07-28) streamable-HTTP adapter on the JVM, Bun and Scala
  Native; 2026-07-28 requests never store a session.
  - **A session is stored only for an `initialize` that succeeded.** A header-less `initialize` is
    answered on a session that is not in the store. One that fails — params that do not decode, or
    a `clientInfo` / `capabilities` over the budget below — returns the JSON-RPC error with no
    `Mcp-Session-Id`, takes no slot and evicts nobody. The cap check, the choice of the session
    that makes room and the insert remain one atomic step.
  - **What a stored session keeps from `initialize` has a fixed budget**: `clientInfo` and
    `capabilities` together may hold at most 256 JSON values and 16 KiB of text (member names,
    strings, number digits). Over either bound the `initialize` is refused with `-32602`. The
    budget does not grow with `maxRequestBodyBytes` or `limits.maxFrameChars`. Stdio and the
    sessionless adapter (`stateless = true`) store nothing and are not budgeted.
  - **One client can no longer fill the store and have every other client refused.** At the
    `maxSessions` cap, sessions are counted per client (the peer address the backend reports). A
    client that already holds as many sessions as any other replaces one of its own; otherwise a
    client holding at least two more than the newcomer's gives one up — its longest-idle session,
    a live and recently used GET stream included. Only when holdings are level do the previous
    rules decide (longest-idle session without a live GET, else the longest-idle GET holder idle
    past `sessionIdleTimeout`, else 503).
  - **Idle time is measured on the monotonic clock.** A session's last-activity time and every
    comparison with it (the idle sweep at `sessionIdleTimeout`, the eviction order at
    `maxSessions`) used the wall clock. A backward step (NTP, a VM resume) made a session used a
    moment ago look like the longest idle one, so it was the next to be evicted at the cap; a
    forward step longer than `sessionIdleTimeout` expired every session without a live GET at
    the next sweep. Found by Antithesis's clock faults. `Session.lastSeen` now returns
    monotonic milliseconds, comparable only with each other.
  - `docs/transports.md` ("The legacy session store") states the resulting worst case:
    `maxSessions` × the per-session budget, about 100 MiB of heap at the defaults, plus the
    subscription and task terms when those features are enabled.

  What changes for a deployment:
  - A client whose `initialize` carries more than the budget (in practice: an icon inlined as a
    large `data:` URI, or a very large `experimental` / `extensions` object) is refused with
    `-32602` on the legacy streamable adapter, where it used to be accepted.
  - A failed header-less `initialize` no longer returns an `Mcp-Session-Id`; a successful one
    returns it as before. Its reply is sent when the handler has finished rather than being opened
    after the one-second legacy grace.
  - Behind a reverse proxy all clients share the proxy's address, so a full store now admits a
    newcomer by closing the longest-idle session — live GET or not — where it answered 503 when
    every session held a live, recently used GET stream. Limit sessions per principal in the proxy.
  - A backend that reports no peer address keeps the previous cap rules unchanged.
- **A tool's advertised `inputSchema` is now enforced on `tools/call`** (TJC-5087). Until now the
  schema was advertised on `tools/list` but arguments were only decoded by Scala type, so a
  constraint that lived in the schema alone — an `enum`, numeric bounds, a length limit,
  `additionalProperties: false`, declared through `@Param(schema = ...)`, `McpSchema` /
  `McpInputCodec` or `McpTool.withSchema` — was not checked, and `ToolRegistrationOptions
  .validateInputSchema` (default `true`) was never read. Now, before a handler or annotated method
  runs, the arguments are validated against the schema; a call that does not conform is answered
  with an `isError` tool result naming the location and the constraint (the same in-band answer an
  undecodable argument gets; the offending value is not echoed) and the handler is not invoked.
  Applies to the annotation path and to typed contracts, on every transport, on the JVM, Scala.js
  and Scala Native, and to task-augmented calls.
  - The validator is built in (`com.tjclp.fastmcp.core.JsonSchemaValidator`: no dependency, no
    regular expressions, no reflection) and covers a documented subset of JSON Schema: `type`,
    `enum`, `const`, `minimum` / `maximum` / `exclusiveMinimum` / `exclusiveMaximum`, `minLength` /
    `maxLength`, `items` / `prefixItems`, `minItems` / `maxItems`, `properties`, `required`,
    `additionalProperties`, `allOf` / `anyOf` / `oneOf` / `not`, and `$ref` to a location inside
    the same schema. A schema is compiled once at registration; a call costs one walk over its
    arguments.
  - **Not enforced, by design:** `pattern` and `patternProperties` (no backtracking regular
    expression is run on client input), `format`, `multipleOf`, `uniqueItems`, `minProperties` /
    `maxProperties`, `propertyNames`, `contains`, the `dependent*` keywords, `if` / `then` /
    `else`, `unevaluated*`, and a `$ref` that is remote, unresolvable or recursive. These remain
    advertised only: a handler (or an `McpInputCodec` decoder) that relies on one must check it.
  - New setting `McpServerSettings.validateToolInput: Boolean = true` — the server-wide switch
    (`false` restores decode-only behaviour for every tool). One tool opts out with
    `ToolRegistrationOptions(validateInputSchema = false)`, which is now honoured.
  - New `McpServer.toolInputValidation: Map[String, ToolInputValidation]` (also
    `ToolManager.inputValidation(name)` / `inputValidationReport`) reports, per tool, whether
    enforcement is on and which declared keywords the validator skips. `McpServerCore` gains
    `toolInputValidation` with an empty default, so third-party implementations keep compiling.
  - `ToolManager` takes an optional constructor argument (`validateInput: Boolean = true`).
  - **What a client or server author can notice** — each of these was accepted before because the
    decoder was more lenient than the schema, and is now rejected because the schema says so:
    a string where the schema says `integer` / `number` (`"5"`), or any other JSON type mismatch;
    a call that omits a member listed in `required`, including an `Option` or defaulted parameter
    annotated `@Param(required = true)` (a parameter or input field with a Scala default is not in
    `required` otherwise, so omitting it is still accepted and the default is applied — see
    *Changed*, TJC-5117); arguments sent to a tool that
    takes none (its derived schema says `additionalProperties: false`); an explicit `null` for an
    `Option` parameter whose `@Param(schema = ...)` override does not admit `null`; any value a
    custom decoder accepts but the advertised schema does not describe (give the type a matching
    `McpSchema` / `McpInputCodec`); and every value under a hand-written `oneOf` whose
    alternatives overlap (`oneOf` means exactly one — add `required` to object alternatives).
    The message for a missing argument changes from `Missing required argument 'x'` to `Invalid
    arguments for tool '<tool>': missing required property 'x'`, and an out-of-enum value is
    reported as `... 'field' must be one of: a, b` instead of the decoder's text.
  - The router-level `SchemaValidator` / `ValidationMiddleware` seam is unchanged and still
    permissive by default; its documentation no longer describes it as the validation mechanism.
  - Docs: `docs/custom-types.md` § "What the server enforces", `SECURITY.md`, the Scaladoc of
    `@Param(schema)`, `McpSchema`, `McpInputCodec`, `McpTool.withSchema` and
    `ToolRegistrationOptions`.
- **BEHAVIOUR CHANGE — Host / Origin validation is on by default for loopback HTTP servers**
  (TJC-5087). A server whose `host` is a loopback bind address (`127.0.0.0/8`, `::1`, `localhost`
  — including the default `127.0.0.1`) now answers **403** to a request whose `Host` is not a
  loopback name, and to a request whose present `Origin` is not the server's own origin or listed
  in `allowedOrigins`, **without any setting**. Previously the guard existed only when
  `allowedHosts` / `allowedOrigins` was set, so a server started with default settings accepted
  any `Host` and `Origin`. Binding loopback keeps other machines out; it does not keep out a web
  page open in a browser on the same machine, and this guard is what does.
  - **What may break: a loopback listener behind a reverse proxy that forwards its own `Host`**
    (`Host: mcp.example.com` arriving at `127.0.0.1:8000`), or a browser front-end on another
    origin talking to a default-settings server. Those requests are now refused with
    `403 {"error":{"code":-32000,"message":"Host/Origin not allowed (DNS-rebinding protection)"}}`.
    Fix it one of two ways:
    - **preferred:** list what the proxy forwards —
      `McpServerSettings(allowedHosts = Some(Set("mcp.example.com")))`, plus
      `allowedOrigins = Some(Set("https://app.example.com"))` for a browser front-end on another
      origin. An explicit `allowedHosts` replaces the automatic names, so add `"localhost"` /
      `"127.0.0.1"` to it if local clients must keep working;
    - **or opt out:** `McpServerSettings(dnsRebindingProtection = false)` (new setting, default
      `true`) accepts every `Host` and `Origin`, as before. It is valid only with both
      allow-lists unset; `runHttp()` refuses the contradictory combination at startup.
  - Clients that reach the server as `localhost`, `127.0.0.1` or `[::1]` — MCP clients, `curl`,
    the conformance harness, an `ssh -L` or IDE port-forward — are unaffected: the automatic names
    are `localhost`, `127.0.0.1`, `[::1]` and the bound address itself, **on any port** (the port
    is not compared). A request with no `Host` and no `Origin` still passes. A host name that only
    resolves to loopback (an `/etc/hosts` alias) is not recognised as a loopback bind: list it.
  - `allowedHosts = None` therefore now means "automatic", not "off"; `Some(Set.empty)` reads the
    same. An explicit `allowedHosts` behaves exactly as before on every bind address.
    `allowedOrigins` on its own keeps its meaning (only the listed origins pass) and, on a loopback
    bind, the `Host` is now additionally held to the loopback names.
  - **A non-loopback bind is not guarded automatically** — the names clients use cannot be
    inferred from `0.0.0.0` or a LAN address — so `runHttp()` (and Bun's `startStatefulHttp()` /
    `startStatelessHttp()`) now logs a **WARN at startup** when `host` is not loopback and neither
    allow-list is set. The server still starts: a container behind an authenticating proxy binds
    `0.0.0.0` legitimately. Set `allowedHosts` / `allowedOrigins`, or `dnsRebindingProtection =
    false` to acknowledge it and silence the warning.
  - Identical on every HTTP backend (zio-http, the socket backend on the JVM and Scala Native,
    `Bun.serve`): the decision is the shared `HostGuard`, now resolved once per settings value
    instead of on every request.
  - The shipped `HttpServer` and `HttpServerJs` examples spell the loopback allow-list out, and the
    `HttpServerJs` comment that presented loopback binding as an alternative to `allowedHosts` is
    corrected. README, `docs/transports.md` and SECURITY.md now say that the two are separate
    protections.
- **The task store is bounded in bytes, not only in entries.** Affects servers with
  `tasks.enabled = true` and at least one tool whose task support is optional or required.
  - A finished task's store entry no longer references its fiber, so nothing of the request that
    created it (its `_meta`, `inputResponses`, allow-listed headers) stays reachable while the
    result waits to be collected. The store's TTL sweeper no longer carries the context of the
    request that happened to start it.
  - A request that becomes a task is measured and capped: new `TaskSettings.maxRequestBytes`
    (default 2 MiB). A larger one is refused with `-32602` before anything is started. While the
    task runs, that size is charged to its owner and pool.
  - A stored result is measured and capped: new `TaskSettings.maxResultBytes` (default 8 MiB). A
    task whose result (or failure) is larger ends `failed` and the oversized value is not kept.
  - New per-owner and per-pool budgets, `TaskSettings.maxBytesPerOwner` (default 16 MiB) and
    `TaskSettings.maxBytesTotal` (default 128 MiB per pool; there are two pools). A create that
    does not fit evicts stored results older than `minResultRetentionMs` in the same order as the
    stored-entry caps and is otherwise refused with `-32003`; a finishing task whose result does
    not fit evicts the same way and otherwise ends `failed` with its result discarded.
  - Sizes are estimated heap bytes (two per string character plus a fixed overhead per JSON node),
    so a document of many small values is charged several times its wire size.
  - A failed task's `statusMessage` keeps at most the first 1024 characters of the failure
    message.
- **A session's out-of-request channel is bounded.** Messages a server emits outside a request's
  own response stream — legacy `notifications/tasks/status`, and the log, progress and
  server-to-client request messages of a task body — used to be queued without limit, whether or
  not anything would ever read them. New `LimitSettings.maxOutboundMessages` (default 256):
  - a legacy streamable-HTTP session on the JVM buffers at most that many for its standalone GET
    stream and drops the oldest at the bound, so the emitting task is never blocked or interrupted
    by a client that does not read;
  - sessions with no reader for the channel — every Bun HTTP session, every 2026-07-28 HTTP
    request, the legacy stateless adapter — buffer nothing: such a message is discarded;
  - the stdio session buffers at most that many and applies back-pressure instead: an emitter
    waits for the stdout writer, so nothing is lost. After stdin reaches EOF nothing is buffered.
  - `Session.make` (unchanged signature; used by tests and embedders that drive a router
    directly) now builds a session whose `outbound` holds 256 messages and drops the oldest.
  - Consequences to plan for: a legacy JVM client whose GET stream falls more than
    `maxOutboundMessages` behind loses the oldest messages; a server-to-client request a task
    body issues after its POST was answered is not delivered on Bun or without a GET stream (it
    fails with its timeout, as before); task status is always available from `tasks/get`.
- **Inbound frames are bounded in array length, value count and number magnitude** (TJC-5087). Four
  new `LimitSettings` fields, enforced like the existing ones on every transport and platform — by
  the linear pre-scan of the raw text before the parser allocates anything, then again on the
  parsed tree — and answered with `-32700` (HTTP 400) before dispatch:
  - `maxArrayElements` (default `4096`): elements of any single JSON array. The array counterpart
    of `maxObjectFields`: a handler parameter that builds a `Set` from a client array is bounded
    to `maxArrayElements² / 2` comparisons per array. The default leaves room for 1536- and
    3072-number embedding vectors, at 16 times the per-object worst case; lower it when no tool
    takes long arrays.
  - `maxValues` (default `65536`): JSON values in one frame. The parsed tree is bounded by this
    figure rather than by a multiple of the body size, and the summed size of all arrays and
    objects in a frame is capped, so the hash-collision cost of a frame is at most
    `maxValues × max(maxObjectFields, maxArrayElements) / 2` comparisons whatever its size.
  - `maxNumberDigits` and `maxNumberExponent` (default `512` each; hard ceilings
    `LimitSettings.MaxSupportedNumberDigits` / `MaxSupportedNumberExponent`, 4096): a number
    literal outside them is refused without work proportional to its magnitude. The full `Long`
    range and every finite `Double` are inside the defaults.
- **Arbitrary-precision argument decoding is bounded by the request size.** The number bounds are
  applied again in `DefaultDecodeContext.decodeRaw`, in front of every argument decoder (typed
  contracts and annotated methods alike), so a `BigInt`, `java.math.BigInteger` or `BigDecimal`
  parameter never receives a number that expands to more than `maxNumberDigits +
  maxNumberExponent` decimal digits (1024 by default, at most 3402 bits) — also for values that
  did not arrive as a JSON number in a frame: in-process calls, prompt and resource-template
  arguments, and a number written as a JSON string, which is refused only when it decodes into a
  `BigDecimal` (`isError: true` on `tools/call`, an error reply on `prompts/get` and
  `resources/read`).
- JSON embedded in string arguments (`McpDecodeContext.parseJsonObject` / `parseJsonArray`) gets
  the same array, value-count and number bounds (`-32602`); `DefaultDecodeContext` takes them as
  four new constructor parameters with the same defaults.

  Upgrading: a frame with an array of more than 4096 elements, more than 65 536 values, or a number
  with more than 512 digits or an exponent beyond ±512 used to be parsed and is now answered
  `400` / `-32700` (`Parse error: a JSON array exceeds limits.maxArrayElements (4096)`, and
  likewise for `maxValues`, `maxNumberDigits`, `maxNumberExponent`). A server whose tools take
  longer arrays or bulk tables by design raises the bounds, e.g.
  `McpServerSettings(limits = LimitSettings(maxArrayElements = 16384, maxValues = 262144))`.
  `LimitSettings` and `DefaultDecodeContext` gain fields at the end with defaults: source
  compatible for named and positional construction (a pattern match that destructures
  `LimitSettings` positionally needs the new fields when it is recompiled), and binary compatible:
  the 1.0.x constructors, `apply` and `copy` are kept (see *Compatibility*).

### Added

- **`McpServerApp.completion`: a declarative server can answer `completion/complete`** (GH #115,
  D6.9). Override `def completion: Option[CompletionHandler[Any]]` on an `McpServerApp` to
  register the argument-completion provider; the default, `None`, registers nothing. Until now
  only `McpServer.completion(...)` could register one, and `McpServerApp.buildCore` is final, so a
  server written as an `McpServerApp` had to build its own `McpServerCoreFactory` to get one.
  - `completion` is now a method of the `McpServerCore` trait (it was on `McpServer` only), with a
    default that fails with an `UnsupportedOperationException` naming the implementation, like the
    Skills methods. `McpServer` implements it; its signature is unchanged.
  - `CompletionHandler` is exported from the root import.
  - An object that extends `McpServerApp` and already has a parameterless member named
    `completion` no longer compiles: rename the member. (A method that takes parameters, a tool
    for instance, is an overload and is unaffected.)
  - A class of your own that extends `McpServerCore` and already declares
    `completion(handler)` (a wrapper that forwards to an inner `McpServer`, for instance) no
    longer compiles either: add `override` to it.
- **Typed contracts: `Unit` input, enum and `List` / `Vector` results, Java enums** (GH #116,
  TJC-2362; C2.11, C2.12, C2.14). Type arguments that had no codec in 1.0.x now have one, on the
  JVM, Scala.js and Scala Native:
  - `McpTool[Unit, Out]` compiles: `given McpDecoder[Unit]` reads nothing. The derived schema is
    the empty object with `additionalProperties: false`, so a call that sends arguments is
    refused. `case class NoArgs()` keeps working.
  - A bare Scala 3 enum result (`McpTool[In, Color]`) is derived like an enum field of a result
    case class: the case name as a JSON string (`"RED"`); an enum with parameterized cases keeps
    zio-json's wrapper object. A `JsonEncoder` or `McpEncoder` you define for the enum wins. The
    instance is in the implicit scope of `McpEncoder` and is not part of
    `import com.tjclp.fastmcp.given`, so an instance in the enum's companion is preferred to it.
  - `List[A]` and `Vector[A]` results are a JSON array in one `TextContent`, for an `A` with a
    `JsonEncoder`, as `Seq[A]` already was. `List[Content]` is still passed through as content.
    A list of collections (`List[List[Int]]`) is still ambiguous: wrap it in a case class.
  - Java enums (`java.util.concurrent.TimeUnit`, your own) derive a string-enum schema of the
    constant names and a codec that reads and writes exactly those names: as an annotated
    parameter, inside `Option` / collections / maps, and as a field of a typed tool's `In` or
    `Out`. The names are listed in declaration order. Before, an annotated `TimeUnit` parameter
    stopped the compiler with `Maximal number of successive inlines exceeded` and a `TimeUnit`
    field had no decoder.
  - `McpEncoder` and `McpDecoder` carry `@implicitNotFound`: a missing instance is reported as
    `No McpEncoder[T] found: ...` with what derives automatically and the three remedies, in
    place of the compiler's generic text.
  - Not changed: `_ => None` for `Out = Option[T]` is still an ambiguous `Builder.apply` overload
    (write `Option.empty[T]`). The pure and the effectful overload both accept it, and no change
    that keeps their signatures removes the ambiguity.
- **`McpContext` is injected by type, on `@Tool` and `@Prompt`** (GH #116, GH #119, TJC-2362;
  D1.32, D1.33, C2.15). An annotated method receives the request context through the parameter
  whose type is `McpContext`, whatever its name and position; `ctx: McpContext` keeps working.
  - `@Tool`: in 1.0.x only a parameter named exactly `ctx` was recognised, and any other name
    failed to compile with `Cannot derive an MCP JSON Schema for ...McpContext`.
  - `@Prompt`: the context is now injected (the prompt is registered through
    `promptContextual`). In 1.0.x a `ctx: McpContext` parameter compiled, was advertised as a
    required prompt argument, and no `prompts/get` could satisfy it.
  - `@Resource`: a `McpContext` parameter is a compile-time error that says the context is
    available on `@Tool` and `@Prompt` only. Before, a template reported that its URI parameters
    did not match and a static resource that it must not have parameters.
  - Two `McpContext` parameters on one method are a compile-time error.
- **`McpServerSettings.sseRetryInterval: Option[java.time.Duration]`** (GH #121): the SSE `retry`
  field on the legacy HTTP adapter (protocol versions before 2026-07-28), the time a client should
  wait before it reconnects after a stream ends. Unset by default, and then nothing changes on the
  wire. When set, every `text/event-stream` body the adapter writes begins with the line
  `retry: <milliseconds>`: the standalone GET stream and a streamed POST reply open with an event
  that is only that line, written before the first message and before any heartbeat, and a
  fixed-length POST reply carries it as the first line of its one event. It is written the same
  way on zio-http, the socket backend (JVM and Scala Native) and Bun; Bun serves no GET stream, so
  there it reaches POST replies only. It is never sent on a 2026-07-28 reply, in legacy stateless mode
  (JSON replies) or over stdio. A negative interval is refused at construction. Reference:
  [docs/transports.md](docs/transports.md#sse-retry-sseretryinterval).
  - This is the `retry` half of SEP-1699 only. The server still sends no event ids and no priming
    event, and does not resume a stream from `Last-Event-ID`: a client reads an event id on a POST
    stream as a promise that the reply can be fetched again over GET, and a request whose
    connection breaks is stopped here, not kept. SSE resumability was removed from MCP in
    2026-07-28. The conformance harness's unscored `server-sse-polling` scenario (2025-11-25
    only) therefore reports `server-sse-retry-field` as passed for a server that sets the option
    and keeps its priming-event recommendation as a warning; `ConformanceServer` does not set the
    option and registers no `test_reconnection` tool.
  - The new field is the last one of `McpServerSettings`; the 1.0.x constructors, `apply` and
    `copy` forwarders give it its default or keep it, as for the other 1.1.0 fields.
- **`McpServerSettings.stdioDrainTimeout`** (GH #113, TJC-2359): how long a stdio server waits at
  end of stdin for the replies to frames it has already read, before it interrupts what is still
  running. Default five seconds; zero interrupts without waiting; a negative value is refused when
  the settings are built. Ignored by the HTTP transports. See *Fixed*, "One stdio lifecycle".
- **Plain HTTP routes next to the MCP endpoint: `McpServerSettings.httpRoutes`** (GH #120,
  TJC-5434). A server can answer `GET /health`-style requests from its MCP listener, on the JVM
  (zio-http and the socket backend), Bun and Scala Native:
  `httpRoutes = List(HttpRoute.get("/health")(_ => ZIO.succeed(HttpRouteResponse.text("ok"))))`.
  Before, every path but the endpoint was 404 and a probe needed a reverse proxy or a second
  listener.
  - New, all in the root import: `HttpRoute.get(path)(handler)` with
    `handler: HttpRouteRequest => UIO[HttpRouteResponse]`; `HttpRouteRequest` (`path`,
    `method`, `header(name)`); `HttpRouteResponse.text` / `.json` / `apply(status, body, contentType)` and
    `.withHeader`.
  - A route is a `GET` on an exact path (the query string is not part of it). A `HEAD` on it runs
    the same handler and gets its status and headers, the `Content-Length` of the `GET`, and no
    body, on every backend; `HttpRouteRequest.method` tells the two apart. Another method on that
    path is 405 with `Allow: GET, HEAD`.
  - A route can never be the MCP endpoint: `runHttp()` fails at startup for a route on
    `httpEndpoint`, a path listed twice, one without a leading `/` and one no request can name.
    Nothing about the endpoint changes, and no request can select a handler that was not listed.
  - The Host/Origin guard applies to routes as to the endpoint (403 before the handler runs), so a
    probe must send a `Host` the guard admits. The endpoint's other gates (`Content-Type`,
    `Accept`, protocol headers, sessions, `limits`) do not apply, and nothing authenticates a
    route.
  - The request body is never read or handed to the handler. A handler that dies is answered with
    the fixed 500; a reply with a line break in a header or a status that cannot carry a body is
    refused where it is built.
  - Empty by default: without routes every reply is what it was. There is still no CORS handling
    on the MCP endpoint. Reference: `docs/transports.md` § "Other routes on the listener".
- **Tasks wait for input: `input_required`** (TJC-2366, TJC-2367). A tool that asks its client
  for input from inside a 2026-07-28 task (`McpContext.elicit`, `createMessage`, `listRoots`,
  `sendRequest`) now puts the task in `input_required`. `tasks/get` returns the outstanding
  `inputRequests`; `tasks/update` delivers `inputResponses` and is acknowledged with an empty
  result. A subset of the keys is accepted and leaves the task waiting on the rest; keys that are
  not outstanding are ignored. When nothing is outstanding the task runs the tool again with every
  response gathered so far, as a client MRTR retry would, and it may ask again later. Before, such
  a task ended `completed` with an `input_required` result that no request could answer.
  - No new public API: the tool is written as it is for MRTR, and must be safe to replay.
  - Input requests and responses are charged to the task: with its request they stay within
    `TaskSettings.maxRequestBytes` and the owner and pool byte budgets. A waiting task is a running
    task for the caps and the TTL.
  - A key is asked once per task; a tool that asks again for a key it was given fails the task.
  - Legacy (2025-11-25) sessions are unchanged. Reference: `docs/tasks.md` § "Waiting for input".
- **Input over MRTR first, then a task: `McpTool.withDeferredTask` and
  `McpContext.continueAsTask`** (TJC-2367). SEP-2663 ("Composition with Multi Round-Trip
  Requests") lets one `tools/call` answer with `input_required` results on the request itself and
  only then with a task handle, and says a server SHOULD resolve the MRTR exchanges before it
  creates the task. A tool that may be a task became one before its handler ran, so it could only
  ask from inside the task.
  - `withDeferredTask` on a typed contract (`McpTool`, `McpTool.WithEnv`) starts every call as an
    ordinary request. What the handler asks is asked with an `input_required` result, and no task
    is created, stored or counted.
  - `continueAsTask: IO[McpError, Boolean]` on `McpContext` is the hand-off: the client gets
    `resultType: "task"` as the reply, and what follows the call runs in the task. It returns
    `true` when the handler runs as a task, `false` when the call stays a request (task support
    `forbidden`, tasks off, an `optional` tool and a client without the extension).
  - The hand-off is a replay, as an MRTR retry is: the task runs the handler again with the
    request's `inputResponses`, so what precedes `continueAsTask` must be safe to repeat.
  - Nothing changes for a tool that does not call `withDeferredTask`, for the annotation path
    (`@Tool` cannot defer), or for 2025-11-25 sessions.
  - Only `McpServer` can register a deferred tool. On another `McpServerCore` (one built by a
    custom `McpServerCoreFactory`) the registration fails with an `UnsupportedOperationException`
    naming the tool.
  - The conformance scenario `tasks-mrtr-composition` passes with it (fixture
    `test_tool_with_task`), on the JVM, Bun and Scala Native. Reference: `docs/tasks.md` §
    "Input first, then a task".

- **Allow-listed HTTP request headers on `McpContext`** (#130): `McpServerSettings.contextHeaders:
  Set[String]` (default empty) names the request headers a handler may read through
  `McpContext.header(name)` and `McpContext.headers` (lower-cased names, listed entries only).
  Meant for an identity that an authenticating proxy forwards — a user id, an email, a forwarded
  access token — so a tool can record who made a call and act as that user downstream.
  - Names compare case-insensitively on the allow-list, on the wire and in the accessor. Nothing is
    exposed unless listed.
  - Read **per request**: a header that changes between two calls of one legacy session is seen
    with its new value, and a 2026-07-28 request (which has no session) sees its own. A task keeps
    the headers of the request that created it, not of the requests that poll it.
  - A header sent more than once is seen as its `", "`-joined value on every backend, so a value a
    client sent and a proxy appended to is never mistaken for the proxy's.
  - Identical on the JVM (zio-http and the socket backend), Bun and Scala Native; always empty on
    stdio. The library never logs the values.
  - An entry that is not an HTTP header name (a typo such as a trailing colon) fails `runHttp()`
    at startup on every backend.
  - Listing a name is the server author's statement that the proxy sets or strips it — a client
    that reaches the server directly can send any header. See SECURITY.md.
- **`McpContext.protocolSessionId: Option[String]`** (#130): `Some` only for a durable legacy
  streamable-HTTP session (the `Mcp-Session-Id` value); `None` for a 2026-07-28 request, legacy
  stateless mode and stdio. `sessionId` is unchanged and keeps returning a stand-in for those
  (`request-…`, `stateless`, `stdio`), so "is there a protocol session?" no longer needs
  pattern-matching the id.

- **Streamable HTTP on Scala Native, and a netty-free HTTP backend on the JVM** (TJC-2223, #81):
  a small HTTP/1.1 + SSE server over `java.net.ServerSocket` (`fast-mcp-scala/jvm-native/`, compiled
  by both the JVM and Scala Native modules) backs `McpServerApp[Http]` / `runHttp()` on Scala Native
  (`NativeHttpBackend`, the platform default — zio-http has no Native artifacts) and ships on the
  JVM as the opt-in `JvmSocketHttpBackend`. It renders the same shared `StreamableHttpHandler` as
  the zio-http backend, so the header gates, body and session caps, the legacy adapter and the
  2026-07-28 stateless path behave identically; it is held to the JVM's EMPTY conformance baseline
  through the new `scripts/conformance.sh scala-native` lane (both modes, on every PR).
  - One thread per connection (ZIO's blocking executor) with plain blocking I/O; the handler runs
    through `Runtime.unsafe.runOrFork`, and a ready reply leaves as a single write. Keep-alive,
    `Content-Length` and chunked request bodies, `Expect: 100-continue`, HTTP/1.0 clients, chunked
    SSE, a once-a-second liveness probe on quiet streams; 8 KiB head cap (431),
    `maxRequestBodyBytes` on the wire (413), 256 concurrent connections by default
    (`JvmSocketHttpBackend.withSettings(maxConnections = n)` / `NativeHttpBackend.withSettings(...)`; the backend class has no public constructor); plaintext only. Because the connection
    cap is a hard ceiling, three timeouts stop a client holding a slot without progress: idle
    (60 s), whole-request read (60 s, 408) and blocked write (30 s, enforced by a once-a-second
    sweep since blocking sockets have no write timeout).
  - JVM opt-in: `import com.tjclp.fastmcp.server.transport.JvmSocketHttpBackend.httpInstance` next
    to the root import (a named import; a differently-named top-level given silently loses to the
    root import inside an object), or `server.runHttp()(using JvmSocketHttpBackend)`.
  - **Experimental on Scala Native, and gated as such.** `NativeHttpBackend` is marked
    `@experimental`: `McpServerApp[Http]` / `runHttp()` on Scala Native compile only with the
    `-experimental` compiler flag (or from an `@experimental` definition); stdio programs are
    unaffected and the library itself is still not compiled with the flag. The reason is a Scala
    Native 0.5.12 runtime defect — its large-object allocator can abort the process when several
    threads allocate 8 KiB or more at once (scala-native#4916, fixed upstream, not yet released).
    The request path stays below that size, but concurrent requests or replies of 8 KiB and up
    reach it. On 0.5.12 resident memory also grows slowly under sustained load (roughly 10 to 30
    bytes per request, not reclaimed). Both are fixed on Scala Native's main branch: the same server
    built against nightly `0.5.13-20261107` survived the large-payload stress and held flat memory
    — see docs/transports.md "The socket backend". Request fibers are not listed in `Fiber.roots`
    on this platform.
- **Skills extension (`io.modelcontextprotocol/skills`, SEP-2640)** as a native part of the shared
  core on JVM, Scala.js/Bun and Scala Native, over stdio and (where available) HTTP, in both the
  2026-07-28 stateless path and the initialize/session adapter. Implements the stable extension page
  (`ext-skills` commit `167da6c0`, blob `824c66ba`, re-verified 2026-10-10) including the optional
  `resources/directory/read`: `skills/list` (paginated, `resultType: "complete"`, `ttlMs`,
  `cacheScope` on 2026-07-28), `skills/get` (`{skill}`, unlisted skills resolve, unknown → `-32602`),
  `resources/directory/read` (direct children, `inode/directory`, unknown/file → `-32602`), skill
  files served through ordinary `resources/read` / `resources/list`, and the capability declared
  inline (`{"directoryRead": true}` or `{}`) alongside `resources`.
  - Authoring: `McpSkill.fromMarkdown` / `parse` (+ byte forms), `SkillFile.text` / `binary`, empty
    directories, `unlisted`, `nestedSkill`; `McpServerApp.skills` / `skillProviders`;
    `McpServerCore.skill` / `skills` / `removeSkills` / `skillProvider` (atomic publish/replace/remove,
    conflicts with static resources and templates refused both ways).
  - `SkillProvider[R]` for generated / remote / authorization-scoped catalogs (`resources: "dynamic"`
    supported); `SkillSettings` (`enabled`, `directoryRead`, page sizes, `ttlMs`/`cacheScope`,
    per-skill limits defaulting to the spec's 512 entries / 16 MiB).
  - `SkillUri`: one literal URI policy (no percent-decoding, segment-aware containment,
    filesystem-style relative resolution, lowercase authority); strict-UTF-8 `SKILL.md` reader with
    YAML → verbatim JSON frontmatter (duplicate keys, anchors, aliases, tags and bombs rejected).
  - Host-side helpers `SkillVerifier`, `HeldEntry`, `SkillIdentity`, `VerificationOutcome`.
  - JVM-only `SkillDirectoryLoader` (regular files only, symlinks/special files refused, bounded
    reads, explicit selection policy).
  - `TransportBackend.sha256` (default: portable FIPS 180-4 `core.skills.Sha256`, pinned to the NIST
    vectors on every platform; the JVM overrides with `MessageDigest`).
  - Examples `SkillsServer` (shared), `SkillsHttpServer` and `SkillDirectoryServer` (JVM); docs
    `docs/skills.md` and `docs/skills-conformance.md`.
- New production dependency `org.virtuslab::scala-yaml:0.3.3` (JVM, Scala.js, Scala Native) for
  `SKILL.md` frontmatter, driven at the event level (see `DEPENDENCY_POLICY.md` rationale in
  `docs/skills-conformance.md`).
- **Sealed-trait hierarchies as arguments** (GH #119, C2.24). A sealed trait or sealed abstract
  class is derived as a tool argument on both registration paths and on all three platforms: as
  a field of a typed tool's `In` (it used to stop with `No given instance of type
  zio.json.JsonDecoder[Shape]`), as an `@Tool` parameter whose cases have enum or case-class
  fields, and inside `Option`, a collection or a `Map[String, V]`. No `McpInputCodec` is needed.
  - The wire shape is zio-json's, and the derived schema describes it:
    `{"Circle": {"radius": 1.5}}`, a `oneOf` of single-key wrapper objects, with `{}` as the
    payload of a case object. A hierarchy of case objects only is the case name as a string
    (`"Fast"`), a string `enum` in the schema. A sealed trait nested in another contributes its
    cases and no level of its own.
  - `@jsonDiscriminator("type")` and `@jsonHintNames(SnakeCase)` on the hierarchy and
    `@jsonHint("name")` on a case are read by the schema derivation as they are by the codec:
    `{"type": "Circle", "radius": 1.5}` is then what is advertised and enforced. The names may
    be string literals or `final val` constants. A `@jsonHintNames(CustomCase(f))` function
    cannot be applied when the schema is derived and is a compile-time error that names
    `@jsonHint` and `McpInputCodec`.
  - A given `JsonCodecConfiguration` does not reach the derived input decoder (as for case
    classes: it is derived with zio-json's defaults), and the input schema describes exactly
    that. It does reach the derived result encoder, so `.withOutputSchema` on a result with a
    sealed-hierarchy field is a compile-time error while a configuration other than zio-json's
    default is in scope where the tool is declared, unless you define the `JsonEncoder` (and
    `McpSchema`) of the hierarchy yourself: its settings are not known when the schema is
    derived.
  - A codec you define for the hierarchy wins, as for every other type, and the derivation does
    not look inside a hierarchy or a case class that has one: a case with a field no codec can
    be derived for is fine behind a hand-written `JsonDecoder[Shape]`. Give the type an
    `McpSchema` or make the instance an `McpInputCodec` when its shape differs from the one
    above.
  - Fields of a result case class may be sealed hierarchies too (`McpTool[In, Out]`, with or
    without `.withOutputSchema`); a bare sealed trait as `Out` still needs a `JsonEncoder`.
  - Still not derived, with a compile-time error that names the remedy: a recursive hierarchy, a
    generic one (`sealed trait Box[T]`), a Scala 3 enum with parameterized cases, and a sealed
    trait as the `In` of a typed tool itself (MCP `arguments` is always an object). `@Param` on a
    field of a case is not carried into the schema.


### Changed

- **An annotated `@Tool` method's result is encoded through the encoder you defined for its
  type** (GH #119, C2.9). In 1.0.x only a typed contract (`McpTool`) used `McpEncoder`; an
  annotated method that returned anything but a `String`, a `Content`, a `List[Content]` or an
  `Array[Byte]` sent the value's `toString`, whatever instances existed.
  - A result type with a `given zio.json.JsonEncoder[T]` of yours (`derives JsonEncoder` and
    `derives JsonCodec` included) is now sent as JSON text, as `McpTool[In, T]` sends it, also
    inside `List`, `Vector`, `Seq`, `Set`, `Option` and `Map[String, T]`. A result type with a
    `given McpEncoder[T]`, in scope where `scanAnnotations` is called or in the companion of
    `T` (not a `private` or `protected` one), is the content that encoder builds. The same holds for `ZIO[R, E, T]`, `Try[T]` and
    `Either[Throwable, T]`.
  - **This changes what such a server sends.** A method that returns `Item(1, "x")`, where
    `Item derives JsonCodec`, sent the text `Item(1,x)` in 1.0.x and sends `{"a":1,"b":"x"}`
    in 1.1.0. Return `item.toString` to keep the old text.
  - Every other result is sent exactly as before, including the types for which only the
    library could derive an encoder: a case class without a `JsonEncoder` is still `Item(1,x)`,
    `Option[String]` is `Some(1)`, `List[String]` is `List(1, b)`, `Unit` is `()`. Return a
    `String` / `Content`, define a `JsonEncoder`, or use a typed `McpTool` for those. There is
    still no `structuredContent` and no `outputSchema` on the annotation path.
  - A result type that nothing can encode now gets a compile-time **warning** where the method
    is registered: a plain class or a sealed trait without a `JsonEncoder`, or a container whose
    element is one (`List[Handle]`, `Option[Handle]`, `Map[String, Handle]`). It says that the
    value is sent as its `toString` text and names the remedies. A build with `-Werror` has to
    act on it: define the encoder, return a `String`, or silence it with
    `-Wconf:msg=has no McpEncoder:s`. Not warned about: a declared result type of `Any` or
    `AnyRef`; every type the library could encode by itself (a case class, `Option[String]`,
    `Unit`, an enum); and a container of those (`List[Item]`, `Option[Item]`,
    `Map[String, Item]` for a case class `Item` without a `JsonEncoder`), which is sent as its
    `toString` like the bare `Item` is.
- **`tools/list` sends each tool with the fields of the client's protocol revision** (GH #120,
  D3.17). Every session used to get every field, so a 2024-11-05 client was sent `annotations`
  (a 2025-03-26 field), `title` and `outputSchema` (2025-06-18) and `execution` (2025-11-25). Now
  a field is sent from the revision that introduced it: `annotations` from 2025-03-26; `title`,
  `outputSchema` and `_meta` from 2025-06-18; `icons` from 2025-11-25; `execution` on 2025-11-25
  only (2026-07-28 removed it, as before). `name`, `description` and `inputSchema` go to everyone.
  - The revision is the one `initialize` negotiated on a legacy session and 2026-07-28 on a
    modern request. Replies to 2025-11-25 and 2026-07-28 clients are unchanged.
  - A 2025-03-26 client keeps the display title as `annotations.title`.
  - Only the list entry is projected. `tools/call` is unchanged: a tool with an `outputSchema`
    still returns `structuredContent` to an older client.
  - The legacy stateless adapter (`stateless = true`) has no `initialize`: there the revision is
    the one the request's `MCP-Protocol-Version` header names, and 2025-03-26 for a request
    without the header, as the specification says to assume. Such a header-less request used to
    get every field and now gets `annotations` but not `title` or `outputSchema`; a client that
    wants them sends the header.
  - New: `WireMapping.toolForVersion(tool, version)`. Reference: `docs/spec-coverage.md` §
    "Fields by revision on `tools/list`".
- **BEHAVIOUR CHANGE — `tasks/cancel` no longer waits for a body that does not stop** (GH #115,
  D6.14 / C3.3). Affects servers with `TaskSettings(enabled = true)` whose task tools have a
  synchronous body: a plain method on the annotation path, a typed-contract handler that returns
  a plain value, `ZIO.attempt { ... }`. Such a body sees an interrupt only when it returns, and
  until now the reply to `tasks/cancel` waited with it: cancelling an 8 s `Thread.sleep` took 8 s.
  - New setting **`TaskSettings.cancelGraceMs`** (default `1000`): how long the cancel waits for
    the body after interrupting it. A body that stops inside the grace is reported as it really
    ended, as before. Otherwise the task is recorded `cancelled` when the grace has passed, the
    cancel is answered, a parked legacy `tasks/result` gets `-32602` (`Task <id> was cancelled`),
    and a legacy session gets its `notifications/tasks/status`.
  - **The body is not stopped.** It runs until it returns, and what it returns or throws then is
    dropped: the task stays `cancelled` and nothing more is sent. The entry holds neither the
    fiber nor the request, but the body keeps its place under `maxConcurrentPerSession` and
    `maxConcurrentTotal` until it returns, so cancelling synchronous tasks in turn cannot stack
    up running bodies beyond the caps. The same now holds for a synchronous body whose task is
    removed by its TTL or with its session; in 1.0.x those ran uncounted. Write long tools as effects that can be interrupted
    (`ZIO.sleep`, streams, `ZIO.attemptBlockingInterrupt` on the JVM). The library does not lift
    bodies with `attemptBlockingInterrupt` itself: that is JVM thread interruption, unsafe for
    arbitrary code and absent on Scala.js and Scala Native.
  - Tools written as ZIO effects are unaffected: they were and are cancelled within milliseconds.
  - To keep the old reply timing, set `cancelGraceMs` above the longest body; `0` never waits.
  - The legacy status notification of a task is now always sent on the session's out-of-request
    channel, never on the reply stream of the request that happened to trigger it.
  - `TaskSettings` gains the field at the end; the 11-field 1.0.x forwarders give it its default
    (`copy` keeps it). Reference: `docs/tasks.md` § "Cancelling a task".
- **A `params.task.ttl` of zero or less is refused** (GH #115, D6.20). A 2025-11-25
  task-augmented `tools/call` with `"task": {"ttl": 0}` or a negative `ttl` is answered `-32602`
  (`params.task.ttl must be greater than 0 (milliseconds), got 0`) and creates nothing. It used to
  be accepted: the reply showed `ttl: 0` and `status: working`, and the TTL sweeper removed the
  task within a second, so the client held a handle that answered `Unknown task`. Refusing was
  chosen over raising the value to a minimum: the revision lets a server shorten a requested
  lifetime, which is what the `maxTtlMs` clamp does, but a server that turns "no lifetime" into
  one of its own choosing hides a client bug. A positive `ttl`, an absent one and `null` behave
  as before. `TaskManager.create` fails with the new `TaskTtlNotPositive` for direct callers.
- **A typed contract's decode failure names the argument, not the tool** (GH #115, D6.23). A
  typed contract decodes the whole `arguments` object as one value, and a failure inside it was
  reported under the tool's name: `Failed to decode parameter 'report' from JSON: .id(Invalid job
  id 'nope'). Value: {"id":"nope"}`. It now reads `Failed to decode parameter 'id' from JSON:
  (Invalid job id 'nope'). Value: "nope"`, the text the annotation path gives for a parameter of
  that name. A failure deeper in an argument keeps the rest of the path (`parameter 'window' from
  JSON: .job(...)`). The same applies to typed prompts and resource templates. Only the message
  text changes: it is still an `isError` tool result, a custom `McpDecoder`'s own exceptions pass
  through as they are, and a failure about the arguments as a whole keeps its message. Since
  1.1.0 validates arguments against the `inputSchema` first, the decoder is reached mostly by
  what the schema cannot express: a custom decoder's own check, a `pattern` or a `format`.
- **A tuple has one wire shape on input: the object `{"_1": ..., "_2": ...}`** (GH #116,
  TJC-2362; C2.13). The derived schema always described a tuple that way, and a bare tuple
  parameter decoded it, but a tuple inside `Option`, a collection, a map or a case-class field was
  decoded by zio-json's tuple decoder, which reads a JSON array. With input validation on (the
  1.1.0 default) such an argument could not be sent at all: the array is refused by the schema and
  the object by the decoder. The derived decoders now read the object everywhere, on the
  annotation path and for the fields of a typed tool's `In`.
  - What can be noticed: with validation off, a call that sent `[1, "x"]` for a nested tuple was
    decoded in 1.0.x and is now refused; send the object the schema advertises.
  - A `JsonDecoder` you define for the tuple type, or for the case class that contains it
    (`derives JsonDecoder` included), is used as written and keeps zio-json's array shape. Results
    are unchanged: a tuple in an `Out` is still written as a JSON array.
  - The same holds for a tuple inside a collection SUBTYPE that zio-json has a decoder for
    (`IndexedSeq[(A, B)]`, `SortedSet[(A, B)]`): the tuple is read as the object its schema
    advertises.
- **`@Param(schema = ...)` keeps the `description` and `examples` of its `@Param`** (GH #116,
  TJC-2362; C2.19). The fragment still replaces the derived property, but the description and the
  examples written next to it are now added to the fragment where it does not state its own; what
  the fragment says wins, and an empty description adds nothing. Before, both were dropped from
  the advertised schema, so `@Param(description = "Sort order", schema = Some("""{"type":
  "string", "enum": [...]}"""))` was advertised without a description. What changes on the wire:
  such a property gains `description` and `examples` in `tools/list`. The merge is done by the
  library when the tool is registered, so a server compiled against 1.0.x gets it without a
  recompile. Validation is unaffected (both keywords are annotations).
- **A malformed `@Param(schema = ...)` literal is a compile-time error** (GH #116, TJC-2362;
  C2.21): `@Param(schema) is not valid JSON: ...`, or `@Param(schema) must be a JSON Schema ...`
  for JSON that is not an object (or `true` / `false`), reported at the argument, on `@Tool`
  parameters and on the fields of a typed tool's `In`. Before, such a literal compiled, was
  dropped without a word, and the derived property was advertised (and enforced) in its place.
  Code that compiled only because the mistake went unnoticed now has to be corrected. A server
  compiled against 1.0.x with such a literal keeps starting as it did.
- **A Scaladoc comment used as a description is cleaned up** (GH #116, TJC-2362; C2.20). When
  `@Tool`, `@Prompt` or `@Resource` has no `description`, the method's Scaladoc is the fallback.
  The whole raw comment used to go on the wire, `/**`, `*/` and the leading asterisks included.
  Now it is the first paragraph as one line: the markers are removed, and the text stops at the
  first blank line, `@tag` or code block. A comment with no text gives no description. Inline
  markup (`[[links]]`, backticks) is left as written.
- **An invalid `@Resource` URI template is a compile-time error** (GH #116, TJC-2362; D1.27).
  Adjacent placeholders (`x://{a}{b}`), a repeated placeholder name, unbalanced or nested braces
  and a `/` inside a placeholder are reported at the method: `@Resource method 'r' has an invalid
  URI template: template 'x://{a}{b}' has adjacent placeholders before '{b}' ...`. Before, such a
  template compiled and the server failed when it started. Registration at run time (a typed
  `McpTemplateResource`, `server.resourceTemplate(...)`) still fails then, and the error message
  now carries the reason: `Failed to register resource template '<pattern>': <reason>` (it was
  only in the cause). Where that failure is printed is unchanged, and now tested and documented:
  `McpServerApp[Stdio]` reports it on stderr and writes nothing to stdout; a plain
  `ZIOAppDefault` that fails before it reaches `runStdio()` is reported by ZIO itself, on
  stdout, unless it installs `StdioLogging.bootstrap` (`docs/transports.md`, "stdout is the
  wire").
- **Typed tools: argument decode errors name the tool as a tool, and a missing argument reads as
  on the annotation path** (GH #116, TJC-2362; C2.18, D1.13). Only the text of an `isError`
  result changes, and only for calls that reach the decoder: with input validation on (the
  default) a missing or mistyped argument is refused by the schema check first, with the message
  both paths already share (`Invalid arguments for tool '<tool>': missing required property
  '<name>'`).
  - A missing top-level argument of a typed tool is `Missing required argument '<name>'`, the
    message of an annotated tool. Before: `Failed to decode parameter '<tool>' from JSON:
    .<name>(missing). Value: {}`.
  - Any other decode failure names the argument it is about, as an annotated tool does:
    `Failed to decode parameter '<argument>' from JSON: ...` (#115, D6.23). One that is about the
    arguments as a whole is `Failed to decode the arguments of tool '<tool>': ...`, and a number
    outside the input limits is `Arguments of tool '<tool>' rejected: ...`. Before, all three
    called the tool a parameter (`... parameter '<tool>' ...`).
  - A missing argument is still an `isError` tool result, not a JSON-RPC `-32602`, although the
    1.0.0 notes had planned the latter. The 2026-07-28 specification (*Tools*, *Error Handling*)
    keeps protocol errors for unknown tools and malformed requests and lists input validation
    errors under tool execution errors, reported with `isError: true`.
- **Clearer compile-time diagnostics on the annotation path** (GH #116, TJC-2362; C2.18). Texts
  only; nothing that compiled stops compiling.
  - Errors about one annotated method are reported at that method (when it is compiled in the
    same run), not at the object that is scanned: the environment mismatch, `required = false`
    without an `Option` or default, `@Tool(taskSupport)`, the `@Resource` parameter checks.
  - Environment mismatch: on a server without an environment the remedy reads
    `McpServer.typed[Ref[Int]]`, not `McpServer.typed[scala.Any & zio.Ref[scala.Int]]`.
  - A parameter type no schema can be derived for (a recursive case class, an arbitrary class, a
    map with non-string keys) is pointed at `McpInputCodec` only. `McpSchema` and
    `McpTool.withSchema` were offered too, but neither helps an annotated parameter, which also
    needs a decoder. Typed contracts keep all three remedies.
  - `@Resource(uri = someVal)` says that the URI must be a string literal or a `final val`
    constant (it said the annotation "must have a 'uri' parameter"). A `final val` is accepted.
  - `@Tool(taskSupport = Some("..."))` with an unknown value names the method.
  - `@Param(required = false)` on a repeated parameter (`parts: String*`) says that such a
    parameter cannot be optional and what to write instead; the message used to print the
    compiler's internal `@scala.annotation.internal.Repeated`. On a field of a typed tool's `In`
    the message now ends with the same remedy as on a method parameter.
- **`java.time.DayOfWeek` and `java.time.Month` advertise `enum`** (GH #116, TJC-2362; C2.14):
  `{"type":"string","enum":["MONDAY", ...]}` in place of `{"type":"string"}`. zio-json's decoders
  for the two also accept other letter cases (`"monday"`); with input validation on, only the
  listed spelling is accepted now.

- **HTTP refusals are the same on every backend** (GH #114, TJC-2360). zio-http, the socket
  backend and Bun disagreed on a handful of requests that are refused either way; they now take
  the same decisions from the shared `HttpRequestGuards`. Requests that were served before are
  served as before, with two exceptions marked *(was served)* below. Reference: "The endpoint:
  path and methods" and "Request requirements and error mapping" in `docs/transports.md`.
  - **GET or DELETE without `Mcp-Session-Id`: 400**, `-32000`, `mcp-session-id header is
    required`. Before: 405 with an empty body (zio-http, socket) or a text body (Bun DELETE). The
    2025-11-25 spec asks for 400 here; an unknown id is still 404. On Bun a GET stays 405: it has
    no standalone stream.
  - **An empty `Mcp-Session-Id` header counts as absent** on every backend: 400 for a GET, a
    DELETE and any POST but `initialize`. Before, zio-http and the socket backend looked the empty
    id up and answered 404 `Session not found: `; Bun already answered 400. An `initialize`
    carrying an empty header now opens a session *(was 404 on the JVM backends)*. A session id
    sent in two header lines is read as one joined value and is 404 everywhere (the JVM backends
    used the first line).
  - **The endpoint path is matched exactly.** `/mcp/` is **404** on zio-http and the socket
    backend, as it always was on Bun *(was served on the JVM backends)*. The query string is
    ignored everywhere (`/mcp?x=1` is the endpoint). zio-http still normalises the request target
    before the match (`/%6dcp`, `//mcp`, `/./mcp` reach the endpoint there); the socket backend
    compares it as written.
  - **Other methods are 405, after the Host/Origin guard.** `PUT`, `PATCH`, `OPTIONS`, `HEAD`,
    `TRACE` on the endpoint: zio-http answered **404** and never ran the guard; it now answers 403
    for a refused `Host`/`Origin` and otherwise **405**. All backends send an `Allow` header naming
    what the endpoint serves in its mode (`POST, GET, DELETE`; `POST, DELETE` on Bun; `POST` with
    `stateless = true`; without `DELETE` under `disallowDelete`) and a JSON-RPC `-32000` body that
    names the method; a `HEAD` gets headers only. Before, the 405 bodies were empty (zio-http,
    socket), `text/plain` (`Method Not Allowed`, Bun) or said `No standalone GET stream; …` for a
    PUT (Bun), and only the socket backend sent `Allow`, for these methods alone.
  - **A GET or DELETE with a refused `Host`/`Origin` on the stateless adapter: 403.** Before: 405
    on zio-http and the socket backend, which skipped the guard there; Bun already answered 403.
  - **A GET or DELETE declaring `MCP-Protocol-Version: 2026-07-28`** is still 405, now with
    `Allow: POST` and a body saying that revision does not use the method.
  - **`Accept` is parsed, not searched** (RFC 9110 §12.5.1): whole media ranges, `type/*` and
    `*/*`, the most specific matching range decides, and `q=0` means not acceptable. `Accept:
    */*;q=0`, `application/json;q=0, text/event-stream` and a look-alike such as
    `application/json-patch+json` are now **406** *(were served)*. `application/*, text/*` is
    accepted on a 2026-07-28 POST, which used to honour only `*/*`.
  - **A 2026-07-28 POST has one 406**: `-32020`, `Accept must include application/json and
    text/event-stream`, whether the header is absent or allows only one of the two types. Before,
    an absent header gave that reply while `Accept: application/json` alone gave `-32000` `Accept
    must allow text/event-stream` from the legacy gate. The reply is now sent before the body is
    read, so its `id` is `null`. Legacy POSTs keep `-32000` and their two messages.
  - **`-32022` lists every supported version.** `data.supported` of an unsupported-version error
    is the list `server/discover` advertises (`2026-07-28` and the five legacy revisions), on HTTP
    and stdio, for requests and notifications. Before: `["2026-07-28"]`, which told a legacy
    client that mis-sent the header that the server was 2026-07-28 only. One case keeps the short
    list: a legacy version written in the 2026-07-28 request shape (`_meta` and header both say
    `2025-11-25`), where the requested version is itself supported, just not in that shape.
  - **Bun's 404 for a path that is not the endpoint has an empty body**, like the other backends
    (it carried `Not Found` as `text/plain`).
  - **`httpEndpoint` is validated at startup.** A value containing `?`, `#`, `%`, whitespace, a
    control character, a `.` / `..` segment or, on the socket and Bun backends, a character
    every client percent-encodes (non-ASCII, `"`, `<`, `>`, `^`, `{`, `}` ...; zio-http decodes the path and serves
    such an endpoint, so there it is a WARN) made a route no request could reach (every request
    404); `runHttp()` now fails with `Invalid HTTP settings: httpEndpoint '…' can never match a
    request path`. On Bun `httpEndpoint = "mcp"` (no leading slash) is now the same as `"/mcp"`,
    as on the JVM; before, it matched nothing there.
- **The Tasks extension's requests follow SEP-2663** (TJC-2367). These change replies on
  2026-07-28 requests when `TaskSettings(enabled = true)`; nothing changes for legacy sessions or
  with tasks off.
  - `tasks/get`, `tasks/update` and `tasks/cancel` are answered `-32021` (missing required client
    capability, naming `extensions["io.modelcontextprotocol/tasks"]`) when the request does not
    declare the extension. Before, they were served.
  - `tasks/cancel` on a task that is already terminal is acknowledged with an empty result.
    Before: `-32602`. An unknown task id is still `-32602`.
  - `tasks/update` on a task that is not waiting for input is acknowledged and ignored. Before:
    `-32602`.
  - A 2025-11-25 `params.task` on a `tools/call` is ignored. Before: `-32602`. It never creates a
    task: that still depends only on the tool's `taskSupport` and the request's capabilities.
  - Over HTTP, `Mcp-Name` must equal `params.taskId` on `tasks/get`, `tasks/update` and
    `tasks/cancel`; a missing or different header is `400` with `-32020`. Before, the header was
    not read on these methods. Clients that follow SEP-2663 already send it.
- **A Base64 header value must be canonical** (TJC-2367). `Mcp-Name` and `Mcp-Param-*` values in
  the `=?base64?...?=` form are accepted only when the payload is the standard Base64 encoding of
  its bytes, padding included. A payload without its `=` padding (`=?base64?SGVsbG8?=`, which
  SEP-2243 lists as "invalid padding: MUST reject") or with unused trailing bits set was decoded
  before and is now refused with `-32020`.
- **The conformance fixture covers the unscored 2026-07-28 scenarios** (TJC-2367).
  `ConformanceServer` enables the Tasks extension and registers the tools the harness's ten
  `tasks-*` scenarios, `json-schema-2020-12` and `http-custom-header-server-validation` call.
  All thirteen unscored scenarios pass on the JVM, on Bun and on Scala Native
  (`tasks-mrtr-composition` since `withDeferredTask`, see Added). The scored results are
  unchanged: 73/73 active, 37/37 for 2026-07-28.
  - `scripts/conformance.sh <platform> <port> 2026` now fails when an unscored scenario fails.
    The harness's exit code covers the 37 scored scenarios only, so the script reads the
    harness's "Not scored for 2026-07-28: N scenario(s) run, M failing" summary and fails on
    `M > 0`, and on a run that prints no such summary. CI runs that mode on every platform.
- **The Skills extension's conformance scenarios are part of the gate** (TJC-2367). The pinned
  harness (`0.2.0-alpha.12`) ships `sep-2640-skills-enumeration`, `sep-2640-skills-manifest` and
  `sep-2640-skills-directory`. Its active suite and its 2026-07-28 requirement set do not include
  them, so nothing ran them automatically.
  - `scripts/conformance.sh <platform> <port> skills` is a third mode. It runs the harness once
    for each scenario and fails on any failed, warning or skipped check.
  - `ConformanceServer.register` mounts the `SkillsServer` example's catalog, so the JVM, Bun,
    Scala Native and GraalVM servers serve the same skills. The fixture now declares the skills
    extension and lists the skill files in `resources/list`. The scored results are unchanged:
    73/73 active, 37/37 for 2026-07-28.
  - Result on the JVM, Bun, Scala Native and the GraalVM image: 32/32, 6/6 and 7/7 checks, no
    warnings, none skipped. It was the first run of these scenarios on anything but the JVM.
  - `conformance.yml` runs the mode for the JVM, Bun and Scala Native on every pull request, and
    `native.yml` runs it against the GraalVM image. The Antithesis workload runs it against a
    node once faults have stopped, as a third drawn mode (`antithesis/README.md`).
- **CI: the workflows are checked by zizmor** (GH #121). A new workflow, `zizmor.yml`, runs
  [zizmor](https://docs.zizmor.sh) 1.32.0 over the workflows, the `setup-build` composite action
  and `dependabot.yml` on every pull request and push to `main`, and fails on a finding of
  severity medium or high. It runs the offline audits only, so its result depends on the commit
  and on nothing else; the action is pinned to a commit and installs zizmor from a hash-locked
  wheel. Low findings are not reported: the known ones are `self-repository` on each
  `uses: ./.github/actions/setup-build`, and moving those lines to the `uses: $/...` form is
  left open until it has been tried on a runner.

- **A parameter or input field with a Scala default is no longer advertised as `required`**
  (TJC-5117, #116 C2.6). Before, a default alone left the name in the `required` array of the
  tool's `inputSchema`, and only `@Param(required = false)` removed it. The handler applied the
  default either way, so the schema was stricter than the tool. With the schema now enforced
  (TJC-5087) that would have refused a call the tool can serve. The schema now says what the
  handler does:
  - `@Tool` methods: a parameter with a default is optional, with or without a `@Param`.
  - Case classes used as tool input (a typed tool's `In`, a case-class parameter of a `@Tool`
    method, and case classes nested inside either, including in collections): a field with a
    default is optional.
  - `@Prompt` methods: an argument with a default is advertised with `required: false`.
  - `@Param(required = true)` on a defaulted parameter or field keeps it required. `Option`
    parameters are unchanged (optional unless `required = true`).
  - Output schemas are unchanged: under `.withOutputSchema` a field of `Out` with a default stays
    in `required`, because the encoder always writes it.
  - `JsonSchemaMacro.schemaForType` follows the input rule. `schemaForFunctionArgs` called on its
    own still lists a defaulted top-level parameter (it cannot see whether a handler applies the
    default); the `@Tool` processor removes it.

  For a server author: `tools/list` and `prompts/list` change for every tool or prompt that has a
  defaulted parameter not already marked `required = false`. The `required` array gets shorter,
  or disappears when nothing is left in it. No code change is needed, and `required = false` can be
  dropped where a default is present. If a field must be sent although it has a default, write
  `@Param("...", required = true)`. If an input type has a hand-written `JsonDecoder` that does not
  fill in the default, do the same or supply a `McpSchema` / `McpInputCodec`: the schema cannot
  see what a hand-written decoder does.

  For a client: a call that omits a defaulted argument is accepted and the default is applied,
  as the handler always did. A client that sends every argument sees no difference. A client that
  caches or compares tool schemas sees the changed `required` arrays.
- **`required` lists parameters in declaration order** (TJC-5117, #116 C2.23). On the annotation
  path, and for a typed tool whose `In` has a `@Param` field, `required` was sorted alphabetically
  (`p`, `p10`, `p11`, `p2`). It now follows the order of `properties`, which is the order the
  parameters or fields are declared in. The set of names is the same; only the order changes. A
  name in `required` that has no entry in `properties` goes last.
- **A reply that is complete at its first frame is sent as a fixed-length body** (TJC-5064), on
  every HTTP backend and on both protocol paths. When a request's first frame is already its final
  reply — a call that emitted no progress, log or sub-request first — the response is still `200
  text/event-stream` with the same single `message` event, but it carries a `Content-Length`
  instead of being a chunked stream, so no stream is built, pulled or finalized for it. Replies
  that do emit something first are streamed exactly as before.
  - **Legacy sessions: the response head may now follow by up to one second.** A legacy
    (pre-2026-07-28) POST reply used to be a chunked stream whose `200` head went out
    immediately, before the handler produced anything. It now goes out with the first frame, or
    after one second (one `keepAliveInterval`, if that is shorter) when the handler is still
    silent. A call that answers promptly therefore gets the fixed-length reply, and a quiet one
    still shows its head well inside any client's response-header timeout. The 2026-07-28 path is
    unchanged: without `keepAliveInterval` its reply waits for the first frame, which decides the
    HTTP status there.
  - **Bun: a client that goes away before the response exists cancels its call.** Until the
    first frame there is no response stream whose cancellation could report the disconnect, so
    the request's abort signal now interrupts the handler. Before, a 2026-07-28 call on a server
    without `keepAliveInterval` kept running to completion for a client that had left.
- **A silent 2026-07-28 call opens its SSE reply on the first heartbeat** (#114 D3.4 / D4.8), on
  every HTTP backend. With `keepAliveInterval` set, a modern POST whose handler has produced
  nothing after one interval gets its `text/event-stream` response started with a heartbeat, and
  heartbeats continue until the reply. Before, the response was withheld until the handler's first
  frame, so a long quiet tool call sent zero bytes and a proxy's idle timeout could cut it.
  Consequence: an error that maps to an HTTP status (`-32020`, `-32021`, `-32022` → 400) raised
  *after* the stream opened is delivered in-band — HTTP 200, the JSON-RPC error as the stream's
  final event — because the status line has already gone. Errors raised within the first interval
  keep their status, and nothing changes when `keepAliveInterval` is `None` (the default).
- **`JvmHttpBackend` is a zio-http adapter over the shared `StreamableHttpHandler`** (TJC-2223):
  every streamable-HTTP decision — the admission gates, body and session caps with eviction,
  only-`initialize`-mints, request→SSE, the GET channel, DELETE, the 2026-07-28 stateless path, the
  JSON-RPC 500 boundary — now lives once in `shared/.../server/transport/http/` and is rendered by
  both the zio-http adapter and the socket server. Wire behaviour on the JVM is unchanged (the
  existing HTTP suites and both conformance modes pass unmodified). The Bun backend still carries
  its own rendering.
- **The router forks each request handler with `forkDaemon`** (TJC-2223): the handler's lifetime
  was already managed explicitly (awaited, and interrupted with its request), so nothing observable
  changes; a scoped `fork` allocated a `WeakReference` per request, which Scala Native does not
  reclaim at request rates.
- `ResourceManager` gains mounted `ResourceSource`s (resolved after static resources and before
  templates) and `readResourceWithMime`; registering a static resource or a template that collides
  with a URI a mounted source serves now fails instead of overwriting.
- `McpServerCore` declares the four skills registration methods. They are not abstract: an
  implementation of the trait that does not override them keeps compiling and linking, and a call
  fails with an `UnsupportedOperationException` that names it. `McpServer` implements them.
- `McpRouter.deriveCapabilities` declares the skills extension when its methods are registered;
  `RouterBuilder.build` and `Builtins` take an optional `SkillRegistry`.

### Fixed

- **The schema of a sealed hierarchy matches zio-json's codec** (GH #119, C2.24). Two shapes
  were advertised that the derived decoder refuses, so with input validation on no call could
  pass: a hierarchy of case objects only was a `oneOf` of `{"Fast": {}}` wrappers (the codec
  reads `"Fast"`), and a sealed trait nested in another was a level of its own
  (`{"Sub": {"Leaf": ...}}`; the codec reads `{"Leaf": ...}`). Both are now derived as the codec
  reads them. A hierarchy with `@jsonDiscriminator`, `@jsonHintNames` or `@jsonHint` was
  advertised with wrapper objects and class names; it now follows the annotations. `outputSchema` follows the same rules.
- **A request that races the end of its session is interrupted** (#117). A request's handler is
  started before it is registered as in flight, so a `DELETE` (or an idle or session-cap eviction)
  that ended the session in between missed it: the handler kept running and its reply stream
  never ended. A request registered on a session that is already terminated is now interrupted at
  registration.
- **A cancellation that overtakes its request is no longer dropped** (#117). Frames are dispatched
  concurrently, so a `notifications/cancelled` sent right after its request could be processed
  before the request was registered, and was then ignored: the handler ran to completion. A
  session now remembers the last 64 cancelled ids it had no request for and cancels the request
  if it is registered within 10 seconds. `initialize` stays exempt. Request ids must be unique
  within a session (JSON-RPC, MCP): a client that cancels a finished request and reuses its id
  within those 10 seconds gets the new request cancelled.
- **Build: `PUBLISH_VERSION` is read on every Mill run** (#117). `publishVersion` was an ordinary
  cached task, so with a warm `out/` a local `PUBLISH_VERSION=<v> ./mill ... publishLocal`
  published whatever version had been cached first. It is now a `Task.Input`. Releases were not
  affected (the workflow starts from an empty `out/`).
- **CI: the OSV job fails when classpath resolution fails** (#117): the resolve step now runs with
  `pipefail`, and advisory text is escaped before it is printed as a workflow annotation.
- The JVM test module no longer depends on mockito and zio-test, which no test used.
- **Build: the coverage reports are no longer empty** (GH #121). `ScoverageModule` was mixed into
  the JVM module, but the tests ran on uninstrumented classes, so nothing was ever measured, and
  the report tasks failed to resolve their own tooling (`scoverageVersion` named 2.3.1, which was
  never published for Scala 3). `./mill fast-mcp-scala.jvm.coverage` now runs the JVM test sources
  on the instrumented classes, and `./mill fast-mcp-scala.jvm.scoverage.htmlReport` (also
  `xmlReport`, `consoleReport`) renders what it measured; the reporter is scoverage 2.5.2
  (`Versions.scoverage`, a build tool on no published classpath). `fast-mcp-scala.jvm.test` is
  unchanged and still runs on the classes that are published. CI: the `Coverage report (JVM)` job
  of `ci.yml` uploads both reports as the `coverage-jvm` artifact and prints the totals in the job
  summary; it compares nothing with a threshold. Scala.js and Scala Native are not measured.
- **At the session cap, sessions last used in the same millisecond are evicted in the order they
  were used** (#117). They tied on `lastSeen`, and the map's iteration order then picked the
  victim. Legacy streamable HTTP on every backend.
- Tests no longer wait on fixed sleeps (#117): time-dependent behaviour is tested on a clock the
  test moves, everything else by waiting for the condition. See CONTRIBUTING.md, "Tests and time".

- **`resources/read` on a resource template returns the template's `mimeType`** (GH #116,
  TJC-2362; D1.23). The declared mime type was sent for static resources only; a templated read
  carried none (and a binary body always `application/octet-stream`). Now the content entry of a
  templated read has the `mimeType` of its template: the one written on `@Resource(mimeType = ...)`
  or passed to `McpTemplateResource`. What changes on the wire: a typed `McpTemplateResource`
  that does not pass `mimeType` gets the contract's default, `text/plain`, on every read, as a
  typed static resource always did. A template whose handler returns bytes is the exception:
  `text/plain`, the default of the typed and programmatic template APIs, is not applied to a
  binary body, which stays `application/octet-stream` unless the template states another type.
  An annotated template without `mimeType` is unchanged.
- **The `@Resource` Scaladoc no longer claims a `text/plain` default** (GH #116, TJC-2362; D1.24).
  An annotated resource that does not state `mimeType` advertises none on `resources/list` and
  sends none with a text body; a binary body is served as `application/octet-stream`. That is
  what 1.0.x did; only the documentation said otherwise. The behaviour is unchanged, because
  adding `text/plain` to every annotated resource would label binary bodies wrongly.
- **One stdio lifecycle on the JVM, Bun and Scala Native** (GH #113, TJC-2359). The edges of a
  stdio session behaved differently per platform; they now behave the same, and
  `docs/transports.md` ("stdio") states the contract.
  - **End of stdin drains.** Every frame the server has read is dispatched and its reply written
    before `runStdio()` returns. Before, the JVM forked each dispatch and returned at EOF without
    waiting: a client that wrote its requests and closed the pipe at once got none of the replies
    (0 of 60 in the probe behind this change, 60 of 60 now), and Scala Native and Bun answered
    only what finished before the process was gone. The wait is bounded by the new
    `McpServerSettings.stdioDrainTimeout` (5 s): a handler still running then is interrupted.
    Background task bodies are not waited for. A handler waiting for the client's answer to a
    server→client request (roots, sampling, elicitation) fails at once at EOF instead of waiting
    out its own timeout, and what handlers pushed to the client before they finished is written
    before the process ends. An answer the client wrote just before it closed stdin still reaches
    its handler: client responses are processed in the order read, before the session stops
    accepting them. A request to the client issued after stdin closed fails without being
    written. An open `subscriptions/listen` ends at EOF and does not hold the exit.
  - **A final line without a newline is a frame.** Bun discarded it; the JVM parsed it and then
    lost the reply to the race above; Scala Native usually answered it. All three answer it.
  - **SIGTERM and SIGINT end a JVM or GraalVM stdio server while its stdin is open.** The main
    fiber sat in a blocking `System.in.read`, which interruption cannot unblock, so the signal took
    effect only after the host closed stdin: `Ctrl-C`, `timeout`, a supervisor and `docker stop`
    hung until SIGKILL. Stdin is now read on a dedicated daemon thread behind a bounded queue (at
    most 128 KiB read ahead of the dispatcher), and the server exits in well under a second. It
    does not rely on `gracefulShutdownTimeout`, whose expiry warning ZIO prints to stdout.
  - **A pipelined handshake is never answered `-32600 Server not initialized`.** Frames are
    dispatched concurrently, so `initialize`, `notifications/initialized` and a first request
    written in one burst could race (5 of 30 bursts on Scala Native in the probe). `initialize`
    is now answered before the next frame is read; every other frame is dispatched concurrently
    as before. A 2026-07-28 request, which carries its protocol version in `_meta`, never needed
    the handshake and is unaffected.
  - The `-32600` text for a request that arrives before `initialize` now names both routes:
    `send initialize before '<method>', or send the request with
    _meta["io.modelcontextprotocol/protocolVersion"] (MCP 2026-07-28, no handshake)`.
  - `scripts/conformance.sh` fails a run on any platform whose server is still alive 15 s after
    SIGTERM (it checked the two native binaries only), and `scripts/native-smoke.sh` sends SIGTERM
    to the stdio binary while its stdin is open.
- **The 2025-11-25 `tasks` capability declares `list` and `cancel`** (GH #115, D6.8). The
  `initialize` result of a server with tasks enabled is now
  `"tasks": {"list": {}, "cancel": {}, "requests": {"tools": {"call": {}}}}`. It used to declare
  `requests.tools.call` only, although `tasks/list` and `tasks/cancel` were always served on the
  same sessions, so a client that gates those calls on the server's capability never made them.
  The 2026-07-28 discovery result is unchanged: it declares the extension and no `tasks` field.
  The stateless legacy adapter (`stateless = true`) refuses every legacy task method with
  `-32601`, and its `initialize` result now declares no `tasks` capability at all. It used to
  declare `requests.tools.call` there too. Its `tools/list` no longer carries
  `execution.taskSupport` either, and a plain call of a `taskSupport = required` tool there is
  refused (`-32601`) with a message that names the limitation — `requires task augmentation,
  which is not available on the legacy stateless transport; call it with MCP 2026-07-28 task
  requests or over a session-bearing transport` — instead of the bare `requires task
  augmentation`, a remedy that transport refuses as well.
- **`subscriptions/listen` refuses task notifications from a client without the Tasks extension**
  (GH #115, TJC-2361). A 2026-07-28 `subscriptions/listen` request that names `taskIds` but does
  not declare `io.modelcontextprotocol/tasks` in its capabilities is answered `-32021`, as
  SEP-2663 requires; it used to be acknowledged. A declaring client is acknowledged without any
  task id, as before: pushing `notifications/tasks` is optional and the server does not, so tasks
  are polled with `tasks/get`.
- **The 2026-07-28 conformance gate no longer counts a skipped check as a pass.** The harness
  prints a scenario whose checks were all skipped as "0 passed, 0 failed" with a tick.
  `scripts/conformance.sh` now reads the harness's `checks.json` and fails on a `SKIPPED` check
  that its `EXPECTED_SKIPS` list does not name. Three are expected today:
  `tasks-status-notifications` (a stub in harness 0.2.0-alpha.12 that never contacts the server)
  and the two `list_changed` subscription checks (the server declares no `listChanged`).
- **A request that ends without a reply is logged** (GH #114, TJC-2360). When a legacy session is
  terminated while one of its requests is still running — HTTP DELETE, `sessionIdleTimeout`, or
  eviction at the `maxSessions` cap — that request gets no response, and until now nothing in the
  server log said so. The router logs one WARN per such request: `Request 'tools/call' ended
  without a reply: session <id> was terminated while it ran …`. It names the method and the
  session, never the request id or its arguments. A request the client cancelled itself
  (`notifications/cancelled`) is logged at DEBUG only.
- **A clean SIGTERM does not log at ERROR** (GH #114). 1.0.0 was seen logging one `level=ERROR
  … InterruptedException: Interrupted by thread "zio-fiber-…"` line per shutdown of an HTTP
  server. It does not reproduce on this tree (`McpServerApp[Http]` and a plain `runHttp()`, with
  and without an open GET stream); `scripts/conformance.sh` now fails a run whose server log
  holds such a line, so it cannot come back unnoticed.

- **A process frozen for longer than five seconds no longer turns a streamed reply into an empty
  `200`** (TJC-5133). The handler releases a streamed reply that no backend has started within
  five seconds, so that an abandoned one cannot hold a request or a session's GET slot. It waited
  for that as one deadline. If the whole process was frozen past it between building the reply
  and streaming it (a long stop-the-world pause, a suspended VM, a paused container), the deadline
  had passed when the process ran again: the reply was released, and the backend then streamed an
  empty body with status 200. The grace is now counted in ten ticks, so a freeze of any length
  costs one of them. Found by Antithesis pausing a node (run
  `138b4b66187ffc9deaf28072fff5b5d9-66-21`). Unreleased code: the grace was added in this cycle.

- **Docs: when a legacy session gets `notifications/tasks/status`** (GH #115, D5.6 / D5.7).
  `docs/tasks.md` said the notification was sent "on every terminal transition". It is sent when
  a task's entry becomes `completed`, `failed` or `cancelled`, on every platform including Scala
  Native. A running task that is removed instead (its TTL passed, its session ended, the server
  shut down) emits none, because no entry is left to report on; that is now stated, with the
  reminder that the 2025-11-25 revision makes the notification optional. Behaviour is unchanged.
  The statement that bearer tasks work over stdio on Scala Native was already in the text.
- **A task interrupted before its fiber had started stayed `working` for ever** (TJC-5087). A
  `tasks/cancel`, a session release or the TTL sweep that reached a task right after its creation
  could end the task's fiber before the step that records the terminal status was in place. The
  client was told the task was cancelled, but the store kept it `working`: it counted against the
  running caps until its TTL, `tasks/get` kept answering `working`, and `tasks/result` never
  completed. On the JVM about 2 in 100 creates followed at once by a cancel hit it under load; on
  Bun, where one thread runs everything, a cancel issued by the same fiber as the create hit it
  every time. Present since tasks were introduced, 1.0.1 included. The task fiber
  now becomes interruptible only once that step is in place. The same ordering is applied to the
  dispatch fiber of a streamed HTTP reply on the JVM backends.

- **2026-07-28 request replies no longer allocate a 32 KiB array each** (TJC-2223): the reply
  stream carried its first message through `ZStream.fromIterable`, which sizes a builder for a full
  4096-element chunk; it is now a single-element stream. Affects every HTTP backend built on the
  shared handler.

## [1.0.1] - 2026-09-18

### Security

- Bouncy Castle 1.85 (managed version on the JVM artifact): `bcprov-jdk18on` 1.84, which reaches the
  classpath through `io.netty:netty-pkitesting` via zio-http, carries GHSA-9pwp-9qqc-pr26 (critical,
  CVE-2026-8763) and GHSA-qp49-qgx5-5m26 (high, CVE-2026-13506). Pinned through `depManagement`, so it
  stays transitive and excluding zio-http still removes it.

### Added

- `McpServerSettings.instructions`: server-level usage guidance returned as `instructions` in the
  `initialize` result and in `server/discover`. The field was plumbed through `RouterBuilder` and
  `Builtins` but `McpServer` hard-coded `None`, so no server built on the library could set it.

## [1.0.0] - 2026-09-09

Highlights since 0.4.0, the last published stable release (the `[0.5.0]` section
below was never tagged or published; its changes first shipped in 1.0.0-RC1):
**MCP 2026-07-28** is the primary protocol (stateless requests,
`server/discover`, MRTR for roots/sampling/elicitation, `subscriptions/listen`,
the Tasks extension) with an initialization-based compatibility adapter for
2025-11-25 and earlier (RC1); `Option` parameter decoding via zio-json (RC2);
**GraalVM native images** for stdio and HTTP servers on a split transport seam
(RC3); and, new in this final release, the **Scala Native target**
(`com.tjclp:fast-mcp-scala_native0.5_3`, published for the first time with
1.0.0), native JSON Schema derivation replacing Tapir, zero-boilerplate enum
support, **Scala 3.9.0 LTS**, the modularized build, and the
**security-hardening wave** (TJC-2294; 12 findings in five arcs, PRs #87–#92):
every inbound frame is bounded by `LimitSettings` (4 MiB frames, depth 64, 1024
object members) on every transport; the HTTP `HostGuard` matches `Origin` as a
full origin and gains `allowedOrigins`; every POST passes the `Content-Type`
(415) and `maxRequestBodyBytes` (413) gates; `maxSessions` caps the legacy
session store; the Tasks store is bounded per owner and per pool under a single
monotonic sweeper; the annotation macros bind to the exact annotated overload
and turn duplicate or non-literal registrations into compile-time errors; and
the CI/release pipeline runs on SHA-pinned actions, a frozen conformance harness
and a split verify → publish → github-release workflow. The wave also carries
deliberate pre-1.0 behaviour changes (verbatim template literals, the 415/413
gates, `BunHttpHandle`, compile-time duplicate registrations), listed under
*Changed* and summarised under *Upgrading*. See the `[1.0.0-RC1]`–`[1.0.0-RC3]`
sections below for the cumulative RC changes rolled into this release.

### Upgrading

The error-by-error migration guide for 0.x and release-candidate projects is
[docs/upgrading.md](docs/upgrading.md); the protocol-side changes are in
[docs/2026-07-28-upgrade.md](docs/2026-07-28-upgrade.md).

- **Consumer compiler floor: Scala 3.9.0 or newer.** 1.0.0 is compiled with Scala 3.9.0 LTS and
  emits TASTy 28.9, which 3.8 and older compilers cannot read; `1.0.0-RC3` (Scala 3.8.3, TASTy
  28.8) is the last release a Scala 3.8 project can consume. A 3.8 compiler fails first on the
  Scala 3.9.0 standard library the POM pulls in transitively (`TASTy file scala/language.tasty
  could not be read ... version 28.9`), then on the library's own `Exports$package.tasty`; every
  `Not found: type ...` after that is a cascade. A 3.9.0 module may depend on your remaining 3.8
  modules, never the reverse. WartRemover users: the `org.wartremover:::wartremover` coordinate
  has no 3.9.0 build below 3.6.1. Scala.js consumers also need a Scala.js 1.22+ linker, and that
  failure is link-time only — `compile` passes because the compiler never reads dependency IR,
  then `fastLinkJS` / `bundle` / `package --js` fails with `IRVersionNotSupportedException ...
  compiled with Scala.js 1.22 (supported up to: 1.21)`. Mill: mill-bun 0.3.1 with an explicit
  `scalaJSVersion` (Mill 1.1.x's bundled linker stops at IR 1.20); the plugin bump makes
  `scalaJSVersion` abstract on every `BunScalaJSModule`, freezes installs (`Missing
  <module>/bun.lock` until `./mill <module>.bunLock` is run and the lockfile committed; a module
  whose only Bun-side dependency is fast-mcp-scala needs none) and writes the bundle to
  `out/<module>/bundle.dest/` instead of `bunBundle.dest/`. scala-cli: `//> using jsVersion
  1.22.0` plus `--js-version 1.22.0` on `package --js`. Scala Native consumers use 0.5.12.
- **`-experimental` is no longer required.** The release candidates were compiled with
  `-experimental`, which stamped every public definition `@experimental` and forced the flag onto
  every consumer on both registration paths and all three platforms; 1.0.0 is not (TJC-2335), so
  remove `-experimental` from your build. The annotation macros use only stable reflect API
  (details under *Changed*).
- **`import com.tjclp.fastmcp.{*, given}` — the `given` selector is mandatory.** The platform
  `TransportBackend` and the `McpServerCoreFactory` are `given` instances re-exported from the
  package object; a plain `import com.tjclp.fastmcp.*` (the 0.3.x idiom, even with the old
  `McpServer.given` / `TransportRunner.given` lines next to it) no longer compiles for
  `McpServerApp` users: `[E172] No given instance of type McpServerCoreFactory ... Note: given
  instance instance in package com.tjclp.fastmcp was not considered because it was not imported
  with import given`. The root import also exports, since 1.0.0, `TaskSettings`,
  `LimitSettings`, `TaskSupport`, `TaskOwnerKey`, `LoggingLevel`, `ProgressToken` and the
  `ResourceContents` / `TextResourceContents` / `BlobResourceContents` payloads (TJC-2336), so
  every documented fence compiles with the root import alone; the release candidates needed them
  imported by name (`com.tjclp.fastmcp.server.{TaskSettings, LimitSettings}`,
  `core.{TaskSupport, TaskOwnerKey}`, `core.wire.{TextResourceContents, BlobResourceContents}`)
  and those imports stay valid.
- **stdio servers log to stderr.** The stdio runner now swaps ZIO's stock stdout logger for the
  same format on stderr (TJC-2338), because stdout is the wire; a project that relied on ZIO log
  lines reaching stdout must override `bootstrap` (`override val`) with a logger of its own. Loggers
  you install yourself are never touched (details under *Changed*).
- **First Scala Native publish.** `com.tjclp:fast-mcp-scala_native0.5_3` (stdio only,
  experimental) is on Maven Central for the first time; `%%%` / `::` coordinates resolve it.
- **Client-facing codes changed by the security wave.** Every POST without
  `Content-Type: application/json` is refused **415**; bodies over `maxRequestBodyBytes` (1 MiB)
  are refused **413** (an empty 413 from netty/Bun when they refuse the body first, a JSON-RPC
  `-32000` body on first-party paths); frames over `limits` answer **`-32700`** (HTTP 400)
  before dispatch; with `allowedHosts` set, a browser page on another loopback port or scheme
  is refused **403** unless its origin is listed in the new `allowedOrigins`. Over HTTP a large
  `sampling/createMessage` or elicitation result meets `maxRequestBodyBytes` first: raise it
  together with `limits.maxFrameChars` (it must stay ≤ `maxFrameChars`).
- **Resource template literals are matched verbatim** — `.` is a dot, not a wildcard — and
  adjacent placeholders (`{a}{b}`), duplicate placeholder names, unbalanced braces and `/`
  inside a placeholder are rejected at registration (the server fails to start).
- **Duplicate registrations are compile-time errors.** Two annotated methods on one object that
  register the same tool/prompt name, static URI or template pattern fail `scanAnnotations` at
  compile time (previously last-writer-wins with a warning); non-literal annotation `Option`
  arguments are compile-time errors too.
- **New compile-time guards on both registration paths** (TJC-2331). Shapes that compiled but
  were broken on the wire or crashed the macro now fail at expansion with a message naming the
  member and the fix: an annotated method with no parameter list, more than one parameter list
  (curried, or a `using` clause), type parameters, or more than 22 parameters; an annotated
  member the declared-only scan skips (inherited from a trait or class, a `val`, a nested
  object's method); a typed `McpTool` whose `In` does not derive an object schema (`String`,
  `Int`, `Option`, a collection, `Either`, an enum — use a case class, `case class NoArgs()` for
  no arguments); and `.withOutputSchema` on a non-object `Out` (wrap it in a case class). Nothing
  that produced a correct `tools/list` entry and a callable tool is rejected (details under
  *Changed*).
- **Bun HTTP API.** `startStatefulHttp()` / `startStatelessHttp()` return a `BunHttpHandle`
  (`port`, `hostname`, `url`, `server`, `stop()`) instead of a `BunServer`, and
  `BunServeOptions.apply` changed shape (details under *Changed*). There is no public
  per-request handler to wrap: 0.x Bun servers that built their own `Bun.serve(fetch = ...)`
  around the SDK transport to add CORS headers, an `OPTIONS` preflight or a `/health` route
  cannot reproduce that shape — `runHttp()` owns the listener and non-endpoint paths answer 404.
  Put those concerns on a reverse proxy in front of the server; a composable fetch handler /
  route hook is tracked for 1.1.0.
- **Removed members.** The RC1 deprecations (`ErrorCodes.ResourceNotFound`,
  `ElicitRequestUrlParams.requiredError`) and the RC4-cycle
  `HostGuard.isAllowed(host, origin, Set[String])` overload are gone (see *Removed*), as are the
  six never-read `McpServerSettings` fields (`debug`, `logLevel`, `warnOnDuplicate*`,
  `dependencies`) and `McpServer.dependencies` (TJC-2336, see *Changed*) — construct settings by
  name. Coming
  from 0.4.0: the removals listed under `[0.5.0] ### Removed` (`FastMcpServer`, `JsMcpServer`,
  `JacksonConverter`, `EmbeddedResourceContent`) and below apply too. Coming from 0.2.x or
  earlier: `@ToolParam` / `@ResourceParam` / `@PromptParam` were removed in 0.3.0 in favour of
  `@Param` (see `[0.3.0] ### Removed`).
- **`Content` and `ResourceContents` ADTs (coming from 0.4.0).** `EmbeddedResourceContent`
  became the sealed `ResourceContents` with `TextResourceContents(uri, text, mimeType, _meta)` /
  `BlobResourceContents(uri, blob, mimeType, _meta)` in `core.wire` (root-exported since 1.0.0);
  `mimeType` is `Option[String]` and `text` / `blob` are plain `String`.
  `EmbeddedResource.resource` exposes only `uri`, `mimeType` and `_meta`, so `resource.text` /
  `resource.blob` no longer compile — match on the two cases instead. `Content` gained
  `AudioContent` and `ResourceLink` in 0.5.0: an exhaustive match written against the 0.4.0 shape
  (`TextContent` / `ImageContent` / `EmbeddedResource`) now warns `match may not be exhaustive`
  and fails under `-Werror`; add the two cases (both root-exported) or a wildcard.
- **Compatibility scope.** The 1.x compatibility promise
  ([DEPENDENCY_POLICY.md](DEPENDENCY_POLICY.md)) covers the public API of `fast-mcp-scala_3`
  except `com.tjclp.fastmcp.examples.*` and `com.tjclp.fastmcp.macros.*`, which ship for the
  example servers and the annotation macros' own use and may change in minor releases. The MiMa
  baseline for 1.1.0 is 1.0.0; the RCs are not baselines.

### Security

Security-hardening wave (TJC-2294; findings F1–F12 of the 2026-09-04 scan). Umbrella for TJC-2295 (core input limits), TJC-2296 (HTTP transport), TJC-2297 (tasks), TJC-2298 (macro binding) and TJC-2299 (CI supply chain).

- **Core input limits** (TJC-2295): inbound frames are bounded on every transport (JVM, Scala.js/Bun,
  Scala Native; stdio and HTTP) by the new `McpServerSettings.limits: LimitSettings` —
  `maxFrameChars` (4 MiB of UTF-16 chars per frame), `maxDepth` (64; hard ceiling
  `LimitSettings.MaxSupportedDepth = 256`), `maxObjectFields` (1024 members per JSON object),
  `maxUriChars` (8192) and `maxSubscriptionsPerSession` (1024). Frame violations answer JSON-RPC
  `-32700` (HTTP 400) before any dispatch work and never mint a session; the check is a linear,
  string-aware pre-scan of the raw text followed by an iterative AST re-check, so a 100 000-deep or
  2^17-key frame costs one character scan. The JSON-RPC envelope decoder, request-context and
  validation middleware and the header-validation / task-routing single-key lookups no longer
  build a `HashMap` from client-chosen keys just to read one field (`JsonFields.get`); the maps
  that remain (`_meta`, `inputResponses`, header-parameter paths) are built only from objects
  already bounded by `limits.maxObjectFields`, which turns the unbounded hash-collision DoS on Bun
  into a bounded per-object constant (see the `LimitSettings.maxObjectFields` scaladoc), and
  parse-error bodies name the offending JSON type instead of echoing the value (fixes response
  amplification). Numeric JSON-RPC ids must fit a 64-bit integer — an out-of-range or fractional id
  is rejected with `-32600` instead of being silently wrapped and echoed back as a different id.
  Resource URI templates are matched by a regex-free, linear-time matcher compiled once at
  registration (`ResourceTemplatePattern`; fixes ReDoS on templates such as `{name}.{ext}`); client
  URIs longer than `limits.maxUriChars` are rejected with `-32602` on `resources/read`,
  `resources/subscribe` and `resources/unsubscribe` and dropped from `subscriptions/listen`; a
  legacy session may hold at most `limits.maxSubscriptionsPerSession` distinct subscriptions
  (`-32602` beyond that; re-subscribing a held URI is free). Subscription admission is atomic,
  so concurrent requests obey the same cap. Tool/prompt/resource argument decoding
  goes through zio-json's guarded `fromJsonAST` instead of an unguarded re-serialisation;
  `DefaultDecodeContext` (now constructed from `settings.limits`) bounds the depth and width of JSON
  embedded in string arguments with a linear pre-scan BEFORE the parser runs — so the bound also
  holds on Scala Native, where a parser stack overflow is not catchable — and converts a JVM
  `StackOverflowError` into `-32602`; a deeply nested `tools/call` can no longer terminate the JVM
  or Native process. All stdio backends bound the line buffer at `limits.maxFrameChars` (JVM/Native:
  `BoundedLines`; Bun: the stdin accumulator): overflow is checked before whitespace filtering
  (including all-whitespace lines), so discarded input can never turn into a valid request. An
  over-long line is truncated, answered with `-32700`, and the remainder discarded; `maxFrameChars = Int.MaxValue` is a valid "unbounded"
  setting.
- **HTTP transport hardening** (TJC-2296): `Origin` is now matched as a full origin
  (`scheme://host[:port]`, default port per scheme, fail-closed parsing) against the request's
  `Host` authority or the new `allowedOrigins` allow-list; port-stripped hostname matching of
  `Origin` is gone, so a page on another loopback port (`http://localhost:3000`, `https://localhost`,
  `http://127.0.0.1:1`, `null`) is refused with 403 when `allowedHosts` is set, and a `Host` header
  with a malformed port (`h:99999`, `h:abc`) refuses every Origin instead of degrading to the
  port-less rule. Unparseable `allowedOrigins` entries fail `runHttp()` at startup (F5). Every POST
  — legacy and modern — must carry `Content-Type: application/json` (media-type parameters are
  allowed, but a `charset` other than utf-8 is refused); anything else is refused 415 before the
  body is read or a session is minted; gate order 403 → 415 → 413 → 406 (F5). New `maxRequestBodyBytes` (default 1 MiB; must not
  exceed `limits.maxFrameChars`, checked at startup) bounds request bodies on every backend —
  zio-http `disableRequestStreaming`, `Bun.serve` `maxRequestBodySize`, plus first-party
  `Content-Length` and post-read checks → 413 (over TCP netty and Bun answer an empty 413;
  first-party paths answer a JSON-RPC `-32000` body) (F1). `Bun.serve` now runs with
  `development: false`, an `error` callback and a first-party `catchAllCause` boundary around the
  fetch handler, so failures and defects answer a fixed JSON-RPC error (400/413/500) with no
  exception text, trace or path regardless of `NODE_ENV`; the JVM answers the same JSON-RPC 500 for
  non-interrupt defects, including a synchronous throw while the handler is built (tool-handler
  defects are still answered in-band by the router as `-32603` with the handler's message) (F10).
  A `Host` or `Origin` header sent more than once is evaluated as its `", "`-joined value on both
  backends (the JVM used to check only the first), so the fail-closed parsers refuse it with 403
  (the `Host` side since TJC-2354 — see *Fixed*); a request whose URL cannot be parsed on Bun
  (e.g. `Host: 127.0.0.1:99999`) answers the host gate's 403 when the guard is on, otherwise a
  JSON-RPC 400 (`Malformed request URL`), instead of a 500 defect. The Bun session mint takes its
  idle/live snapshot in the same synchronous step as the eviction and insert, so concurrent
  header-less initializes at `maxSessions` are never refused while an evictable session exists
  (JVM parity, F12). The Bun stdio dispatch bridge gained the same `catchAllCause` boundary as the
  HTTP handler, so a defect can no longer surface as an unhandled promise rejection (which
  terminates the Bun process).
  `HttpHeaderValidation`: sentinel-shaped header values shorter than `=?base64?` + `?=` yield
  `-32020 Malformed Base64 header sentinel` instead of throwing (F10). New `maxSessions` (default
  `Some(1000)`, `None` disables) caps the legacy streamable session store on both platforms: at the
  cap the longest-idle session without a live GET is evicted (on the JVM the admission is one
  serialised `Ref.Synchronized.modifyZIO`, so concurrent initializes never get a spurious 503), and
  503 `Session limit reached; retry later` only when every stored session holds a live GET. Trade-off:
  an unauthenticated flood of initializes at the cap evicts idle legitimate sessions — on Bun (no GET
  channel) every stored session is evictable — so front non-loopback deployments with
  `allowedHosts`/`allowedOrigins` and an authenticating proxy (F12). On Bun the idle-session sweeper
  no longer dies after its first tick (`Schedule.spaced` needed tzdb on Scala.js), so
  `sessionIdleTimeout` now actually evicts on Bun, including under `runHttp()`.
- **Tasks hardening** (TJC-2297): the task store is bounded independently of client behaviour. New
  `TaskSettings.maxStoredPerOwner` (256) and `maxStoredTotal` (4096, per pool) count terminal
  entries too: at a cap the oldest completed entry older than `minResultRetentionMs` (30 s) is
  evicted — the pool cap charges the creating owner's own stale results first, then the owner
  holding the most stale results, never an owner whose results are all inside the grace — and when
  nothing is evictable the create is rejected with the new error `-32003 Task capacity exceeded
  (<kind>, limit N)` (`kind` in running | stored-per-owner | stored; `ErrorCodes.CapacityExceeded`).
  `maxConcurrentTotal` (1024) is a running ceiling applied separately to the legacy-session pool and
  the modern-bearer pool, so a flood of freely minted legacy sessions can never starve bearer
  clients (and vice versa); `maxConcurrentPerSession` (64) is now the per-OWNER running cap and
  still answers `-32602`. Modern bearer tasks are bucketed per client through
  `TaskSettings.ownerKey`: `TaskOwnerKey.Transport` (default) uses the transport-supplied
  `Session.clientKey` — the TCP peer address on both shipped HTTP backends (zio-http
  `remoteAddress`, Bun `server.requestIP`) — and `TaskOwnerKey.Custom(f)` lets operators behind an
  authenticating reverse proxy (where every peer collapses to one address) derive a key; keyless
  requests share one anonymous bucket bounded by the per-owner cap; `_meta` / `clientInfo` are
  attacker-controlled and must never be used as a key unless the proxy rewrites them (F9). The
  pool ceilings are a documented residual: a client controlling >= `maxConcurrentTotal /
  maxConcurrentPerSession` distinct peer addresses (16 at the defaults) can still fill a pool and
  cause `-32003` for everyone else — pair the peer-address key with edge rate limiting, or use
  `TaskOwnerKey.Custom` with an authenticated principal. Per-task
  TTL eviction fibers were replaced by a single lazily started, self-terminating sweeper
  (`sweepIntervalMs`, 1 s); expiry, the retention grace and eviction order are measured on the
  monotonic clock, so an NTP step or VM resume neither cuts running tasks short nor extends
  retention (F8). `TaskManager.create` is atomic under interruption: a client abort or
  `notifications/cancelled` landing mid-create leaves no entry and no parked fiber behind, and the
  legacy task branch registers its session release hook before the create (F11). `Session.terminate`
  — now used by DELETE, idle eviction and session-cap eviction on both backends — is a latch that
  interrupts the session's in-flight requests, runs the registered finalizers once (releasing,
  i.e. interrupting, that session's tasks) and shuts the outbound queue; `McpServer.runStdio` /
  `runHttp` stop the sweeper and running tasks on shutdown (the Bun `BunHttpHandle.stop()` too);
  should the sweeper fiber ever die with a defect, it releases its claim and logs, so the next
  create starts a fresh one instead of TTL expiry silently stopping. Additive API:
  `Session.clientKey`,
  `Session.addFinalizer`, `Session.terminate`, `Session.isTerminated`, `Session.subscriptionCount`,
  `TaskScope`, `TaskManager.create(scope, ...)`, `TaskManager.releaseScope`, `TaskManager.shutdown`,
  `TaskManager.ownerKeyFor`, `TaskOwnerContext`, `TaskOwnerKey`, `TaskCapacityExceeded`,
  `ErrorCodes.CapacityExceeded`; `TaskManager`'s primary constructor is no longer public (use
  `TaskManager.make`); `TaskSettings(...)` throws `IllegalArgumentException` when
  `maxConcurrentPerSession`, `maxStoredPerOwner`, `maxStoredTotal` or `sweepIntervalMs` is < 1,
  `minResultRetentionMs` is negative, or `maxConcurrentTotal` < `maxConcurrentPerSession`.
- **Annotation macros bind to the exact annotated overload** (TJC-2298, F4 / CWE-706) — see
  *Fixed* below; duplicate registrations and non-literal annotation arguments within a scanned
  object are now compile-time errors — see *Changed*.
- **Supply-chain hardening of the CI/release pipeline** (TJC-2299): the MCP conformance harness
  (`@modelcontextprotocol/conformance@0.2.0-alpha.11`) is now resolved only from the committed,
  integrity-hashed `conformance/bun.lock` (`conformance/package.json` pins the exact version) with
  `bun install --frozen-lockfile --ignore-scripts` into a fresh per-run install cache, and
  `scripts/conformance.sh` executes the installed `node_modules/.bin/conformance` directly (never
  `bunx`, never a `bun run` PATH fallback) — a run whose resolution differs from the lock fails
  before the suite starts; the script requires Bun ≥ 1.4 and prefers the Mill-managed 1.4.1
  (`FAST_MCP_BUN` overrides; a non-executable override is an error). Every GitHub Action is pinned
  to a full-length commit SHA (`# vX.Y.Z` comments) with Dependabot (weekly, 7-day cooldown;
  workflows and the `setup-build` composite) keeping pins current. The release workflow is split
  into `verify` → `publish` (`contents: read`, `persist-credentials: false`, no cache restore, the
  Sonatype publish is the last step) → `github-release` (the only `contents: write` grant;
  `gh release create --verify-tag --generate-notes`, no third-party action;
  `softprops/action-gh-release` removed). The Mill launcher distribution is verified against pinned
  SHA-256s (`.github/mill-dist.sha256`, `.github/scripts/install-mill.sh`) in every CI job before
  the first `./mill` (Mill's own jars still come from coursier: SHA-1-checked on download,
  cache-trusted only in non-release jobs); setup-bun's executable cache is disabled and
  harness-running jobs restore the shared Mill/coursier cache read-only. `ci.yml` no longer exports
  `GITHUB_TOKEN` workflow-wide: it is scoped to the Mill steps that need it (as `native.yml`
  already did), so the third-party setup actions never see it.
- **Netty 4.2.17.Final** (TJC-2327, TJC-2357): zio-http 3.4.0 declared netty 4.2.3.Final, whose
  16 modules carried 27 OSV advisories (12 HIGH / 13 MODERATE / 2 LOW), 7 of them reachable from
  the default JVM HTTP path — CVE-2026-33870 (HIGH, request smuggling), CVE-2026-42577 (HIGH,
  epoll DoS on every Linux JVM), CVE-2026-42585, CVE-2026-42580, CVE-2026-42581, CVE-2026-50020
  and CVE-2025-58056 — plus 20 in code paths this library never installs (TLS, compression,
  WebSocket, proxy, IP filtering): CVE-2025-58057, CVE-2025-67735, CVE-2026-41417,
  CVE-2026-42578, CVE-2026-42583, CVE-2026-42584, CVE-2026-42587, CVE-2026-44249,
  CVE-2026-45416, CVE-2026-45536, CVE-2026-50010, CVE-2026-55831, CVE-2026-55833,
  CVE-2026-56745, CVE-2026-56746, CVE-2026-59898, CVE-2026-59899, CVE-2026-59901,
  CVE-2026-59903, CVE-2026-59921. The 1.0.0 classpath resolves netty 4.2.17.Final, which clears
  all 27; the version now comes from zio-http 3.11.4 itself (the ZIO stack bump under *Changed*),
  and the JVM module imports `io.netty:netty-bom` at the same version (`Versions.netty`) into the
  published POM, so a consumer's resolution sees a single netty version
  — the classified native artifacts included — and a future netty advisory can be answered by
  moving that one constant ahead of zio-http. The interim direct pins of all 16 `io.netty` modules
  (in place while zio-http stayed at 3.4.0) are gone with the bump, so netty is a transitive
  dependency again and a stdio-only GraalVM build sheds it by excluding `dev.zio:zio-http_3` alone
  (see [docs/native-image.md](docs/native-image.md)). The OSV audit of the resolved 1.0.0
  classpath reports 0 advisories.

### Added

- **Project governance for 1.0** (TJC-2277, #86): `CONTRIBUTING.md`,
  `SECURITY.md` (private vulnerability reporting enabled), `CODE_OF_CONDUCT.md`
  (Contributor Covenant 2.1), `DEPENDENCY_POLICY.md`, `ROADMAP.md`, issue
  templates, and the MCP SDK-tiering triage labels. The README is slimmed to a
  quickstart plus index; transports, Tasks, custom types, platforms, spec
  coverage, and examples each have a page under `docs/`.

- **Scala Native target (experimental)** (TJC-2188, #82):
  `com.tjclp:fast-mcp-scala_native0.5_3` — stdio MCP servers compiled to
  standalone binaries via Scala Native 0.5.12 (21MB debug links in
  seconds). HTTP is excluded by design (zio-http has no Native
  artifacts): the platform provides only the `TransportBackend` given,
  so `McpServerApp[Http]` fails at compile time while
  `McpServerApp[Stdio]` works unchanged. Session/task ids come from
  `/dev/urandom` (javalib `UUID.randomUUID` doesn't link on SN); stdin
  reads via `ZStream.fromReader`. CI links the `AnnotatedServer` demo
  binary and drives it with the same stdio smoke script that gates the
  GraalVM images.

- **Mirror-based `McpEncoder` fallback**: `Out` case classes without any
  `JsonEncoder` in scope now encode (text + `structuredContent`)
  automatically; guarded by `NotGiven[JsonEncoder[A]]` so every existing
  explicit-encoder call site resolves exactly as before (TJC-2167, #78).
- `McpSchema[A]` for nested custom schema shapes and `McpInputCodec[A]`, a
  single customization point that supplies both the zio-json decoder used
  inside typed request case classes and the JSON Schema advertised for a
  custom wire type.
- **OSV advisory gate** (TJC-2329): `.github/workflows/osv.yml` queries [OSV.dev](https://osv.dev)
  for every coordinate on the production classpath of the three published modules
  (`fast-mcp-scala.{jvm,js,scalaNative}.resolvedMvnDeps` — the same coursier resolution Mill puts
  on the classpath, netty included) weekly, on every pull request that touches `build.mill`,
  `fast-mcp-scala/package.mill`, the workflow or the script, and on demand. The job fails on any
  advisory rated MODERATE or higher (GitHub Advisory Database label, else the CVSS v3 base score)
  or of unknown severity; LOW advisories are reported only, and an accepted advisory is recorded in
  `.github/osv-ignore`. Run locally with `scripts/osv-scan.sh`. GitHub's dependency graph cannot
  see Mill-resolved Maven dependencies, so this is the published classpath's CVE feed.
- **Root-import surface** (TJC-2336): `import com.tjclp.fastmcp.{*, given}` now also exports the
  settings sub-records `TaskSettings` and `LimitSettings`, the per-tool task policy `TaskSupport`
  and `TaskOwnerKey`, and the `resources/read` payload ADT `ResourceContents` /
  `TextResourceContents` / `BlobResourceContents`, so every documented fence compiles with the root
  import alone (`RootImportExportsTest` type-checks the `docs/tasks.md` and `docs/transports.md`
  fences in a root-import-only scope). It also exports every shape a handler must name to call
  the public `McpContext` / `McpServer` surface: the server→client request params and results
  (`CreateMessageRequestParams` / `CreateMessageResult` with `SamplingMessage`,
  `ModelPreferences`, `ModelHint`, `ToolChoice`; `ElicitRequestParams` /
  `ElicitRequestUrlParams` / `ElicitResult`; `ListRootsResult` / `Root`), the client identity
  snapshots `Implementation` / `ClientCapabilities`, the notification arguments `LoggingLevel` /
  `ProgressToken`, and the `completion/complete` provider types (`CompleteRequestParams`,
  `CompletionReference` with `PromptReference` / `ResourceTemplateReference`,
  `CompletionArgument`, `CompletionContext`, `Completion`). `core.wire.Tool` (the sampling
  `tools` element) is deliberately not exported — it would collide with the `@Tool` annotation —
  so a sampling request that passes tools still needs `import com.tjclp.fastmcp.core.wire.Tool`.
  Additive: an export alias and its `server.*` / `core.*` / `core.wire.*` target resolve as one
  reference, so files that already import both are unaffected.

### Changed

- **ZIO stack bump** (TJC-2357): ZIO 2.1.20 → 2.1.26, zio-json 0.7.44 → 0.10.0 (JVM, Scala.js and
  Scala Native artifacts alike) and zio-http 3.4.0 → 3.11.4 (JVM). zio-http 3.11.4 declares netty
  4.2.17.Final itself, so the 16 direct `io.netty` pins the TJC-2327 override added to the JVM
  module are removed again: netty is a transitive dependency of zio-http, the published
  `fast-mcp-scala_3` POM lists only `zio`, `zio-json`, `zio-http` and the Scala 3 library as
  dependencies plus the `import`-scoped `io.netty:netty-bom` entry (kept at `Versions.netty`,
  equal to what zio-http declares, as the single switch for a future advisory),
  and a stdio-only consumer sheds the HTTP stack by excluding `dev.zio:zio-http_3` alone (the
  two-exclusion form stays valid). Two zio-http behaviour deltas reach the wire, neither on a
  first-party path: a request netty's decoder rejects is now answered with zio-http's own status
  mapping — 431 for an over-long header block, 414 for an over-long request line, 413 for a body
  over the aggregator cap, 400 for any other decoder failure — where 3.4.0 routed every decoder
  failure through its generic 500 error-response path (this library's 413 / `-32000` body-cap
  replies and the aggregator's empty 413 are unchanged); and the channel's auto-read is paused
  while a streamed SSE body is being written, so a pipelined follow-up request is no longer read
  interleaved with it. Resolved-tree side effects: zio-schema 1.7.4 → 1.8.6, zio-prelude RC41 →
  RC48, magnolia 1.3.18 → 1.3.23, izumi-reflect 3.0.5 → 3.0.9, scala-collection-compat 2.13.0 →
  2.14.0, scala-java-time 2.6.0 → 2.7.0 (Scala.js / Scala Native). No source change was needed;
  the three platforms' test suites, the official conformance suite (both revisions, JVM, Bun and
  the GraalVM HTTP image) and the OSV audit (0 advisories) gate the pairing.
- **Misplaced annotations are a compile error** (TJC-2331, C2.8): the scan still registers only
  members declared directly on the scanned object (inherited members would break default-argument
  getter lookup and exact-overload binding), but an annotated member it skips — inherited from a
  trait or class, on a `val`, or in a nested object — is now reported by name with the rule and the
  remedy instead of silently producing an empty `tools/list` (`McpServerApp`'s quiet scan included).
  A nested annotated object next to declared members is a warning, since it may be scanned
  separately; `private` / `protected` declared members are registered as before.
- **Annotated method shapes are checked at expansion** (TJC-2331, C2.7; rejects shapes that were
  silently broken or crashed): a `@Tool` / `@Prompt` / `@Resource` method with no parameter list
  (`def m: String`), more than one parameter list (curried, or a `using` / implicit clause), type
  parameters, or more than 22 parameters is now a compile error positioned at the method, naming it
  and the fix. Before: a curried method registered its first list only and put a
  `Function1.toString` on the wire; a generic method crashed the macro ("partially applied Term"); a
  `using` clause failed with a raw `?=>` type mismatch at the object header; a no-parens method failed
  naming only its return type; a 23-parameter method registered and every call died at the
  `RefResolver` arity guard.
- **`.withOutputSchema` requires an object `Out`** (TJC-2331, C2.5; rejects a shape that was silently
  broken): `Out = String`, `Option[_]`, a collection or an enum advertised a non-object
  `outputSchema` and emitted no `structuredContent` (the spec says a tool with `outputSchema` MUST
  return a conforming one). The derived `ToolOutputSchemaProvider` now aborts at compile time naming
  the type and the remedy (wrap the result in a case class, or drop `.withOutputSchema`). Case
  classes, `Map[String, V]` and `Unit` are unaffected.
- **`McpTool` `In` must derive an object schema** (TJC-2331, C2.4; rejects a shape that was silently
  broken): `McpTool[String, _]`, `McpTool[Int, _]`, a collection, `Option`, `Either`, an enum or a
  sealed trait as `In` used to compile and advertise a non-object `inputSchema` that no MCP
  `arguments` object could ever satisfy — the tool could not be called. The derived
  `ToolSchemaProvider` now aborts at compile time: `McpTool In must be a case class (use `case class
  NoArgs()` for no arguments)`. Case classes, `Map[String, V]`, `Unit` and types with a user
  `McpSchema` / `McpInputCodec` are unaffected.
- **CI gates the 2026-07-28 requirements run on every PR** (TJC-2356): `conformance.yml` now runs
  both `scripts/conformance.sh` modes per platform — the active suite (31 scenarios / 73 checks,
  every one at the 2025-11-25 wire, empty baselines) and `--requirements 2026-07-28` (37 scored
  scenarios) — on the JVM and Bun. Until now only the active suite was gated, so no workflow sent a
  2026-07-28 request as a pass/fail check; `native.yml`'s JVM-vs-native 2026 parity step ran the
  mode, but as a diff whose `grep` filter masked the harness verdict. That step now runs under
  `pipefail` (a harness failure fails the job) and rejects an empty normalized result instead of
  diffing two empty files.
- **Legacy HTTP session cap: idle GET holders become evictable** (TJC-2355): at `maxSessions` the
  JVM adapter still evicts the longest-idle session without a live GET stream first; when every
  stored session holds a live GET, it now evicts the longest-idle of them once it has been idle
  longer than `sessionIdleTimeout` (its GET stream is closed by `Session.terminate`; clients reopen
  it as usual) instead of refusing the `initialize` with 503. The 503 remains only when no session
  qualifies under either rule, and `sessionIdleTimeout = None` keeps GET holders exempt. The
  periodic idle sweeper is unchanged (live GET streams stay exempt while capacity is free). Bun is
  unaffected (no standalone GET channel). zio-http 3.11.4 exposes no accepted-socket option, so TCP
  keepalive is not set by the server; `docs/transports.md` describes how a vanished GET peer is
  detected.
- **stdio servers log to stderr by default** (TJC-2338): on the stdio transport stdout is the wire,
  but ZIO's default logger prints there (`println` on the JVM and Scala Native, `console.log` on
  Scala.js/Bun for every level below Error), so a `ZIO.logInfo` inside a tool put a non-JSON line on
  the channel and, under load, spliced it into a reply the client could never parse. The stdio
  runner now installs the same log format on stderr: `McpServerApp[Stdio]` gets
  `Runtime.removeDefaultLoggers ++ Runtime.addLogger(StdioLogging.stderrLogger)` as its ZIO
  `bootstrap` (new `TransportRunner.bootstrap`; `McpServerApp[Http]` keeps `ZLayer.empty`), and
  `McpServer.runStdio()` makes the same swap for a plain `ZIOAppDefault` while ZIO's stock logger is
  still installed. Loggers you install yourself are never touched. Anyone who relied on ZIO log
  lines appearing on stdout must override `bootstrap` (`override val`, not `def`) — see
  docs/transports.md "stdout is the wire".
- **Behaviour changes from the security wave (pre-1.0)** (TJC-2294):
  - Resource template literal text is matched verbatim — a `.` in `file://{name}.txt` is a dot, not
    a regex wildcard. Placeholders in one path segment must be separated by literal text (`{a}{b}`
    is rejected at registration, as are duplicate placeholder names, unbalanced or nested braces,
    and `/` inside a placeholder name). Results are otherwise identical to the former greedy regex:
    within a segment each separator binds to its last occurrence, so `{name}.{ext}` on
    `archive.tar.gz` yields `name = archive.tar`, `ext = gz`. Registering a template with the same
    placeholder shape as an existing one (`users://{id}` vs `users://{userId}`) logs a warning.
  - `ResourceTemplatePattern` is now a `final class` (not a case class — no `unapply`/`copy`);
    `matches` returns `Option[Map[String, String]]`; `extractParams(uri, Regex.Match)` was removed;
    `ResourceManager.findMatchingTemplate` keeps its tuple shape.
  - Frames larger than 4 MiB (any transport) are refused unless `limits.maxFrameChars` is raised —
    sampling/createMessage results carrying large base64 images over stdio may need
    `McpServerSettings(limits = LimitSettings(maxFrameChars = 8 * 1024 * 1024))`; over HTTP the
    same result meets `maxRequestBodyBytes` (1 MiB, 413) first, so raise that in step (it must
    stay ≤ `maxFrameChars`). `LimitSettings`
    validates its values at construction (`IllegalArgumentException`). `DefaultDecodeContext` gained
    constructor parameters `(maxDepth, maxObjectFields)`; `DefaultDecodeContext.default` is
    unchanged for callers. JSON-RPC ids such as `1e30` or `1.5` are now `-32600` (`id: null`).
  - Every HTTP POST needs `Content-Type: application/json` (415 otherwise). With `allowedHosts` set,
    browser pages on another port/scheme than the listener need `allowedOrigins`. `maxSessions` is
    an `Option[Int]` (`Some(1000)` default, `None` disables). Request bodies over
    `maxRequestBodyBytes` (1 MiB) get 413.
  - Bun: `startStatefulHttp()` / `startStatelessHttp()` return a `BunHttpHandle` (`port`,
    `hostname`, `url`, `server`, `stop()`) instead of a `BunServer` and run the idle-session
    sweeper for the listener's lifetime; `startBun` is internal; `BunServeOptions.apply` now takes
    `fetch: js.Function2[js.Dynamic, js.Dynamic, js.Promise[js.Dynamic]]` (Bun calls
    `fetch(request, server)`), `maxRequestBodySize: Int`, `development: Boolean` and
    `error: js.Function1[js.Dynamic, js.Dynamic]` (source-breaking for the JS helpers and the
    facade). `startStatefulHttp()` / `startStatelessHttp()` are aliases (the mode comes from
    `settings.stateless`); their handle's `stop()` also shuts the `TaskManager` down.
  - HTTP `DELETE` and idle/session-cap eviction now call `Session.terminate`: a request still in
    flight on that session is interrupted (no reply) and its running legacy tasks are released
    (interrupted); previously tasks survived eviction until their own TTL.
  - `scanAnnotations` now fails at compile time when two annotated methods on the same object
    register the same tool name, prompt name, static resource URI, or resource template pattern
    (templates that differ only in placeholder names — `users://{id}` vs `users://{userId}` — count
    as the same pattern; a static URI and a template are never compared with each other).
    Previously this was last-writer-wins with a stderr warning, or nondeterministic template
    selection. The error names every colliding method as `name(param: Type, ...)` with its
    file:line (for objects compiled in the same run) and is also reported at the `scanAnnotations`
    call site. Fix: give one of them an explicit `name = Some(...)` / a distinct `uri`, or remove
    its annotation. `scanAnnotations[T]` also now fails at compile time when `T` is not an object's
    singleton type. The check is per scanned object: duplicates across objects, or between
    annotations and typed contracts mounted on the same server, remain a runtime overwrite
    (ToolManager, ResourceManager and now PromptManager warn on stderr).
  - Annotation `Option` arguments must be literals: `@Tool(name = Some(someVal))` (or any
    non-literal `description` / `title` / `taskSupport` / `mimeType` / `schema` / hint) is now a
    compile-time error — `@Tool(name) must be a literal Option[String] — Some(<literal>),
    Option(<literal>) or None — but was ...` — instead of being silently dropped. `final val`
    string/boolean constants are accepted.
  - `@Tool(description = Some(...))` / `@Prompt(description = Some(...))` without `name` now
    registers under the method name with that description (previously the description text became
    the registered name).
- **No more `-experimental`** (TJC-2335): fast-mcp-scala is no longer compiled with
  `-experimental`; consumers may drop the flag (annotation and typed-contract paths, all three
  platforms). The annotation macros use only stable reflect API: the five `Symbol.info` uses
  (the only `@experimental` reflect member the macros touched) became
  `Symbol.termRef.widenTermRefByName`. The Scaladoc-as-description fallback (`Symbol.docstring`,
  stable) is unchanged.
- **Scala 3.9.0 LTS** (TJC-2273): all three platforms now build with Scala 3.9.0
  (LTS, released 2026-09-03), up from 3.8.3. Companion bumps: WartRemover
  3.5.6 → 3.6.1 (first release for the 3.9.0 compiler) and the Scala.js
  linker to 1.22.0 (Scala 3.9.0 emits 1.22 IR); Scala Native stays on 0.5.12.
  CI now tests LTS JDKs only (17, 21, 25 — the non-LTS 24 is dropped).
- **mill-bun-plugin 0.2.1 → 0.3.1** (TJC-2274): Mill 1.1.x's bundled Scala.js
  linker stops at IR 1.20 and cannot link Scala 3.9 output, so the js module
  now pins `scalaJSVersion` explicitly (1.22.0) through the plugin's 0.3
  `ScalaJSModule` path. With it: `fast-mcp-scala/js/bun.lock` is committed
  and installs are frozen (regenerate via `./mill fast-mcp-scala.js.bunLock`);
  the test-only TS SDK moved from `bunDeps` to `bunDevDeps`, so the published
  `_sjs1_3` JAR no longer advertises it in a bun dependency manifest; the
  plugin manages Bun 1.4.1 itself (CI's system Bun moves to 1.4.1 to match);
  `js.test.bunTest` is replaced by the inherited `js.test` (`testForked`).
  The js test module also drops the Scala 2.13 `scalajs-scalalib` that Mill's
  isolated test-bridge resolution prepends to the test link on Scala 3.8+ —
  it shadowed the 3.9.0 stdlib and made the linker report the new
  `Option.orNull()` as non-existent.
- **Build and source layout modularized** (TJC-2198): Mill 1.1.5 → 1.1.8;
  module definitions moved out of the monolithic `build.mill` into
  `fast-mcp-scala/package.mill`, next to the code they build (task paths such
  as `fast-mcp-scala.jvm.test` are unchanged, as are all three published
  artifacts). The schema-derivation macros (`JsonSchemaMacro`, `MacroUtils`,
  `FunctionAnalyzer`) and the platform-pure examples (`HelloWorld`,
  `AnnotatedServer`, `ContractServer`, `ContextEchoServer`) moved from
  `jvm/src/` to `shared/src/`, so each module now compiles exactly
  `shared/src/` + its own platform tree instead of reaching across into
  another's — those four examples now build on all three platforms, and the
  duplicated `HelloWorldJs` is gone. The stdio serving lifecycle (session,
  single-writer stdout, outbound drainer, EOF teardown) is now shared as
  `StdioLoop`, replacing byte-identical copies in the JVM and Scala Native
  backends.
- JSON Schema derivation is now a native Scala 3 macro that emits `zio-json`
  AST values directly on JVM and Scala.js. Typed contracts no longer require
  `sttp.tapir.generic.auto.*` at call sites.
- **Release workflow dry run** (TJC-2329): `release.yml` accepts `workflow_dispatch` with a
  `version` input. A dispatch runs the full test suite and then `publishLocal` of all three
  artifacts at that version on the runner (everything the release does except PGP signing and the
  Sonatype upload) and asserts the three artifact directories exist; the Sonatype step and the
  GitHub-release job run only on a `v*` tag push, so no publishing secret is reachable from a
  dispatch. The pre-publish version check now asserts all three modules' `publishVersion` (the
  former `show a b c` form printed only the JVM module's). Every CI checkout sets
  `persist-credentials: false`.
- **Never-read `McpServerSettings` fields removed** (TJC-2336): `debug`, `logLevel`,
  `warnOnDuplicateResources`, `warnOnDuplicateTools`, `warnOnDuplicatePrompts` and `dependencies`
  were accepted and silently ignored (nothing read them; duplicate registrations always warn on
  stderr), as was the `McpServer.dependencies` copy. Construct settings by name — every shipped
  example and test already does; a positional construction that passed these fields no longer
  compiles. Removed rather than deprecated while still pre-1.0: a knob that does nothing must not
  be frozen into the 1.x line.

### Deprecated

- The six inert `@Tool` parameters `examples`, `version`, `deprecated`, `deprecationMessage`,
  `tags` and `timeoutMillis`, the matching `ToolDefinition` fields and `ToolExample` (TJC-2336):
  `@deprecated("metadata only; not emitted on the wire; removed in 2.0.0", "1.0.0")`.
  `scanAnnotations` never read them and no wire shape carries them; they stay accepted through 1.x
  and are removed in 2.0.0. `@Param(examples = ...)` is unaffected (it populates the schema's
  `examples` array). The dead `MacroUtils.parseToolParams` helper is gone.

### Fixed

- **`Out = Unit` with `.withOutputSchema` emits `structuredContent: {}`** (TJC-2331, C2.5): the
  tool advertised the empty-object `outputSchema` but emitted no `structuredContent` at all (the
  spec requires a conforming one whenever `outputSchema` is declared);
  `McpEncoder[Unit].encodeStructured` is now `Some(Json.Obj())`.
- **`Either[A, B]` parameters decode the shape their schema advertises** (TJC-2331, C2.3): when a
  side needed derivation (`Either[Color, String]`), the Mirror sum fallback produced a decoder
  wanting `{"Left":{"value":"Red"}}` while the schema advertises zio-json's `{"Left":"Red"}` — every
  schema-conforming call was rejected, bare or inside `Option` / `List` / `Map[String, _]`. An
  `Either` arm now derives both sides and summons zio-json's `Either` instance, so the annotation
  path matches the typed path and the docs' "collections derive with no givens" promise holds for
  `List`, `Vector`, `Set`, `Seq`, `Array`, `Map[String, V]` and `Either`.
- **`Set[T]` parameters derive a decoder like `List[T]`** (TJC-2331, C2.2): `Set[T]` of a derived
  element type advertised a `uniqueItems` array schema but decoder synthesis aborted with `No
  McpDecoder or derivable JsonDecoder found for type: Set[...]` (no `Set` arm; `Set` is not a
  `Seq`), while the typed path decoded it. Every decoder abort on the annotation path now names the
  parameter and states the remedy (`given JsonDecoder[T]` or `McpInputCodec[T]`) and lists what
  derives automatically.
- **`Vector[T]` parameters of derived element types no longer crash the macro** (TJC-2331, C2.1):
  an annotated `Vector[T]` parameter whose `T` needs derivation (an enum, a case class, an `Option`
  or `Either` of one) aborted expansion with an `ExprCastException` and a compiler stack trace — the
  `Seq[a]` decoder arm matched `Vector` by conformance, built a `JsonDecoder[Seq[T]]` and cast it to
  the invariant `JsonDecoder[Vector[T]]`. A dedicated `Vector` arm now derives the element decoder
  and summons zio-json's `Vector` instance (the shape the schema already advertised), and a derived
  decoder that does not fit its parameter's type (e.g. `IndexedSeq[T]`) is a compile error naming
  the parameter and the `given JsonDecoder[T]` / `McpInputCodec[T]` remedy instead of a crash.
- **`allowedHosts` parses the `Host` header fail-closed** (TJC-2354): the `Host` value must be one
  `host[:port]` authority. A value containing a comma — the `", "`-joined form of a `Host` sent
  more than once, or any second authority — is refused with 403 in either order instead of being
  matched on its first hostname, and an explicit port that is not 1..65535 decimal digits refuses
  the request whether or not an `Origin` is present (it used to be admitted as "port-less" when no
  `Origin` was sent; the `Origin` side was already fail-closed). Bracketed IPv6 authorities
  (`[::1]:8080`) are unchanged, and `allowedHosts` IPv6 entries must be written bracketed
  (`Set("[::1]")`). Same rule on the JVM and Bun backends through the shared `HostGuard`; on Bun a
  `Host: 127.0.0.1:99999` with the guard on now consistently answers the host gate's 403.
- **stdio frames are written atomically** (TJC-2338): `StdioLoop.writeLine` (JVM and Scala Native)
  emitted a reply as three `PrintStream` calls — the frame, its newline, then the flush — so any
  concurrent `System.out` writer (a stray `println`, or ZIO's stdout logger above) could land
  between the frame and its newline; the client then saw `{...}noise` plus an empty line and never
  got that reply (the dogfooding stress lost one reply per 200 calls; 90-183 of 201 under `println`
  spam). Frame and newline now go out in one call, so a foreign line can only ever land *between*
  frames. Bun already wrote `line + "\n"` in one `process.stdout.write`.
- **Legacy `tasks/result` always answers** (TJC-2353): a `tasks/result` for a task that was
  cancelled — by `tasks/cancel`, by the TTL sweep, or with its session's release, whether the task
  was already terminal or the waiter was parked when it happened — now fails with JSON-RPC
  `-32602` (`Task <id> was cancelled`, the same family as `Unknown task`; new
  `TaskCancelledError` carrier in `server.manager`). The awaiting handler used to re-raise the
  task fiber's interrupt-only cause, which the router treated as a client-cancelled request and
  answered with nothing: the streamable-HTTP SSE stream closed after at most a keepalive ping (JVM
  and Bun), stdio wrote no frame, and the TypeScript SDK's `getTaskResult` hung until its 60 s
  timeout. Real task failures keep their full cause; `tasks/get` snapshots of a cancelled task are
  unchanged (no `result` / `error` block).
- **Scala default arguments are applied on the annotation path** (TJC-2334): a `tools/call` or
  `prompts/get` that omits a parameter declared with a default (`operation: String = "add"`,
  `title: String = ""`) now invokes the method with that default — exactly what a direct Scala
  call does — instead of failing with `Key not found in map: <param>` (`isError: true` on tools,
  `-32603` on prompts). The generated handler resolves the compiler's `<method>$default$N` getter
  for every parameter flagged `HasDefault` on the annotated method itself, so the flagship
  `AnnotatedServer.calculator` / `greeting_prompt` and the README `search` / `greeting` examples
  work as documented on JVM, Scala.js/Bun and Scala Native. An omitted `Option` parameter with a
  non-`None` default now also takes that default (previously `None`). An omitted parameter without
  a default fails with `Missing required argument '<param>'`, naming the argument, in the same
  place as before (an `isError` tool result; `-32602` on prompts and resources).
- **`@Param` no longer re-requires `Option` parameters** (TJC-2334): a description-only
  `@Param("Maximum results") limit: Option[Int]` used to land in the advertised `required` array
  (the bare parameter was optional, the annotated one was not). `required` now defaults to
  `!isOption` for `@Tool` parameters, typed-request case-class fields and `@Prompt` arguments
  (whose `Option` parameters were advertised `required: true` even without `@Param`); only an
  explicit `@Param(required = true)` re-requires an `Option`. Existing `required = false` spellings
  keep working.
- **Prompt failures carry their cause** (TJC-2334): the `-32603` for a failing `@Prompt` handler
  reads `Error rendering prompt '<name>': <cause message>` instead of swallowing the cause.
- **Annotation macros bind to the annotated overload** (F4 / CWE-706, TJC-2298): `scanAnnotations`
  used to re-resolve `@Tool` / `@Resource` / `@Prompt` targets by method name and could register,
  schema-describe and invoke a different same-named overload (for example an un-annotated raw
  helper declared before the annotated wrapper). The macro now emits a reference to the exact
  annotated symbol, so the advertised `inputSchema`, the argument decoder and the invoked body
  always come from the annotated declaration. Related name-based lookups were removed too:
  `@Param(required = false)` default detection on method parameters and on typed-request
  case-class fields now uses the parameter's own default flag instead of `name$default$N` /
  `apply$default$N` lookups (a same-named sibling method or a companion `apply` overload with
  defaults no longer satisfies it).
- **Every literal spelling of an annotation `Option` argument is honoured** (TJC-2298):
  `@Tool(name = scala.Some("x"))`, `Option("x")`, `Some.apply("x")`, `new Some("x")`,
  `Some[String]("x")` and `final val` constants used to be silently ignored (the tool registered
  under the method name); they now register under the given name. The same applies to
  `description`, `title`, `taskSupport`, `mimeType`, `@Param(schema = ...)` and the boolean hints,
  and to positional `@Resource(uri, name, description, mimeType)` arguments.
- **Zero-boilerplate Scala 3 enum support** (TJC-2167, #78): enum fields —
  in typed contracts and annotation tools alike — derive string-enum JSON
  schemas (`{"type":"string","enum":[...]}`) and string-based zio-json
  codecs with no user-supplied givens, at any nesting depth, including
  through `Option`, collections, and nested case classes. User-defined
  `JsonDecoder`/`JsonEncoder`/`McpSchema` instances always win: derivation
  is macro-side and summon-first (locals planted only where the call-site
  search finds nothing), never exported givens that could shadow
  companions. Parameterized-case enums intentionally keep wrapper-object
  codecs; provide an `McpInputCodec` for a custom shape.
- **Bun SSE keepalive no longer drops a reply that lands on a heartbeat tick** (TJC-2337): with
  `keepAliveInterval` set, the Scala.js/Bun HTTP backend implemented the heartbeat as a timed `take`
  on the per-request stream queue; a tool reply arriving in the same tick as the timeout was
  discarded by the interrupted take and the stream then ended as `: ping` frames only — HTTP 200,
  nothing logged (deterministic when the handler ran for exactly one interval, intermittent at
  multiples; legacy per-request streams from the first frame, modern 2026-07-28 streams from the
  second). The heartbeat is now a fiber that offers a ping marker into the queue — the Bun twin of
  the JVM's stream merge — so the pull is a plain `take` and every reply frame is delivered.
- **Bun's `idleTimeout` no longer cuts a slow tool's reply** (TJC-2337): the Scala.js/Bun HTTP
  backend passed no `idleTimeout` to `Bun.serve`, whose 10 s default closes any connection with no
  bytes in either direction — a per-request SSE response awaiting a slow tool included. With the
  documented default `keepAliveInterval = None` a `tools/call` slower than that lost its reply: the
  socket was cut mid-stream (measured 9–12 s) and the client saw only its own request timeout
  (`-32001`). The listener now runs with `idleTimeout: 0`, disabling Bun's runtime idle close —
  parity with the JVM listener, which has none; legacy session lifetime is still governed by
  `sessionIdleTimeout` — so a quiet stream stays open until the reply. `keepAliveInterval` remains
  the knob for intermediaries with idle timers of their own.

### Removed

- Tapir, ApiSpec, Circe, and Cats production dependencies. Existing
  `sttp.tapir.Schema` overrides should migrate to `McpInputCodec`,
  `McpSchema`, `@Param(schema = ...)`, or `McpTool.withSchema`. Consumers that
  relied on Tapir, ApiSpec, sttp, Circe, Cats or jawn arriving transitively
  through `fast-mcp-scala_3` / `_sjs1_3` (they were in the RC3 POMs) must now
  declare them explicitly.
- The Scala.js TS-SDK facades (`com.tjclp.fastmcp.facades.server`) and
  `McpServer#connect`, removed in the 0.5.0 development cycle and never
  published: the library now owns the listener — use `runHttp()` /
  `runStdio()` (or `startStatefulHttp()` / `startStatelessHttp()` on Bun).
- The members deprecated at RC1, neither of which shipped in a stable release
  (TJC-2277): `ErrorCodes.ResourceNotFound` (modern resource misses use
  `InvalidParams`, `-32602`; legacy sessions keep `LegacyResourceNotFound`,
  `-32002`) and `ElicitRequestUrlParams.requiredError` (the legacy `-32042`
  helper; modern handlers use `McpContext.elicitUrl` and MRTR).
- `HostGuard.isAllowed(host, origin, allowed: Set[String])` (TJC-2296, TJC-2277): deprecated
  during the RC4 development cycle, never shipped in a stable release. Use
  `HostGuard.isAllowed(host, origin, settings: McpServerSettings)`, which matches `Origin` as a
  full origin and honours `allowedOrigins`. RC3 callers passed a `Set[String]` to the only
  overload that existed then and must migrate to the settings overload.

## [1.0.0-RC3] - 2026-08-31

### Added

- **GraalVM native-image support for stdio servers** (TJC-2114, #66): the
  non-published `nativeSmoke.stdio` Mill module builds `examples.AnnotatedServer`
  into a native binary (GraalVM 25, `--no-fallback`) with **zero hand-written
  reachability metadata**, and `scripts/native-smoke.sh` drives the full MCP
  handshake against it — including the runtime tapir→circe schema path — plus a
  netty-shed assertion (`io.netty`/`zio.http` string counts ≈ 0). A new
  PR-blocking `native.yml` workflow runs both on linux-x64 so the metadata
  story can't rot. Downstream recipe and audit loop in `docs/native-image.md`.
- **GraalVM native-image support for HTTP servers** (TJC-2114, #66): the
  `nativeSmoke.http` module compiles the conformance server (zio-http/netty)
  to a native binary with a four-flag recipe: `--install-exit-handlers`,
  `--initialize-at-run-time=io.netty` (countering netty-codec-http's blanket
  build-time-init rule, incompatible with GraalVM on JDK 25), and
  `-H:+UnlockExperimentalVMOptions -H:+SharedArenaSupport` (netty's JDK-25
  direct-buffer cleaner allocates via `Arena.ofShared` at runtime; without it
  event-loop threads die one by one and SIGTERM shutdown hangs).
  `scripts/conformance.sh native` runs the official MCP conformance suite
  against the binary: identical results to the JVM in both `active` (empty
  baseline) and `2026` modes, CI-gated in `native.yml`. Netty runs on NIO
  inside images (auto-detected; `-Dfastmcp.http.channelType` overrides).

### Changed

- **BREAKING (binary): the transport seam is split in two** (TJC-2114, #66).
  `TransportBackend` keeps `serveStdio` + `randomId`; `serveHttp` moves to the
  new `HttpTransportBackend` trait, `runHttp()` takes it as a `using`
  parameter, and the `TransportRunner[Http]` given is conditional on it. On
  the JVM the HTTP implementation now lives in `JvmHttpBackend`
  (`JvmTransportBackend` is stdio-only and netty-free); on JS
  `JsTransportBackend` provides both givens. Typical users are
  source-compatible (`import com.tjclp.fastmcp.{*, given}` puts both givens
  in scope), but code referencing `JvmTransportBackend.httpRoutes` or
  implementing `TransportBackend` directly must adjust. The payoff: a
  stdio-only program has no reachable path into the HTTP stack, so GraalVM
  native images (and DCE'd JS bundles) shed zio-http/netty entirely.
- **Netty channel type is now pinned deliberately**: `AUTO` on a normal JVM
  (unchanged behavior), `NIO` inside a GraalVM native image (where `AUTO`'s
  runtime epoll/kqueue/io_uring probing breaks closed-world analysis), with a
  `-Dfastmcp.http.channelType=nio|epoll|kqueue|auto` escape hatch.

### Removed

- The phantom `fastmcp.FastMCPMain` `mainClass` in `build.mill` (the class
  never existed) and the unused zio-schema dependencies
  (`zio-schema`/`-json`/`-derivation` had zero usages; schema derivation is
  tapir-based).

## [1.0.0-RC2] - 2026-08-28

### Fixed

- `Option` tool parameters decode via zio-json instead of a `Mirror` sum
  decoder (#64, #65).

## [1.0.0-RC1] - 2026-08-17

### Added

- **Context-aware prompt handlers**: `McpPrompt` builders gain `.contextual`
  (parity with `McpTool`), `McpServerCore.promptContextual` registers raw
  context-aware handlers, and `prompts/get` can now drive MRTR input requests
  end to end (the `input_required` sentinel raised inside a prompt reaches the
  router intact instead of being wrapped into a `-32603`).
- `McpError.inputRequired` multi-entry variant: one `InputRequiredResult` can
  batch several pending input requests (SEP-2322).
- **Official 2026-07-28 conformance**: both platforms pass
  `--requirements 2026-07-28` on conformance `0.2.0-alpha.11` (all scored
  scenarios; extension/pending scenarios are reported but unscored).
  `scripts/conformance.sh` gains an `active|2026` mode argument, and the
  ConformanceServer carries the SEP-2575/SEP-2322 diagnostic fixtures.
- **Lifecycle soak gate**: dropped `subscriptions/listen` streams and task-TTL
  expiry are proven to leave no fibers or task entries behind
  (`LifecycleSoakTest`).
- **MCP 2026-07-28 protocol path** with required `server/discover`, per-request
  protocol version/client capabilities/client identity, required `resultType`,
  and server identity on every modern result.
- **Multi Round-Trip Requests (MRTR)** for `roots/list`,
  `sampling/createMessage`, and `elicitation/create`. Tool, resource, and
  prompt handlers return `input_required`; clients retry the original request
  with `inputResponses` and a fresh JSON-RPC id.
- **`subscriptions/listen`** as a long-lived POST response stream, including
  the required first `notifications/subscriptions/acknowledged` notification
  and subscription-id metadata. Dynamic list/resource change publishers are
  not exposed yet, so the acknowledgement currently accepts only supported
  filters.
- **2026 Streamable HTTP request metadata validation** on JVM and Bun:
  `MCP-Protocol-Version`, `Mcp-Method`, conditional `Mcp-Name`, Base64 sentinel
  decoding, and schema-driven `Mcp-Param-*` values from `x-mcp-header`.
- Required cache hints (`ttlMs`, `cacheScope`) on discovery, list, and resource
  read results. Tool/resource/prompt lists are deterministic.
- W3C trace propagation metadata is preserved and available through
  `McpContext#getRequestMeta` / `requestMetadata`.

### Changed

- The latest protocol version is `2026-07-28`. Modern requests are stateless;
  `initialize`, `notifications/initialized`, protocol sessions, standalone
  HTTP GET/DELETE, SSE replay, and server-initiated JSON-RPC requests are no
  longer used on this path.
- Removed modern RPCs (`ping`, `logging/setLevel`, `resources/subscribe`,
  `resources/unsubscribe`, `tasks/list`, and `tasks/result`) now return Method
  Not Found. Modern log opt-in is carried per request in `_meta`.
- Symmetrically, modern-only RPCs (`server/discover`, `subscriptions/listen`,
  `tasks/update`) return Method Not Found on legacy sessions.
- HeaderMismatch, MissingRequiredClientCapability, and
  UnsupportedProtocolVersion now use allocated codes `-32020`, `-32021`, and
  `-32022`. Resource-not-found uses Invalid Params (`-32602`) on the
  2026-07-28 path; legacy sessions retain the reserved `-32002`.
- On the modern path, an `McpError` raised inside a tool handler escapes
  `tools/call` as a JSON-RPC protocol error (so `-32021` capability failures
  map to HTTP 400); legacy sessions keep the 0.5.0 in-band `isError: true`
  contract for every handler failure.
- The 2026 sub-capability gates (`elicitation.url`, `sampling.tools`,
  `sampling.context`) apply to modern requests only; legacy sessions keep
  accepting the bare `elicitation` / `sampling` declarations.
- The 0.5.0 startup guard for `tasks.enabled` + `stateless` HTTP is replaced
  by a runtime rejection scoped to the legacy adapter: modern bearer tasks are
  spec-legal on stateless HTTP, while legacy task requests there answer
  `-32601` (all stateless legacy clients share one session identity).
- Tasks moved from the old core draft to the optional
  `io.modelcontextprotocol/tasks` extension. Modern clients declare the
  extension once per request and may receive unsolicited flat task handles;
  `tasks/get`, `tasks/update`, and `tasks/cancel` use bearer task IDs.
- URL elicitation drops `elicitationId` on modern MRTR messages, carries its
  opaque value as `requestState`, and exposes echoed retry state through
  `McpContext.getRequestState`. The field is retained for older-protocol encoding.

### Fixed

- Modern bearer tasks (owner-less handles) are no longer visible to legacy
  protocol sessions: `tasks/list` / `tasks/result` / `tasks/cancel` from a
  legacy session cannot enumerate, read, or cancel another client's bearer
  tasks, and bearer-scope callers cannot see session-bound tasks.
- Task fibers are no longer cancelled when their creating POST's SSE stream
  closes: a task that emits progress, logs, or its status notification after
  the `CreateTaskResult` response completes now runs to completion, with
  post-response messages routed to the session's GET SSE channel.
- Stateless HTTP handlers receive the real `McpServerSettings`, so
  `keepAliveInterval` heartbeats now flow on modern POST SSE streams in
  stateless mode (both platforms).
- MRTR input keys are derived from request content
  (`input-<hash>-<occurrence>`), so parallel handler branches
  (`elicit(a) zipPar elicit(b)`) no longer collide on one key or cross-wire
  retry answers. Keys remain opaque to clients.
- An unrecognized `mcp-protocol-version` on a POST answers `-32022` with
  `data.supported` (the downgrade signal) instead of a misleading `-32602`
  about missing `_meta`.

### Compatibility

- Initialization-based versions remain available through an explicit legacy
  adapter. On HTTP, those versions retain `Mcp-Session-Id`, GET/DELETE, and the
  old task/logging/resource-subscription surface; modern requests never touch
  or mint legacy session state.
- Legacy sessions retain the full 0.5.0 behavior surface: in-band
  `isError: true` tool failures (including handler-raised `McpError`s), the
  reserved `-32002` resource-not-found code, and bare `elicitation` /
  `sampling` capability acceptance for `elicitUrl` / `createMessage`.
- Existing servers do not need to change tool/resource/prompt registration.
  Clients adopting 2026-07-28 must send the new request `_meta` and HTTP
  metadata headers.

## [0.5.0] - 2026-07-29

_Never tagged or published to Maven Central; these changes first shipped in
`1.0.0-RC1`. Kept as a section because the 1.0.0 rollup refers to it._

Highlights: **the entire MCP protocol layer is now native pure-Scala 3** — both
vendored SDKs are gone from the production classpath. The JSON-RPC core, wire
types, router, built-in handlers, middleware, and the Tasks state machine all
live in `shared/`; the JVM and Scala.js modules contribute only a single
`given TransportBackend`. The headline user-facing API (`@Tool`,
`McpTool[In, Out]`, `McpServer.typed[R]`) is unchanged; see **Removed** for the
internals that went with the SDKs. Verified against the official MCP
conformance suite: **42/42 on both platforms**, zero expected failures.

### Added

- **Server→client requests with response correlation** on session-bearing
  transports (stdio + streamable HTTP): `McpContext.listRoots()`,
  `createMessage(...)` (sampling — including the 2025-11-25 `tools` /
  `toolChoice` fields), `elicit(...)` (form mode), and `elicitUrl(...)`
  (URL mode, with `ElicitRequestUrlParams.requiredError` producing the spec's
  `-32042` error carrying `data.elicitations`).
- **Structured tool output**: `McpTool#withOutputSchema` derives an
  `outputSchema` from `Out` (`ToolOutputSchemaProvider`, both platforms) and
  every call then emits conforming `structuredContent` alongside the text
  fallback. (Annotation-path derivation from method return types is a tracked
  follow-up.)
- **Progress + logging APIs on `McpContext`**: `progressToken`,
  `sendProgress(...)`, `sendLogMessage(...)` (honoring `logging/setLevel`).
- **`completion/complete`** via `server.completion(handler)`, and opt-in
  **`resources/subscribe` / `unsubscribe`** (`resourcesSubscribe = true`) and
  **`logging/setLevel`** (`loggingEnabled = true`) — each advertised only when
  wired.
- **Transport hardening**: DNS-rebinding protection (`allowedHosts` +
  `HostGuard`, 403), `Accept` / `mcp-protocol-version` validation (absent
  version header ⇒ `2025-03-26` assumed), idle-session eviction
  (`sessionIdleTimeout`, default 30 minutes, live-GET-exempt), SSE keepalives
  (`keepAliveInterval` — previously accepted but never implemented, in any
  release), one GET SSE stream per session (409 on the second), and JSON-RPC
  error bodies (`-32000`/`-32001`) on transport-level rejections.
- **Per-request POST SSE on both platforms**: each streamable request's
  notifications and server→client sub-requests stream on its own response,
  ordered before the final reply.
- Session and task ids from the **platform CSPRNG** (`java.util.UUID` /
  Web Crypto).
- Wire completeness: `Icon.sizes`/`theme`, `PromptArgument.title`,
  `Tool.outputSchema` on `tools/list`.
- **Official conformance harness in CI**: `scripts/conformance.sh` +
  `.github/workflows/conformance.yml`, both platforms, empty
  expected-failure baselines; the TS SDK conformance client and bun are now
  pinned (1.29.0 / 1.3.14).

### Changed

- **BREAKING — native MCP core; both SDKs removed from production.** The Java MCP
  SDK (`mcp-core` + `mcp-json-jackson3`) and Jackson are removed from the JVM
  classpath, and the TypeScript `@modelcontextprotocol/sdk` is removed from the
  JS production bundle (it stays as a test-time conformance client). Wire
  (de)serialization is ZIO JSON on both platforms.
- **One `McpServer[R]` for both platforms.** The per-platform `FastMcpServer`
  (JVM) and `JsMcpServer` (JS) are replaced by a single `shared/` `McpServer`;
  each platform supplies only a `TransportBackend` given.
- **Capabilities are derived from the registered handler map.** A capability is
  advertised only when its handler is wired — so `logging` is no longer
  advertised unless a logging handler exists (the root cause of #56).
- **Tool handler failures now surface as `CallToolResult { isError: true }`**
  (with the message as text content) instead of a JSON-RPC protocol error, per
  the MCP spec. An unknown tool name still returns a protocol error.
- **Spec target is 2025-11-25.** Pre-2025-06-18 wire support is dropped.
- **BREAKING — HTTP servers bind `127.0.0.1` by default** (was `0.0.0.0`), per
  the spec's bind-localhost guidance against DNS-rebinding exposure.
  **Migration:** containerized or externally exposed deployments must set
  `McpServerSettings(host = "0.0.0.0")` explicitly.
- **Streamable POSTs must `Accept` both `application/json` and
  `text/event-stream`** (replies stream as SSE; TS SDK parity — absent `Accept`
  is still treated as accept-anything). Stateless HTTP keeps the json-only
  requirement. Only `initialize` may open a session: header-less non-initialize
  POSTs get `400`, malformed bodies `400` with a `-32700` JSON-RPC body (both
  used to mint a session and answer `200`).
- **Requests before `initialize` answer `-32600`** (`ping` exempt; the gate
  opens once `initialize` is answered; re-initialize renegotiates leniently).
  Stateless sessions are born ready.
- **Tasks transport policy**: tasks are router middleware and now work over
  **stdio** as well as streamable HTTP (the 0.4.0 stdio ban was a Java-SDK
  limitation); `tasks.enabled` with `stateless = true` **fails fast at
  startup** — stateless previously appeared to work but every client shared one
  task namespace. A task that outlives its TTL is now interrupted, terminal
  results stay pollable until the TTL sweeps them, and `tasks/list` rejects
  cursors it never issued (`-32602`).
- Transports, native: stdio + stateless HTTP + streamable HTTP (durable sessions,
  SSE, DELETE) on the JVM via pure ZIO HTTP (no `Unsafe`/Mono bridge); `Bun.serve`
  + Node stdio on Scala.js. The streamable `GET` SSE *push* channel is JVM-only
  for now; the JS transport returns `405` for `GET` (spec-allowed — per-request
  POST SSE carries server→client traffic on both platforms).

### Removed

- The deprecated `FastMcpServerSettings` alias (use `McpServerSettings`).
- **`FastMcpServer` and `JsMcpServer`** (never deprecated — they went with the
  SDKs they wrapped). **Migration:** construct via `McpServer("name")` /
  `McpServer.typed[R]("name")`; bare type references become `McpServer[Any]`.
- **`JacksonConverter`, `DeriveJacksonConverter`, `JacksonConversionContext`**
  (the Jackson decode path is gone). **Migration:** supply a
  `given JsonDecoder[T]` — the shared zio-json derivation
  (`codec/McpDecoders.scala`) turns it into the `McpDecoder[T]` contracts use.
  Note `java.time` fields no longer decode for free; give them a `JsonDecoder`.
- **`JsMcpContext`** — the shared `McpContext` now carries client info,
  capabilities, progress, logging, and server→client requests on both platforms.
- **Content ADT reshape** (spec alignment): `audience`/`priority` moved off the
  content constructors into `annotations` (`ContentAnnotations`), and
  `EmbeddedResourceContent` is replaced by `ResourceContents`
  (`TextResourceContents` / `BlobResourceContents` in `com.tjclp.fastmcp.core.wire`, with
  `mimeType: Option[String]` and plain-`String` `text` / `blob`). `Content` also gained the
  `AudioContent` and `ResourceLink` cases, so exhaustive matches over the 0.4.0 shape need two
  more cases (see `[1.0.0] ### Upgrading`).
- The Scala.js TS-SDK facade package `com.tjclp.fastmcp.facades.server` and
  `McpServer#connect(transport)` went with the vendored SDK — the library now owns the listener
  (migration under `[1.0.0] ### Removed`).
- Stale GraalVM native-image reachability metadata (it described the removed
  Java SDK + Jackson reflection). Regenerate with the `native-image-agent`
  against a native-core server if you build native images.

### Fixed

- **#56** — the server no longer advertises a `logging` capability when no
  logging handler is registered, on every transport (stdio, stateless HTTP,
  streamable HTTP). Verified end-to-end on both platforms.
- **Spec error codes at the dispatch boundary**: unknown `resources/read` URIs
  now answer `-32002` with `data.uri` (was `-32603`); unknown prompts, unknown
  task ids on `tasks/result`, and the task concurrency cap answer `-32602`
  (were `-32603` / `-32002` / `-32603`; 0.4.0 parity restored for the task
  codes).
- **`notifications/cancelled` now closes the request's SSE stream** instead of
  holding the HTTP connection open forever; client disconnects mid-request
  interrupt the handler on JS too (ReadableStream `cancel` hook). The
  `initialize` request cannot be cancelled (spec).
- **Task TTL expiry interrupts still-running work** instead of orphaning an
  invisible daemon fiber whose task polls as "Unknown task".
- **JSON-RPC envelope hardening**: a request with explicit `id: null` answers
  `-32600` (it used to decode as a droppable notification); missing/wrong
  `jsonrpc` version, fractional ids, and non-string methods answer `-32600`
  with the id echoed where recoverable; `tools/call` with a non-object
  `arguments` answers `-32602` (used to become an empty argument map).
- **stdio frames dispatch concurrently**, so a handler awaiting a
  server→client response (roots/sampling/elicitation) no longer deadlocks the
  read loop; both stdio loops interrupt their outbound drainer at EOF.
- `Task.ttl` encodes as an explicit `null` when absent (2025-11-25 requires
  present-and-nullable; strict TS-SDK clients rejected the omitted key).
- The `Content` wire discriminator uses `@jsonHint` values (`"text"`,
  `"image"`, ...) — a latent bug in the pre-native codec that never reached the
  wire while Jackson owned serialization.
- `tasks/list` with no `params` now decodes (optional cursor) instead of failing
  with `-32602`.

## [0.4.0] - 2026-05-27

Highlights: a type-safety overhaul that threads the ZIO environment `R`
through the entire server stack, plus a fix for issue #56.

### Added

- **End-to-end ZIO environment threading for handlers (`R`-aware servers).**
  `@Tool` / `@Resource` / `@Prompt` methods — and typed-contract handlers —
  can now return `ZIO[R, E, A]` with `R ≠ Any`. Construct the server with
  `McpServer.typed[R]("name")` (or `FastMcpServer.typed[R]`) and provide the
  layer once at the boundary: `server.runHttp().provide(Client.default)`.
  No more wrapping every method body in its own `.provide(...)`. Closes #55.
- **Compile-time `R`-mismatch errors from the annotation macros.** If a
  `@Tool` / `@Resource` / `@Prompt` method requires an `R` the server can't
  satisfy, the macro now emits a targeted compile-time error pointing at the
  offending handler, instead of failing at runtime when a missing layer is
  encountered. Replaces the previous blanket `errorAndAbort` on any
  `ZIO[R, ...]` return type.
- **Typed contract factories accept an explicit environment type.**
  `McpTool[In, Out, R]`, `McpPrompt[In, R]`, `McpTemplateResource[In, R]`,
  and `McpStaticResource.withEnv[R]` cover the typed paths. Existing
  no-environment arities (`McpTool[In, Out]`, `McpPrompt[In]`,
  `McpStaticResource`, `McpTemplateResource[In]`) remain source-compatible.

### Changed

- **`McpServerCore`, `FastMcpServer`, `JsMcpServer`, the managers, and the
  typed-contract handlers are now parameterized on `R`.** The default
  `McpServer("name")` factory still returns the `R = Any` form for
  back-compat; explicit type application (`FastMcpServer[Client]("name")`)
  or `McpServer.typed[R]("name")` gives a typed server.
  **Migration:** code that referenced `FastMcpServer` or `JsMcpServer` as
  bare types now needs `FastMcpServer[Any]` / `JsMcpServer[Any]`.
- **Handler dispatch captures `ZIO.runtime[R]` once at server entry and
  runs every handler effect on that runtime.** This is how the user's
  `.provide(layer)` at the server boundary reaches every handler
  invocation, including forked daemon fibers used by `TaskDispatcher` (JVM)
  and `TaskManager.create` (JS) — they inherit the surrounding runtime via
  `forkDaemon`.

### Fixed

- **Stop advertising the `logging` capability on the stateless HTTP transport.** The Java MCP
  SDK 1.1.1 stateless server never registers a `logging/setLevel` handler, so spec-compliant
  clients (e.g. MCP Inspector) would call the advertised method and receive HTTP 400 with
  `Missing handler for request type: logging/setLevel`. `FastMcpServer` now passes `null` for
  the `logging` argument when building `ServerCapabilities`, matching the JS path which never
  advertised it. The stateful HTTP and stdio paths still cosmetically advertise `logging:{}`
  because the underlying Java SDK forces `.mutate().logging().build()` at
  `McpAsyncServer.java:136,164`; there the SDK auto-registers a no-op handler so clients do
  not see a 400. Closes #56.

## [0.3.2] - 2026-04-28

### Added

- **Experimental MCP Tasks API exported at the top level.** The 2025-11-25 Tasks surface is now available from the root package exports.

### Fixed

- **Effectful annotation handlers now execute their returned effects.** `@Tool`, `@Resource`, and `@Prompt` macro-generated handlers now run returned `ZIO`, `Try`, and `Either` values instead of treating them as plain return payloads.

## [0.3.1] - 2026-04-22

### Added

- **`BunPublishModule` mixin on the Scala.js artifact.** `fast-mcp-scala_sjs1_3` now publishes with `META-INF/bun/bun-dependencies.json` embedded in the JAR, listing the runtime JS dependencies (`@modelcontextprotocol/sdk@1.29.0`, `zod@4.3.6`, `zod-to-json-schema@3.25.1`). Downstream Scala.js consumers that use `BunScalaJSModule` (from `mill-bun-plugin` 0.2.0+) pick these up automatically via `classpathBunManifests` — no need to redeclare the SDK in their own `bunDeps`. Manifest-only by default (cross-platform safe); set `bunPublishVendoredRuntime = true` to also embed a resolved `node_modules/` tree.

## [0.3.0] - 2026-04-22

### Added

- **GraalVM native-image reachability metadata** shipped with the JVM artifact at `META-INF/native-image/com.tjclp/fast-mcp-scala_3/reachability-metadata.json`. Covers Jackson record introspection over `io.modelcontextprotocol.spec.McpSchema$*`, zio-json's derivation, reactor-core, izumi-reflect, and `JacksonConversionContext`. Downstream apps can now build a working `native-image` of a fast-mcp-scala stdio server with zero hand-written config — just add `mill.javalib.NativeImageModule` and `jvmId = "graalvm-community:25.0.1"`. Covers initialize / notifications/initialized / tools/list / tools/call / ping / resources/list / prompts/list — the full protocol surface the Claude Agent SDK exercises during handshake.

See the `[0.3.0-rc4]` section below for the cumulative rc1..rc4 changes rolled into this release (shared typed contracts, `McpServerApp` sugar, Jackson 3 migration, cross-platform Scala.js split, unified HTTP transport, MCP Tool Annotations, `$schema` key fix).

### Removed

- The `@ToolParam`, `@ResourceParam` and `@PromptParam` annotations, deprecated in favour of the
  single `@Param` annotation (`@since 0.2.1`), were removed (#34). Replace each with `@Param`;
  the parameter shape (`description`, `example`, `required`, `schema`) is unchanged.

## [0.3.0-rc4] - Strip `$schema` root key from tool inputSchema

### Fixed

- **`$schema` root key in generated tool `inputSchema` breaks Anthropic clients.** Tapir's `TapirSchemaToJsonSchema` emits a `"$schema": "http://json-schema.org/draft/2020-12/schema#"` annotation on every generated schema. Anthropic validates tool `input_schema` keys against `^[a-zA-Z0-9_.-]{1,64}$`, so the leading `$` triggers `invalid_request_error` in Claude Code and an opaque `model_request_failed_error` in Claude managed agents — killing the session before any tool call runs. `MacroUtils.resolveJsonRefs` now strips the root `$schema` key alongside `$defs`. See issue #44.
- **`McpServerApp[T, Self]` annotation scan.** The rc2 tag shipped with a silent bug: the inline `scanAnnotationsQuiet[Self]` call expanded with `Self` still abstract at the trait compile site, so every `@Tool` / `@Prompt` / `@Resource` method on a subclass was invisible to MCP clients. rc3 introduces a `SelfScan[Self]` typeclass whose `inline given` expands at the subclass's instantiation site — where `Self` is concrete — so the macro sees the real singleton and registrations fire. No subclass code changes required.

### Deprecated

- **`0.3.0-rc2` is broken.** The artifact exists on Maven Central but the `McpServerApp` sugar trait does not register annotated methods. Do not use it — skip straight to rc4.
- **`0.3.0-rc3` is broken on Anthropic clients.** Every tool registered via `@Tool` or `McpTool` ships a `$schema` root key in its `inputSchema` that Anthropic's tool_use validator rejects — Claude Code surfaces `invalid_request_error`, and Claude managed agents surface an opaque `model_request_failed_error` that kills the session before any tool call runs. Do not use rc3 with Anthropic clients — skip to rc4.

### Added
- **`McpServerApp[T, Self]` sugar trait** — declarative entry point for building MCP servers. Extend on a top-level object; transport is a phantom type parameter (`Stdio` / `Http`); no `override def run`, no `import zio.*`, no ZIO ceremony in user code. Eight-line Hello World.
- **`Transport` marker types + `TransportRunner[T]` typeclass** — compile-time dispatch from transport parameter to `runStdio()` / `runHttp()`. Future transports slot in as a new case object + new given.
- **`ToHandlerEffect[F[_]]` typeclass** — lifts plain values, `ZIO[Any, E, _]` (any `E <: Throwable`), `Either[Throwable, _]`, or `scala.util.Try` into the internal ZIO handler shape. Bring your own given for other effect systems (`cats.effect.IO`, Monix, ...).
- **`AsResourceBody[A]` typeclass** — witnesses `String` / `Array[Byte]` for resource handler returns so pure-value `McpStaticResource(uri)("hello")` works without union-type annotations.
- **`McpServerCoreFactory` typeclass** — platform-neutral factory with given instances on JVM (builds `FastMcpServer`) and JS (`JsMcpServer`). Lets shared code construct the right concrete server without linking against platform types.
- **`scanAnnotationsQuiet[T]` macro overload** — variant of `scanAnnotations` that suppresses the "no annotations found" warning. Used internally by `McpServerApp` so contract-only servers don't flag it.

### Changed (breaking)
- **`McpServerPlatform` → `McpServerCore`.** The `type McpServer = McpServerPlatform` alias is retired. Users who annotated variables as `McpServer` (the type) change to `McpServerCore`. The platform-specific `object McpServer` factory (`McpServer("name", "0.1.0")`) is unchanged.
- **`FastMcpServerSettings` → `McpServerSettings`.** A deprecated type alias + val alias stays for one release cycle to ease the rename.
- **Typed contract factories collapsed.** `McpTool.derived`, `derivedContextual`, `withDefinition`, `contextualWithDefinition` removed from the public API. Replaced by a single `McpTool[In, Out](name, ...) { handler }` primary factory (Builder pattern — schema auto-derived from `ToolSchemaProvider[In]`) and `McpTool.withSchema` for hand-written JSON schemas. Same shape for `McpPrompt`, `McpStaticResource`, `McpTemplateResource`.
- **`McpTool` / `McpPrompt` / `McpTemplateResource` case classes** now carry their decoder/encoder as `private[fastmcp]` fields, stored at construction time. `McpServerCore.tool(contract)` / `.prompt(contract)` / `.resource(contract)` no longer require `using McpDecoder / McpEncoder` at the call site — they read from the contract.
- **Six macro files consolidated into `shared/src/.../macros/`.** `AnnotationProcessorBase`, `MapToFunctionMacro`, `PromptProcessor`, `RegistrationMacro`, `ResourceProcessor`, `ToolProcessor` now live once, target `Expr[McpServerCore]`, and compile for both platforms. `MapToFunctionMacro` stays per-platform (Jackson vs zio-json divergence). Deletes ~620 duplicate lines net.

### Migration

```scala
// Before (0.3.0-rc1)
object HelloWorld extends ZIOAppDefault:
  @Tool(name = Some("add"))
  def add(a: Int, b: Int): Int = a + b

  override def run: ZIO[Any, Throwable, Unit] =
    for
      server <- ZIO.succeed(FastMcpServer("HelloWorld", "0.1.0"))
      _      <- ZIO.attempt(server.scanAnnotations[HelloWorld.type])
      _      <- server.runStdio()
    yield ()

// After (0.3.0-rc4)
object HelloWorld extends McpServerApp[Stdio, HelloWorld.type]:
  @Tool(name = Some("add"))
  def add(a: Int, b: Int): Int = a + b
```

```scala
// Before
val addTool = McpTool.derived[AddArgs, AddResult](name = "add") { args =>
  ZIO.succeed(AddResult(args.a + args.b))
}

// After — pure value
val addTool = McpTool[AddArgs, AddResult](name = "add") { args =>
  AddResult(args.a + args.b)
}
// — or keep using ZIO; `given zio` lifts it transparently
val addTool = McpTool[AddArgs, AddResult](name = "add") { args =>
  ZIO.succeed(AddResult(args.a + args.b))
}
```

```scala
// Before
val settings = FastMcpServerSettings(port = 8090)
val server: McpServer = concrete

// After
val settings = McpServerSettings(port = 8090)
val server: McpServerCore = concrete
```

## [0.2.3] - Bug Fix Release (2026-02-16)

### Fixed
- Exit cleanly on stdin EOF instead of hanging forever (#25)

### Changed
- Updated Scala from 3.7.4 to 3.8.1
- Updated MCP SDK from 0.17.0 to 0.17.2
- Updated WartRemover from 3.4.1 to 3.5.5

## [0.2.2] - Annotation Enhancements (2026-01-12)

### Added
- Made `@Param` `examples` field functional with `List[String]` (#23)
- Made `@Param` annotation `example`, `required`, and `schema` fields functional (#22)

## [0.1.1] - `RefResolver` Patch (2025-05-08)

### Fixed
- Fixed `RefResolver` to handle functions with more than 3 arguments
- Added explicit support for functions with 4-22 arguments
- Added clear error message when attempting to use more than 22 arguments (Scala's built-in limit)

## [0.1.0] - Initial Release (2025-04-25)

### Added
- Initial public release of FastMCP
- Support for Scala-native MCP function tools
- JSON Schema generation for function parameters
- Runtime function resolution
