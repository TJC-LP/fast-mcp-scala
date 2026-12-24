package com.tjclp.fastmcp.server.webhook

import zio.*

/** One lock for each key that is in use. */
private[webhook] final class KeyedLock[K]:

  private val locks =
    new java.util.concurrent.atomic.AtomicReference[Map[K, (Semaphore, Int)]](Map.empty)

  def apply[R, E, A](key: K)(effect: ZIO[R, E, A]): ZIO[R, E, A] =
    ZIO.acquireReleaseWith(Semaphore.make(1).map(enter(key, _)))(_ => ZIO.succeed(leave(key)))(
      _.withPermit(effect)
    )

  private def enter(key: K, fresh: Semaphore): Semaphore =
    locks
      .updateAndGet(current =>
        val (lock, users) = current.getOrElse(key, (fresh, 0))
        current.updated(key, (lock, users + 1))
      )
      .get(key)
      .fold(fresh)(_._1)

  private def leave(key: K): Unit =
    val _ = locks.updateAndGet(current =>
      current.get(key) match
        case Some((lock, users)) if users > 1 => current.updated(key, (lock, users - 1))
        case _ => current - key
    )
