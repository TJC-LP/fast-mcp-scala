package com.tjclp.fastmcp.server.router

import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.LoggingLevel
import com.tjclp.fastmcp.core.skills.Sha256
import com.tjclp.fastmcp.core.wire.{ClientCapabilities, Implementation}
import com.tjclp.fastmcp.jsonrpc.{JsonRpcErrorObject, JsonRpcMessage, McpError, RequestId}
import com.tjclp.fastmcp.server.ServerClock

/** Mutable request/connection state owned by a transport.
  *
  * Modern HTTP creates one ephemeral instance per request, while stdio uses one connection object
  * whose modern request data remains fiber-local. The legacy HTTP adapter keeps one instance per
  * `mcp-session-id`. It also owns compatibility handshake state and the in-flight fiber registry.
  *
  * `outbound` is the channel a transport drains for messages emitted outside a request's own
  * response stream: everything on stdio, and on a legacy streamable-HTTP session whatever a task
  * emits after its creating POST has answered (the standalone GET stream delivers it). It is
  * bounded — see [[outboundCapacity]] — and what happens at the bound depends on the transport:
  *
  *   - a stdio session ([[Session.makeDrained]]) applies back-pressure: the emitter waits for the
  *     writer, so nothing is lost;
  *   - a legacy streamable-HTTP session ([[Session.makeProtocolSession]]) and a session built with
  *     [[Session.make]] drop the OLDEST buffered message, so an emitter is never blocked by a
  *     client that does not read;
  *   - a session with no reader at all ([[Session.makeRequestScoped]], a Bun HTTP session) buffers
  *     nothing.
  */
final class Session private (
    val sessionId: String,
    /** False only for the shared legacy-stateless session, whose id is not a client identity — task
      * ownership keyed on it would be cross-client. Stdio ("stdio") and streamable sessions are one
      * client each and keep the legacy task surface.
      */
    val supportsTasks: Boolean,
    /** Transport-supplied client identity (peer address on the shipped HTTP backends), used to
      * bucket tasks per client and, on a durable legacy session, to count the sessions one client
      * holds when the store is full. `None` when the transport cannot tell clients apart; never
      * derived from request content.
      */
    val clientKey: Option[String],
    /** Who opened a durable legacy session, as `McpServerSettings.sessionPrincipal` names callers.
      * `None` when the server does not set it; the session id alone then grants access.
      */
    private[fastmcp] val principal: Option[String],
    /** True only for a durable legacy streamable-HTTP session — the one case where [[sessionId]] is
      * a protocol session id (the `Mcp-Session-Id` value) rather than a stand-in.
      */
    val isProtocolSession: Boolean,
    /** How many messages [[outbound]] buffers (`LimitSettings.maxOutboundMessages`): the channel
      * holds at most this many, whether or not anything reads it. `0` marks a session whose
      * transport has no reader for the channel (a 2026-07-28 HTTP request, the legacy stateless
      * adapter, any Bun HTTP session): [[send]] then discards a message that has no per-request
      * sink instead of buffering it.
      */
    val outboundCapacity: Int,
    private val protocolVersionRef: Ref[String],
    private val logLevelRef: Ref[Option[LoggingLevel]],
    private val initializedRef: Ref[Boolean],
    private val subscriptionsRef: Ref[Set[String]],
    private val serverRequestCounter: Ref[Long],
    private val inflight: Ref[Map[RequestId, (String, Fiber.Runtime[?, ?])]],
    private val pendingRef: Ref[Map[RequestId, Promise[McpError, Json]]],
    private val clientInfoRef: Ref[Option[Implementation]],
    private val clientCapabilitiesRef: Ref[Option[ClientCapabilities]],
    val outbound: Queue[JsonRpcMessage],
    private val sinkRef: FiberRef[Option[RequestSink]],
    private val requestContextRef: FiberRef[Option[RequestContext]],
    private val requestIdRef: FiberRef[Option[RequestId]],
    private val inputKeyOccurrencesRef: FiberRef[Option[Ref[Map[String, Int]]]],
    private val lastSeenRef: java.util.concurrent.atomic.AtomicLong,
    private val activeGetRef: java.util.concurrent.atomic.AtomicBoolean,
    /** `Some(finalizers)` while live; `None` once [[terminate]] has run (the terminated latch). */
    private val finalizersRef: Ref[Option[Map[String, UIO[Unit]]]],
    /** The clock of [[lastSeen]] and of the early-cancellation window. */
    private val clock: ServerClock
):

  /** Set once the transport's reader of [[outbound]] is gone for good ([[closeOutbound]]). A plain
    * field rather than a `Ref`: a request-scoped session is built on every 2026-07-28 request and
    * never needs it.
    */
  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  @volatile private var outboundClosed: Boolean = false

  /** Set once the transport can no longer deliver a client message ([[closeInbound]]). */
  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  @volatile private var inboundClosed: Boolean = false

  private val inboundClosedSignal: Promise[Nothing, Unit] =
    Unsafe.unsafe(implicit unsafe => Promise.unsafe.make[Nothing, Unit](FiberId.None))

  /** Completes when [[closeInbound]] has run; never on a transport that does not close its inbound
    * side (HTTP). A handler that owes no reply and would otherwise wait for ever
    * (`subscriptions/listen`) ends on it, so it does not hold the stdio drain at EOF.
    */
  private[fastmcp] def awaitInboundClosed: UIO[Unit] = inboundClosedSignal.await

  /** When the client was last active (transports touch on every request), in milliseconds on the
    * MONOTONIC clock (the session's `ServerClock`) — comparable only with another reading of that
    * clock, never with wall-clock time. Drives idle eviction and the eviction order at the session
    * cap, so a wall-clock step (NTP, a VM resume, a manual change) can neither make a session just
    * used look like the longest idle one nor expire every session at once.
    */
  def lastSeen: UIO[Long] = ZIO.succeed(lastSeenRef.get())

  /** `(lastSeen, hasActiveGet)` read synchronously — for a single-threaded runtime (Bun) that must
    * snapshot every stored session and decide an eviction in ONE step, with no fiber yield between
    * the snapshot and the decision.
    */
  private[fastmcp] def idleStateUnsafe(implicit unsafe: Unsafe): (Long, Boolean) =
    (lastSeenRef.get(), activeGetRef.get())

  def touch: UIO[Unit] =
    ZIO.succeed {
      lastSeenRef.set(clock.monotonicMs())
      touchOrderValue = Session.nextTouchOrder()
    }

  // Not for a request-scoped session (one is built on every 2026-07-28 request and is never
  // stored, so it has no place in an eviction order and should not pay for the shared counter).
  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  @volatile private var touchOrderValue: Long =
    if isProtocolSession || outboundCapacity > 0 then Session.nextTouchOrder() else 0L

  /** Where this session's last activity (its creation, or its latest [[touch]]) falls among the
    * activity of all sessions of this process: a larger number is more recent. [[lastSeen]] has
    * millisecond resolution, so two sessions used within the same millisecond tie on it; the
    * session stores hand their sessions to the eviction policy in this order, which makes "the
    * longest idle" one definite session even then (`HttpRequestGuards.pickVictim`).
    */
  private[fastmcp] def touchOrder: Long = touchOrderValue

  /** At most one standalone GET SSE stream may drain `outbound` — two would round-robin-steal
    * messages. `tryAcquireGet` is an atomic test-and-set (false = a stream is already live, answer
    * 409). Whoever acquires the slot must hand it, in the same uninterruptible step, to something
    * that calls [[releaseGet]] whether or not a stream is ever run — a stream's finalizer alone is
    * not enough, since it does nothing for a stream nobody starts (the streamable-HTTP handler's
    * `ownedSse`). Sessions with a live GET are exempt from the periodic idle sweep (push-only
    * consumers may never POST); at the `maxSessions` cap a GET holder idle past
    * `sessionIdleTimeout` may still be evicted, which closes its stream.
    */
  def tryAcquireGet: UIO[Boolean] = ZIO.succeed(activeGetRef.compareAndSet(false, true))
  def releaseGet: UIO[Unit] = ZIO.succeed(activeGetRef.set(false))
  def hasActiveGet: UIO[Boolean] = ZIO.succeed(activeGetRef.get())

  def protocolVersion: UIO[String] = protocolVersionRef.get
  def setProtocolVersion(v: String): UIO[Unit] = protocolVersionRef.set(v)

  def logLevel: UIO[Option[LoggingLevel]] = logLevelRef.get
  def setLogLevel(level: LoggingLevel): UIO[Unit] = logLevelRef.set(Some(level))

  /** Client identity + capabilities, captured from the `initialize` request. On a durable legacy
    * session their size is bounded by [[ClientRetention]] before they are stored.
    */
  def clientInfo: UIO[Option[Implementation]] = clientInfoRef.get
  def clientCapabilities: UIO[Option[ClientCapabilities]] = clientCapabilitiesRef.get

  def setClientInfo(info: Implementation, caps: ClientCapabilities): UIO[Unit] =
    clientInfoRef.set(Some(info)) *> clientCapabilitiesRef.set(Some(caps))

  def markInitialized: UIO[Unit] = initializedRef.set(true)
  def isInitialized: UIO[Boolean] = initializedRef.get

  def subscribe(uri: String): UIO[Unit] = subscriptionsRef.update(_ + uri)

  /** Atomically admit a distinct URI within the cap. Re-subscribing an existing URI is free. */
  def trySubscribe(uri: String, maxSubscriptions: Int): UIO[Boolean] =
    subscriptionsRef.modify { subscriptions =>
      if subscriptions.contains(uri) then (true, subscriptions)
      else if subscriptions.size >= maxSubscriptions then (false, subscriptions)
      else (true, subscriptions + uri)
    }

  def unsubscribe(uri: String): UIO[Unit] = subscriptionsRef.update(_ - uri)
  def isSubscribed(uri: String): UIO[Boolean] = subscriptionsRef.get.map(_.contains(uri))
  def subscriptionCount: UIO[Int] = subscriptionsRef.get.map(_.size)

  // --- termination ---

  /** Register (or replace) a keyed finalizer run by [[terminate]]. Keyed so a component that
    * re-registers on every request stays idempotent (e.g. the task manager releasing the session's
    * tasks). A finalizer registered AFTER the session was terminated runs immediately instead of
    * being parked on a dead session — so a request whose registration completes after a racing
    * `DELETE` / idle eviction still gets its state released.
    */
  def addFinalizer(key: String)(f: UIO[Unit]): UIO[Unit] =
    finalizersRef
      .modify {
        case Some(fs) => (false, Some(fs.updated(key, f)))
        case None => (true, None)
      }
      .flatMap(late => ZIO.when(late)(f.ignore).unit)

  /** True once [[terminate]] has run. */
  def isTerminated: UIO[Boolean] = finalizersRef.get.map(_.isEmpty)

  /** Terminate the session: latch the terminated flag, interrupt the session's in-flight request
    * fibers (a request cannot outlive its session; `interruptFork` so a fiber parked in an
    * uninterruptible region never blocks the caller), run every registered finalizer once (failures
    * ignored), then shut the outbound channel down. Idempotent. A strict superset of
    * `outbound.shutdown`; transports call it on `DELETE` and idle eviction so session-bound state
    * (tasks) does not outlive the session.
    */
  def terminate: UIO[Unit] =
    // Uninterruptible as a whole: the latch makes a second call a no-op, so a caller interrupted
    // between the latch and the sweep would leave the in-flight requests running, the finalizers
    // unrun and the outbound channel open, with nothing left to finish the job.
    finalizersRef
      .getAndSet(None)
      .flatMap {
        case None => ZIO.unit
        case Some(fs) =>
          inflight
            .getAndSet(Map.empty)
            .flatMap(fibers => ZIO.foreachDiscard(fibers.values)(_._2.interruptFork)) *>
            ZIO.foreachDiscard(fs.values)(_.ignore) *>
            outbound.shutdown
      }
      .uninterruptible

  /** Allocate the next id for a server-initiated request. Prefixed so server ids never collide with
    * client-issued ids on the same connection.
    */
  def nextServerRequestId: UIO[RequestId] =
    serverRequestCounter.updateAndGet(_ + 1).map(n => RequestId.StrId(s"srv-$n"))

  /** Push a message to the client. Routed to the current request's per-POST SSE sink when one is
    * active (see [[runWithSink]]), else to the shared outbound channel drained by the GET SSE
    * stream or the stdio writer.
    *
    * The shared channel never grows past [[outboundCapacity]]. On a legacy streamable-HTTP session
    * it is a sliding buffer: a send to a full one drops the oldest undelivered message and returns
    * at once, so the emitter (a task fiber, typically) is neither blocked nor interrupted by a
    * client that never opens its GET stream. On a stdio session the emitter waits for the writer
    * instead, so no message is lost. On a session whose transport has no reader for the channel —
    * or whose reader is gone ([[closeOutbound]]) — the message is discarded here rather than kept
    * for nobody.
    *
    * A request's own reply stream never makes the emitter wait either: while it holds
    * `LimitSettings.maxOutboundMessages` unread messages, log and progress messages are dropped
    * ([[ReplyChannel]]).
    */
  def send(message: JsonRpcMessage): UIO[Unit] =
    sinkRef.get.flatMap {
      case Some(sink) => sink.offer(message)
      case None =>
        if outboundCapacity > 0 && !outboundClosed then outbound.offer(message).unit else ZIO.unit
    }

  /** The transport's reader of [[outbound]] is gone for good (stdin reached EOF): from now on a
    * message with no per-request sink is discarded instead of buffered, and the channel is shut
    * down, which releases any emitter still waiting on a full back-pressured buffer (it is
    * interrupted, like any fiber parked on a queue that shuts down). Without this a handler or a
    * task that outlives the read loop would wait for a writer that no longer exists. Idempotent.
    */
  private[fastmcp] def closeOutbound: UIO[Unit] =
    ZIO.succeed { outboundClosed = true } *>
      ZIO.suspendSucceed {
        ZIO.foreachDiscard(outboundClosedHooks.getAndSet(None).getOrElse(Nil))(_.ignore)
      } *> outbound.shutdown

  // `Some(hooks)` until [[closeOutbound]] has run.
  private val outboundClosedHooks =
    new java.util.concurrent.atomic.AtomicReference(Option(List.empty[UIO[Unit]]))

  /** Run `f` once when [[closeOutbound]] runs, or at once if it already has. For state that lives
    * outside the session and exists only to reach its out-of-request channel (its entry among the
    * change listeners): a stdio session is never [[terminate]]d, so a finalizer alone would keep
    * such state for the life of the server.
    */
  private[fastmcp] def onOutboundClosed(f: UIO[Unit]): UIO[Unit] =
    ZIO.suspendSucceed {
      @scala.annotation.tailrec
      def register(): Boolean =
        outboundClosedHooks.get() match
          case None => false
          case current @ Some(hooks) =>
            if outboundClosedHooks.compareAndSet(current, Some(f :: hooks)) then true
            else register()
      if register() then ZIO.unit else f.ignore
    }

  /** Hooks waiting for [[closeOutbound]] (test seam). */
  private[fastmcp] def outboundClosedHookCount: Int =
    outboundClosedHooks.get().fold(0)(_.size)

  /** [[send]] on the shared outbound channel, whatever per-request sink the calling fiber sits in:
    * for a message that belongs to no request (a change notification on a legacy session), which
    * must not ride the reply of whichever request happened to cause it.
    */
  private[fastmcp] def sendOutOfRequest(message: JsonRpcMessage): UIO[Unit] =
    sinkRef.locally(None)(send(message))

  /** How many messages the current request's own reply stream holds that its transport has not
    * taken yet; `0` outside a per-request sink (stdio, where [[outbound]] applies back-pressure
    * instead). A long-lived request that keeps sending (`subscriptions/listen`) reads it to notice
    * a client that has stopped reading: what it sends is never dropped.
    */
  private[fastmcp] def sinkBacklog: UIO[Int] =
    sinkRef.get.flatMap {
      case Some(sink) => sink.size
      case None => ZIO.succeed(0)
    }

  /** Wait until the transport has taken everything sent on the current request's own reply stream;
    * returns at once outside of one.
    */
  private[fastmcp] def awaitSinkTaken: UIO[Unit] =
    sinkRef.get.flatMap(ZIO.foreachDiscard(_)(_.awaitTaken))

  /** End the current request's own reply stream because its client does not read it: what it has
    * not read is released and the connection is given up ([[ReplyChannel.cutOff]]).
    */
  private[fastmcp] def cutOffSink: UIO[Unit] =
    sinkRef.get.flatMap(ZIO.foreachDiscard(_)(_.cutOff))

  /** Route server→client messages emitted by `zio` (and its forked children) to `q` instead of the
    * shared outbound channel. Lets the streamable POST handler stream a request's notifications and
    * sub-requests (progress, sampling, elicitation) on that request's own SSE response, ordered
    * before the final reply — eliminating the cross-stream race a GET-only side channel has.
    */
  def runWithSink[R, E, A](q: Queue[JsonRpcMessage])(zio: ZIO[R, E, A]): ZIO[R, E, A] =
    runWithSink(RequestSink.of(q))(zio)

  /** [[runWithSink]] on the bounded channel the HTTP backends answer from ([[ReplyChannel]]). */
  private[fastmcp] def runWithSink[R, E, A](sink: RequestSink)(zio: ZIO[R, E, A]): ZIO[R, E, A] =
    sinkRef.locally(Some(sink))(zio)

  /** Run `zio` — and, crucially, anything it forks — with pushes routed to the shared outbound
    * channel even when the caller sits inside a per-POST sink scope ([[runWithSink]]). Task fibers
    * outlive their creating POST; that POST's queue is shut down when its SSE stream ends, and an
    * offer to a shutdown queue interrupts the offering fiber — which would cancel the task itself.
    * Status/progress/log messages from a task belong on the shared channel anyway.
    */
  def runWithoutSink[R, E, A](zio: ZIO[R, E, A]): ZIO[R, E, A] =
    sinkRef.locally(None)(zio)

  /** Bind stateless per-request metadata to the handler fiber and all of its children. The MRTR
    * occurrence cell is a fresh `Ref` per request attempt: forked children copy the `Some(ref)`
    * VALUE — i.e. the same cell — so parallel handler branches share one atomic map, while each
    * retry replay starts from an empty one.
    */
  def runWithRequest[R, E, A](
      id: RequestId,
      context: RequestContext
  )(zio: ZIO[R, E, A]): ZIO[R, E, A] =
    Ref.make(Map.empty[String, Int]).flatMap { occurrences =>
      requestContextRef.locally(Some(context))(
        requestIdRef.locally(Some(id))(inputKeyOccurrencesRef.locally(Some(occurrences))(zio))
      )
    }

  /** Run `zio` under the current request's id with `context` in place of the request's own, and
    * with a fresh MRTR occurrence cell. This is how a task re-runs its tool with the input it has
    * gathered through `tasks/update`: the handler sees those responses exactly as it would see the
    * `inputResponses` of a client retry.
    */
  private[fastmcp] def rebindRequest[R, E, A](context: RequestContext)(
      zio: ZIO[R, E, A]
  ): ZIO[R, E, A] =
    Ref.make(Map.empty[String, Int]).flatMap { occurrences =>
      requestContextRef.locally(Some(context))(
        inputKeyOccurrencesRef.locally(Some(occurrences))(zio)
      )
    }

  def currentRequestContext: UIO[Option[RequestContext]] = requestContextRef.get
  def currentRequestId: UIO[Option[RequestId]] = requestIdRef.get

  /** Content-derived MRTR key: the SHA-256 of (method, canonically rendered params) plus an
    * occurrence index for byte-identical repeats within one request. Deterministic in request
    * content — a retry replay of the same handler reallocates the same keys, including inside
    * parallel (`zipPar`) branches, so `inputResponses` route to the branch that asked. Occurrence
    * order among byte-identical PARALLEL questions follows scheduling; such questions are
    * wire-indistinguishable, so any assignment is content-equivalent. The hash is the only link
    * between an answer and its question, and callers can influence the question's text, so it has
    * to be collision-resistant. (The portable digest: the key must be the same on every platform.)
    */
  def nextInputRequestKey(method: String, params: Option[Json]): UIO[String] =
    val question = method + "\n" + params.fold("")(_.toJson)
    // UTF-16 units, not UTF-8: a charset encoder maps every unpaired surrogate to one substitute.
    val units = question.toCharArray.flatMap(c => Array((c >> 8).toByte, c.toByte))
    val hash = Sha256.hex(Sha256.digest(units))
    inputKeyOccurrencesRef.get.flatMap {
      case Some(cell) =>
        cell.modify { m =>
          val n = m.getOrElse(hash, 0) + 1
          (s"input-$hash-$n", m.updated(hash, n))
        }
      case None => ZIO.succeed(s"input-$hash-1") // defensive: only reachable outside runWithRequest
    }

  // --- cancellation registry ---

  def trackInflight(id: RequestId, method: String, fiber: Fiber.Runtime[?, ?]): UIO[Unit] =
    inflight.update(_ + (id -> (method, fiber))) *>
      ZIO.suspendSucceed {
        // A `notifications/cancelled` that was processed before this request was registered:
        // honour it now. `initialize` stays exempt, as in `cancelInflight`.
        if takeEarlyCancel(id) && method != Methods.Initialize then fiber.interruptFork
        else ZIO.unit
      } *>
      // The dispatcher forks the handler before it registers it, so `terminate` can sweep the
      // registry in between. It latches the terminated flag before sweeping: a registration that
      // finds the latch set was missed by the sweep and interrupts the fiber itself, or the
      // request would outlive its session.
      isTerminated.flatMap(gone => (clearInflight(id) *> fiber.interruptFork).when(gone).unit)

  // Ids cancelled while no request with that id was registered, oldest first, each with the
  // monotonic time of the cancellation. Frames are dispatched concurrently, so a cancellation sent
  // right after its request can be processed first; without this memory it would be dropped.
  // Two bounds keep a cancellation of a request that already finished (or never existed) from
  // touching anything else: at most `MaxEarlyCancels` entries, and an entry applies only to a
  // request registered within `EarlyCancelWindowMs` of it. Request ids are unique within a
  // session; the window limits the damage for a client that reuses them anyway. An id is at most
  // `Protocol.MaxCorrelationIdChars` characters, and entries past the window are dropped whenever
  // the memory is read or written, so a stored session keeps at most 32 Ki characters here.
  private val earlyCancelled =
    new java.util.concurrent.atomic.AtomicReference(Vector.empty[(RequestId, Long)])

  private def rememberEarlyCancel(id: RequestId): Unit =
    val now = clock.monotonicMs()
    val _ = earlyCancelled.updateAndGet(entries =>
      (applicable(entries, now).filterNot(_._1 == id) :+ (id -> now))
        .takeRight(Session.MaxEarlyCancels)
    )

  private def takeEarlyCancel(id: RequestId): Boolean =
    val now = clock.monotonicMs()
    earlyCancelled
      .getAndUpdate(applicable(_, now).filterNot(_._1 == id))
      .exists((cancelled, at) => cancelled == id && now - at <= Session.EarlyCancelWindowMs)

  private def applicable(
      entries: Vector[(RequestId, Long)],
      now: Long
  ): Vector[(RequestId, Long)] =
    entries.filter((_, at) => now - at <= Session.EarlyCancelWindowMs)

  /** Cancellations remembered for requests not registered yet (test seam). */
  private[fastmcp] def earlyCancelledIds: Vector[RequestId] = earlyCancelled.get().map(_._1)

  def clearInflight(id: RequestId): UIO[Unit] = inflight.update(_ - id)

  /** Ids currently tracked in the in-flight registry (test seam: lets a cancellation test wait
    * until `trackInflight` has run, since the dispatcher forks before tracking).
    */
  private[fastmcp] def inflightIds: UIO[Set[RequestId]] = inflight.get.map(_.keySet)

  /** Interrupt the in-flight fiber for `id`, if any (drives `notifications/cancelled`). The
    * `initialize` request is exempt — the spec forbids cancelling it. A cancellation for an id that
    * is not registered yet is remembered (the last [[Session.MaxEarlyCancels]] of them) and applied
    * by [[trackInflight]] if that request is registered within [[Session.EarlyCancelWindowMs]].
    */
  def cancelInflight(id: RequestId): UIO[Unit] =
    inflight.get.flatMap(_.get(id) match
      case Some((Methods.Initialize, _)) => ZIO.unit
      case Some((_, fiber)) => fiber.interrupt.unit *> clearInflight(id)
      case None =>
        // Register-then-recheck, so a request registered between the lookup above and the
        // write below is still cancelled by one side.
        ZIO.succeed(rememberEarlyCancel(id)) *>
          inflight.get.flatMap(_.get(id) match
            case Some((method, fiber)) if method != Methods.Initialize =>
              ZIO.when(takeEarlyCancel(id))(fiber.interrupt.unit *> clearInflight(id)).unit
            case _ => ZIO.unit
          )
    )

  // --- server-initiated request/response correlation ---

  /** Send a server→client request and await the client's response. Allocates a server id, registers
    * a pending promise, pushes the request to `outbound`, and resolves when the matching response
    * arrives (via [[completePending]]) or fails on timeout. The pending entry is always cleaned up
    * (success / timeout / interrupt).
    */
  def sendRequest(method: String, params: Option[Json], timeout: Duration): IO[McpError, Json] =
    for
      id <- nextServerRequestId
      promise <- Promise.make[McpError, Json]
      _ <- pendingRef.update(_ + (id -> promise))
      // Registered first, checked second: `closeInbound` sets the flag and then fails what is
      // registered, so a request racing it is failed by one side or the other.
      closed <- ZIO.succeed(inboundClosed)
      _ <- ZIO.when(closed)(promise.fail(Session.inboundClosedError(method)))
      result <-
        // A request the client can no longer answer is not written either.
        (ZIO.unless(closed)(send(JsonRpcMessage.Request(id, method, params))) *>
          promise.await.timeoutFail(
            McpError.internalError(s"Server request '$method' timed out")
          )(timeout)).ensuring(pendingRef.update(_ - id))
    yield result

  /** The client can no longer answer (stdin reached EOF): fail every server→client request still
    * waiting for its response, and every later one at once, instead of leaving the handler to wait
    * out its own timeout for a frame that cannot arrive. Idempotent.
    */
  private[fastmcp] def closeInbound: UIO[Unit] =
    ZIO.succeed { inboundClosed = true } *> inboundClosedSignal.succeed(()) *>
      pendingRef
        .getAndSet(Map.empty)
        .flatMap(pending =>
          ZIO.foreachDiscard(pending.values)(_.fail(Session.inboundClosedError("request")))
        )

  /** Resolve a pending server→client request with the client's response. No-op if the id is unknown
    * or already completed (so stray/duplicate responses are harmless).
    */
  def completePending(id: RequestId, outcome: Either[JsonRpcErrorObject, Json]): UIO[Unit] =
    pendingRef.modify(m => (m.get(id), m - id)).flatMap {
      case None => ZIO.unit
      case Some(promise) =>
        outcome match
          case Right(json) => promise.succeed(json).unit
          case Left(err) => promise.fail(McpError(err.code, err.message, err.data)).unit
    }

object Session:

  /** [[Session.outboundCapacity]] of a session built without a `LimitSettings` at hand (tests,
    * embedders): the default of `LimitSettings.maxOutboundMessages`.
    */
  val DefaultOutboundCapacity: Int = 256

  private def inboundClosedError(method: String): McpError =
    McpError.internalError(s"Server $method failed: the client closed its input stream")

  private val touchCounter = new java.util.concurrent.atomic.AtomicLong(0L)

  private def nextTouchOrder(): Long = touchCounter.incrementAndGet()

  /** `items` in ascending order of `order`, with `order` read ONCE for each item.
    *
    * The session stores sort their sessions by [[Session.touchOrder]], which other requests change
    * while the sort runs. `sortBy` reads its key again at every comparison, so a session touched in
    * the middle of a sort compared differently from one moment to the next, and the JDK's sort then
    * fails with "Comparison method violates its general contract!": an `initialize` at the session
    * cap was answered 500 (found by Antithesis, run 2231d6e2). Sorting a snapshot of the keys has
    * no such moment.
    */
  private[fastmcp] def inOrderOf[A](items: Iterable[A])(order: A => Long): List[A] =
    items.iterator.map(item => (order(item), item)).toList.sortBy(_._1).map(_._2)

  /** Sessions least recently used first, by a snapshot of each one's [[Session.touchOrder]]. */
  private[fastmcp] def leastRecentlyUsedFirst(sessions: Iterable[Session]): List[Session] =
    inOrderOf(sessions)(_.touchOrder)

  /** How many cancellations of not-yet-registered request ids a session remembers. */
  private[fastmcp] val MaxEarlyCancels: Int = 64

  /** How long such a cancellation stays applicable, in milliseconds. Reordering between a request
    * and its cancellation is a matter of milliseconds; the window is generous for a loaded host.
    */
  private[fastmcp] val EarlyCancelWindowMs: Long = 10_000L

  /** A reading of the system clock (`ServerClock.system`: `System.nanoTime`, in milliseconds) — the
    * clock of [[Session.lastSeen]] and of every "how long idle" comparison in the session stores
    * unless a session was built on another one. Its origin is arbitrary; only differences mean
    * anything.
    */
  private[fastmcp] def monotonicMs(): Long = ServerClock.system.monotonicMs()

  /** What [[Session.outbound]] does with a message offered to a full buffer. */
  private enum AtBound:
    /** Drop the oldest buffered message; the emitter never waits. */
    case DropOldest

    /** The emitter waits until the reader has made room; nothing is dropped. */
    case BackPressure

  /** A session whose [[Session.outbound]] buffers at most [[DefaultOutboundCapacity]] messages and
    * drops the oldest at the bound — safe whether or not the caller ever drains it. The shipped
    * transports use the purpose-built constructors below instead.
    */
  def make(
      sessionId: String,
      supportsTasks: Boolean = true,
      clientKey: Option[String] = None
  ): UIO[Session] =
    build(
      sessionId,
      supportsTasks,
      clientKey,
      isProtocolSession = false,
      DefaultOutboundCapacity,
      AtBound.DropOldest,
      ServerClock.system
    )

  /** [[make]] on `clock` instead of the system clock: a test that asserts on idle time or on the
    * early-cancellation window moves the clock itself.
    */
  private[fastmcp] def makeOn(clock: ServerClock, sessionId: String): UIO[Session] =
    build(
      sessionId,
      supportsTasks = true,
      clientKey = None,
      isProtocolSession = false,
      DefaultOutboundCapacity,
      AtBound.DropOldest,
      clock
    )

  /** The session of a transport that drains [[Session.outbound]] for its whole life (stdio). The
    * channel buffers at most `outboundCapacity` undelivered messages and applies back-pressure at
    * the bound: an emitter waits for the writer rather than lose a message. The transport calls
    * [[Session.closeOutbound]] when its writer stops for good.
    */
  private[fastmcp] def makeDrained(
      sessionId: String,
      outboundCapacity: Int,
      clock: ServerClock = ServerClock.system
  ): UIO[Session] =
    build(
      sessionId,
      supportsTasks = true,
      clientKey = None,
      isProtocolSession = false,
      outboundCapacity,
      AtBound.BackPressure,
      clock
    )

  /** A session nothing will ever read [[Session.outbound]] of: one 2026-07-28 HTTP request, a
    * notification, a legacy stateless request. Messages emitted outside the request's own response
    * stream have no delivery path there, so they are discarded instead of buffered.
    */
  private[fastmcp] def makeRequestScoped(
      sessionId: String,
      supportsTasks: Boolean = true,
      clientKey: Option[String] = None,
      clock: ServerClock = ServerClock.system
  ): UIO[Session] =
    build(
      sessionId,
      supportsTasks,
      clientKey,
      isProtocolSession = false,
      outboundCapacity = 0,
      AtBound.DropOldest,
      clock
    )

  /** A durable legacy streamable-HTTP session, whose id is the client's `Mcp-Session-Id`.
    * `clientKey` is the peer address of the `initialize` that opened it, when the backend knows it:
    * it counts the sessions one client holds when the store is full. `outboundCapacity` is
    * `LimitSettings.maxOutboundMessages` on a backend with a standalone GET stream (the JVM) and
    * `0` on one without (Bun answers that GET with 405). The client decides whether and how fast
    * that stream is read, so at the bound the oldest message is dropped.
    */
  private[fastmcp] def makeProtocolSession(
      sessionId: String,
      clientKey: Option[String] = None,
      outboundCapacity: Int = DefaultOutboundCapacity,
      clock: ServerClock = ServerClock.system,
      principal: Option[String] = None
  ): UIO[Session] =
    build(
      sessionId,
      supportsTasks = true,
      clientKey,
      isProtocolSession = true,
      outboundCapacity,
      AtBound.DropOldest,
      clock,
      principal
    )

  private def build(
      sessionId: String,
      supportsTasks: Boolean,
      clientKey: Option[String],
      isProtocolSession: Boolean,
      outboundCapacity: Int,
      atBound: AtBound,
      clock: ServerClock,
      principal: Option[String] = None
  ): UIO[Session] =
    // One effect for the queue, then a single synchronous step for everything else: a 2026-07-28
    // request builds a Session of its own, so a dozen chained `Ref.make`s here are a dozen
    // interpreter steps on every request.
    //
    // A bounded queue pre-allocates its ring (`outboundCapacity` slots), so only a session whose
    // channel something may drain pays for one. A request-scoped session never offers to its
    // channel ([[Session.send]]); it gets a one-slot placeholder (no ring at all), which costs no
    // more than the unbounded queue this used to be and cannot grow even if something offers to
    // it directly.
    val channel =
      if outboundCapacity <= 0 then Queue.dropping[JsonRpcMessage](1)
      else
        atBound match
          case AtBound.DropOldest => Queue.sliding[JsonRpcMessage](outboundCapacity)
          case AtBound.BackPressure => Queue.bounded[JsonRpcMessage](outboundCapacity)
    channel.map { outbound =>
      Unsafe.unsafe { implicit u =>
        new Session(
          sessionId,
          supportsTasks,
          clientKey,
          principal,
          isProtocolSession,
          outboundCapacity,
          Ref.unsafe.make(""),
          Ref.unsafe.make(Option.empty[LoggingLevel]),
          Ref.unsafe.make(false),
          Ref.unsafe.make(Set.empty[String]),
          Ref.unsafe.make(0L),
          Ref.unsafe.make(Map.empty[RequestId, (String, Fiber.Runtime[?, ?])]),
          Ref.unsafe.make(Map.empty[RequestId, Promise[McpError, Json]]),
          Ref.unsafe.make(Option.empty[Implementation]),
          Ref.unsafe.make(Option.empty[ClientCapabilities]),
          outbound,
          FiberRef.unsafe.make(Option.empty[RequestSink]),
          FiberRef.unsafe.make(Option.empty[RequestContext]),
          FiberRef.unsafe.make(Option.empty[RequestId]),
          FiberRef.unsafe.make(Option.empty[Ref[Map[String, Int]]]),
          new java.util.concurrent.atomic.AtomicLong(clock.monotonicMs()),
          new java.util.concurrent.atomic.AtomicBoolean(false),
          Ref.unsafe.make(Option(Map.empty[String, UIO[Unit]])),
          clock
        )
      }
    }
