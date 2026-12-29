# Events extension — conformance, pinned sources and test matrix

← [README](../README.md) · [Events guide](./events.md) · [Spec coverage](./spec-coverage.md)

## Pinned sources

| Source | Revision used | Notes |
|---|---|---|
| **Normative extension spec** — `modelcontextprotocol/ext-events`, `specification/beta/events/events.mdx` (SEP-3415, Beta) | repository commit **`537c03d0815f422ce2b347651185164d53abbd32`** (`main` head on 2026-12-23, committed 2026-12-11); Git blob SHA of the file **`a9550a57cbd0822d02b40749b912dfa8fa159350`** | § below refers to its headings |
| Wire types — same repository, `schema/beta/schema.ts` | same commit; blob `c7f02eb0` | not normative; consulted for optionality and minimums |
| Base protocol — MCP 2026-07-28 | as implemented by this repository | `Result.resultType`, pagination, `Mcp-Name`, `Mcp-Param-*` |

The pinned harness (`@modelcontextprotocol/conformance` 0.2.0) has no Events scenario, so the matrix
is the whole of the evidence.

## Requirement → test matrix

`EventsSpec` runs on the JVM, on Scala.js/Bun and in the Scala Native test binary.
`EventStreamsSpec` does too. `EventsHttpHandlerTest` runs on the JVM and Scala Native,
`JsEventsHttpTest` on Bun. For webhooks, `WebhookPartsSpec` and `WebhooksSpec` run on all three
platforms, the second against a scripted endpoint. `WebhookTransportContract` runs on all three
against a real TLS server (`JvmWebhookTransportTest`, `JsWebhookTransportTest`,
`NativeWebhookTransportTest`), and `WebhookLifecycleTest` on the JVM.

| # | Requirement (§) | Test(s) |
|---|---|---|
| 1 | Defined for 2026-07-28 and later (§Specification) | `EventsSpec` "server/discover declares the extension with empty settings; initialize does not" (`events/list` on a legacy session is `-32601`) |
| 2 | Results carry `resultType: "complete"` (§Specification) | "events/list describes an event type", "a poll without a cursor…" |
| 3 | Declared under `capabilities.extensions`; an empty object means no list-change notifications (§Capability Negotiation) | "server/discover declares the extension…" |
| 4 | A server that does not offer the extension answers `events/*` with `-32601` (§Capability Negotiation) | "a server without event types declares nothing and answers -32601", "webhook methods are not served" |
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
| 16 | A subscription that is not valid is an immediate error and no stream is opened (§Event delivery) | `EventStreamsSpec` "a subscription that is not valid is an error reply…"; `EventsHttpHandlerTest` "events/stream refuses with one JSON-RPC error…" |
| 17 | `active` comes first with the granted `heartbeatMs`; every message carries the request id as `subscriptionId` (§Event delivery) | "a stream is confirmed first…", "an occurrence's _meta is kept beside the subscription id…" |
| 18 | The stream carries this subscription's messages only (§Push-Based Delivery) | `EventsHttpHandlerTest` "events/stream answers with an SSE stream of the subscription's messages only" |
| 19 | A heartbeat with the position checked so far whenever the interval passes without a message; the suggestion is clamped; 30 s by default (§Lifecycle) | "a heartbeat is sent after a quiet interval…", "a quiet poll moves the cursor of the next heartbeat", "the suggested heartbeat interval is granted within the server's bounds" |
| 20 | The final frame is an empty result with the subscription id (§Lifecycle) | "a stream is confirmed first…" |
| 21 | Cancellation stops delivery and releases resources; no reply on stdio (§Lifecycle) | "notifications/cancelled ends the stream…", "the end of stdin ends the stream…"; over HTTP `EventsHttpHandlerTest`, `JsEventsHttpTest` |
| 22 | `events/stream` is exempt from any general cap on concurrent requests (§Lifecycle) | the server has no such cap; streams have a quota of their own, `-32025`: "streams are capped per server and per client…" |
| 23 | `error` keeps the subscription, `terminated` ends it, both `{error, _meta}` (§Subscription Termination) | "a problem the source recovers from is reported…", "an error that revokes the subscription…", "any other failure is an error…" |
| 24 | A gap is a fresh `active` with `truncated: true` on the same stream (§Cursor Lifecycle) | "a gap is a new confirmation with truncated…", "events older than maxAgeMs are not replayed…", "pushFromPoll resumes after the client's cursor…" |
| 25 | `cursor: null` throughout for event types without replay (§Cursor Lifecycle) | "an event type without replay reports null cursors everywhere" |
| 26 | `listChanged` and the `eventsListChanged` filter; omitted from the acknowledgement when not declared (§Dynamic event types) | "events.listChanged is declared, acknowledged and published by registration" |
| 27 | `events/subscribe` / `events/unsubscribe` need a principal, else `-32024` (§Subscription Identity) | `WebhooksSpec` "webhooks need a caller, the setting, and a source"; `EventsHttpHandlerTest` "the webhook methods are routed by Mcp-Name too…" |
| 28 | `https` only; `whsec_` and 24 to 64 bytes; `mode`, `ttlMs` checked; `-32602` | "a malformed request is refused before anything is opened or sent…"; `WebhookPartsSpec` "a callback URL…", "a secret is…" |
| 29 | The key is (principal, url, name, arguments), arguments compared canonically; the derived `id` is stable; subscribing again is a refresh | "a refresh is the same subscription…"; `WebhookPartsSpec` "equal arguments have one canonical text…" |
| 30 | Only the owner can unsubscribe; an unknown subscription is `-32023` with `kind: "subscription"`; delivery stops at once | "unsubscribing stops delivery at once…" |
| 31 | `refreshBefore`: suggestion clamped; `null` only when asked for, and then persisted | "the server decides the lifetime…", "with a store a subscription may have no expiry…" |
| 32 | Endpoint verification before any delivery, per (principal, url); `-32027` with a category and nothing of the response | "the endpoint is asked first…", "an endpoint that does not confirm…", "subscriptions are limited…", "an address gets ten verifications a minute…", "one caller is allowed five verifications…" |
| 33 | SSRF: addresses checked per request and connected to; no redirects; certificate and SNI for the host | "the address is checked for every request…"; `WebhookPartsSpec` "addresses that are not globally reachable…"; `WebhookTransportContract` |
| 34 | Standard Webhooks headers and signature; `webhook-id` reused by retries, not derived from `eventId`; new timestamp and signature each time | "events are retried one by one…"; `WebhookPartsSpec` "the signature is the one of Standard Webhooks", "HMAC-SHA256 agrees with RFC 4231" |
| 35 | Both secrets sign during a grace window after a rotation | "the old secret signs along for ten minutes" |
| 36 | Each event retried independently with backoff; `410` and `413` final | "events are retried…", "410 and 413 are final…" |
| 37 | The delivered `cursor` is a safe watermark | "events are retried one by one…"; `WebhookPartsSpec` "the watermark never passes an open event…" |
| 38 | `gap` and `terminated` envelopes, signed; `truncated` in the reply | "a gap is told once…", "a gap that could not be told…", "a source that starts late…", "an error of the source that ends the subscription…" |
| 39 | `deliveryStatus` on a refresh; suspension on a sustained failure rate; a refresh reactivates | "events are retried…", "after an hour of failures…" |
| 40 | Permission checked at subscribe time, refresh included, and before the endpoint is contacted | "who may not subscribe is refused…", "a refresh asks the source again…" |

## Left to the event's author

- The permission check at subscribe time (server MUST when the caller is authenticated) and the
  refusal after a revocation: the library cannot know the policy. `McpError.forbidden` is the signal.
- A stable `eventId`: it is a required field, and none is generated.
- Checking permissions again while a stream is open (server SHOULD). `pushFromPoll` does it with
  every poll; a feed fails with `McpError.forbidden`.
- Payload minimality, additive schema evolution.

## Decisions

- **`start` and `fetch` are separate functions**, so a poll without a cursor cannot return history.
- **The dropped-by-age check is applied to every batch** the source returns, on top of what the
  source does with `notBefore`.
- **A cursor in a reply is always a string.** Replies with `cursor: null` are allowed for event
  types without replay; with polling alone those could never deliver an event.
- **The extension's settings are `{}`** unless `EventSettings.listChanged` is on: `listChanged` is
  optional with the default `false`.
- **A cursor is never ahead of what was delivered.** An event without a position of its own repeats the
  last one known. A gap found by `pushFromPoll` together with events is reported with the old cursor,
  because the poll source only says where it is after them; a reconnect in between reads them again.
- **An error the author did not choose does not end a subscription.** Only an `McpError` with one of
  four codes is sent as `terminated`; an exception that would map to `-32602` closes the stream.
- **A refused address is `connection_refused`** to the client, and a warning with the address in the
  log: the reply must not tell a client what a name resolves to inside the network.
- **A subscription loaded from a store starts from now with a `gap`.** Cursors are not stored: writing
  one for each event would make the store the bottleneck, and the client has the last safe cursor.
- **No expiry needs a store.** Without one a request for it gets the longest finite lifetime.
- **The principal comes from a function of the server's author.** The library does not authenticate, and
  a default such as the peer address would let clients behind one proxy end each other's subscriptions.
- **Consecutive gaps are one gap.** No second `active` is sent until an event was delivered.
