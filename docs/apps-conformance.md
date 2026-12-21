# MCP Apps — conformance, pinned sources and test matrix

← [README](../README.md) · [MCP Apps guide](./apps.md) · [Spec coverage](./spec-coverage.md)

This page records which revision of the MCP Apps extension the implementation follows, maps every
server-side requirement to the test that locks it, and states what was decided where the
specification is silent. It is the evidence behind the ✅ in [spec-coverage.md](./spec-coverage.md).

## Pinned sources

| Source | Revision used | Notes |
|---|---|---|
| **Normative extension spec** — `modelcontextprotocol/ext-apps`, `specification/2026-01-26/apps.mdx` (SEP-1865, "Status: Stable (2026-01-26)") | repository commit **`28501ce9f6db6f3adf170915ebdbb2dac6915da3`** (`main` head on 2026-12-20); the file was last changed by `298e884ec3f02daba085acdb02042d73bd00b355` (2026-01-26); Git blob SHA of the file **`43fef209d449c5456808ec82da8fb012c3b9b678`** | read on 2026-12-21; § below refers to its headings |
| Draft of the next revision — same repository, `specification/draft/apps.mdx` | same commit; blob `ec4f535cd33911aecee486d91e3ea5fab7ffa54d` | read only to know what to leave out: see [Not in the stable revision](#not-in-the-stable-revision) |
| Extensions overview — `modelcontextprotocol/modelcontextprotocol`, `docs/extensions/overview.mdx` | repository commit `4f01812225e7f3862d9ebf19de6b8e173e253102` (`main` head on 2026-12-19); blob `2af4da78c82609826b6dd8c1a321e4ff895c8e64` | the source of the server's declaration (row 11) |
| Reference server helpers — `modelcontextprotocol/ext-apps`, `src/server/index.ts` | same ext-apps commit; blob `a78e047ebc061658c47f036e0185f44089250618` | consulted for behaviour the page leaves open; not normative. Differences are listed under [Decisions](#decisions) |
| Base protocol — MCP 2026-07-28 and the legacy adapter | as implemented by this repository | `Tool._meta`, `Resource`, `TextResourceContents._meta` / `BlobResourceContents._meta`, `capabilities.extensions` |

There is no upstream conformance scenario for MCP Apps in the pinned harness
(`@modelcontextprotocol/conformance` 0.2.0), so the matrix below is the whole of the evidence.

## Requirement → test matrix

Server requirements of the stable page. `McpAppsSpec` is in `shared/test/src` and runs on the JVM,
on Scala.js/Bun and in the Scala Native test binary; its test names start with the row numbers.
Each wire assertion is made on a 2026-07-28 request and on a 2025-11-25 session.

| # | Requirement (§) | Kind | Test(s) |
|---|---|---|---|
| 1 | A UI resource's "URI MUST start with `ui://` scheme" (§UI Resource Format, Content Requirements) | server MUST | `McpAppsSpec` "R1: a UI resource URI must use the ui:// scheme" (`McpUiResource`, `McpUiResource.withEnv` and `withUi` refuse anything else), "R1-R3: resources/list declares…" |
| 2 | "`mimeType` MUST be `text/html;profile=mcp-app`" | server MUST | "R1-R3…" (the string as it is on the wire, parameter included), "R4-R5…", "R2, R9: a reference to a resource of another MIME type…" |
| 3 | UI resources are "declared using the standard MCP resource pattern": `uri`, `name`, optional `description`, `mimeType` on `resources/list` | server | "R1-R3: resources/list declares the ui:// resource with the MCP Apps MIME type" (the whole entry) |
| 4 | "Content MUST be provided via either `text` (string) or `blob` (base64-encoded)", returned by `resources/read` | server MUST | "R4-R5: resources/read returns the HTML as text…", "R5: … bytes are sent as blob" |
| 5 | `_meta.ui` on the contents item: `csp` (`connectDomains`, `resourceDomains`, `frameDomains`, `baseUriDomains`), `permissions` (`camera`, `microphone`, `geolocation`, `clipboardWrite`, each `{}`), `domain`, `prefersBorder`; all optional | server | "R4-R5…" (the whole contents item), "R5: the members of _meta.ui are written in the specification's order, unset ones left out", "R5: a UI resource that states no metadata has no _meta…" |
| 6 | "Servers MAY omit UI-only resources from `resources/list`" (§Resource Discovery, Behavior) | server MAY | "R6: an unlisted UI resource is absent from resources/list and still read" (and the server still declares `resources`) |
| 7 | A tool is associated with a UI resource through `_meta.ui.resourceUri`; `resourceUri` and `visibility` are both optional (§Resource Discovery) | server | "R7-R8: tools/list carries _meta.ui; visibility is written only when stated" (typed contracts and `@Tool(meta = ...)`), "R7: a tool may state a visibility without a resource" |
| 8 | `visibility` is an array of `"model"` / `"app"`, default `["model", "app"]` when omitted; filtering is the host's ("Host MUST NOT include…", "Host MUST reject…") (§Visibility) | server shape; host MUST | "R7-R8…", "R8: an app-only tool is still listed and callable: visibility is the host's to enforce" |
| 9 | "Resource MUST exist on the server" (§Resource Discovery, Behavior) | server MUST | "R9: a tool registered before its UI resource, and after it, both build", "R9: McpServerApp registers tools before resources, and builds", "R9: a dangling reference fails the build with the tool and the URI named" (typed, annotated, `McpServerApp`), "R9: registering the missing resource afterwards…", "R9: a ui:// template that matches the reference satisfies it", "R2, R9: a reference to a resource of another MIME type, scheme or JSON type is refused" |
| 10 | "Host MUST use `resources/read` to fetch the referenced resource URI" | host MUST; the server answers the ordinary `resources/read` | "R4-R5…", "R6…"; `AppsServerExampleTest` |
| 11 | "Clients and servers negotiate MCP Apps support through the standard MCP extensions capability mechanism" (§Capability Negotiation); the page defines the client's declaration only | see [Decisions](#decisions) | "R11: a server with a UI resource declares the extension on both protocol paths", "R11: the declaration sits next to a registered extension's", "a server without UI declares nothing and sends what it always sent", "the identifier io.modelcontextprotocol/ui cannot be registered as an extension" |
| 12 | "Servers SHOULD check client capabilities before registering UI-enabled tools"; the client's settings are `mimeTypes` (REQUIRED) (§Server Behavior) | server SHOULD | "R12: clientUiMimeTypes / clientSupportsUi, client …" (seven declarations, on both protocol paths) |
| 13 | "Servers SHOULD provide text-only fallback behavior for all UI-enabled tools"; "Tools MUST return meaningful content array even when UI is available" (§Graceful Degradation) | server SHOULD / MUST; the tool author's | "R13: a UI tool answers a client without UI support with text, and both with content"; documented in [apps.md](./apps.md#text-fallback) |

Rules of the registration API that are this library's, not the specification's:

| Rule | Test(s) |
|---|---|
| `withUi` merges into the existing `_meta`; `withMeta` / `withContentsMeta` replace it, `ui` included | "tool: withMeta then withUi keeps the meta; withUi then withMeta drops the ui member", "tool: a second withUi replaces resourceUri and visibility and keeps other ui members", "tool: McpTool.WithEnv merges the same way", "resource: withContentsMeta then withUi keeps the meta; the other order drops ui", "resource: McpStaticResource.WithEnv merges the same way…" |
| A session on a revision without `Tool._meta` (before 2025-06-18) sees the tool without its link | "a session on a revision without Tool._meta sees the tool without its UI link" |
| Where no UI is used, payloads are what they were | "a server without UI declares nothing and sends what it always sent"; `UserMetaSpec` and `McpExtensionSpec` pin the same payloads byte for byte and are unchanged |
| The snippets of `docs/apps.md` compile with the root import | `AppsRootImportTest` |
| The example server | `AppsServerExampleTest` |
| Binary compatibility of `ResourceDefinition` with its new last field `listed` | `BinaryCompatibilityTest` "ResourceDefinition: the 6-field constructor, apply and copy of 1.0.0 to 1.2.0"; `mimaCheck` |

## Decisions

Where the page is silent or allows a choice.

| Topic | What the sources say | What this library does |
|---|---|---|
| The server's declaration | The Apps page defines only the client's (`mimeTypes`). The extensions overview: "Servers advertise extension support in the `server/discover` response", with `"io.modelcontextprotocol/ui": {}` as its example; "an empty object indicates no settings". The reference helpers declare nothing | Declares `{}` when the server has a UI resource or a tool with `_meta.ui.resourceUri`, in `server/discover` and in the legacy `initialize` result; nothing otherwise |
| Where `_meta.ui` of a resource goes | The `UIResource` type allows `_meta.ui` on the resource; the `resources/read` shape has it on the contents item, and the host's CSP is built from "the `contents` of the `resources/read` result". "Either or both, the content item wins" is draft text | Written on the contents item only. `withMeta` can add it to the list entry |
| The flat `_meta["ui/resourceUri"]` | "deprecated … will be removed before GA". The reference helpers still write both forms | Not written |
| When "Resource MUST exist" is checked | not stated | When the router is built (`runStdio()` / `runHttp()`), after every registration; a failure stops startup |
| `visibility: []` | not excluded by the type | `McpUiToolMeta(visibility = Some(Nil))` writes `[]`; `withUi(uri)` with no visibility leaves the member out |
| "Content MUST be valid HTML5 document" | server MUST | Not checked: the document is the author's. Documented |
| A client that declares a `revision` | the extension has none; SEP-3392: an unknown revision "SHOULD NOT enable the extension" | `clientUiMimeTypes` is `None` and `clientSupportsUi` is `false` |
| Registering different tools per client ("Servers MAY register different tool variants based on host capabilities") | server MAY | Not offered: one tool list per server. A handler branches on `clientSupportsUi` |

## Not in the stable revision

Present in `specification/draft/apps.mdx` and left out here: `entrypoints` on `McpUiToolMeta`;
`availableDisplayModes` and `preferredDisplayMode` on `UIResourceMeta`; the "Metadata Location"
section (metadata on the list entry, the contents item, or both, with precedence). None has a typed
field; `withMeta` / `withContentsMeta` can carry any of them, and `withUi` keeps members of `ui` it
does not own.

## Host-side requirements

Not implemented and not testable in a server library: the sandboxed iframe and the sandbox proxy,
CSP construction and enforcement, `ui/initialize` and every other `ui/*` message, theming, display
modes, container dimensions, visibility filtering, and the review of UI templates. The example view
in `AppsServer` speaks `ui/initialize` and `tools/call` over `postMessage`; it was not run in a
host.
