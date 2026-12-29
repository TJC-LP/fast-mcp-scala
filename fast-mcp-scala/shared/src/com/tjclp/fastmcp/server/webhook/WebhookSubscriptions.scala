package com.tjclp.fastmcp.server.webhook

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec

import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.jsonrpc.{JsonFields, McpError}
import com.tjclp.fastmcp.server.{
  HandlerFailure,
  McpContext,
  ServerClock,
  StoredWebhook,
  WebhookSettings,
  WebhookStore
}
import com.tjclp.fastmcp.server.router.{ChangeHub, EventFeeds, EventRegistry}
import com.tjclp.fastmcp.server.webhook.WebhookSender.ErrorCategory

/** The webhook subscriptions of one server: `events/subscribe`, `events/unsubscribe`, and what
  * happens between them.
  *
  * A subscription exists once its source was opened, which is where the author checks the
  * permission, and its endpoint was verified. Everything that creates, refreshes or ends the
  * subscription with one id runs under that id's lock.
  */
private[fastmcp] final class WebhookSubscriptions[R](
    registry: EventRegistry[R],
    feeds: EventFeeds[R],
    settings: WebhookSettings,
    clock: ServerClock,
    randomId: UIO[String],
    sha256: Array[Byte] => Array[Byte],
    changeHub: ChangeHub,
    // Those the server was built with: its loggers and configuration, and no request in sight.
    fiberRefs: FiberRefs
):
  import WebhookSubscriptions.*

  private val sender = new WebhookSender(settings, clock, sha256)
  private val subscriptions = new AtomicReference(Map.empty[String, WebhookSubscription])
  private val admitted = new AtomicReference(Map.empty[String, Int])
  private val verified = new AtomicReference(Map.empty[(String, String), Long])
  private val challenges = new AtomicReference(Map.empty[String, List[Long]])
  private val locks = new KeyedLock[String]

  /** The last write to the store for an id, while it is under way. */
  private val writes = new AtomicReference(Map.empty[String, Promise[Nothing, Unit]])

  /** What a client ended and the store would not delete. */
  private val undeleted = new AtomicReference(Set.empty[String])
  private val verifying = new KeyedLock[(String, String)]
  // Ends subscriptions, tells their endpoints, resumes stored ones.
  private val background = new FiberBag
  private val runs = new AtomicReference(0)
  private val stopped = new AtomicReference(false)
  // While stored subscriptions are being resumed: those that ended since the server started, which
  // what was read from the store may still contain.
  private val ended = new AtomicReference(Option.empty[Set[String]])

  def principalOf(context: McpContext): IO[McpError, Option[String]] =
    HandlerFailure.forReply("WebhookSettings.principal")(settings.principal(context))

  /** The position of each live subscription. For tests. */
  def cursors: List[Option[String]] = subscriptions.get().values.map(_.cursor).toList

  // ---- the server's lifecycle ----

  /** Resume the stored subscriptions, unless another transport of this server did. */
  def start: ZIO[R, Throwable, Unit] =
    ZIO
      .suspendSucceed(
        ZIO.foreachDiscard(starting())(store =>
          guarded(store.load).flatMap(stored => background.fork(detached(resumeAll(stored))))
        )
      )
      .onError(_ => stop)

  /** Count one more transport; the store to resume from, if this is the first. */
  private def starting(): Option[WebhookStore] =
    stopped.set(false)
    val store = settings.store.filter(_ => runs.get() == 0)
    val _ = runs.updateAndGet(_ + 1)
    if store.isDefined then ended.set(Some(Set.empty))
    store

  private def resumeAll(stored: List[StoredWebhook]): URIO[R, Unit] =
    ZIO
      .foreachParDiscard(stored)(one =>
        // One record must not keep the others from being resumed.
        resume(one).catchAllDefect(defect =>
          ZIO.logError(s"stored webhook ${one.id} could not be resumed: $defect")
        )
      )
      .withParallelism(16)
      .ensuring(ZIO.succeed(ended.set(None)))

  /** [[start]] for a transport that serves before the store was read and cannot fail any more: the
    * store is read on a fiber, again and again until it answers. [[stop]] ends that too.
    */
  def startInBackground: URIO[R, Unit] =
    def loading(store: WebhookStore, failures: Int): URIO[R, Unit] =
      guarded(store.load)
        .foldZIO(
          error =>
            val delay = ReopenDelays(math.min(failures, ReopenDelays.length - 1))
            ZIO.logError(s"cannot load the webhook subscriptions, will try again: $error") *>
              clock.sleep(delay) *> loading(store, failures + 1)
          ,
          resumeAll
        )
    ZIO.suspendSucceed(
      ZIO.foreachDiscard(starting())(store => background.fork(detached(loading(store, 0))))
    )

  /** Stop delivering when the last transport ends. What is stored stays stored. */
  def stop: UIO[Unit] =
    ZIO.suspendSucceed {
      if runs.updateAndGet(_ - 1) > 0 then ZIO.unit
      else
        stopped.set(true)
        for
          // First whoever may add a subscription, then those there are, then what they left to do.
          _ <- background.drain
          live <- ZIO.succeed(subscriptions.getAndSet(Map.empty).values.toList)
          _ <- ZIO.foreachDiscard(live)(_.fibers.close)
          _ <- background.drain
          _ <- ZIO.succeed {
            admitted.set(Map.empty)
            ended.set(None)
          }
        yield ()
    }.uninterruptible

  private def resume(stored: StoredWebhook): URIO[R, Unit] =
    locks(stored.id)(
      Clock.instant.flatMap { now =>
        val remaining = stored.expiresAt.map(at => at.toEpochMilli - now.toEpochMilli)
        val parsed = for
          url <- WebhookUrl.parse(stored.url).toOption
          secret <- WebhookSignature.key(stored.secret)
        yield (
          SubscriptionKey(stored.id, stored.principal, url, stored.event, stored.arguments),
          secret
        )
        // A client may have subscribed anew in the meantime, or unsubscribed: what was read is old.
        val outOfDate = subscriptions.get().contains(stored.id) ||
          ended.get().exists(_.contains(stored.id))
        parsed match
          case _ if outOfDate => ZIO.unit
          case _ if remaining.exists(_ <= 0L) => forget(stored.id)
          case None =>
            ZIO.logError(s"stored webhook ${stored.id} is not one this server wrote; ignored")
          case Some((key, secret)) =>
            holds(settings.allowsUrl, key.url).flatMap {
              case true =>
                resumed(
                  key,
                  secret,
                  Grant(remaining.map(clock.monotonicMs() + _), stored.expiresAt)
                )
              // Kept in the store: the setting may be a mistake, and deleting cannot be undone.
              case false =>
                ZIO.logWarning(
                  s"stored webhook ${stored.id} is not resumed: its URL is not allowed any more"
                )
            }
      }
    )

  private def resumed(key: SubscriptionKey, secret: Chunk[Byte], grant: Grant): URIO[R, Unit] =
    make(key, secret, grant, None).flatMap { subscription =>
      val _ = admit(key.principal, limited = false)
      markVerified(key, grant)
      insertUnlessStopped(subscription).flatMap {
        case false => ZIO.unit
        case true =>
          registry
            .resolve(key.event, key.arguments, EventDeliveryMode.Webhook)
            .foldZIO(
              error => endLater(subscription, Some(outdated(error))),
              event => begin(subscription, event, None)
            )
      }
    }.uninterruptible

  // ---- events/subscribe ----

  def subscribe(params: Json, principal: Option[String]): ZIO[R, McpError, Json] =
    for
      request <- ZIO.fromEither(EventRegistry.SubscribeRequest.decode(params))
      caller <- authenticated(McpEvents.MethodSubscribe, principal)
      _ <- ZIO
        .fail(McpError.forbidden("This callback URL is not allowed"))
        .unlessZIO(holds(settings.allowsUrl, request.url))
      event <- registry.resolve(request.name, request.arguments, EventDeliveryMode.Webhook)
      key = keyOf(caller, request.url, request.name, request.arguments)
      result <- locks(key.id)(
        ZIO.suspendSucceed(subscriptions.get().get(key.id) match
          case Some(live) => permitted(live, event) *> refresh(live, request)
          case None => create(key, event, request)
        )
      )
    yield result

  private def authenticated(method: String, principal: Option[String]): IO[McpError, String] =
    ZIO
      .fromOption(principal.filter(_.nonEmpty))
      .orElseFail(McpError.forbidden(s"$method needs an authenticated caller"))

  /** A refresh is a call to subscribe, so the source is asked again whether the caller may: opened
    * from now, and closed at once. Any failure but a refusal is the running reader's to handle.
    */
  private def permitted(
      live: WebhookSubscription,
      event: McpEvent[?, ?, R]
  ): ZIO[R, McpError, Unit] =
    ZIO
      .acquireReleaseWith(Scope.make)(closed(_, Exit.unit))(open(event, live.key, None, None, _))
      .unit
      .mapError(McpError.fromThrowable)
      .catchAll { error =>
        if error.code == ErrorCodes.Forbidden then endLater(live, Some(error)) *> ZIO.fail(error)
        else ZIO.unit
      }

  private def refresh(
      live: WebhookSubscription,
      request: EventRegistry.SubscribeRequest
  ): IO[McpError, Json] =
    for
      _ <- verify(live.key, List(request.key))
      grant <- granted(request.ttl)
      // Together: a request cancelled in between would leave the store with another secret.
      refreshed <- save(live.key, request.secret, grant)
        .zipRight(live.refresh(request.key, grant))
        .uninterruptible
      _ = markVerified(live.key, grant)
      (active, status) = refreshed
      time = (at: Option[Instant]) => at.fold[Json](Json.Null)(t => Json.Str(t.toString))
    yield result(
      live.key.id,
      grant,
      live.cursor,
      live.takeMissedGap,
      Some(
        Json.Obj(
          Chunk[(String, Json)](
            "active" -> Json.Bool(active),
            "lastDeliveryAt" -> time(status.lastDeliveryAt),
            "lastError" -> status.lastError.fold[Json](Json.Null)(e => Json.Str(e.wireName))
          ) ++ status.failedSince.map(at => "failedSince" -> Json.Str(at.toString))
        )
      )
    )

  private def create(
      key: SubscriptionKey,
      event: McpEvent[?, ?, R],
      request: EventRegistry.SubscribeRequest
  ): ZIO[R, McpError, Json] =
    ZIO.uninterruptibleMask { restore =>
      for
        _ <- ZIO.fromEither(admit(key.principal, limited = true))
        scope <- Scope.make
        floor <- EventRegistry.floor(request.maxAgeMs.filter(_ => request.cursor.isDefined))
        result <- restore(
          for
            // First of all the source: it refuses who may not subscribe, before anything is sent.
            feed <- HandlerFailure.forReply(s"The source of event '${event.name}'")(
              open(event, key, request.cursor, floor, scope)
            )
            _ <- verify(key, List(request.key))
            grant <- granted(request.ttl)
            _ <- save(key, request.secret, grant)
          yield (feed, grant)
        ).flatMap { (feed, grant) =>
          markVerified(key, grant)
          for
            subscription <- make(key, request.key, grant, feed.cursor)
            inserted <- insertUnlessStopped(subscription)
            _ <- ZIO.fail(McpError.internalError("The server is stopping")).unless(inserted)
            _ = if feed.truncated then subscription.startsWithGap()
            _ <- begin(
              subscription,
              event,
              Some(Opened(feed, floor.filter(_ => feed.cursor.isDefined), scope))
            )
          yield result(key.id, grant, feed.cursor, feed.truncated, None)
        }.onError(cause =>
          // It may have been saved before the request was cancelled.
          closed(scope, Exit.failCause(cause)) *> forget(key.id) *>
            ZIO.succeed(release(key.principal))
        )
      yield result
    }

  private def result(
      id: String,
      grant: Grant,
      cursor: Option[String],
      truncated: Boolean,
      status: Option[Json]
  ): Json =
    Json.Obj(
      Chunk[(String, Json)](
        "id" -> Json.Str(id),
        "refreshBefore" -> grant.expiresAt.fold[Json](Json.Null)(at => Json.Str(at.toString)),
        "cursor" -> cursor.fold[Json](Json.Null)(Json.Str(_)),
        "truncated" -> Json.Bool(truncated)
      ) ++ status.map("deliveryStatus" -> _)
    )

  private def granted(ttl: EventRegistry.SubscribeRequest.Ttl): UIO[Grant] =
    import EventRegistry.SubscribeRequest.Ttl
    val millis = ttl match
      case Ttl.Default => Some(settings.defaultTtl.toMillis)
      // Without a store nothing survives a restart, which is what no expiry would promise.
      case Ttl.Unlimited => Option.when(settings.store.isEmpty)(settings.maxTtl.toMillis)
      case Ttl.Millis(asked) =>
        Some(math.min(math.max(asked, settings.minTtl.toMillis), settings.maxTtl.toMillis))
    Clock.instant.map(now =>
      Grant(millis.map(clock.monotonicMs() + _), millis.map(now.plusMillis(_)))
    )

  // ---- events/unsubscribe ----

  def unsubscribe(params: Json, principal: Option[String]): IO[McpError, Json] =
    for
      request <- ZIO.fromEither(EventRegistry.UnsubscribeRequest.decode(params))
      caller <- authenticated(McpEvents.MethodUnsubscribe, principal)
      key = keyOf(caller, request.url, request.name, request.arguments)
      _ <- locks(key.id)(
        ZIO
          .suspendSucceed(subscriptions.get().get(key.id) match
            // It may be one that is not resumed yet; the store does not say whether it had it.
            // Or one that ended, and is still in the store.
            case None if ended.get().isDefined || undeleted.get().contains(key.id) =>
              deleteStored(key.id) *> ZIO.succeed {
                noteEnd(key.id)
                val _ = undeleted.updateAndGet(_ - key.id)
              }
            case None =>
              ZIO.fail(McpError.notFound("No such subscription", Some("subscription")))
            case Some(live) =>
              // Whatever the store does, nothing more is delivered. The client hears of a failure,
              // since the subscription would be back after a restart, and may try again.
              close(live) *> deleteStored(key.id).tapError(_ =>
                ZIO.succeed(undeleted.updateAndGet(_ + key.id))
              )
          )
          .uninterruptible
      )
    yield Json.Obj()

  private def deleteStored(id: String): IO[McpError, Unit] =
    ZIO.foreachDiscard(settings.store)(s => written(id)(s.delete(id))).catchAll(storeFailed)

  private def noteEnd(id: String): Unit =
    val _ = ended.updateAndGet(_.map(_ + id))

  // ---- a subscription's life ----

  private final case class Opened(
      feed: EventFeeds.Feed[R],
      floor: Option[Instant],
      scope: Scope.Closeable
  )

  private def make(
      key: SubscriptionKey,
      secret: Chunk[Byte],
      grant: Grant,
      cursor: Option[String]
  ): UIO[WebhookSubscription] =
    for
      slots <- Semaphore.make(settings.maxInFlight.toLong)
      changed <- Queue.sliding[Unit](1)
    yield new WebhookSubscription(
      key,
      secret,
      grant,
      cursor,
      settings,
      sender,
      clock,
      randomId,
      slots,
      changed
    )

  /** Either [[stop]] finds the subscription, or this finds that the server stopped. */
  private def insertUnlessStopped(subscription: WebhookSubscription): UIO[Boolean] =
    ZIO.succeed {
      val id = subscription.key.id
      val _ = subscriptions.updateAndGet(_.updated(id, subscription))
      val serving = !stopped.get()
      if !serving then
        val _ = subscriptions.updateAndGet(_ - id)
      serving
    }

  private def begin(
      subscription: WebhookSubscription,
      event: McpEvent[?, ?, R],
      first: Option[Opened]
  ): URIO[R, Unit] =
    val reading = detached(read(subscription, event, first))
    subscription.fibers.fork(
      reading,
      // Also when the reader never ran.
      after = ZIO.foreachDiscard(first)(opened => closed(opened.scope, Exit.unit))
    ) *> subscription.fibers.fork(
      detached(subscription.awaitEnd.flatMap(expired(subscription, _)))
    )

  /** Read the source for as long as the subscription lasts. A source that ends or fails is opened
    * again, sooner or later depending on how often it did so without yielding anything.
    */
  private def read(
      subscription: WebhookSubscription,
      event: McpEvent[?, ?, R],
      first: Option[Opened]
  ): URIO[R, Unit] =

    def consume(opened: Opened): URIO[R, (Boolean, Option[Throwable])] =
      val progressed = new AtomicReference(false)
      opened.feed.updates
        .runForeach { update =>
          update match
            case EventUpdate.Problem(_) => ()
            case _ => progressed.set(true)
          subscription.accept(update, opened.floor)
        }
        .exit
        .map(exit => (progressed.get(), exit.causeOption.map(_.squash)))
        .ensuring(closed(opened.scope, Exit.unit))

    def reopen(failures: Int): URIO[R, Unit] =
      val from = subscription.position
      ZIO
        .uninterruptibleMask(restore =>
          for
            scope <- Scope.make
            round <- restore(
              open(event, subscription.key, from, None, scope).foldZIO(
                error => ZIO.succeed((false, Some(error))),
                feed =>
                  // Restored, or the source could not go on where it stopped.
                  subscription
                    .gap(feed.cursor)
                    .when(feed.cursor.isDefined && (from.isEmpty || feed.truncated))
                    .zipRight(consume(Opened(feed, None, scope)))
              )
            ).onExit(closed(scope, _))
          yield round
        )
        .flatMap((progressed, error) => again(if progressed then 0 else failures, error))

    def again(failures: Int, error: Option[Throwable]): URIO[R, Unit] =
      error match
        case Some(e) if EventFeeds.endsSubscription(e) =>
          endLater(subscription, Some(McpError.fromThrowable(e)))
        case _ =>
          val delay = ReopenDelays(math.min(failures, ReopenDelays.length - 1))
          ZIO.foreachDiscard(error)(e =>
            ZIO.logWarning(
              s"event '${event.name}': the source of webhook ${subscription.key.id} failed: $e"
            )
          ) *> clock.sleep(delay) *> reopen(failures + 1)

    first match
      case Some(opened) =>
        consume(opened).flatMap((_, error) => again(0, error))
      case None => reopen(0)

  private def open(
      event: McpEvent[?, ?, R],
      key: SubscriptionKey,
      cursor: Option[String],
      floor: Option[Instant],
      scope: Scope
  ): ZIO[R, Throwable, EventFeeds.Feed[R]] =
    ZIO
      .fromOption(event.webhookFeed)
      .orElseFail(McpError.internalError(s"event '${event.name}' has no webhook source"))
      .flatMap(source =>
        guarded(
          scope.extend[R](
            feeds.open(
              event,
              source,
              key.arguments,
              cursor,
              floor,
              McpContext.forPrincipal(key.principal, Some(changeHub))
            )
          )
        )
      )

  private def expired(
      subscription: WebhookSubscription,
      reason: WebhookSubscription.End
  ): UIO[Unit] =
    reason match
      case WebhookSubscription.End.Expired => endLater(subscription, None, onlyIfExpired = true)
      case WebhookSubscription.End.Unreachable =>
        endLater(
          subscription,
          Some(McpError.internalError("The endpoint did not accept deliveries for too long"))
        )

  /** End `subscription` on a fiber that is none of its own, and tell the endpoint why. */
  private def endLater(
      subscription: WebhookSubscription,
      error: Option[McpError],
      onlyIfExpired: Boolean = false
  ): UIO[Unit] =
    val id = subscription.key.id
    background.fork(
      locks(id) {
        ZIO.suspendSucceed {
          val current = subscriptions.get().get(id).exists(_ eq subscription)
          // A refresh may have been faster.
          val extended =
            onlyIfExpired && subscription.grantedUntil.deadlineMs.forall(_ > clock.monotonicMs())
          if !current then ZIO.succeed(false)
          else if extended then
            subscription.fibers
              .fork(detached(subscription.awaitEnd.flatMap(expired(subscription, _))))
              .as(false)
          else (close(subscription) *> forget(id)).uninterruptible.as(true)
        }
      }.flatMap(ended =>
        ZIO.foreachDiscard(error.filter(_ => ended))(e => subscription.terminated(errorJson(e)))
      )
    )

  /** Stop delivering at once. Never from a fiber of the subscription. */
  private def close(subscription: WebhookSubscription): UIO[Unit] =
    ZIO.succeed {
      noteEnd(subscription.key.id)
      val _ = subscriptions.updateAndGet(_ - subscription.key.id)
      release(subscription.key.principal)
    } *> subscription.fibers.close

  // ---- limits ----

  private def admit(principal: String, limited: Boolean): Either[McpError, Unit] =
    @tailrec
    def go(): Either[McpError, Unit] =
      val current = admitted.get()
      val own = current.getOrElse(principal, 0)
      if limited && own >= settings.maxPerPrincipal then
        Left(exhausted("this caller already holds", settings.maxPerPrincipal))
      else if limited && current.values.sum >= settings.maxSubscriptions then
        Left(exhausted("the server already holds", settings.maxSubscriptions))
      else if admitted.compareAndSet(current, current.updated(principal, own + 1)) then Right(())
      else go()
    go()

  private def exhausted(who: String, max: Int): McpError =
    McpError.resourceExhausted(
      s"${McpEvents.MethodSubscribe}: $who $max webhook subscriptions",
      "subscriptions",
      Some(max.toLong)
    )

  private def release(principal: String): Unit =
    val _ = admitted.updateAndGet(current =>
      current.get(principal) match
        case Some(held) if held > 1 => current.updated(principal, held - 1)
        case _ => current - principal
    )

  // ---- endpoint verification ----

  /** Make sure that whoever runs the endpoint wants to be called. */
  private def verify(key: SubscriptionKey, keys: List[Chunk[Byte]]): IO[McpError, Unit] =
    val target = (key.principal, key.url.raw)
    verifying(target)(
      ZIO.suspendSucceed {
        val known = verified.get().get(target).exists(_ > clock.monotonicMs())
        ZIO.unlessZIODiscard(
          if known then ZIO.succeed(true) else holds(settings.trustsUrl, key.url)
        )(
          ZIO.fromEither(admitChallenge(key.url.host)) *> challenge(key, keys)
        )
      }
    )

  private def challenge(key: SubscriptionKey, keys: List[Chunk[Byte]]): IO[McpError, Unit] =
    for
      nonce <- randomId.zipWith(randomId)(_ + _).map(_.filter(_ != '-'))
      id <- randomId
      response <- sender
        .send(
          key.url,
          key.id,
          keys,
          s"msg_verification_${id.filter(_ != '-')}",
          Json.Obj("type" -> Json.Str("verification"), "challenge" -> Json.Str(nonce)).toJson
        )
        .mapError(callbackError)
      _ <- ZIO
        .fail(callbackError(WebhookSender.categoryOf(response.status)))
        .unless(WebhookSender.isSuccess(response.status))
      echoed = new String(response.body, java.nio.charset.StandardCharsets.UTF_8)
        .fromJson[Json]
        .toOption
        .flatMap(JsonFields.get(_, "challenge"))
        .collect { case Json.Str(text) => text }
      _ <- ZIO
        .fail(callbackError(ErrorCategory.ChallengeFailed))
        .unless(echoed.exists(WebhookSignature.constantTimeEquals(_, nonce)))
      // Until the grant says for how long: the rest of this request.
      _ <- ZIO.succeed(remember((key.principal, key.url.raw), clock.monotonicMs() + 60_000L))
    yield ()

  private def callbackError(category: ErrorCategory): McpError =
    McpError.callbackEndpoint("The callback endpoint could not be verified", category.wireName)

  /** An endpoint stays verified as long as the subscriptions it was granted last. */
  private def markVerified(key: SubscriptionKey, grant: Grant): Unit =
    remember((key.principal, key.url.raw), grant.deadlineMs.getOrElse(Long.MaxValue))

  private def remember(target: (String, String), untilMs: Long): Unit =
    val now = clock.monotonicMs()
    val _ = verified.updateAndGet { current =>
      val valid = if current.size < settings.maxSubscriptions then current else pruned(current, now)
      valid.updated(target, math.max(untilMs, valid.getOrElse(target, 0L)))
    }

  /** Without what has expired, and without endpoints nothing is delivered to any more. */
  private def pruned(
      current: Map[(String, String), Long],
      now: Long
  ): Map[(String, String), Long] =
    val used = subscriptions.get().values.map(s => (s.key.principal, s.key.url.raw)).toSet
    current.filter((target, untilMs) => untilMs > now && used(target))

  /** Subscribing must not be a way to make the server flood a host with challenges. */
  private def admitChallenge(host: String): Either[McpError, Unit] =
    val now = clock.monotonicMs()
    val before = challenges.getAndUpdate { current =>
      val recent = current.view
        .mapValues(_.filter(_ > now - ChallengeWindowMs))
        .filter(_._2.nonEmpty)
        .toMap
      val sent = recent.getOrElse(host, Nil)
      if sent.length >= MaxChallenges then recent else recent.updated(host, now :: sent)
    }
    Either.cond(
      before.getOrElse(host, Nil).count(_ > now - ChallengeWindowMs) < MaxChallenges,
      (),
      McpError.resourceExhausted(
        s"${McpEvents.MethodSubscribe}: too many endpoint verifications for this host; try again " +
          "in a minute",
        "verifications",
        Some(MaxChallenges.toLong)
      )
    )

  // ---- the store ----

  private def save(key: SubscriptionKey, secret: String, grant: Grant): IO[McpError, Unit] =
    ZIO
      .foreachDiscard(settings.store)(store =>
        written(key.id)(
          store.save(
            StoredWebhook(
              key.id,
              key.principal,
              key.url.raw,
              secret,
              key.event,
              key.arguments,
              grant.expiresAt
            )
          )
        )
      )
      .catchAll(storeFailed)

  private def forget(id: String): UIO[Unit] =
    ZIO.foreachDiscard(settings.store)(store =>
      written(id)(store.delete(id))
        .catchAll(error => ZIO.logError(s"webhook $id is still in the store: $error"))
    )

  /** The client learns that it failed, the log why. */
  private def storeFailed(error: Throwable): IO[McpError, Nothing] =
    ZIO.logError(s"the webhook store failed: $error") *>
      ZIO.fail(McpError.internalError("The subscription could not be stored"))

  // ---- helpers ----

  /** Code of the server's author, whose exceptions are failures like any other here: a fiber that
    * died of one would leave its subscription, or all of them, half alive.
    */
  private def guarded[R1, A](effect: => RIO[R1, A]): RIO[R1, A] =
    ZIO.suspend(effect).catchAllDefect(ZIO.fail(_))

  /** A write to the store. It is awaited where nothing may be interrupted, and with the lock of its
    * subscription held, so it has a limit: a store that hangs is one that failed.
    *
    * What was given up may still happen. The writes for one id are therefore made one after the
    * other, each when the one before has really ended: a save that comes late is still followed by
    * the delete that was to undo it.
    */
  private def written(id: String)(effect: => zio.Task[Unit]): zio.Task[Unit] =
    ZIO
      .uninterruptible(
        for
          ended <- Promise.make[Nothing, Unit]
          answer <- Promise.make[Throwable, Unit]
          before <- ZIO.succeed(writes.getAndUpdate(_.updated(id, ended)).get(id))
          write =
            for
              _ <- ZIO.foreachDiscard(before)(_.await)
              running <- guarded(effect).interruptible.fork
              result <- withinLimit(running.await).flatMap(ZIO.done(_)).sandbox.either
              _ <- answer.done(result.fold(cause => Exit.fail(cause.squash), Exit.succeed(_)))
              _ <- running.interrupt
              _ = writes.updateAndGet(all => if all.get(id).contains(ended) then all - id else all)
              _ <- ended.succeed(())
            yield ()
          _ <- write.forkDaemon
        yield ZIO.foreachDiscard(before)(earlier => withinLimit(earlier.await)) *> answer.await
      )
      .flatten

  private def withinLimit[A](effect: zio.Task[A]): zio.Task[A] =
    // Both sides can be interrupted wherever this runs: the one that loses is waited for.
    effect.interruptible.raceFirst(
      (clock.sleep(StoreTimeout) *>
        ZIO.fail(
          new java.io.IOException(s"no answer within ${StoreTimeout.toSeconds} s")
        )).interruptible
    )

  /** Close the scope of a source, whose cleanup may fail like the rest of it. */
  private def closed(scope: Scope.Closeable, exit: Exit[Any, Any]): UIO[Unit] =
    scope
      .close(exit)
      .catchAllDefect(defect => ZIO.logError(s"the cleanup of an event source failed: $defect"))

  /** A rule about URLs that throws does not hold. */
  private def holds(rule: String => Boolean, url: WebhookUrl): UIO[Boolean] =
    ZIO
      .attempt(rule(url.raw))
      .catchAll(error =>
        ZIO
          .logError(s"a URL rule of WebhookSettings failed for a URL on '${url.host}': $error")
          .as(false)
      )

  private def keyOf(
      principal: String,
      url: WebhookUrl,
      event: String,
      arguments: Json.Obj
  ): SubscriptionKey =
    val text = CanonicalJson.text(
      Json.Arr(Json.Str(principal), Json.Str(url.raw), Json.Str(event), arguments)
    )
    val hash = sha256(text.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    val id = hash.take(16).map(b => f"${b & 0xff}%02x").mkString
    SubscriptionKey(s"sub_$id", principal, url, event, arguments)

  /** Why a stored subscription cannot go on with the event types of today. */
  private def outdated(error: McpError): McpError =
    if error.code != ErrorCodes.InvalidParams then error
    else
      McpError(
        ErrorCodes.Unsupported,
        "The event type changed",
        Some(
          Json.Obj("feature" -> Json.Str("inputSchema"), "reason" -> Json.Str("schema_changed"))
        )
      )

  private def errorJson(error: McpError): Json =
    val reported = error.toErrorObject
    Json.Obj(
      Chunk[(String, Json)](
        "code" -> Json.Num(reported.code),
        "message" -> Json.Str(reported.message)
      ) ++ reported.data.map("data" -> _)
    )

  /** `effect` with the `FiberRef` values of the server in place of the request's: a subscription
    * lasts for hours, and would hold the request that created it for as long.
    */
  private def detached[R1](effect: URIO[R1, Any]): URIO[R1, Unit] =
    ZIO.environmentWithZIO[R1](environment =>
      ZIO.updateFiberRefs((id, _) => fiberRefs.forkAs(id)) *>
        effect.provideEnvironment(environment).unit
    )

private[fastmcp] object WebhookSubscriptions:

  /** Challenges sent to one host in [[ChallengeWindowMs]]. */
  private val MaxChallenges = 10
  private val ChallengeWindowMs = 60_000L

  private val StoreTimeout: Duration = 10.seconds

  private val ReopenDelays: Vector[Duration] =
    Vector(1.second, 5.seconds, 15.seconds, 1.minute)
