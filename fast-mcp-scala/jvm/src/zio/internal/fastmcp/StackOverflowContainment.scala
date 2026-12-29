package zio.internal.fastmcp

import java.util.concurrent.locks.LockSupport

import zio.*
import zio.internal.{FiberMessage, FiberRuntime}

/** Turns a `StackOverflowError` in a fiber into a defect of that fiber.
  *
  * ZIO treats every `VirtualMachineError` as fatal, a fixed rule since 2.1.21: the fiber's run loop
  * hands it to the `reportFatal` function, whose default exits the JVM. A stack overflow is over
  * once the stack has unwound to the run loop, and a handler that recurses with the length of a
  * client's string must not end the server. No wrapper around a handler can catch it: a step of a
  * returned effect, or of a fiber it forked, runs directly on the run loop.
  *
  * So the server runs with a `reportFatal` of its own, inherited by every fiber it forks. For a
  * stack overflow it resumes the fiber with `Cause.die`, which is what the run loop does itself
  * with any other exception: finalizers run and `catchAllDefect` sees it. Everything else, an
  * `OutOfMemoryError` for one, goes to the function that was installed before.
  *
  * In a package of `zio` because resuming a fiber is `private[zio]`. If a later ZIO no longer has
  * these members, a stack overflow is fatal again.
  */
object StackOverflowContainment:

  def contained[R, E, A](effect: ZIO[R, E, A])(implicit trace: Trace): ZIO[R, E, A] =
    FiberRef.currentReportFatal
      .locallyWith(previous => reporter(previous))(effect)
      // The reporter has to know which fiber it was called for.
      .withRuntimeFlags(RuntimeFlags.enable(RuntimeFlag.CurrentFiber))

  /** `reportFatal` cannot return, so this ends the thread's current work. */
  private final class Unwound(cause: StackOverflowError)
      extends RuntimeException("stack overflow in a fiber", cause, false, false)

  private def reporter(previous: Throwable => Nothing): Throwable => Nothing =
    case overflow: StackOverflowError =>
      val resumed =
        try resume(overflow)
        catch case _: LinkageError => false
      if resumed then throw new Unwound(overflow) else previous(overflow)
    case other => previous(other)

  /** Arrange for the current fiber to go on once this thread has let go of it. */
  private def resume(overflow: StackOverflowError): Boolean =
    Fiber._currentFiber.get() match
      case fiber: FiberRuntime[?, ?] =>
        // Set by the run loop. It would make a later SIGTERM skip the graceful shutdown.
        FiberRuntime.catastrophicFailure.set(false)
        val message =
          if leavesRunLoop then FiberMessage.Resume(Exit.die(overflow))
          // The run loop catches what is thrown here and fails the fiber itself. What is left to do
          // is to wake a fiber that was not running when it was called (an interruption handler).
          else FiberMessage.Stateful(_ => ())
        // If this is a thread of ZIO's scheduler, it dies of the exception and is not replaced,
        // unless it says that it blocks.
        scala.concurrent.blocking(())
        val waker = new Thread(
          () =>
            while isRunning(fiber) do LockSupport.parkNanos(100_000L)
            fiber.tell(message)
          ,
          "fast-mcp-stack-overflow"
        )
        waker.setDaemon(true)
        waker.start()
        true
      case _ => false

  private def isRunning(fiber: FiberRuntime[?, ?]): Boolean =
    fiber.getStatus() match
      case _: Fiber.Status.Running => true
      case _ => false

  /** Whether an exception thrown now leaves the fiber's run loop. It does when the loop itself
    * reported the error, and does not when a callback inside the loop did.
    */
  private def leavesRunLoop: Boolean =
    val runtime = classOf[FiberRuntime[?, ?]].getName
    StackWalker
      .getInstance()
      .walk(
        _.filter(frame =>
          frame.getClassName == runtime && !frame.getMethodName.contains("handleFatalError")
        ).findFirst()
      )
      .map(_.getMethodName.contains("evaluateEffect"))
      .orElse(true)
