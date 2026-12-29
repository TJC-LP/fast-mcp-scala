package com.tjclp.fastmcp.server.webhook

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.server.{ServerClock, WebhookSettings}
import com.tjclp.fastmcp.server.router.EventRegistry
import com.tjclp.fastmcp.server.webhook.WebhookSender.{ErrorCategory, Status}

/** What identifies a subscription. `arguments` as the client sent them; `id` is the hash of the
  * canonical form of the other four.
  */
private[webhook] final case class SubscriptionKey(
    id: String,
    principal: String,
    url: WebhookUrl,
    event: String,
    arguments: Json.Obj
)

/** How long a subscription was granted; both `None` without expiry. The deadline is on the server's
  * clock, the instant is what the client is told.
  */
private[webhook] final case class Grant(deadlineMs: Option[Long], expiresAt: Option[Instant])

/** One live subscription: what the client may change, and the delivery of its events.
  *
  * Its fibers are in [[fibers]]: one reads the event source, one waits for the expiry, and there is
  * one for each event under way. Whatever ends the subscription closes the bag, and so must run on
  * a fiber that is not in it.
  */
private[webhook] final class WebhookSubscription(
    val key: SubscriptionKey,
    /** What [[SubscriptionQuota]] holds for it. */
    val charged: Long,
    secret: Chunk[Byte],
    grant: Grant,
    startAt: Option[String],
    settings: WebhookSettings,
    sender: WebhookSender,
    clock: ServerClock,
    randomId: UIO[String],
    slots: Semaphore,
    changed: Queue[Unit]
):
  import WebhookSubscription.*

  val fibers: FiberBag = new FiberBag

  private val live = new AtomicReference(Live(secret, None, grant))
  private val watermark = new AtomicReference(Watermark(startAt))
  // Reported gaps: only the fiber that reads the source looks at this.
  private val gapReported = new AtomicReference(false)
  private val gapMissed = new AtomicReference(false)

  /** The safe-to-persist position. */
  def cursor: Option[String] = watermark.get().cursor

  /** Where to read on after the source was lost: behind everything that is being delivered. */
  def position: Option[String] = watermark.get().head

  def grantedUntil: Grant = live.get().grant

  // ---- the client's side ----

  /** Apply a refresh; the status is the one before it. A suspended delivery goes on. */
  def refresh(secret: Chunk[Byte], grant: Grant): UIO[(Boolean, Status)] =
    for
      now <- ZIO.succeed(clock.monotonicMs())
      before <- ZIO.succeed(live.getAndUpdate(_.refreshed(secret, grant, now)))
      _ <- ZIO.foreachDiscard(before.suspension)(_.over.succeed(()))
      _ <- changed.offer(())
    yield (before.suspension.isEmpty, before.status)

  /** Whether a gap could not be reported since the last time this was asked. */
  def takeMissedGap: Boolean = gapMissed.getAndSet(false)

  /** Returns when the subscription is over: expired, or without expiry and suspended for too long.
    */
  def awaitEnd: UIO[End] =
    ZIO.suspendSucceed {
      val current = live.get()
      val now = clock.monotonicMs()
      val due = current.grant.deadlineMs match
        case Some(deadline) => Some((deadline, End.Expired))
        case None => current.suspension.map(s => (s.sinceMs + DropAfterMs, End.Unreachable))
      due match
        case Some((atMs, reason)) if atMs <= now => ZIO.succeed(reason)
        case Some((atMs, _)) =>
          changed.take.raceFirst(clock.sleep(Duration.fromMillis(atMs - now))) *> awaitEnd
        case None => changed.take *> awaitEnd
    }

  // ---- the source's side ----

  /** Take one update of the source. Returns when there is room for the next. */
  def accept(update: EventUpdate[Json.Obj], floor: Option[Instant]): UIO[Unit] =
    update match
      case EventUpdate.Position(cursor) => pass(Some(cursor))
      case EventUpdate.Gap(cursor) => gap(Some(cursor))
      case EventUpdate.Problem(error) =>
        ZIO.logWarning(s"event '${key.event}': the source of webhook ${key.id} reported: $error")
      case EventUpdate.Event(event) if floor.exists(event.timestamp.isBefore(_)) =>
        gap(event.cursor)
      case EventUpdate.Event(event) =>
        ZIO.succeed(gapReported.set(false)) *> deliver(event)

  /** The client knows of a gap at the start already. */
  def startsWithGap(): Unit = gapReported.set(true)

  private def pass(cursor: Option[String]): UIO[Unit] =
    ZIO.succeed { val _ = watermark.updateAndGet(_.pass(cursor)) }

  private def deliver(event: EventOccurrence[Json.Obj]): UIO[Unit] =
    ZIO.uninterruptibleMask { restore =>
      for
        release <- held(1, restore)
        id <- ZIO.succeed(added(event.cursor))
        work =
          for
            messageId <- randomId.map(id => s"msg_${id.filter(_ != '-')}")
            // Decided once: a retry is the same message.
            body = occurrence(event, watermark.get().cursorFor(id)).toJson
            _ <- retried(messageId)(attempt(messageId, body))
            _ <- ZIO.succeed(watermark.updateAndGet(_.settle(id)))
          yield ()
        _ <- fibers.fork(work, after = release)
      yield ()
    }

  private def added(cursor: Option[String]): Long =
    val before = watermark.getAndUpdate(_.add(cursor)._2)
    before.add(cursor)._1

  /** Tell the client that events were skipped; one message for a run of them. It names a position
    * the client will resume from, so everything before it has to be settled first.
    */
  def gap(cursor: Option[String]): UIO[Unit] =
    if gapReported.getAndSet(true) then pass(cursor)
    else
      slots.withPermits(settings.maxInFlight.toLong) {
        for
          messageId <- randomId.map(id => s"msg_gap_${id.filter(_ != '-')}")
          body = Json
            .Obj(
              "type" -> Json.Str("gap"),
              "cursor" -> cursor.orElse(this.cursor).fold[Json](Json.Null)(Json.Str(_))
            )
            .toJson
          sent <- retried(messageId)(attempt(messageId, body))
          _ <- ZIO.succeed(gapMissed.set(true)).unless(sent)
          _ <- pass(cursor)
        yield ()
      }

  /** Tell the endpoint that the subscription is over. Nobody refreshes one that is gone, so this
    * neither waits for that nor counts towards a suspension: it ends with the last retry.
    */
  def terminated(error: Json): UIO[Unit] =
    val body = Json.Obj("type" -> Json.Str("terminated"), "error" -> error).toJson
    for
      messageId <- randomId.map(id => s"msg_terminated_${id.filter(_ != '-')}")
      _ <- retried(messageId)(post(messageId, body))
    yield ()

  // ---- delivery ----

  /** Deliver one message, with its retries. False when it was given up. */
  private def retried(messageId: String)(attempt: UIO[Outcome]): UIO[Boolean] =
    def go(delays: List[Duration]): UIO[Boolean] =
      attempt.flatMap {
        case Outcome.Accepted => ZIO.succeed(true)
        case Outcome.Rejected(_) => ZIO.succeed(false)
        case Outcome.Failed(category) =>
          delays match
            case Nil =>
              ZIO
                .logWarning(
                  s"event '${key.event}': webhook ${key.id} did not accept $messageId " +
                    s"(${category.wireName}); it is given up"
                )
                .as(false)
            case delay :: rest => clock.sleep(delay) *> go(rest)
      }
    go(settings.retryDelays)

  private def awaitActive: UIO[Unit] =
    ZIO.suspendSucceed(live.get().suspension.fold(ZIO.unit)(_.over.await *> awaitActive))

  /** One attempt of a live subscription: waits while it is suspended, and may suspend it. */
  private def attempt(messageId: String, body: String): UIO[Outcome] =
    awaitActive *> post(messageId, body).tap(record)

  private def post(messageId: String, body: String): UIO[Outcome] =
    ZIO.suspendSucceed {
      sender
        .send(key.url, key.id, live.get().keys(clock.monotonicMs()), messageId, body)
        .fold(
          Outcome.Failed(_),
          response =>
            if WebhookSender.isSuccess(response.status) then Outcome.Accepted
            // Not wanted, or too large: no retry changes that.
            else if response.status == 410 then Outcome.Rejected(None)
            else if response.status == 413 then Outcome.Rejected(Some(ErrorCategory.Http4xx))
            else Outcome.Failed(WebhookSender.categoryOf(response.status))
        )
    }

  private def record(outcome: Outcome): UIO[Unit] =
    for
      wall <- Clock.instant
      over <- Promise.make[Nothing, Unit]
      now = clock.monotonicMs()
      before <- ZIO.succeed(live.getAndUpdate(_.recorded(outcome, wall, now, over)))
      suspended = before.suspension.isEmpty && live.get().suspension.exists(_.over eq over)
      _ <- (ZIO.logWarning(
        s"event '${key.event}': webhook ${key.id} is suspended, nearly every delivery of the " +
          "last hour failed. It resumes when the client refreshes the subscription."
      ) *> changed.offer(())).when(suspended)
    yield ()

  /** Take `permits` slots and hand out the effect that returns them, for another fiber to run. */
  private def held(
      permits: Long,
      restore: ZIO.InterruptibilityRestorer
  ): UIO[UIO[Unit]] =
    Scope.make.flatMap(scope =>
      restore(scope.extend[Any](slots.withPermitsScoped(permits)))
        .onError(cause => scope.close(Exit.failCause(cause)))
        .as(scope.close(Exit.unit))
    )

  private def occurrence(event: EventOccurrence[Json.Obj], cursor: Option[String]): Json =
    Json.Obj(
      EventRegistry.occurrenceFields(key.event, event) ++
        Chunk("cursor" -> cursor.fold[Json](Json.Null)(Json.Str(_))) ++
        event.meta.map(meta => "_meta" -> Json.Obj(Chunk.fromIterable(meta)))
    )

private[webhook] object WebhookSubscription:

  /** Deliveries are signed with the previous secret too for this long after a change. */
  private val SecretGraceMs: Long = 10L * 60 * 1000

  /** A subscription without expiry is dropped when it was suspended this long. */
  private val DropAfterMs: Long = 24L * 60 * 60 * 1000

  // Suspend above 95 % failures in an hour, of at least 100 attempts.
  private val WindowMinutes = 60L
  private val WindowAttempts = 100

  enum End:
    case Expired

    /** Without expiry, and the endpoint has not accepted anything for a day. */
    case Unreachable

  private enum Outcome:
    case Accepted

    /** Not to be repeated, with the error to report if there is one. */
    case Rejected(error: Option[ErrorCategory])
    case Failed(category: ErrorCategory)

  private final case class Suspension(sinceMs: Long, over: Promise[Nothing, Unit])

  private final case class Live(
      secret: Chunk[Byte],
      previous: Option[(Chunk[Byte], Long)],
      grant: Grant,
      suspension: Option[Suspension] = None,
      status: Status = Status(),
      // Minute -> (attempts, failures)
      attempts: Map[Long, (Int, Int)] = Map.empty
  ):

    def keys(now: Long): List[Chunk[Byte]] =
      secret :: previous.collect { case (old, untilMs) if now < untilMs => old }.toList

    def refreshed(newSecret: Chunk[Byte], newGrant: Grant, now: Long): Live =
      copy(
        secret = newSecret,
        previous = if newSecret == secret then previous else Some((secret, now + SecretGraceMs)),
        grant = newGrant,
        suspension = None,
        attempts = if suspension.isDefined then Map.empty else attempts
      )

    def recorded(outcome: Outcome, wall: Instant, now: Long, over: Promise[Nothing, Unit]): Live =
      outcome match
        case Outcome.Accepted =>
          copy(status = Status(lastDeliveryAt = Some(wall)), attempts = counted(now, 0))
        // The endpoint works and said no to this one event.
        case Outcome.Rejected(error) =>
          copy(
            status = error.fold(status)(category => status.copy(lastError = Some(category))),
            attempts = counted(now, 0)
          )
        case Outcome.Failed(category) =>
          val window = counted(now, 1)
          val (all, failed) = window.values.foldLeft((0, 0))((a, b) => (a._1 + b._1, a._2 + b._2))
          val suspend = all >= WindowAttempts && failed.toDouble / all > 0.95
          copy(
            status = status.copy(
              lastError = Some(category),
              failedSince = status.failedSince.orElse(Some(wall))
            ),
            attempts = window,
            suspension = suspension.orElse(Option.when(suspend)(Suspension(now, over)))
          )

    private def counted(now: Long, failures: Int): Map[Long, (Int, Int)] =
      val minute = Math.floorDiv(now, 60000L)
      val recent = attempts.filter((at, _) => at > minute - WindowMinutes)
      val (all, failed) = recent.getOrElse(minute, (0, 0))
      recent.updated(minute, (all + 1, failed + failures))
