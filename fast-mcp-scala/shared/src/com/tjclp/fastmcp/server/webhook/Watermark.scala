package com.tjclp.fastmcp.server.webhook

/** The position up to which a subscription is settled: every event at or before it was accepted by
  * the endpoint or given up. Events are settled in any order; the position moves over the settled
  * ones at the front only.
  *
  * Settled neighbours are kept as one, with the later position. However many events are settled
  * while an earlier one is open, no more is kept than twice the number of open events.
  */
private[fastmcp] final case class Watermark(
    cursor: Option[String],
    private val pending: Vector[Watermark.Entry] = Vector.empty,
    private val nextId: Long = 0L
):

  /** How many entries are kept. For tests. */
  def size: Int = pending.size

  /** The position after everything handed in, settled or not. */
  def head: Option[String] =
    pending.reverseIterator.flatMap(_.cursor).nextOption().orElse(cursor)

  /** Add what comes next, whose position is `position` when it has one. */
  def add(position: Option[String]): (Long, Watermark) =
    (nextId, copy(pending = pending :+ Watermark.Entry(nextId, position), nextId = nextId + 1))

  def settle(id: Long): Watermark =
    val merged = pending.foldLeft(Vector.empty[Watermark.Entry]) { (done, next) =>
      val entry = if next.id == id then next.copy(settled = true) else next
      done.lastOption match
        case Some(last) if last.settled && entry.settled =>
          done.init :+ entry.copy(cursor = entry.cursor.orElse(last.cursor))
        case _ => done :+ entry
    }
    copy(pending = merged).advanced

  /** Move past what needs no delivery. */
  def pass(position: Option[String]): Watermark =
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
