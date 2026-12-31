package com.tjclp.fastmcp.server.router

import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.jsonrpc.{JsonRpcMessage, McpError}
import com.tjclp.fastmcp.server.{
  EventSettings,
  HandlerFailure,
  McpContext,
  McpServerSettings,
  ServerClock
}

/** `events/stream`: push delivery of the Events extension. One request is one subscription; its
  * handler lives as long as the stream does and is the only fiber that writes to it.
  *
  * Around the handler run three fibers that only put something in its mailbox: one pulls the event
  * source, one says when a heartbeat may be due, one watches for the end of stdin. The mailbox
  * holds one element, so a source is pulled no faster than the client is written to.
  *
  * The streams are counted by [[EventRegistry.openStreams]], apart from `subscriptions/listen`.
  */
private[fastmcp] final class EventStreams[R](
    registry: EventRegistry[R],
    feeds: EventFeeds[R],
    serverSettings: McpServerSettings,
    clock: ServerClock
):
  import EventFeeds.{endsSubscription, Feed}
  import EventStreams.*

  private val settings: EventSettings = serverSettings.events
  private val maxBacklog: Int = serverSettings.limits.maxOutboundMessages

  def serve(session: Session, params: Json, context: McpContext): ZIO[R, McpError, Json] =
    for
      _ <- ZIO.foreachDiscard(ClientRetention.streamOverBudget(params, serverSettings.limits))(
        reason => ZIO.fail(McpError.invalidParams(s"${McpEvents.MethodStream}: $reason"))
      )
      request <- ZIO.fromEither(EventRegistry.StreamRequest.decode(params))
      event <- registry.resolve(request.name, request.arguments, EventDeliveryMode.Push)
      source <- ZIO
        .fromOption(event.pushSource)
        .orElseFail(McpError.internalError(s"event '${event.name}' has no push source"))
      requestId <- session.currentRequestId.someOrFail(
        McpError.internalError(s"${McpEvents.MethodStream} is missing its request id")
      )
      heartbeatMs = request.heartbeatMs.fold(settings.heartbeat.toMillis)(asked =>
        math.min(math.max(asked, settings.minHeartbeat.toMillis), settings.maxHeartbeat.toMillis)
      )
      // Without a cursor delivery starts now, and there is nothing to bound.
      floor <- EventRegistry.floor(request.maxAgeMs.filter(_ => request.cursor.isDefined))
      result <- ZIO.acquireReleaseWith(registry.openStreams.open(session.clientKey, Set.empty))(
        admitted => ZIO.foreachDiscard(admitted.toOption)(registry.openStreams.close)
      ) {
        case Left(refusal) => ZIO.fail(refused(refusal)): ZIO[R, McpError, Json]
        case Right(_) =>
          ZIO.scoped[R] {
            // Out of the request's reply stream: that carries this subscription's messages only.
            HandlerFailure
              .forReply(s"The source of event '${event.name}'")(
                session.runWithoutSink(
                  feeds.open(event, source, request.arguments, request.cursor, floor, context)
                )
              )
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
              report(method, error) *> closed
        // Nothing more can be read, and no reply is owed.
        case Wake.InputClosed => ZIO.interrupt
      }

    /** Write what `update` amounts to; `None` when the client no longer reads. */
    private def deliver(update: EventUpdate[Json.Obj], state: State): UIO[Option[State]] =
      update match
        case EventUpdate.Position(cursor) => ZIO.some(state.at(Some(cursor)))
        case EventUpdate.Gap(cursor) => gap(state.at(Some(cursor)))
        case EventUpdate.Problem(error) =>
          report(McpEvents.NotificationError, error).map(Option.when(_)(state))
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
      * heartbeat interval. The reply is cut off then: the stream's slot is about to be given back,
      * and what the client has not read must go with it. On stdio the channel itself makes the
      * sender wait.
      */
    private def send(message: JsonRpcMessage): UIO[Boolean] =
      def attempt(deadlineMs: Long): UIO[Boolean] =
        session.sinkBacklog.flatMap { backlog =>
          if backlog < maxBacklog then
            // Noted before the message can be read: what happens because of it is later.
            ZIO.succeed(lastSentMs.set(clock.monotonicMs())) *> session.send(message).as(true)
          else if clock.monotonicMs() >= deadlineMs then
            ZIO
              .logWarning(
                s"events/stream '$name': the client has not read $backlog messages for " +
                  s"$heartbeatMs ms (limits.maxOutboundMessages = $maxBacklog); the stream is " +
                  "closed. The client resumes from its last cursor."
              ) *> session.cutOffSink.as(false)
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

    /** Tell the client that the source failed, and the log why. */
    private def report(method: String, error: Throwable): UIO[Boolean] =
      HandlerFailure.log(s"The source of event '$name'", error) *> send(failure(method, error))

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

  /** `cursor`: the last position known. `gapReported`: a gap was reported and no event since. */
  private final case class State(cursor: Option[String], gapReported: Boolean):
    def at(position: Option[String]): State = copy(cursor = position.orElse(cursor))

  private enum Wake:
    case Updates(chunk: Chunk[EventUpdate[Json.Obj]])
    case Ended(exit: Exit[Throwable, Unit])
    case Tick
    case InputClosed

  private def cursorJson(cursor: Option[String]): Json =
    cursor.fold[Json](Json.Null)(Json.Str(_))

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
