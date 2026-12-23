package com.tjclp.fastmcp.server.router

import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

import zio.*
import zio.json.*
import zio.json.ast.Json
import zio.stream.ZStream

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.jsonrpc.{JsonRpcMessage, McpError, McpErrorCarrier}
import com.tjclp.fastmcp.server.{EventSettings, McpContext, McpServerSettings, ServerClock}

/** `events/stream`: push delivery of the Events extension. One request is one subscription; its
  * handler lives as long as the stream does and is the only fiber that writes to it.
  *
  * Around the handler run three fibers that only put something in its mailbox: one pulls the event
  * source, one says when a heartbeat may be due, one watches for the end of stdin. The mailbox
  * holds one element, so a source is pulled no faster than the client is written to.
  *
  * The streams are counted by a [[ListenerRegistry]] of their own, apart from
  * `subscriptions/listen`; it is used for its admission only.
  */
private[fastmcp] final class EventStreams[R](
    registry: EventRegistry[R],
    serverSettings: McpServerSettings,
    clock: ServerClock
):
  import EventStreams.*

  private val settings: EventSettings = serverSettings.events
  private val maxBacklog: Int = serverSettings.limits.maxOutboundMessages

  /** The open streams. */
  val open: ListenerRegistry =
    new ListenerRegistry(settings.maxStreams, settings.maxStreamsPerClient)

  def serve(session: Session, params: Json, context: McpContext): ZIO[R, McpError, Json] =
    for
      request <- ZIO.fromEither(EventRegistry.StreamRequest.decode(params))
      event <- registry.resolve(request.name, request.arguments, EventDeliveryMode.Push)
      requestId <- session.currentRequestId.someOrFail(
        McpError.internalError(s"${McpEvents.MethodStream} is missing its request id")
      )
      heartbeatMs = request.heartbeatMs.fold(settings.heartbeat.toMillis)(asked =>
        math.min(math.max(asked, settings.minHeartbeat.toMillis), settings.maxHeartbeat.toMillis)
      )
      // Without a cursor delivery starts now, and there is nothing to bound.
      floor <- EventRegistry.floor(request.maxAgeMs.filter(_ => request.cursor.isDefined))
      result <- ZIO.acquireReleaseWith(open.open(session.clientKey, Set.empty))(admitted =>
        ZIO.foreachDiscard(admitted.toOption)(open.close)
      ) {
        case Left(refusal) => ZIO.fail(refused(refusal)): ZIO[R, McpError, Json]
        case Right(_) =>
          ZIO.scoped[R] {
            // Out of the request's reply stream: that carries this subscription's messages only.
            session
              .runWithoutSink(feedOf(event, request, floor, context))
              .mapError(McpError.fromThrowable)
              .flatMap(feed =>
                new Delivery(
                  session,
                  event.name,
                  requestId.toJsonAST.getOrElse(Json.Null),
                  heartbeatMs,
                  floor.filter(_ => feed.cursor.isDefined),
                  feed
                ).run
              )
          }
      }
    yield result

  private def feedOf(
      event: McpEvent[?, ?, R],
      request: EventRegistry.StreamRequest,
      floor: Option[Instant],
      context: McpContext
  ): ZIO[R & Scope, Throwable, Feed[R]] =
    event.pushSource match
      case None =>
        ZIO.fail(McpError.internalError(s"event '${event.name}' has no push source"))
      case Some(source: McpEvent.PushSource.Feed[R]) =>
        source
          .open(request.arguments, registry.decodeContext, request.cursor, floor, context)
          .map(feed => Feed(feed.cursor, feed.truncated, feed.updates))
      case Some(source: McpEvent.PushSource.Polling) =>
        polled(event, request, floor, source.every, context)

  // ---- a poll source, asked by the server ----

  private def polled(
      event: McpEvent[?, ?, R],
      request: EventRegistry.StreamRequest,
      floor: Option[Instant],
      every: Duration,
      context: McpContext
  ): ZIO[R, Throwable, Feed[R]] =

    def fetch(cursor: String, floor: Option[Instant]) =
      registry.fetch(event, request.arguments, cursor, event.maxEvents, floor, context)

    def next(state: Polling): ZIO[R, Throwable, Option[(Chunk[EventUpdate[Json.Obj]], Polling)]] =
      clock.sleep(state.delay) *>
        fetch(state.cursor, state.floor)
          .map { batch =>
            val gap =
              if batch.truncated then Chunk(EventUpdate.Gap(startOf(batch, state.cursor)))
              else Chunk.empty
            Some((gap ++ updatesOf(batch), after(batch, state.floor)))
          }
          .catchSome {
            // The poll after a failed one starts where the failed one did.
            case error if !endsSubscription(error) =>
              ZIO.some((Chunk(EventUpdate.Problem(error)), state.copy(delay = every)))
          }

    def after(batch: EventBatch[Json.Obj], floor: Option[Instant]) =
      val delay =
        if batch.hasMore then Duration.Zero
        // A source may ask to be left alone for longer, not to be asked more often.
        else batch.nextPoll.fold(every)(recommended => recommended.max(every))
      // Once the backlog is read, what comes is newer than any floor.
      Polling(batch.cursor, floor.filter(_ => batch.hasMore), delay)

    def feed(
        cursor: String,
        truncated: Boolean,
        first: Chunk[EventUpdate[Json.Obj]],
        state: Polling
    ) =
      Feed(Some(cursor), truncated, ZStream.fromChunk(first) ++ ZStream.unfoldChunkZIO(state)(next))

    request.cursor match
      case None =>
        registry
          .position(event, request.arguments, context)
          .map(cursor => feed(cursor, false, Chunk.empty, Polling(cursor, None, every)))
      case Some(cursor) =>
        // Read before the stream is confirmed: a cursor the source refuses is an error reply, and
        // a gap is reported with the confirmation.
        fetch(cursor, floor).map(batch =>
          feed(startOf(batch, cursor), batch.truncated, updatesOf(batch), after(batch, floor))
        )

  // ---- delivery ----

  /** One open stream. Its state is only touched by the handler's fiber, one step at a time. */
  private final class Delivery(
      session: Session,
      name: String,
      subscriptionId: Json,
      heartbeatMs: Long,
      floor: Option[Instant],
      feed: Feed[R]
  ):
    private val lastSentMs = new AtomicLong(clock.monotonicMs())

    def run: URIO[R, Json] =
      for
        mailbox <- Queue.bounded[Wake](1)
        start = State(feed.cursor, gapReported = feed.truncated)
        opened <- send(active(feed.cursor, feed.truncated))
        result <-
          if !opened then closed
          else
            ZIO.acquireReleaseWith(
              // An acquisition is uninterruptible and a fiber inherits that: without `interruptible`
              // the release would wait for these for ever.
              ZIO.foreach(List(pull(mailbox), tick(mailbox), watch(mailbox)))(
                _.interruptible.forkDaemon
              )
              // Awaited: the source must have let go before its scope is closed.
            )(fibers => Fiber.interruptAll(fibers))(_ => loop(mailbox, start))
      yield result

    private def pull(mailbox: Queue[Wake]): URIO[R, Unit] =
      session
        .runWithoutSink(
          feed.updates.runForeachChunk(chunk =>
            mailbox.offer(Wake.Updates(chunk)).unless(chunk.isEmpty)
          )
        )
        .exit
        .flatMap(exit => mailbox.offer(Wake.Ended(exit)).unit)

    /** Wakes the handler when nothing was sent for a heartbeat interval. */
    private def tick(mailbox: Queue[Wake]): UIO[Unit] =
      ZIO.suspendSucceed {
        val remaining = lastSentMs.get() + heartbeatMs - clock.monotonicMs()
        if remaining > 0L then clock.sleep(Duration.fromMillis(remaining))
        else mailbox.offer(Wake.Tick) *> clock.sleep(Duration.fromMillis(heartbeatMs))
      }.forever

    private def watch(mailbox: Queue[Wake]): UIO[Unit] =
      session.awaitInboundClosed *> mailbox.offer(Wake.InputClosed).unit

    private def loop(mailbox: Queue[Wake], state: State): UIO[Json] =
      mailbox.take.flatMap {
        case Wake.Updates(chunk) =>
          ZIO
            .foldLeft(chunk)(Option(state)) {
              case (Some(current), update) => deliver(update, current)
              case (None, _) => ZIO.none
            }
            .flatMap(_.fold(closed)(loop(mailbox, _)))
        case Wake.Tick =>
          // Something may have been sent since the tick was put in the mailbox.
          if clock.monotonicMs() - lastSentMs.get() < heartbeatMs then loop(mailbox, state)
          else
            send(heartbeat(state.cursor)).flatMap(sent =>
              if sent then loop(mailbox, state) else closed
            )
        case Wake.Ended(exit) =>
          exit match
            case Exit.Success(_) => closed
            case Exit.Failure(cause) =>
              val error = cause.squash
              val method =
                if endsSubscription(error) then McpEvents.NotificationTerminated
                else McpEvents.NotificationError
              send(failure(method, error)) *> closed
        // Nothing more can be read, and no reply is owed.
        case Wake.InputClosed => ZIO.interrupt
      }

    /** Write what `update` amounts to; `None` when the client no longer reads. */
    private def deliver(update: EventUpdate[Json.Obj], state: State): UIO[Option[State]] =
      update match
        case EventUpdate.Position(cursor) => ZIO.some(state.at(Some(cursor)))
        case EventUpdate.Gap(cursor) => gap(state.at(Some(cursor)))
        case EventUpdate.Problem(error) =>
          send(failure(McpEvents.NotificationError, error)).map(Option.when(_)(state))
        case EventUpdate.Event(event) =>
          val next = state.at(event.cursor)
          if floor.exists(event.timestamp.isBefore(_)) then gap(next)
          else
            send(occurrence(event, next.cursor)).map(Option.when(_)(next.copy(gapReported = false)))

    /** Report a gap, once until the next event: a long run of skipped events is one gap. */
    private def gap(state: State): UIO[Option[State]] =
      if state.gapReported then ZIO.some(state)
      else send(active(state.cursor, true)).map(Option.when(_)(state.copy(gapReported = true)))

    /** Send unless the client does not read: false after it left a full backlog unread for a whole
      * heartbeat interval. On stdio the channel itself makes the sender wait.
      */
    private def send(message: JsonRpcMessage): UIO[Boolean] =
      def attempt(deadlineMs: Long): UIO[Boolean] =
        session.sinkBacklog.flatMap { backlog =>
          if backlog < maxBacklog then
            session.send(message) *>
              ZIO.succeed { lastSentMs.set(clock.monotonicMs()); true }
          else if clock.monotonicMs() >= deadlineMs then
            ZIO
              .logWarning(
                s"events/stream '$name': the client has not read $backlog messages for " +
                  s"$heartbeatMs ms (limits.maxOutboundMessages = $maxBacklog); the stream is " +
                  "closed. The client resumes from its last cursor."
              )
              .as(false)
          else clock.sleep(BacklogCheck) *> attempt(deadlineMs)
        }
      ZIO.suspendSucceed(attempt(clock.monotonicMs() + heartbeatMs))

    private val closed: UIO[Json] = ZIO.succeed(ChangeHub.closure(subscriptionId))

    // ---- messages ----

    private val meta: (String, Json) = "_meta" -> ChangeHub.subscriptionMeta(subscriptionId)

    private def notification(method: String, fields: (String, Json)*): JsonRpcMessage =
      JsonRpcMessage.Notification(method, Some(Json.Obj(Chunk.fromIterable(fields))))

    private def active(cursor: Option[String], truncated: Boolean): JsonRpcMessage =
      notification(
        McpEvents.NotificationActive,
        "cursor" -> cursorJson(cursor),
        "truncated" -> Json.Bool(truncated),
        "heartbeatMs" -> Json.Num(java.math.BigDecimal.valueOf(heartbeatMs)),
        meta
      )

    private def heartbeat(cursor: Option[String]): JsonRpcMessage =
      notification(McpEvents.NotificationHeartbeat, "cursor" -> cursorJson(cursor), meta)

    private def occurrence(
        event: EventOccurrence[Json.Obj],
        cursor: Option[String]
    ): JsonRpcMessage =
      // The subscription id is the server's, whatever the author put in `_meta`.
      val own = event.meta.getOrElse(Map.empty) + (ChangeHub.SubscriptionIdKey -> subscriptionId)
      notification(
        McpEvents.NotificationEvent,
        (EventRegistry.occurrenceFields(name, event) ++ Chunk(
          "cursor" -> cursorJson(cursor),
          "_meta" -> Json.Obj(Chunk.fromIterable(own))
        ))*
      )

    private def failure(method: String, error: Throwable): JsonRpcMessage =
      val reported = wireError(error).toErrorObject
      notification(
        method,
        "error" -> Json.Obj(
          Chunk[(String, Json)](
            "code" -> Json.Num(reported.code),
            "message" -> Json.Str(reported.message)
          ) ++ reported.data.map("data" -> _)
        ),
        meta
      )

private[fastmcp] object EventStreams:

  /** How often a sender looks whether the client has read some of a full backlog. */
  private val BacklogCheck: Duration = 20.millis

  /** An open source: [[EventFeed]] with the environment of a poll source. */
  private final case class Feed[-R](
      cursor: Option[String],
      truncated: Boolean,
      updates: ZStream[R, Throwable, EventUpdate[Json.Obj]]
  )

  private final case class Polling(cursor: String, floor: Option[Instant], delay: Duration)

  /** `cursor`: the last position known. `gapReported`: a gap was reported and no event since. */
  private final case class State(cursor: Option[String], gapReported: Boolean):
    def at(position: Option[String]): State = copy(cursor = position.orElse(cursor))

  private enum Wake:
    case Updates(chunk: Chunk[EventUpdate[Json.Obj]])
    case Ended(exit: Exit[Throwable, Unit])
    case Tick
    case InputClosed

  /** The position a batch was read from. A source that could not start at the cursor it was given
    * says where it is AFTER the batch, and that may only be handed out once the batch is delivered.
    */
  private def startOf(batch: EventBatch[?], asked: String): String =
    if batch.events.isEmpty then batch.cursor else asked

  /** The events of a batch. The position after the batch belongs to the last one. */
  private def updatesOf(batch: EventBatch[Json.Obj]): Chunk[EventUpdate[Json.Obj]] =
    val events = Chunk.fromIterable(batch.events)
    events.lastOption match
      case None => Chunk(EventUpdate.Position(batch.cursor))
      case Some(last) =>
        (events.dropRight(1) :+ last.copy(cursor = Some(batch.cursor))).map(EventUpdate.Event(_))

  private def cursorJson(cursor: Option[String]): Json =
    cursor.fold[Json](Json.Null)(Json.Str(_))

  private val TerminalCodes: Set[Int] = Set(
    ErrorCodes.InvalidParams,
    ErrorCodes.NotFound,
    ErrorCodes.Forbidden,
    ErrorCodes.Unsupported
  )

  /** Whether a failure of the source ends the subscription, and not only this stream. Only an error
    * the author chose does: an exception that happens to be mapped to `-32602` does not.
    */
  private def endsSubscription(error: Throwable): Boolean =
    error match
      case e: McpError => TerminalCodes.contains(e.code)
      case c: McpErrorCarrier => TerminalCodes.contains(c.toMcpError.code)
      case _ => false

  private def wireError(error: Throwable): McpError =
    if McpError.inputRequiredResult(error).isDefined then
      McpError.internalError("an event source cannot ask the client for input")
    else McpError.fromThrowable(error)

  private def refused(refusal: ListenerRegistry.Refusal): McpError =
    val (detail, max) = refusal match
      case ListenerRegistry.Refusal.ServerFull(max) =>
        (s"the server already serves $max event streams (events.maxStreams)", max)
      case ListenerRegistry.Refusal.ClientFull(max) =>
        (s"this client already holds $max event streams (events.maxStreamsPerClient)", max)
    McpError.resourceExhausted(s"${McpEvents.MethodStream}: $detail", "subscriptions", Some(max))
