package com.tjclp.fastmcp.server

import zio.*

import com.tjclp.fastmcp.jsonrpc.McpError

/** What happens to an exception from code of the server's author: a handler, a provider, an event
  * source, a settings callback. The client gets a fixed text ([[McpError.fromThrowable]]) and the
  * log gets the exception, once, at warning level. The log line names what failed by its registered
  * name and never holds the arguments of the call.
  */
private[fastmcp] object HandlerFailure:

  /** `effect` with every exception as an ordinary failure: one thrown while the effect is built,
    * and a defect of the running effect.
    */
  def guarded[R, A](effect: => ZIO[R, Throwable, A]): ZIO[R, Throwable, A] =
    ZIO.suspend(effect).catchAllDefect(ZIO.fail(_))

  /** Log `error`, unless it was raised for the client to read. */
  def log(what: String, error: Throwable): UIO[Unit] =
    warn(what, error).unless(McpError.isForClient(error)).unit

  /** [[log]] where the reply says nothing of `error`, whoever it was raised for. */
  def logHidden(what: String, error: Throwable): UIO[Unit] =
    warn(what, error).unless(McpError.isArgumentError(error)).unit

  private def warn(what: String, error: Throwable): UIO[Unit] =
    ZIO.logWarningCause(s"$what failed", Cause.fail(error))

  /** Run `effect` for a reply. */
  def forReply[R, A](what: String)(effect: => ZIO[R, Throwable, A]): ZIO[R, McpError, A] =
    guarded(effect).tapError(log(what, _)).mapError(McpError.fromThrowable)
