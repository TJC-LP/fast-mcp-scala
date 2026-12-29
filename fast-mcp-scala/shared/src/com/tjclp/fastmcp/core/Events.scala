package com.tjclp.fastmcp.core

import java.time.Instant

import scala.annotation.implicitNotFound

import zio.*
import zio.json.JsonEncoder
import zio.json.ast.Json
import zio.stream.ZStream

import com.tjclp.fastmcp.server.{McpContext, McpServerCore}

/** Constants of the Events extension (`io.modelcontextprotocol/events`, SEP-3415, Beta), for
  * protocol revision 2026-07-28 and later.
  */
object McpEvents:
  val ExtensionId = "io.modelcontextprotocol/events"

  val MethodList = "events/list"
  val MethodPoll = "events/poll"

  val MethodStream = "events/stream"

  val NotificationActive = "notifications/events/active"
  val NotificationEvent = "notifications/events/event"
  val NotificationHeartbeat = "notifications/events/heartbeat"
  val NotificationError = "notifications/events/error"
  val NotificationTerminated = "notifications/events/terminated"
  val NotificationListChanged = "notifications/events/list_changed"

  // Webhook delivery, served with `EventSettings.webhooks`.
  val MethodSubscribe = "events/subscribe"
  val MethodUnsubscribe = "events/unsubscribe"

  /** The wait between polls an event type recommends unless it states its own. */
  val DefaultPollInterval: Duration = 30.seconds

  /** How many events one poll returns at most unless the event type states its own limit. */
  val DefaultMaxEvents: Int = 100

/** How an event type can be delivered. */
enum EventDeliveryMode(val wireName: String):
  case Poll extends EventDeliveryMode("poll")
  case Push extends EventDeliveryMode("push")
  case Webhook extends EventDeliveryMode("webhook")

/** One occurrence of an event.
  *
  * @param eventId
  *   the stable identifier of the upstream event. A client drops duplicates by it, so use what the
  *   source provides (a Stripe `evt_*`, a GitHub delivery GUID, a Kafka offset) and return the same
  *   value whenever the same event is read again.
  * @param timestamp
  *   when the event occurred
  * @param data
  *   the payload; keep it to what identifies the event, and let the client fetch the rest with a
  *   tool
  * @param meta
  *   the occurrence's `_meta`
  * @param cursor
  *   the position after this event, for push delivery. Without one the client is told the last
  *   position known before it, so that a reconnect repeats events and never loses one. A poll
  *   carries the position of the whole batch instead ([[EventBatch.cursor]]).
  */
final case class EventOccurrence[+A](
    eventId: String,
    timestamp: Instant,
    data: A,
    meta: Option[Map[String, Json]] = None,
    cursor: Option[String] = None
)

/** What an event source found after a cursor.
  *
  * @param events
  *   in the order the source produced them, at most [[EventPoll.maxEvents]]
  * @param cursor
  *   the position after these events, or after everything that was checked when there are none
  * @param hasMore
  *   more events are available now: the client polls again at once
  * @param truncated
  *   delivery started later than the cursor that was asked for, so events were skipped (the cursor
  *   fell out of the source's retention window, or the source applied a replay limit)
  * @param nextPoll
  *   the wait to recommend before the next poll; `None` recommends the event type's interval
  */
final case class EventBatch[+A](
    events: List[EventOccurrence[A]],
    cursor: String,
    hasMore: Boolean = false,
    truncated: Boolean = false,
    nextPoll: Option[Duration] = None
)

/** One request to read the events after a position. Built by the server.
  *
  * @param arguments
  *   the subscription's arguments, valid against the event type's `inputSchema`
  * @param cursor
  *   a position this event type handed out earlier. It comes from the client: treat it as untrusted
  *   input and answer one that is not yours with `McpError.invalidParams`.
  * @param maxEvents
  *   the most events to return: the smaller of what the client asked for and the event type's limit
  * @param notBefore
  *   do not replay events older than this (the client's `maxAgeMs`). The server drops older events
  *   from the batch itself and reports `truncated`; a source that can seek by time should start
  *   here and set `truncated` when that skips events.
  */
final class EventPoll[+Args] private[fastmcp] (
    val arguments: Args,
    val cursor: String,
    val maxEvents: Int,
    val notBefore: Option[Instant]
)

/** One request to push the events of a subscription. Built by the server.
  *
  * @param arguments
  *   the subscription's arguments, valid against the event type's `inputSchema`
  * @param cursor
  *   where to resume: a position this event type handed out earlier, or `None` for "from now". It
  *   comes from the client: treat it as untrusted input and answer one that is not yours with
  *   `McpError.invalidParams`.
  * @param notBefore
  *   do not replay events older than this (the client's `maxAgeMs`); only ever set together with a
  *   cursor. The server drops older events itself; a source that can seek by time should start here
  *   and set [[EventFeed.truncated]] when that skips events.
  */
final class EventSubscription[+Args] private[fastmcp] (
    val arguments: Args,
    val cursor: Option[String],
    val notBefore: Option[Instant]
)

/** What a push source emits. */
enum EventUpdate[+A]:

  /** An event, delivered at once. */
  case Event(occurrence: EventOccurrence[A])

  /** Everything up to `cursor` was checked and nothing matched. Not delivered by itself: the next
    * heartbeat carries the position, so that a quiet subscription stays inside the source's
    * retention window.
    */
  case Position(cursor: String)

  /** Events were skipped, and delivery goes on from `cursor`. The client is told that it has a gap.
    */
  case Gap(cursor: String)

  /** A failure the source recovers from by itself, such as one failed upstream request. The client
    * is told, and the subscription goes on.
    */
  case Problem(error: Throwable)

/** An open subscription of a push source.
  *
  * How `updates` ends decides what the client does next:
  *   - a failure with `McpError.forbidden`, `notFound`, `unsupported` or `invalidParams` ends the
  *     SUBSCRIPTION (`notifications/events/terminated`): the client gives it up. Fail with
  *     `forbidden` when access is revoked;
  *   - any other failure is reported as an error and closes the stream: the client reconnects with
  *     its last cursor;
  *   - a normal end closes the stream without a message.
  *
  * @param cursor
  *   the position delivery starts from; `None` for an event type that cannot replay
  * @param updates
  *   what happens after that position, in order. The server takes the next elements only when the
  *   client keeps up, so a source that cannot wait needs a buffer that drops (`Hub.sliding`).
  * @param truncated
  *   delivery starts later than the cursor that was asked for, so events were skipped
  */
final case class EventFeed[+A](
    cursor: Option[String],
    updates: ZStream[Any, Throwable, EventUpdate[A]],
    truncated: Boolean = false
)

object EventFeed:

  /** A feed without replay: only what happens while the client is connected. */
  def live[A](events: ZStream[Any, Throwable, EventOccurrence[A]]): EventFeed[A] =
    EventFeed(None, events.map(EventUpdate.Event(_)))

/** Turns the payload of an event into the JSON it is delivered as. There is one for every type with
  * a zio-json `JsonEncoder`, for every case class, and for `Unit` (`{}`).
  *
  * An `McpEncoder` is not used: it renders a tool result as content, for which JSON is optional,
  * while an event has nothing but JSON. A payload type with a hand-written `McpEncoder` is
  * therefore delivered as its `JsonEncoder` or its fields say.
  */
@implicitNotFound(
  "No EventPayloadEncoder[${A}] found: the payload of an event is delivered as a JSON object. A case " +
    "class has an encoder; for another type define a given zio.json.JsonEncoder[${A}]"
)
trait EventPayloadEncoder[A]:
  def encode(payload: A): Either[String, Json]

/** Consulted after the instances of the companion itself. */
trait EventPayloadEncoderLowPriority:

  given fromJsonEncoder[A](using encoder: JsonEncoder[A]): EventPayloadEncoder[A] =
    EventPayloadEncoder.instance(encoder.toJsonAST(_))

  /** A case class without a `JsonEncoder`: the same derivation as for tool results. */
  inline given derived[A](using
      m: scala.deriving.Mirror.ProductOf[A],
      ev: scala.util.NotGiven[JsonEncoder[A]]
  ): EventPayloadEncoder[A] =
    val encoder = com.tjclp.fastmcp.macros.ZioJsonEnumDerivation.deriveEncoder[A](using m)
    EventPayloadEncoder.instance(encoder.toJsonAST(_))

object EventPayloadEncoder extends EventPayloadEncoderLowPriority:

  def instance[A](f: A => Either[String, Json]): EventPayloadEncoder[A] =
    new EventPayloadEncoder[A]:
      def encode(payload: A): Either[String, Json] = f(payload)

  given unit: EventPayloadEncoder[Unit] = instance(_ => Right(Json.Obj()))

  /** zio-json writes a tuple as an array, and an event's payload is an object. */
  inline given tuple[A <: Tuple]: EventPayloadEncoder[A] =
    scala.compiletime.error(
      "A tuple cannot be the payload of an event: it is written as a JSON array, and a payload is a " +
        "JSON object. Use a case class."
    )

/** Typed contract for an event type (Events extension, `io.modelcontextprotocol/events`).
  *
  * {{{
  *   case class IncidentFilter(@Param("Only this severity") severity: Option[String])
  *   case class Incident(id: String, severity: String)
  *
  *   val incidentCreated =
  *     McpEvent[IncidentFilter, Incident]("incident.created", "Fires when an incident is created")
  *       .poll((filter, _) => log.position) { (request, _) =>
  *         log.after(request.cursor, request.arguments, request.maxEvents)
  *       }
  *
  *   server.event(incidentCreated) *> server.runHttp()
  * }}}
  *
  * The server keeps nothing per subscriber: each poll carries the arguments and the cursor. A value
  * of this class is immutable; every builder method returns a new one.
  *
  * @tparam Args
  *   the subscription arguments; the `inputSchema` is derived from it as for a tool
  * @tparam Payload
  *   the `data` of a delivered event; the `payloadSchema` is derived from it
  * @tparam R
  *   the ZIO environment the event source needs
  */
final class McpEvent[Args, Payload, -R] private (
    val name: String,
    val description: String,
    val title: Option[String],
    val inputSchema: ToolInputSchema,
    val payloadSchema: Json,
    val meta: Option[Map[String, Json]],
    /** The wait between polls recommended when a batch states none. */
    val pollInterval: Duration,
    /** The most events one poll returns. */
    val maxEvents: Int,
    private[fastmcp] val pollSource: Option[McpEvent.PollSource[R]],
    private[fastmcp] val pushSource: Option[McpEvent.PushSource[R]],
    private[fastmcp] val webhook: Option[McpEvent.WebhookSource],
    decoder: McpDecoder[Args],
    encoder: EventPayloadEncoder[Payload]
):

  /** The delivery modes this event type offers: those a source was attached for. */
  def delivery: List[EventDeliveryMode] =
    pollSource.map(_ => EventDeliveryMode.Poll).toList ++
      pushSource.map(_ => EventDeliveryMode.Push) ++
      webhook.map(_ => EventDeliveryMode.Webhook)

  /** Serve this event type by polling. The two functions are the two kinds of poll the protocol
    * has:
    *   - `start` answers a poll without a cursor, "start from now": it returns the current position
    *     and no events, so a new subscriber is never sent history;
    *   - `fetch` returns what happened after [[EventPoll.cursor]].
    *
    * When the caller is authenticated, both must check that it may subscribe with these arguments
    * and fail with `McpError.forbidden` otherwise; on a later poll the same error ends the
    * subscription. Any other failure is logged, and the client gets a fixed text.
    */
  def poll[R1, R2](
      start: (Args, McpContext) => ZIO[R1, Throwable, String]
  )(
      fetch: (EventPoll[Args], McpContext) => ZIO[R2, Throwable, EventBatch[Payload]]
  ): McpEvent[Args, Payload, R & R1 & R2] =
    val source = new McpEvent.PollSource[R1 & R2](
      start = (arguments, decodeContext, ctx) =>
        decode(arguments, decodeContext).flatMap(start(_, ctx)),
      fetch = (arguments, decodeContext, window, ctx) =>
        for
          args <- decode(arguments, decodeContext)
          batch <- fetch(
            new EventPoll(args, window.cursor, window.maxEvents, window.notBefore),
            ctx
          )
          events <- ZIO.foreach(batch.events)(encoded)
        yield batch.copy(events = events)
    )
    withSources(Some(source), pushSource)

  /** Serve this event type by pushing: the client holds an `events/stream` request open and the
    * server writes each event to it. For a source that is told about events (a queue, a hub, a
    * database's change feed); one that has to look is served by [[pushFromPoll]].
    *
    * `open` runs once per stream. It acquires what the feed needs in its `Scope`, which is closed
    * when the stream ends, however it ends. A failure of `open` refuses the subscription and no
    * stream is opened. When the caller is authenticated it must check that it may subscribe with
    * these arguments, as for [[poll]]; see [[EventFeed]] for ending a subscription later.
    *
    * {{{
    *   event.push { (subscription, _) =>
    *     ZStream.fromHubScoped(created).map(EventFeed.live(_))   // subscribed before it returns
    *   }
    * }}}
    *
    * A log message or progress notification sent from the feed is not delivered over HTTP: the
    * stream carries the subscription's own messages only.
    */
  def push[R1](
      open: (EventSubscription[Args], McpContext) => ZIO[
        R1 & Scope,
        Throwable,
        EventFeed[Payload]
      ]
  ): McpEvent[Args, Payload, R & R1] =
    val source = new McpEvent.PushSource.Feed[R1]((arguments, decodeContext, cursor, floor, ctx) =>
      for
        args <- decode(arguments, decodeContext)
        feed <- open(new EventSubscription(args, cursor, floor), ctx)
      yield feed.copy(updates = feed.updates.mapZIO {
        case EventUpdate.Event(event) => encoded(event).map(EventUpdate.Event(_))
        case EventUpdate.Position(position) => ZIO.succeed(EventUpdate.Position(position))
        case EventUpdate.Gap(position) => ZIO.succeed(EventUpdate.Gap(position))
        case EventUpdate.Problem(error) => ZIO.succeed(EventUpdate.Problem(error))
      })
    )
    withSources(pollSource, Some(source))

  /** Offer push delivery on top of [[poll]]: while a client holds a stream open, the server polls
    * the event's own source for it, every `every`, and pushes what it finds. The source is asked
    * once per stream and interval, so its permission check is repeated each time, and one that
    * fails with `McpError.forbidden` ends the subscription. Any other failure is reported to the
    * client and the poll is tried again.
    *
    * Throws `IllegalArgumentException` unless `every` is at least a millisecond.
    */
  def pushFromPoll(every: Duration): McpEvent[Args, Payload, R] =
    require(every.toMillis >= 1L, "the interval must be at least one millisecond")
    withSources(pollSource, Some(new McpEvent.PushSource.Polling(every)))

  /** Offer webhook delivery of what [[push]] or [[pushFromPoll]] provides: the client names a URL
    * and the server posts each event to it. Needs `EventSettings.webhooks`.
    *
    * The source is read for as long as the subscription lasts, which outlives the request that
    * created it, and may be read again after a restart. Its `McpContext` therefore has nothing of
    * that request: only `McpContext.principal`, which it must check the subscriber's permission by.
    * A feed that ends or fails is opened again from the last position it reported, unless its error
    * ends the subscription ([[EventFeed]]).
    */
  def withWebhook: McpEvent[Args, Payload, R] = updated(webhook = Some(McpEvent.WebhookSource.Push))

  /** Offer webhook delivery on top of [[poll]], without offering push: the server polls the event's
    * own source every `every` for each subscription. See [[withWebhook]].
    *
    * Throws `IllegalArgumentException` unless `every` is at least a millisecond.
    */
  def webhookFromPoll(every: Duration): McpEvent[Args, Payload, R] =
    require(every.toMillis >= 1L, "the interval must be at least one millisecond")
    updated(webhook = Some(McpEvent.WebhookSource.Polling(every)))

  /** Where the events of a webhook subscription come from. */
  private[fastmcp] def webhookFeed: Option[McpEvent.PushSource[R]] =
    webhook.flatMap {
      case McpEvent.WebhookSource.Push => pushSource
      case McpEvent.WebhookSource.Polling(every) =>
        pollSource.map(_ => new McpEvent.PushSource.Polling(every))
    }

  private lazy val validator = JsonSchemaValidator.compile(inputSchema)

  private def decode(arguments: Json.Obj, context: McpDecodeContext): Task[Args] =
    ZIO
      .attempt {
        // The request was validated (`EventRegistry.resolve`); see `judgeRounding`.
        val checked = validator.judgeRounding(arguments, identity)
        McpServerCore.decodeArguments(decoder, name, checked, context)
      }
      .mapError(McpEvent.argumentError(name, _))

  private def encoded(event: EventOccurrence[Payload]): Task[EventOccurrence[Json.Obj]] =
    encoder.encode(event.data) match
      case Right(data: Json.Obj) => ZIO.succeed(event.copy(data = data))
      case other =>
        ZIO.fail(
          com.tjclp.fastmcp.jsonrpc.McpError.internalError(
            s"event '$name': the payload must encode to a JSON object" +
              other.left.toOption.fold("")(reason => s" ($reason)")
          )
        )

  private def withSources[R1](
      poll: Option[McpEvent.PollSource[R1]],
      push: Option[McpEvent.PushSource[R1]]
  ): McpEvent[Args, Payload, R1] =
    new McpEvent(
      name,
      description,
      title,
      inputSchema,
      payloadSchema,
      meta,
      pollInterval,
      maxEvents,
      poll,
      push,
      webhook,
      decoder,
      encoder
    )

  /** A name for display. */
  def withTitle(title: String): McpEvent[Args, Payload, R] = updated(title = Some(title))

  /** The `_meta` of the event type's `events/list` entry. Replaces any set before. */
  def withMeta(meta: Map[String, Json]): McpEvent[Args, Payload, R] = updated(meta = Some(meta))

  /** Use a hand-written `inputSchema` instead of the derived one, for example to mirror an argument
    * into an HTTP header with `x-mcp-header`. It is enforced on every poll like the derived one, so
    * it must describe what the `Args` decoder accepts.
    */
  def withInputSchema(schema: ToolInputSchema): McpEvent[Args, Payload, R] =
    updated(inputSchema = schema)

  /** The wait between polls to recommend. Throws `IllegalArgumentException` for a negative one. */
  def withPollInterval(interval: Duration): McpEvent[Args, Payload, R] =
    require(!interval.isNegative, "the poll interval must not be negative")
    updated(pollInterval = interval)

  /** The most events one poll returns, whatever the client asks for. Throws
    * `IllegalArgumentException` when it is less than 1.
    */
  def withMaxEvents(maxEvents: Int): McpEvent[Args, Payload, R] =
    require(maxEvents >= 1, "maxEvents must be at least 1")
    updated(maxEvents = maxEvents)

  private def updated(
      title: Option[String] = title,
      inputSchema: ToolInputSchema = inputSchema,
      meta: Option[Map[String, Json]] = meta,
      pollInterval: Duration = pollInterval,
      maxEvents: Int = maxEvents,
      webhook: Option[McpEvent.WebhookSource] = webhook
  ): McpEvent[Args, Payload, R] =
    new McpEvent(
      name,
      description,
      title,
      inputSchema,
      payloadSchema,
      meta,
      pollInterval,
      maxEvents,
      pollSource,
      pushSource,
      webhook,
      decoder,
      encoder
    )

  override def toString: String =
    s"McpEvent($name, delivery = ${delivery.map(_.wireName).mkString("[", ", ", "]")})"

object McpEvent:

  /** An event type with no delivery mode yet: attach one with [[McpEvent.poll]] or
    * [[McpEvent.push]] before registering it. `Args` and `Payload` must be types whose JSON is an
    * object (`Unit` for no arguments).
    */
  def apply[Args, Payload](name: String, description: String)(using
      input: ToolSchemaProvider[Args],
      payload: ToolOutputSchemaProvider[Payload],
      decoder: McpDecoder[Args],
      encoder: EventPayloadEncoder[Payload]
  ): McpEvent[Args, Payload, Any] =
    new McpEvent[Args, Payload, Any](
      name,
      description,
      None,
      input.inputSchema,
      wire.toAst(payload.outputSchema),
      None,
      McpEvents.DefaultPollInterval,
      McpEvents.DefaultMaxEvents,
      None,
      None,
      None,
      decoder,
      encoder
    )

  /** The part of an [[EventPoll]] that does not depend on the argument type. */
  private[fastmcp] final class Window(
      val cursor: String,
      val maxEvents: Int,
      val notBefore: Option[Instant]
  )

  /** A poll source after its codecs were applied. */
  private[fastmcp] final class PollSource[-R](
      val start: (Json.Obj, McpDecodeContext, McpContext) => ZIO[R, Throwable, String],
      val fetch: (Json.Obj, McpDecodeContext, Window, McpContext) => ZIO[
        R,
        Throwable,
        EventBatch[Json.Obj]
      ]
  )

  /** Where the events of a stream come from. */
  private[fastmcp] sealed trait PushSource[-R]

  private[fastmcp] object PushSource:

    /** A source of its own, after its codecs were applied. */
    final class Feed[-R](
        val open: (
            Json.Obj,
            McpDecodeContext,
            Option[String],
            Option[Instant],
            McpContext
        ) => ZIO[R & Scope, Throwable, EventFeed[Json.Obj]]
    ) extends PushSource[R]

    /** The event type's poll source, asked by the server. */
    final class Polling(val every: Duration) extends PushSource[Any]

  /** Which of the event type's sources webhook subscriptions read. */
  private[fastmcp] enum WebhookSource:
    case Push
    case Polling(every: Duration)

  /** Arguments a decoder refused are the request's fault (`-32602`), whatever it threw. */
  private def argumentError(event: String, error: Throwable): Throwable =
    import com.tjclp.fastmcp.jsonrpc.McpError
    error match
      case e: McpError => e
      case other =>
        McpError.invalidParams(
          s"Invalid arguments for event '$event'" +
            (if McpError.isForClient(other) then s": ${other.getMessage}" else "")
        )
