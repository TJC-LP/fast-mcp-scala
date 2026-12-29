package com.tjclp.fastmcp.server.webhook

import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec

import com.tjclp.fastmcp.core.McpEvents
import com.tjclp.fastmcp.jsonrpc.McpError
import com.tjclp.fastmcp.server.WebhookSettings
import com.tjclp.fastmcp.server.manager.RetainedBytes

/** How many subscriptions there are and how much of their requests they keep, for each principal
  * and in all. A subscription is charged before anything is done for it, and until it is gone with
  * the last message about it.
  */
private[webhook] final class SubscriptionQuota(settings: WebhookSettings):
  import SubscriptionQuota.*

  private val state = new AtomicReference(State())

  /** Estimated bytes held in all. For tests. */
  def bytes: Long = state.get().total.bytes

  /** Charge one more subscription to `principal`. */
  def admit(principal: String, bytes: Long): Either[McpError, Unit] =
    if bytes > settings.maxSubscriptionBytes then
      // No later attempt changes that, so it is not a limit that was reached.
      Left(
        McpError.invalidParams(
          s"${McpEvents.MethodSubscribe}: the request is larger than one subscription may be " +
            s"(estimated ${settings.maxSubscriptionBytes} bytes)"
        )
      )
    else charge(principal, bytes)

  @tailrec
  private def charge(principal: String, bytes: Long): Either[McpError, Unit] =
    val current = state.get()
    val own = current.of(principal)
    if own.count >= settings.maxPerPrincipal then
      Left(exhausted("this caller already holds", settings.maxPerPrincipal))
    else if own.bytes + bytes > settings.maxPrincipalBytes then
      Left(full("this caller's", settings.maxPrincipalBytes))
    else if current.total.count >= settings.maxSubscriptions then
      Left(exhausted("the server already holds", settings.maxSubscriptions))
    else if current.total.bytes + bytes > settings.maxTotalBytes then
      Left(full("the server's", settings.maxTotalBytes))
    else if state.compareAndSet(current, current.changed(principal, 1, bytes)) then Right(())
    else charge(principal, bytes)

  /** Charge a subscription the server has accepted before, whatever the limits are now. */
  def readmit(principal: String, bytes: Long): Unit =
    val _ = state.updateAndGet(_.changed(principal, 1, bytes))

  /** Once for each time it was charged. */
  def release(principal: String, bytes: Long): Unit =
    val _ = state.updateAndGet(_.changed(principal, -1, -bytes))

  private def exhausted(who: String, max: Int): McpError =
    McpError.resourceExhausted(
      s"${McpEvents.MethodSubscribe}: $who $max webhook subscriptions",
      "subscriptions",
      Some(max.toLong)
    )

  private def full(whose: String, max: Long): McpError =
    McpError.resourceExhausted(
      s"${McpEvents.MethodSubscribe}: $whose webhook subscriptions may not take more memory",
      "subscriptionBytes",
      Some(max)
    )

private[webhook] object SubscriptionQuota:

  /** What a subscription keeps of the request that made it, in estimated heap bytes; the walk stops
    * once it is over `limit`. The URL is kept whole and in parts. The cursor may stay with the
    * source.
    */
  def bytesOf(
      key: SubscriptionKey,
      cursor: Option[String],
      limit: Long = Long.MaxValue
  ): Long =
    2 * RetainedBytes.ofText(key.url.raw) + RetainedBytes.ofText(key.event) +
      cursor.fold(0L)(RetainedBytes.ofText) + RetainedBytes.ofJson(key.arguments, limit)

  private final case class Held(count: Int = 0, bytes: Long = 0L):

    def changed(count: Int, bytes: Long): Held = Held(this.count + count, this.bytes + bytes)

  private final case class State(
      principals: Map[String, Held] = Map.empty,
      total: Held = Held()
  ):
    def of(principal: String): Held = principals.getOrElse(principal, Held())

    def changed(principal: String, count: Int, bytes: Long): State =
      val own = of(principal).changed(count, bytes)
      State(
        if own.count == 0 then principals - principal else principals.updated(principal, own),
        total.changed(count, bytes)
      )
