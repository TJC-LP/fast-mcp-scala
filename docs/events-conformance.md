# Events extension — conformance, pinned sources and test matrix

← [README](../README.md) · [Events guide](./events.md) · [Spec coverage](./spec-coverage.md)

## Pinned sources

| Source | Revision used | Notes |
|---|---|---|
| **Normative extension spec** — `modelcontextprotocol/ext-events`, `specification/beta/events/events.mdx` (SEP-3415, Beta) | repository commit **`537c03d0815f422ce2b347651185164d53abbd32`** (`main` head on 2026-12-21, committed 2026-12-11); Git blob SHA of the file **`a9550a57cbd0822d02b40749b912dfa8fa159350`** | § below refers to its headings |
| Wire types — same repository, `schema/beta/schema.ts` | same commit; blob `c7f02eb0` | not normative; consulted for optionality and minimums |
| Base protocol — MCP 2026-07-28 | as implemented by this repository | `Result.resultType`, pagination, `Mcp-Name`, `Mcp-Param-*` |

The pinned harness (`@modelcontextprotocol/conformance` 0.2.0) has no Events scenario, so the matrix
is the whole of the evidence.

## Requirement → test matrix

`EventsSpec` runs on the JVM, on Scala.js/Bun and in the Scala Native test binary.
`EventsHttpHandlerTest` runs on the JVM and Scala Native, `JsEventsHttpTest` on Bun.

| # | Requirement (§) | Test(s) |
|---|---|---|
| 1 | Defined for 2026-07-28 and later (§Specification) | `EventsSpec` "server/discover declares the extension with empty settings; initialize does not" (`events/list` on a legacy session is `-32601`) |
| 2 | Results carry `resultType: "complete"` (§Specification) | "events/list describes an event type", "a poll without a cursor…" |
| 3 | Declared under `capabilities.extensions`; an empty object means no list-change notifications (§Capability Negotiation) | "server/discover declares the extension…" |
| 4 | A server that does not offer the extension answers `events/*` with `-32601` (§Capability Negotiation) | "a server without event types declares nothing and answers -32601", "push and webhook methods are not served" |
| 5 | Event type descriptor; `delivery` is non-empty; `title` and `_meta` optional (§Listing Available Events) | "events/list describes an event type", "title and _meta are absent when not set", "registrations that cannot be served are refused" |
| 6 | `events/list` is paginated like `tools/list` | "events/list is paginated by name, and refuses a cursor that is not its own" |
| 7 | `EventOccurrence` fields; poll carries the cursor at the response level (§Event Occurrences) | "a poll with a cursor returns the occurrences after it", "a delivered payload conforms to the advertised payloadSchema", "payloads are delivered as JSON whatever McpEncoder the type has" |
| 8 | `cursor: null` starts from now, no events, a fresh cursor; absent means `null` (§Cursor Lifecycle) | "a poll without a cursor starts from now…" |
| 9 | `maxEvents` caps the batch; a partial batch has `hasMore: true` (§Poll-Based Delivery) | "maxEvents pages through a backlog with hasMore, arguments applied", "the event type's own limit caps maxEvents…", "a source that returns more than maxEvents is an internal error…" |
| 10 | `nextPollMs` is the server's recommendation | "a poll without a cursor…", "what the source reports is passed on…" |
| 11 | `maxAgeMs`: older events are not replayed, `truncated: true` when it skips any; ignored without a cursor (§Cursor Lifecycle) | "maxAgeMs drops older events and reports truncated", "a poll without a cursor…" |
| 12 | A gap is `truncated: true` in the result, never an error | "what the source reports is passed on…" |
| 13 | `Mcp-Name` is `params.name`, plain or Base64; missing or different is 400 `-32020`; `events/list` has none (§Routing Headers) | `EventsHttpHandlerTest`, `JsEventsHttpTest` |
| 14 | `x-mcp-header` arguments are validated against `Mcp-Param-*` (§Custom headers) | `EventsHttpHandlerTest` "an annotated argument must be mirrored…", `JsEventsHttpTest` |
| 15 | Error codes `-32602`, `-32023` to `-32026` (§Error Handling) | "an unknown event is -32023 with data.kind", "malformed params…", "a source refuses a subscription with forbidden…", "the general-purpose errors carry their typed data" |

`-32027` (`CallbackEndpointError`) belongs to webhook delivery; only the constant exists.

## Left to the event's author

- The permission check at subscribe time (server MUST when the caller is authenticated) and the
  refusal after a revocation: the library cannot know the policy. `McpError.forbidden` is the signal.
- A stable `eventId`: it is a required field, and none is generated.
- Payload minimality, additive schema evolution.

## Decisions

- **`start` and `fetch` are separate functions**, so a poll without a cursor cannot return history.
- **The dropped-by-age check is applied to every batch** the source returns, on top of what the
  source does with `notBefore`.
- **A cursor in a reply is always a string.** Replies with `cursor: null` are allowed for event
  types without replay; with polling alone those could never deliver an event.
- **The extension's settings are `{}`**: `listChanged` is optional with the default `false`.
