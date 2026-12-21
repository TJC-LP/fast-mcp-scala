# Events (`io.modelcontextprotocol/events`)

← [README](../README.md) · see also [Extensions](./extensions.md) · [Transports](./transports.md) · [Events conformance](./events-conformance.md) · [Spec coverage](./spec-coverage.md)

The Events extension (SEP-3415, **Beta**) lets a client subscribe to things that happen on the
server's side: an email arrives, an incident is opened. The specification has three delivery modes.
fast-mcp-scala serves **poll**; push (`events/stream`) and webhooks (`events/subscribe`) are not
implemented and answer `-32601`. It works on the JVM, Scala.js/Bun and Scala Native, over stdio and
HTTP, for MCP 2026-07-28 requests only: the extension is not defined for earlier revisions.

The upstream page is Beta, so its wire format, and this API with it, may still change.

## An event type

```scala 3 raw
import com.tjclp.fastmcp.{*, given}
import zio.*

case class IncidentFilter(@Param("Only this severity") severity: Option[String])
case class Incident(id: String, severity: String)

trait IncidentLog:
  def position: Task[String]
  def after(cursor: String, severity: Option[String], max: Int): Task[EventBatch[Incident]]

def incidentCreated(log: IncidentLog): McpEvent[IncidentFilter, Incident, Any] =
  McpEvent[IncidentFilter, Incident]("incident.created", "Fires when an incident is created")
    .withTitle("Incident created")
    .withPollInterval(10.seconds)
    .poll((_, _) => log.position) { (request, _) =>
      log.after(request.cursor, request.arguments.severity, request.maxEvents)
    }

def program(log: IncidentLog): ZIO[Any, Throwable, Unit] =
  val server = McpServer("Incidents")
  server.event(incidentCreated(log)) *> server.runStdio()
```

Registering an event type declares the extension in `server/discover` and routes `events/list` and
`events/poll`. `McpServerApp` has an `events` list for the same purpose. Registration is an effect:
sequence it, before the server runs.

`inputSchema` is derived from the arguments type as for a tool and is enforced on every poll
(`-32602`). `payloadSchema` is derived from the payload type; a payload must encode to a JSON
object. A case class does; a `JsonEncoder` of your own is honoured, and an `McpEncoder`, which renders
tool results, is not used. A tuple, a collection or a scalar is refused: wrap it in a case class. Use `Unit` for an event type without arguments.

## The two functions

`poll` takes one function per kind of poll the protocol has:

- **`start`** answers a poll without a cursor, which means "start from now". It returns the current
  position. The server sends no events with it, so a new subscriber never receives history.
- **`fetch`** receives an `EventPoll` and returns an `EventBatch`: the events after
  `request.cursor`, and the position after them.

The server keeps nothing per subscriber. The client stores the cursor and sends it back, so any
instance behind a load balancer can answer any poll.

| `EventPoll` | |
| --- | --- |
| `arguments` | the decoded arguments |
| `cursor` | a position from an earlier reply. It comes from the client: refuse one that is not yours with `McpError.invalidParams` |
| `maxEvents` | the smaller of what the client asked for and the event type's `withMaxEvents` (100). Returning more is an internal error: the batch cannot be cut, because its cursor is the position after all of it |
| `notBefore` | the client's `maxAgeMs` as an instant. The server drops older events itself and reports `truncated`; a source that can seek by time should start here |

| `EventBatch` | |
| --- | --- |
| `events` | `EventOccurrence(eventId, timestamp, data, meta)`, in order |
| `cursor` | the position after everything that was checked. Advance it when nothing matched too, or a quiet subscription falls out of the source's retention window |
| `hasMore` | more is available now: the client polls again at once |
| `truncated` | events were skipped because the source could not start at `cursor` |
| `nextPoll` | the wait to recommend, when it differs from `withPollInterval` (30 s) |

**`eventId`** is what a client removes duplicates by. Use the identifier of the source, and return
the same one when the same event is read again.

## Refusing a subscriber

When the caller is authenticated, the specification requires a permission check for the event type
*with these arguments*. Do it in both functions and fail with `McpError.forbidden` (`-32024`). On a
later poll that error is also how a subscription ends after access was revoked.
`McpContext.header` reads the request headers `contextHeaders` allows.

Two other rules are the author's to follow: keep payloads to what identifies the event, and treat
payloads as untrusted text, as tool results are.

## HTTP headers

`events/poll` carries the event name in `Mcp-Name`. An argument whose schema has an `x-mcp-header`
annotation is mirrored in `Mcp-Param-{Name}`; state the schema with `withInputSchema`. A missing or
different header is a 400 with `-32020`, as for `tools/call`. An invalid annotation fails
registration.

## Errors

| Code | Constructor | When |
| --- | --- | --- |
| `-32602` | `McpError.invalidParams` | malformed params, arguments that do not match `inputSchema`, a cursor the source refuses |
| `-32023` | `McpError.notFound` | unknown event name (`data.kind: "event"`) |
| `-32024` | `McpError.forbidden` | raised by the event source |
| `-32025` | `McpError.resourceExhausted` | for event sources with a quota |
| `-32026` | `McpError.unsupported` | a delivery mode or option the event type does not offer |

The runnable example is
[`examples/EventsServer.scala`](../fast-mcp-scala/shared/src/com/tjclp/fastmcp/examples/EventsServer.scala)
(`./mill fast-mcp-scala.jvm.runMain com.tjclp.fastmcp.examples.EventsServer`).

## Not implemented

- Push (`events/stream`) and webhook (`events/subscribe`, `events/unsubscribe`) delivery.
- `notifications/events/list_changed`: `listChanged` is not declared, and `eventsListChanged` on
  `subscriptions/listen` is not acknowledged.
- Poll-only event types without replay (`cursor: null` in a reply): with polling alone such a type
  could never deliver anything.
