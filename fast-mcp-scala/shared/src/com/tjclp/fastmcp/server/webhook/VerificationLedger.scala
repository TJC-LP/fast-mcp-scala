package com.tjclp.fastmcp.server.webhook

import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.collection.immutable.Queue

import com.tjclp.fastmcp.core.McpEvents
import com.tjclp.fastmcp.jsonrpc.McpError
import com.tjclp.fastmcp.server.ServerClock

/** The endpoint verifications of the last minute: how many each caller asked for, and how many
  * connections each address got. Subscribing must not be a way to make the server flood somebody,
  * whatever names point there, nor may one caller use up what an address is allowed for the others.
  *
  * A caller is counted first and has the smaller bound, so it adds only a few entries a minute to a
  * ledger that holds [[VerificationLedger.MaxEntries]]. Each entry is added and removed once.
  */
private[webhook] final class VerificationLedger(clock: ServerClock):
  import VerificationLedger.*

  private val state = new AtomicReference(State())

  /** One more verification for `principal`. */
  def caller(principal: String): Either[McpError, Unit] = count(Subject.Caller(principal))

  /** One more connection to `address`. */
  def connection(address: IpAddress): Either[McpError, Unit] =
    count(Subject.Destination(address.destination))

  /** What is kept at the moment. For tests. */
  def size: Int = state.get().size

  @tailrec
  private def count(subject: Subject): Either[McpError, Unit] =
    val now = clock.monotonicMs()
    val current = state.get()
    val recent = current.since(now - WindowMs)
    val admitted = recent.counts.getOrElse(subject, 0) < subject.max && recent.size < MaxEntries
    if !state.compareAndSet(current, if admitted then recent.added(subject, now) else recent) then
      count(subject)
    else
      Either.cond(
        admitted,
        (),
        McpError.resourceExhausted(
          s"${McpEvents.MethodSubscribe}: too many endpoint verifications; try again in a minute",
          "verifications",
          Some(subject.max.toLong)
        )
      )

private[webhook] object VerificationLedger:

  val MaxPerCaller = 5
  val MaxPerDestination = 10
  val MaxEntries = 16384
  private val WindowMs = 60_000L

  private enum Subject(val max: Int):
    case Caller(principal: String) extends Subject(MaxPerCaller)
    case Destination(address: IpAddress) extends Subject(MaxPerDestination)

  /** `entries` in the order they were made, `counts` how many of them each subject has. */
  private final case class State(
      entries: Queue[(Long, Subject)] = Queue.empty,
      counts: Map[Subject, Int] = Map.empty,
      size: Int = 0
  ):

    def added(subject: Subject, at: Long): State =
      State(
        entries.enqueue((at, subject)),
        counts.updated(subject, counts.getOrElse(subject, 0) + 1),
        size + 1
      )

    @tailrec
    def since(start: Long): State =
      entries.headOption match
        case Some((at, subject)) if at <= start =>
          val left = counts.getOrElse(subject, 0) - 1
          State(
            entries.tail,
            if left > 0 then counts.updated(subject, left) else counts - subject,
            size - 1
          ).since(start)
        case _ => this
