# Events (`io.modelcontextprotocol/events`)

← [README](../README.md) · see also [Extensions](./extensions.md) · [Transports](./transports.md) · [Events conformance](./events-conformance.md) · [Spec coverage](./spec-coverage.md)

The Events extension (SEP-3415, **Beta**) lets a client subscribe to things that happen on the
server's side: an email arrives, an incident is opened. fast-mcp-scala serves the three delivery
modes of the specification: **poll**, **push** (`events/stream`) and, when you turn them on,
**webhooks** (`events/subscribe`). It works on the JVM, Scala.js/Bun and Scala Native, over stdio and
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
client gets an error and no stream is opened. `EventFeed.live` is a feed without replay: its cursors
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

A stream is also cut off when an HTTP client leaves `limits.maxOutboundMessages` (256) messages unread
for a whole heartbeat interval: the unread messages are dropped and the connection is closed, without
a result. The client resumes from the last cursor it read.

An open stream keeps its request, so `events/stream` refuses with `-32602` a request whose `params`,
`_meta` included, hold more than 256 JSON values or 16 KiB of text (`limits.maxRetainedValues`,
`maxRetainedChars`). Log and progress notifications sent from a source are not delivered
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

## Webhooks

With webhooks the client names an HTTPS endpoint, and the server posts each event to it. No
connection stays open. Two things turn them on: `EventSettings.webhooks`, and an event type that
offers them.

```scala 3 raw
def hooks(log: IncidentLog): ZIO[Any, Throwable, Unit] =
  val server = McpServer(
    "Incidents",
    settings = McpServerSettings(
      contextHeaders = Set("x-user"),
      events = EventSettings(webhooks =
        Some(
          WebhookSettings(ctx => ZIO.succeed(ctx.header("x-user")))
            .withAllowedUrls(_.startsWith("https://hooks.example.com/"))
        )
      )
    )
  )
  server.event(incidentCreated(log).webhookFromPoll(10.seconds)) *> server.runHttp()
```

- `.webhookFromPoll(every)` polls the `poll` source for each subscription, like `pushFromPoll`.
- `.withWebhook` offers webhooks with the source of `push` or `pushFromPoll`.

Registering such an event type on a server without `EventSettings.webhooks` fails, and without that
setting `events/subscribe` and `events/unsubscribe` answer `-32601`.

**Who is calling.** The function given to `WebhookSettings` names the caller of a request, and the
two methods refuse with `-32024` when it returns `None`. Return an identity something trustworthy
established: a header your authenticating proxy sets *and removes from incoming requests*, or a token
you verified. Subscriptions belong to that identity, and anyone who can claim it can end them or
replace their secret. Event sources read it as `McpContext.principal`. For a webhook that is all the
context has: there is no request behind it, so no headers, no session and no client to send to.

**The permission check** is the one in your source (see [below](#refusing-a-subscriber)). The source is
opened before anything is sent to the endpoint. At each refresh it is opened a second time, from now,
and closed at once: `McpError.forbidden` then ends the subscription.

### What the server does

| | |
| --- | --- |
| **Asks the endpoint first** | a new endpoint gets a signed `verification` message and has to return its `challenge`; otherwise `-32027`, with only a category such as `timeout` or `http_4xx` as the reason. How many of these are sent is [limited](#how-many-verifications-are-sent) |
| **Signs** | [Standard Webhooks](https://www.standardwebhooks.com/) headers with the client's `whsec_` secret, and `X-MCP-Subscription-Id`. After a change of secret both sign for ten minutes |
| **Retries** | anything but a 2xx, after 5 s, 30 s, 2 min and 5 min, then the event is given up. `410` and `413` are final at once. Events may arrive out of order |
| **Keeps the cursor safe** | the `cursor` of a message never passes an event that is still being delivered, so a client may always store the last one. One event that is retried for minutes holds the cursor back and nothing else |
| **Reports gaps** | a `gap` message, or `truncated` in the next reply to `events/subscribe` when it could not be delivered |
| **Ends** | when the client does not refresh in time, silently; when the source refuses, with a `terminated` message, which is retried like an event and then given up |
| **Suspends** | after 95 % of at least 100 attempts within an hour failed. A refresh resumes it, and `deliveryStatus` in its reply says what went wrong |
| **Reopens the source** | after 1 s, 5 s, 15 s and then every minute, when it ends or fails |

### Where requests go

A client chooses the address, so the server must not be a way into your network:

- Only `https`, and the certificate has to match the host. Redirects are not followed and proxy
  settings of the environment are not used.
- The host is resolved for every request, and only globally routable addresses are used: not
  loopback, private, link-local (cloud metadata) or other special ranges. The connection goes to the
  address that was checked, so a name that changes in between gains nothing.
- `withAllowedUrls` narrows it further. Compare whole origins with their final slash:
  `startsWith("https://hooks.example.com")` also matches `https://hooks.example.com.attacker.net/`.
- `withPrivateAddresses` lifts the address rule, for a server whose clients are all trusted with your
  network. `withTrustedUrls` skips the challenge for endpoints you know.

If the server can only reach the internet through a proxy, webhooks do not work.

### How many verifications are sent

A verification goes to an address that has not agreed to anything yet, so in any minute there are at
most

- **5 for one caller** (the principal), whatever URLs it names. This is looked at first: a caller over
  its limit uses up nothing that others need.
- **10 connections to one address**, for all callers together and whatever names lead there. It is
  the address the server connects to that counts, an IPv6 /64 as one. A verification tries at most
  three addresses of a host, one after the other, and each of them counts.

Those that fail count too. Beyond either limit the answer is `-32025` with
`data.limit: "verifications"` and the number in `data.max`. An endpoint stays verified for its caller
as long as a subscription to it lasts, so refreshing in time needs none. A URL that names a private
address outright is refused (`-32027`, `connection_refused`) without being counted. The server
remembers at most 16384 of these events; while that many are less than a minute old, every new
verification is refused.

`withVerificationLimits(perPrincipal, perAddress)` changes the two numbers, for clients you trust with
more. Keep the first below the second, or one caller can use up an address for the others. Endpoints
you know are better named in `withTrustedUrls`: they are not asked at all.

### Settings

| `WebhookSettings` | Default | |
| --- | --- | --- |
| `withTtl(default, min, max)` | 1 h, 1 min, 1 h | how long a subscription lasts without a refresh |
| `withStore(store)` | none | see below |
| `withMaxSubscriptions(total, perPrincipal)` | 1024, 64 | `-32025` beyond. One that the source ended counts until its endpoint was told, or the retries of that are over |
| `withMaxSubscriptionBytes(perSubscription, perPrincipal, total)` | 256 KiB, 4 MiB, 64 MiB | memory for what subscriptions keep of their requests (`arguments`, URL, `cursor`), estimated: many small values take several times their JSON text. `-32602` for one that is too large, `-32025` with `data.limit: "subscriptionBytes"` when there is no room |
| `withVerificationLimits(perPrincipal, perAddress)` | 5, 10 | endpoint verifications a minute, see [above](#how-many-verifications-are-sent) |
| `withMaxInFlight(n)` | 16 | events of one subscription under way at once, waiting for a retry included. The source is not read further meanwhile |
| `withRequestTimeout(d)` | 5 s | for one request |
| `withRetryDelays(delays)` | 5 s, 30 s, 2 min, 5 min | one attempt more than there are delays |

### Restarts

Subscriptions are in memory. A restart loses them until the clients refresh, which is why the longest
lifetime is an hour. With a `WebhookStore` (`load`, `save`, `delete`) they survive, and a client may
ask for one without expiry. Resumed subscriptions count towards the limits, and are
resumed even when those are lower by now. The store does not keep cursors: a resumed subscription starts from now
and the client is told of a `gap`. One without expiry is dropped after 24 hours of suspension.

- A stored subscription whose URL `withAllowedUrls` no longer allows is not resumed; it stays in the
  store, so a wrong setting can be put right.
- `save` and `delete` have ten seconds to answer; after that they are interrupted and count as
  failed, and the request that needed them is refused. Writes for one id never overlap.
- `events/unsubscribe` stops delivery whatever the store does. If the store cannot delete the
  subscription the client gets an error and may call again: until then it would be back after a restart.
- A stored subscription contains the client's secret. Protect the store like a credential.
- One running server per store: two would both deliver every event. Without a store too, several
  instances behind a load balancer need sticky routing, or a refresh creates a second subscription.

### Platforms

The JVM uses its TLS sockets and trust store, Bun `node:https`. Scala Native uses **libcurl** 7.85 or
newer: a program that uses `WebhookSettings` links against it (`libcurl4-openssl-dev` on Debian and
Ubuntu, part of macOS), any other does not.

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
`McpContext.header` reads the request headers `contextHeaders` allows. With webhooks on, use
`McpContext.principal`, which is there in all three modes.

Two other rules are the author's to follow: keep payloads to what identifies the event, and treat
payloads as untrusted text, as tool results are.

## HTTP headers

`events/poll`, `events/stream`, `events/subscribe` and `events/unsubscribe` carry the event name in `Mcp-Name`. An argument whose schema has an `x-mcp-header`
annotation is mirrored in `Mcp-Param-{Name}`; state the schema with `withInputSchema`. A missing or
different header is a 400 with `-32020`, as for `tools/call`. An invalid annotation fails
registration.

## Errors

An `McpError` from an event source is sent as it is. Of any other exception the client learns only that
the source failed (`Internal error`); the exception is in the server's log.

| Code | Constructor | When |
| --- | --- | --- |
| `-32602` | `McpError.invalidParams` | malformed params, arguments that do not match `inputSchema` or are too large for a webhook subscription, a cursor the source refuses |
| `-32023` | `McpError.notFound` | unknown event name (`data.kind: "event"`), or no such webhook subscription (`"subscription"`) |
| `-32024` | `McpError.forbidden` | raised by the event source; a webhook request without a principal, or with a URL that is not allowed |
| `-32025` | `McpError.resourceExhausted` | too many open streams or webhooks (`data.limit: "subscriptions"`), no room for a webhook's arguments (`"subscriptionBytes"`), too many challenges for one caller or address (`"verifications"`); also for event sources with a quota |
| `-32026` | `McpError.unsupported` | a delivery mode or option the event type does not offer |
| `-32027` | | the webhook endpoint did not confirm; `data.reason` is a category |

The runnable example is
[`examples/EventsServer.scala`](../fast-mcp-scala/shared/src/com/tjclp/fastmcp/examples/EventsServer.scala)
(`./mill fast-mcp-scala.jvm.runMain com.tjclp.fastmcp.examples.EventsServer`).

## Not implemented

- For webhooks: signing with a server key (`v1a`), the receiver's well-known document as a substitute
  for the challenge, and a limit on the size of a payload (the specification recommends 256 KiB).
- Removing an event type, and with it ending its streams.
- Closing open streams with a result when the server stops: they end with the connection.
- Poll-only event types without replay (`cursor: null` in a reply): with polling alone such a type
  could never deliver anything.
