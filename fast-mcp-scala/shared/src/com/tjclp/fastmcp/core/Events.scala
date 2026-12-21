package com.tjclp.fastmcp.core

import java.time.Instant

import scala.annotation.implicitNotFound

import zio.*
import zio.json.JsonEncoder
import zio.json.ast.Json

import com.tjclp.fastmcp.server.{McpContext, McpServerCore}

/** Constants of the Events extension (`io.modelcontextprotocol/events`, SEP-3415, Beta), for
  * protocol revision 2026-07-28 and later.
  */
object McpEvents:
  val ExtensionId = "io.modelcontextprotocol/events"

  val MethodList = "events/list"
  val MethodPoll = "events/poll"

  // Reserved by the extension and not served yet: push and webhook delivery.
  val MethodStream = "events/stream"
  val MethodSubscribe = "events/subscribe"
  val MethodUnsubscribe = "events/unsubscribe"

  /** The wait between polls an event type recommends unless it states its own. */
  val DefaultPollInterval: Duration = 30.seconds

  /** How many events one poll returns at most unless the event type states its own limit. */
  val DefaultMaxEvents: Int = 100

/** How an event type can be delivered. This release serves [[EventDeliveryMode.Poll]]. */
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
  */
final case class EventOccurrence[+A](
    eventId: String,
    timestamp: Instant,
    data: A,
    meta: Option[Map[String, Json]] = None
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
    decoder: McpDecoder[Args],
    encoder: EventPayloadEncoder[Payload]
):

  /** The delivery modes this event type offers: those a source was attached for. */
  def delivery: List[EventDeliveryMode] = pollSource.map(_ => EventDeliveryMode.Poll).toList

  /** Serve this event type by polling. The two functions are the two kinds of poll the protocol
    * has:
    *   - `start` answers a poll without a cursor, "start from now": it returns the current position
    *     and no events, so a new subscriber is never sent history;
    *   - `fetch` returns what happened after [[EventPoll.cursor]].
    *
    * When the caller is authenticated, both must check that it may subscribe with these arguments
    * and fail with `McpError.forbidden` otherwise; on a later poll the same error ends the
    * subscription. Any other failure is mapped like a tool handler's.
    */
  def poll[R1, R2](
      start: (Args, McpContext) => ZIO[R1, Throwable, String]
  )(
      fetch: (EventPoll[Args], McpContext) => ZIO[R2, Throwable, EventBatch[Payload]]
  ): McpEvent[Args, Payload, R1 & R2] =
    val eventName = name
    def decode(arguments: Json.Obj, context: McpDecodeContext): Task[Args] =
      ZIO
        .attempt(
          McpServerCore.decodeArguments(decoder, eventName, arguments.fields.toMap, context)
        )
        .mapError(McpEvent.argumentError(eventName, _))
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
          events <- ZIO.foreach(batch.events) { event =>
            encoder.encode(event.data) match
              case Right(data: Json.Obj) => ZIO.succeed(event.copy(data = data))
              case other =>
                ZIO.fail(
                  com.tjclp.fastmcp.jsonrpc.McpError.internalError(
                    s"event '$eventName': the payload must encode to a JSON object" +
                      other.left.toOption.fold("")(reason => s" ($reason)")
                  )
                )
          }
        yield batch.copy(events = events)
    )
    new McpEvent(
      name,
      description,
      title,
      inputSchema,
      payloadSchema,
      meta,
      pollInterval,
      maxEvents,
      Some(source),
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
      maxEvents: Int = maxEvents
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
      decoder,
      encoder
    )

  override def toString: String =
    s"McpEvent($name, delivery = ${delivery.map(_.wireName).mkString("[", ", ", "]")})"

object McpEvent:

  /** An event type with no delivery mode yet: attach one with [[McpEvent.poll]] before registering
    * it. `Args` and `Payload` must be types whose JSON is an object (`Unit` for no arguments).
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

  /** Arguments a decoder refused are the request's fault (`-32602`), whatever it threw. */
  private def argumentError(event: String, error: Throwable): Throwable =
    import com.tjclp.fastmcp.jsonrpc.McpError
    error match
      case e: McpError => e
      case other =>
        McpError.invalidParams(
          s"Invalid arguments for event '$event': " +
            Option(other.getMessage).getOrElse(other.getClass.getSimpleName)
        )
