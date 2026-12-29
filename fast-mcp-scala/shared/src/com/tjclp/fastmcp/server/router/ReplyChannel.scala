package com.tjclp.fastmcp.server.router

import java.util.concurrent.atomic.AtomicReference

import scala.collection.immutable.Queue as Fifo

import zio.*

import com.tjclp.fastmcp.core.wire.NotificationMethods
import com.tjclp.fastmcp.jsonrpc.JsonRpcMessage
import com.tjclp.fastmcp.server.transport.MessageLoop

/** Where a request's server→client messages go while it runs ([[Session.runWithSink]]). */
private[fastmcp] trait RequestSink:

  /** Hand a message over. Never waits for the client. */
  def offer(message: JsonRpcMessage): UIO[Unit]

  /** Messages the transport has not taken yet. */
  def size: UIO[Int]

  /** Wait until the transport has taken every message. */
  def awaitTaken: UIO[Unit]

  /** The client does not read: see [[ReplyChannel.cutOff]]. */
  def cutOff: UIO[Unit]

private[fastmcp] object RequestSink:

  /** A queue the caller made, reads and bounds itself: it is neither waited for nor cut off. */
  def of(queue: Queue[JsonRpcMessage]): RequestSink = new RequestSink:
    def offer(message: JsonRpcMessage): UIO[Unit] = queue.offer(message).unit
    def size: UIO[Int] = queue.size
    def awaitTaken: UIO[Unit] = ZIO.unit
    def cutOff: UIO[Unit] = ZIO.unit

/** The messages of one HTTP request on their way to its client: what the handler sends, then the
  * final reply, then the end-of-stream marker. Many fibers offer, one reader (the transport) takes.
  *
  * An offer never waits, so a client that does not read cannot park a handler. What bounds the
  * channel is that log and progress messages are shed while `capacity` messages are unread. Any
  * other message is always kept: the final reply, a server→client request (whose sender waits for
  * its answer), and the notifications of a long-lived stream, whose sender watches the backlog
  * itself (`Builtins.subscriptionsListen`, `EventStreams`).
  *
  * Once closed it holds nothing, and a fiber that still sends to it is interrupted.
  */
private[fastmcp] final class ReplyChannel private (capacity: Int) extends RequestSink:
  import ReplyChannel.*

  private val state = new AtomicReference[State](Open(Fifo.empty, 0, None, None))
  private val onCut = new AtomicReference(Option(ZIO.unit: UIO[Unit]))
  private val shedReported = new java.util.concurrent.atomic.AtomicBoolean(false)

  // Each step that changes the state also completes the signals it took out of it, uninterruptibly:
  // an interrupt between the two would leave the other side asleep next to a message.

  def offer(message: JsonRpcMessage): UIO[Unit] =
    ZIO.suspendSucceed {
      @scala.annotation.tailrec
      def loop(): UIO[Unit] =
        state.get() match
          case Closed | CutOff => ZIO.interrupt
          // A heartbeat behind another message says nothing that message does not say.
          case open: Open if open.size > 0 && MessageLoop.isKeepAliveSentinel(message) => ZIO.unit
          case open: Open if open.size >= capacity && isDroppable(message) => shed
          case open: Open =>
            val next = open.copy(open.messages.enqueue(message), open.size + 1, arrival = None)
            if state.compareAndSet(open, next) then wake(open.arrival) else loop()
      loop()
    }.uninterruptible

  /** The next message, waiting for one; `None` once the channel is closed. After a cut-off the
    * reader is interrupted instead: a transport that saw an ordinary end would finish the reply and
    * keep the connection.
    */
  def next: UIO[Option[JsonRpcMessage]] =
    step.flatMap {
      case Left(arrival) => arrival.await *> next
      case Right(taken) => ZIO.succeed(taken)
    }

  private def step: UIO[Either[Signal, Option[JsonRpcMessage]]] =
    ZIO.suspendSucceed {
      @scala.annotation.tailrec
      def loop(): UIO[Either[Signal, Option[JsonRpcMessage]]] =
        state.get() match
          case Closed => ZIO.succeed(Right(None))
          case CutOff => ZIO.interrupt
          case open: Open if open.size > 0 =>
            val (message, rest) = open.messages.dequeue
            val last = open.size == 1
            val left = open.copy(rest, open.size - 1, taken = if last then None else open.taken)
            if state.compareAndSet(open, left) then
              wake(if last then open.taken else None).as(Right(Some(message)))
            else loop()
          case open: Open =>
            val arrival = open.arrival.getOrElse(newSignal())
            if state.compareAndSet(open, open.copy(arrival = Some(arrival))) then
              ZIO.succeed(Left(arrival))
            else loop()
      loop()
    }.uninterruptible

  /** [[next]] for a reader with nothing to do once the channel is closed: it is interrupted. */
  def take: UIO[JsonRpcMessage] = next.someOrElseZIO(ZIO.interrupt)

  def size: UIO[Int] =
    ZIO.suspendSucceed {
      state.get() match
        case Closed | CutOff => ZIO.interrupt
        case open: Open => ZIO.succeed(open.size)
    }

  def awaitTaken: UIO[Unit] =
    ZIO.suspendSucceed {
      @scala.annotation.tailrec
      def loop(): UIO[Unit] =
        state.get() match
          case open: Open if open.size > 0 =>
            val signal = open.taken.getOrElse(newSignal())
            if state.compareAndSet(open, open.copy(taken = Some(signal))) then signal.await
            else loop()
          case _ => ZIO.unit
      loop()
    }

  /** Close the channel and return what was in it. */
  def closeAndDrain: UIO[Chunk[JsonRpcMessage]] =
    close(Closed).map(_.fold(Chunk.empty)(open => Chunk.fromIterable(open.messages)))

  /** The reply is over, however it ended: drop what is unread. Idempotent. */
  def shutdown: UIO[Unit] = closeAndDrain.unit

  /** Give up on a client that does not read: drop what is unread and run the hook of [[onCutOff]].
    * Without it the transport, blocked in a write, would keep the connection and never learn that
    * the reply is over. Does nothing once the channel is closed.
    */
  def cutOff: UIO[Unit] =
    close(CutOff).flatMap {
      case None => ZIO.unit
      case Some(_) => ZIO.suspendSucceed(onCut.getAndSet(None).getOrElse(ZIO.unit))
    }.uninterruptible

  /** What ends the connection under a blocked write. Runs at most once, and at once when the
    * channel was cut off already. The hook must not wait for the reply to end.
    */
  def onCutOff(hook: UIO[Unit]): UIO[Unit] =
    ZIO.suspendSucceed {
      val before = onCut.get()
      if before.isDefined && onCut.compareAndSet(before, Some(hook)) then ZIO.unit else hook
    }

  /** What the channel held; `None` when it had ended already, which `end` then does not change. */
  private def close(end: State): UIO[Option[Open]] =
    ZIO.suspendSucceed {
      state.getAndUpdate {
        case _: Open => end
        case ended => ended
      } match
        case Closed | CutOff => ZIO.none
        case open: Open => (wake(open.arrival) *> wake(open.taken)).as(Some(open))
    }.uninterruptible

  private def shed: UIO[Unit] =
    if shedReported.compareAndSet(false, true) then
      ZIO.logWarning(
        s"A client has not read $capacity messages of its request's reply " +
          "(limits.maxOutboundMessages): log and progress messages are dropped until it does"
      )
    else ZIO.unit

private[fastmcp] object ReplyChannel:

  def make(capacity: Int): UIO[ReplyChannel] = ZIO.succeed(new ReplyChannel(capacity))

  private type Signal = Promise[Nothing, Unit]

  /** `arrival` is completed by the next offer, `taken` when the last message is taken; both when
    * the channel is closed.
    */
  private sealed trait State

  private final case class Open(
      messages: Fifo[JsonRpcMessage],
      size: Int,
      arrival: Option[Signal],
      taken: Option[Signal]
  ) extends State
  private case object Closed extends State

  /** Closed because the client does not read. */
  private case object CutOff extends State

  private def newSignal(): Signal =
    Unsafe.unsafe(implicit unsafe => Promise.unsafe.make[Nothing, Unit](FiberId.None))

  private def wake(signal: Option[Signal]): UIO[Unit] =
    signal.fold(ZIO.unit)(_.succeed(()).unit)

  /** Messages a client can miss without missing an outcome. */
  private def isDroppable(message: JsonRpcMessage): Boolean =
    message match
      case JsonRpcMessage.Notification(
            NotificationMethods.Message | NotificationMethods.Progress,
            _
          ) =>
        true
      case _ => false
