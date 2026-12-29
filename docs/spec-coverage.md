# Spec coverage

← [README](../README.md) · see also [2026-07-28 upgrade guide](./2026-07-28-upgrade.md) · [CHANGELOG](../CHANGELOG.md)

## Protocol targets

The native path targets **MCP 2026-07-28** and retains an initialization-based compatibility
adapter for the older revisions listed in `Protocol.LegacyProtocolVersions`
([`Protocol.scala`](../fast-mcp-scala/shared/src/com/tjclp/fastmcp/core/Protocol.scala)):
2025-11-25, 2025-06-18, 2025-03-26, 2024-11-05, and 2024-10-07. `server/discover` advertises all
of them, newest first.

### Fields by revision on `tools/list`

A `tools/list` entry carries the fields of the revision the client speaks — the one `initialize`
negotiated on a legacy session, 2026-07-28 on a modern request — and no field that revision does
not define (since 1.1.0; before, every session was sent every field):

| `Tool` field | Sent to |
|---|---|
| `name`, `description`, `inputSchema` | every revision |
| `annotations` | 2025-03-26 and later |
| `title`, `outputSchema`, `_meta` | 2025-06-18 and later |
| `icons` | 2025-11-25 and later |
| `execution` (`taskSupport`) | 2025-11-25 only (2026-07-28 removed it) |

So a 2024-11-05 or 2024-10-07 client gets `name`, `description` and `inputSchema`. A 2025-03-26
client still sees a tool's display title, as `annotations.title`. The projection is on the list
entry only: `tools/call` results are unchanged, and a tool with an `outputSchema` still returns
`structuredContent` to an older client, which ignores it. The legacy **stateless** adapter has no
`initialize` and so nothing negotiated: there the revision is the one the request's
`MCP-Protocol-Version` header names, and 2025-03-26 for a request without the header (the
specification's rule for a missing header).

## Coverage matrix (MCP 2026-07-28)

| Capability | Status |
|---|---|
| Tools (list, call) + Tool Annotations/hints | ✅ |
| Structured tool output (`outputSchema` + `structuredContent` via `.withOutputSchema`) | ✅ |
| Static resources & resource templates | ✅ |
| Prompts with arguments | ✅ |
| Stateless per-request metadata + `server/discover` | ✅ |
| Required `resultType` + cache hints | ✅ |
| `McpContext` (client info, capabilities, progress, trace metadata) | ✅ |
| Stdio transport | ✅ |
| Streamable HTTP (stateless POST + request-scoped SSE) | ✅ |
| Legacy initialize/session/GET/DELETE HTTP adapter | ✅ |
| `Mcp-Method`, `Mcp-Name`, and `x-mcp-header` validation | ✅ |
| Progress notifications | ✅ |
| MRTR for Roots, Sampling, and Elicitation | ✅ |
| Completion (`completion/complete`) | ✅ |
| `subscriptions/listen` handshake and stream lifecycle | ✅ |
| Change notifications: `notifications/tools|prompts|resources/list_changed`, `notifications/resources/updated` | ✅ (opt-in, `McpServerSettings.changeNotifications`): `server.notifyToolsListChanged` / `notifyPromptsListChanged` / `notifyResourcesListChanged` / `notifyResourceUpdated(uri)`, and registration publishes by itself. Delivered on `subscriptions/listen` streams (stdio and every HTTP backend) and to legacy sessions (stdio; the GET stream on the JVM and Scala Native backends). Not delivered to a legacy session on Bun HTTP or on the legacy stateless adapter, which have no out-of-request channel; `listChanged` is not advertised there. No graceful-closure result at server shutdown. [transports.md](./transports.md#change-notifications) |
| Per-request log level | ✅ (opt-in) |
| Deprecated Roots, Sampling, Logging legacy surfaces | ✅ (compatibility only) |
| Cancellation (`notifications/cancelled`) | ✅ |
| Tasks extension | ✅ (opt-in). Tasks wait for input in `input_required` and resume on `tasks/update`; `tasks/get`/`update`/`cancel` require the `io.modelcontextprotocol/tasks` client capability (`-32021`) and a matching `Mcp-Name: <taskId>` over HTTP; a legacy `params.task` on a 2026-07-28 request is ignored; `tasks/cancel` and `tasks/update` are acknowledgements; `tasks/cancel` waits at most `TaskSettings.cancelGraceMs` for a body that does not stop. A typed contract can gather input over MRTR on the creating request and then return a task (SEP-2663 "Composition with Multi Round-Trip Requests": `McpTool.withDeferredTask` + `McpContext.continueAsTask`). The 2025-11-25 `tasks` capability declares `list`, `cancel` and `requests.tools.call`. `notifications/tasks` is sent on a `subscriptions/listen` stream that names the task's id. Reference: [tasks.md](./tasks.md). |
| Skills extension (`io.modelcontextprotocol/skills`, SEP-2640: `skills/list`, `skills/get`, `resources/directory/read`, skill files as resources) | ✅ (declared when a skill/provider is registered or `SkillSettings.enabled`); `specification/beta/skills.mdx` at `ext-skills@1556add7` (blob `9c71c420`); both protocol eras; pinned sources and requirement-to-test matrix in [skills-conformance.md](./skills-conformance.md) |
| MCP Apps extension (`io.modelcontextprotocol/ui`, SEP-1865: `ui://` resources, a tool's `_meta.ui`) | ✅ server side of the stable revision 2026-01-26 (`ext-apps@28501ce9`, blob `43fef209`): `McpUiResource` serves a view as `text/html;profile=mcp-app` with `_meta.ui` (`csp`, `permissions`, `domain`, `prefersBorder`) on the `resources/read` contents item, optionally unlisted; `McpTool.withUi` writes `_meta.ui.resourceUri` / `visibility`; a reference to a resource the server does not serve fails startup; `McpContext.clientSupportsUi` reads the client's `mimeTypes`; the extension is declared when a UI resource or a UI tool is registered. Visibility filtering, the sandbox and the `ui/*` messages are the host's. Draft-only fields (entrypoints, display modes) are not typed. Both protocol eras; pinned sources and requirement-to-test matrix in [apps-conformance.md](./apps-conformance.md); guide: [apps.md](./apps.md). |
| Events extension (`io.modelcontextprotocol/events`, SEP-3415, Beta) | ✅ `events/list`, `events/poll`, `events/stream`, `notifications/events/list_changed`, and `events/subscribe` / `events/unsubscribe` when `EventSettings.webhooks` is set (`McpEvent`, `ext-events@537c03d0`, blob `a9550a57`), 2026-07-28 only, declared when an event type is registered. Matrix: [events-conformance.md](./events-conformance.md); guide: [events.md](./events.md). |
| Extensions (SEP-2133; lifecycle SEP-3392) | ✅ `McpExtension` registers an extension: its settings are declared under `capabilities.extensions[id]` in `server/discover` and the legacy `initialize` result, its methods are routed on both protocol paths, a required client declaration is enforced with `-32021` on 2026-07-28, and a `revision` must match exactly. `McpContext.clientExtension` reads the client's declaration. Reference: [extensions.md](./extensions.md). |
| DNS-rebinding / browser-origin protection (`allowedHosts`, `allowedOrigins`) | ✅ (on by default for a loopback bind; on a non-loopback bind for connections on loopback, the rest needs `allowedHosts` and startup warns without it; opt-out `dnsRebindingProtection = false`) |
| Input limits (`limits: LimitSettings`) + HTTP body / session caps (`maxRequestBodyBytes`, `maxSessions`) | ✅ (on by default) |
| Legacy session idle eviction + SSE keepalives | ✅ |
| SSE `retry` field on the legacy adapter (SEP-1699, 2025-11-25) | ✅ (opt-in: `sseRetryInterval`) |
| SSE priming event, event ids, `Last-Event-ID` resumption (SEP-1699, 2025-11-25) | ❌ by design: removed in 2026-07-28; a broken request is stopped, not kept. See [transports.md](./transports.md#sse-retry-sseretryinterval) |

The deliberately unimplemented pieces (no dynamic subscription publishers, no task-status notifications for modern bearer tasks — legacy 2025-11-25 sessions
do receive `notifications/tasks/status` — no authorization server) are enumerated in the upgrade
guide's [Deliberate boundaries](./2026-07-28-upgrade.md#deliberate-boundaries).

## How coverage is verified

- **Official MCP conformance suite.** [`scripts/conformance.sh`](../scripts/conformance.sh) boots
  the cross-platform `ConformanceServer` over streamable HTTP and drives it with
  `@modelcontextprotocol/conformance`. The `active` mode runs the harness's active suite at
  `--spec-version 2025-11-25` (without it, harness 0.2.0 targets 2026-07-28 only) — 31
  scenarios, 73 checks, every one at the 2025-11-25 wire — against the per-platform
  expected-failure baseline; the `2026` mode runs `--requirements 2026-07-28`, exactly the
  scenarios that revision requires (37 scored, 118 checks; the harness reports but never scores
  the 13 extension and pending scenarios, the ten `tasks-*` ones among them — the script does:
  all 13 pass, and it fails the mode when one of them fails), and is the only run of the two that
  sends 2026-07-28 requests; the `skills` mode runs the
  three Skills extension scenarios (`sep-2640-skills-enumeration`, `-manifest`, `-directory`: 32, 6
  and 7 checks at the 2026-07-28 wire), one harness run each, and fails on any failed, warning or
  skipped check. Baselines live in
  [`conformance/`](../conformance/) and are kept **empty** on every platform, so any regression
  fails the gate. [`conformance.yml`](../.github/workflows/conformance.yml) runs all three modes on
  every PR for the JVM, Bun and Scala Native — **73/73** active checks, **37/37** scored 2026-07-28
  scenarios and **45/45** skills checks on each; [`native.yml`](../.github/workflows/native.yml)
  runs the same server as a GraalVM native image: the active suite against the unchanged JVM
  baseline, the 2026-07-28 run as a scenario-by-scenario parity diff against the JVM, and the
  skills mode.
- **Harness pin.** The suite version is pinned in [`conformance/package.json`](../conformance/package.json)
  (currently `0.2.0`) and frozen
  by the integrity-hashed [`conformance/bun.lock`](../conformance/bun.lock); the script installs it
  with `bun install --frozen-lockfile` (Bun ≥ 1.4) and runs the installed binary, never `bunx`.
  Bumps are deliberate and recorded in the upgrade guide's gate ledger.
- **Real client over stdio.**
  [`ConformanceTest.scala`](../fast-mcp-scala/js/test/src/com/tjclp/fastmcp/conformance/ConformanceTest.scala)
  drives the official TypeScript SDK client against `AnnotatedServer` over stdio.
- **Bun HTTP routing.**
  [`JsServerHttpTest.scala`](../fast-mcp-scala/js/test/src/com/tjclp/fastmcp/conformance/JsServerHttpTest.scala)
  covers Bun HTTP routing, the legacy session lifecycle, and `HostGuard`.
- **Native stdio smoke.** [`scripts/native-smoke.sh`](../scripts/native-smoke.sh) drives a stdio
  binary (GraalVM or Scala Native) through the full handshake with raw JSON-RPC and `jq`.

See the [CHANGELOG](../CHANGELOG.md) for release-by-release changes.
