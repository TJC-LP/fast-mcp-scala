package com.tjclp.fastmcp.server.webhook

import scala.collection.immutable.Queue

/** The position up to which a subscription is settled: every event at or before it was accepted by
  * the endpoint or given up. Events are settled in any order; the position moves over the settled
  * ones at the front only.
  */
private[fastmcp] final case class Watermark(
    cursor: Option[String],
    private val pending: Queue[Watermark.Entry] = Queue.empty,
    private val nextId: Long = 0L
):

  /** The position after everything handed in, settled or not. */
  def head: Option[String] =
    pending.reverseIterator.flatMap(_.cursor).nextOption().orElse(cursor)

  /** Add what comes next, whose position is `position` when it has one. */
  def add(position: Option[String]): (Long, Watermark) =
    (nextId, copy(pending = pending :+ Watermark.Entry(nextId, position), nextId = nextId + 1))

  def settle(id: Long): Watermark =
    copy(pending =
      pending.map(entry => if entry.id == id then entry.copy(settled = true) else entry)
    ).advanced

  /** Move past what needs no delivery. Successive positions are kept as one, so that a source which
    * only reports positions adds nothing while an event before them is open.
    */
  def pass(position: Option[String]): Watermark =
    pending.lastOption match
      case Some(last) if last.settled =>
        copy(pending = pending.init :+ last.copy(cursor = position.orElse(last.cursor)))
      case _ =>
        val (id, added) = add(position)
        added.settle(id)

  /** The position to send with the event `id`: accepting it settles it, so its own position when
    * nothing before it is open, else the watermark.
    */
  def cursorFor(id: Long): Option[String] =
    pending.headOption.filter(_.id == id).flatMap(_.cursor).orElse(cursor)

  private def advanced: Watermark =
    val (done, open) = pending.span(_.settled)
    copy(
      cursor = done.reverseIterator.flatMap(_.cursor).nextOption().orElse(cursor),
      pending = open
    )

private[fastmcp] object Watermark:

  private[webhook] final case class Entry(
      id: Long,
      cursor: Option[String],
      settled: Boolean = false
  )
