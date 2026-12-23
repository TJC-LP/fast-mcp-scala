# Events (`io.modelcontextprotocol/events`)

← [README](../README.md) · see also [Extensions](./extensions.md) · [Transports](./transports.md) · [Events conformance](./events-conformance.md) · [Spec coverage](./spec-coverage.md)

The Events extension (SEP-3415, **Beta**) lets a client subscribe to things that happen on the
server's side: an email arrives, an incident is opened. The specification has three delivery modes.
fast-mcp-scala serves **poll** and **push** (`events/stream`); webhooks (`events/subscribe`) are not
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

Registering an event type declares the extension in `server/discover` and routes `events/list`,
`events/poll` and `events/stream`. The `delivery` of an event type lists the modes it has a source for. `McpServerApp` has an `events` list for the same purpose. Registration is an effect:
sequence it, before the server runs.

`inputSchema` is derived from the arguments type as for a tool and is enforced on every poll
and on every stream (`-32602`). `payloadSchema` is derived from the payload type; a payload must encode to a JSON
object. A case class does; a `JsonEncoder` of your own is honoured, and an `McpEncoder`, which renders
tool results, is not used. A tuple, a collection or a scalar is refused: wrap it in a case class. Use `Unit` for an event type without arguments.

## Polling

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
| `events` | `EventOccurrence(eventId, timestamp, data, meta, cursor)`, in order; a poll ignores `cursor` |
| `cursor` | the position after everything that was checked. Advance it when nothing matched too, or a quiet subscription falls out of the source's retention window |
| `hasMore` | more is available now: the client polls again at once |
| `truncated` | events were skipped because the source could not start at `cursor` |
| `nextPoll` | the wait to recommend, when it differs from `withPollInterval` (30 s) |

**`eventId`** is what a client removes duplicates by. Use the identifier of the source, and return
the same one when the same event is read again.

## Push

With push the client holds one `events/stream` request open per subscription, and each event is
written to it at once. There are two ways to offer it.

**On top of `poll`**, for a source that has to look:

```scala 3 raw
def both(log: IncidentLog): McpEvent[IncidentFilter, Incident, Any] =
  incidentCreated(log).pushFromPoll(2.seconds)
```

While a stream is open, the server calls the poll source for it every two seconds and pushes what it
finds. Cursors, gaps, `maxAgeMs` and the permission check work as they do for a polling client. A
failed poll is reported to the client and tried again. Each open stream polls for itself, so the
load on the source grows with the number of streams.

**From a source that is told**, such as a hub, a queue or a change feed:

```scala 3 raw
import zio.stream.ZStream

case class Created(id: String, at: java.time.Instant, severity: String)

def pushed(created: Hub[Created]): McpEvent[IncidentFilter, Incident, Any] =
  McpEvent[IncidentFilter, Incident]("incident.created", "Fires when an incident is created")
    .push { (subscription, _) =>
      ZStream.fromHubScoped(created).map { incidents =>
        EventFeed.live(
          incidents
            .filter(i => subscription.arguments.severity.forall(_ == i.severity))
            .map(i => EventOccurrence(i.id, i.at, Incident(i.id, i.severity)))
        )
      }
    }
```

The function runs once per stream, in a `Scope` that is closed when the stream ends. If it fails, the
client gets the error and no stream is opened. `EventFeed.live` is a feed without replay: its cursors
are `null`, and what happens while a client is disconnected is lost to it. A source with a history
returns `EventFeed(cursor, updates, truncated)` and starts after `subscription.cursor`:

| `EventUpdate` | |
| --- | --- |
| `Event(occurrence)` | delivered at once. Set the occurrence's `cursor`; without one the client is told the last position known, so a reconnect repeats events and loses none |
| `Position(cursor)` | nothing matched up to here; the next heartbeat carries it |
| `Gap(cursor)` | events were skipped; the client gets a new `active` message with `truncated: true` |
| `Problem(error)` | a failure the source recovers from; reported, and the stream goes on |

The server takes the next update only when the client keeps up. Give a source that cannot wait a
buffer that drops, such as `Hub.sliding`.

**How a stream ends** tells the client what to do:

| The source | The client gets | and |
| --- | --- | --- |
| fails with `McpError.forbidden`, `notFound`, `unsupported` or `invalidParams` | `notifications/events/terminated`, then the result | gives up the subscription |
| fails with anything else | `notifications/events/error`, then the result | reconnects with its last cursor |
| ends | the result | reconnects with its last cursor |

A stream is also closed when an HTTP client leaves `limits.maxOutboundMessages` (256) messages unread
for a whole heartbeat interval. Log and progress notifications sent from a source are not delivered
over HTTP, because the stream carries the subscription's messages only.

`McpServerSettings(events = EventSettings(...))`:

| Setting | Default | |
| --- | --- | --- |
| `heartbeat` | 30 s | a stream with nothing to send sends a heartbeat this often, unless the client suggests an interval |
| `minHeartbeat`, `maxHeartbeat` | 1 s, 60 s | the bounds of what a client is granted. Stay below the idle timeout of a load balancer in front of the server |
| `maxStreams` | 1024 | open streams per server, `-32025` beyond |
| `maxStreamsPerClient` | 64 | the same per client: the peer address on HTTP, the connection on stdio |
| `listChanged` | `false` | see below |

Behind a reverse proxy every client may share one peer address, and then one `maxStreamsPerClient`.

## When the event types change

With `EventSettings(listChanged = true)` the server declares `listChanged`, and sends
`notifications/events/list_changed` to the `subscriptions/listen` streams that ask for
`eventsListChanged`: after each `server.event(...)`, and when you call
`server.notifyEventsListChanged` or `McpContext.notifyEventsListChanged`. The extension is then
declared even while no event type is registered. These streams count toward
`changeNotifications.maxListeners`.

## Refusing a subscriber

When the caller is authenticated, the specification requires a permission check for the event type
*with these arguments*. Do it in both functions of `poll`, and in the function of `push`, and fail
with `McpError.forbidden` (`-32024`). On a later poll, or as the failure of a feed, that error is also
how a subscription ends after access was revoked. `pushFromPoll` repeats the check with every poll; a
feed of your own has to look again by itself.
`McpContext.header` reads the request headers `contextHeaders` allows.

Two other rules are the author's to follow: keep payloads to what identifies the event, and treat
payloads as untrusted text, as tool results are.

## HTTP headers

`events/poll` and `events/stream` carry the event name in `Mcp-Name`. An argument whose schema has an `x-mcp-header`
annotation is mirrored in `Mcp-Param-{Name}`; state the schema with `withInputSchema`. A missing or
different header is a 400 with `-32020`, as for `tools/call`. An invalid annotation fails
registration.

## Errors

| Code | Constructor | When |
| --- | --- | --- |
| `-32602` | `McpError.invalidParams` | malformed params, arguments that do not match `inputSchema`, a cursor the source refuses |
| `-32023` | `McpError.notFound` | unknown event name (`data.kind: "event"`) |
| `-32024` | `McpError.forbidden` | raised by the event source |
| `-32025` | `McpError.resourceExhausted` | too many open streams (`data.limit: "subscriptions"`); also for event sources with a quota |
| `-32026` | `McpError.unsupported` | a delivery mode or option the event type does not offer |

The runnable example is
[`examples/EventsServer.scala`](../fast-mcp-scala/shared/src/com/tjclp/fastmcp/examples/EventsServer.scala)
(`./mill fast-mcp-scala.jvm.runMain com.tjclp.fastmcp.examples.EventsServer`).

## Not implemented

- Webhook delivery (`events/subscribe`, `events/unsubscribe`).
- Removing an event type, and with it ending its streams.
- Closing open streams with a result when the server stops: they end with the connection.
- Poll-only event types without replay (`cursor: null` in a reply): with polling alone such a type
  could never deliver anything.
