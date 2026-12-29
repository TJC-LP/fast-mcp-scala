package com.tjclp.fastmcp.server.webhook

import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec

import zio.*

/** Fibers that end together. Each is forgotten when it is done. */
private[webhook] final class FiberBag:

  // The next id and the fibers; None once closed.
  private type State = Option[(Long, Map[Long, Fiber[Any, Any]])]

  private val state = new AtomicReference[State](Some((0L, Map.empty)))

  /** Run `effect` on a fiber of its own; does nothing after [[close]]. `after` runs when the effect
    * is over, however that came about, and also when it never started.
    */
  def fork[R](effect: URIO[R, Any], after: UIO[Any] = ZIO.unit): URIO[R, Unit] =
    ZIO.uninterruptible {
      for
        gate <- Promise.make[Nothing, Long]
        fiber <- gate.await
          .flatMap(id => effect.ensuring(ZIO.succeed(remove(id))))
          // A fiber inherits that its parent cannot be interrupted here.
          .interruptible
          .ensuring(after)
          .forkDaemon
        added <- ZIO.succeed(add(fiber))
        _ <- added.fold(fiber.interrupt.unit)(gate.succeed(_).unit)
      yield ()
    }

  /** How many fibers there are. For tests. */
  def size: Int = state.get().fold(0)(_._2.size)

  /** Interrupt every fiber and wait until they are gone. Not from one of them. */
  def close: UIO[Unit] = stop(_ => None)

  /** [[close]], but the bag can be used again. */
  def drain: UIO[Unit] = stop(_.map((next, _) => (next, Map.empty)))

  private def stop(next: State => State): UIO[Unit] =
    ZIO.suspendSucceed(
      Fiber.interruptAll(state.getAndUpdate(next(_)).fold(Nil)(_._2.values.toList))
    )

  @tailrec
  private def add(fiber: Fiber[Any, Any]): Option[Long] =
    state.get() match
      case None => None
      case current @ Some((id, fibers)) =>
        if state.compareAndSet(current, Some((id + 1, fibers.updated(id, fiber)))) then Some(id)
        else add(fiber)

  private def remove(id: Long): Unit =
    val _ = state.updateAndGet(_.map((next, fibers) => (next, fibers - id)))
