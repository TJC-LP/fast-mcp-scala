package com.tjclp.fastmcp
package server.transport.http

import java.net.Socket

/** TCP keepalive on accepted sockets: the kernel asks a peer that has been quiet for
  * `ConnectionSettings.tcpKeepAliveIdle` whether it is still there, and fails the connection when
  * [[Probes]] questions, [[IntervalSeconds]] apart, go unanswered. That is what finds a client that
  * vanished without closing its connection while the server has nothing to send it, after
  * [[detectionSeconds]] at most. It costs the HTTP reply nothing: no byte of it changes.
  *
  * While sent data waits for its acknowledgement the kernel does not probe; it retransmits, and
  * gives the peer up after its own budget (Linux `tcp_retries2`, about 15 minutes). Where the
  * option can be set ([[unacknowledgedMs]]) that is shortened as well.
  */
private[fastmcp] trait TcpKeepAlive:

  /** The listener is bound to `port` and has accepted nothing yet: the place for a platform that
    * can only set options accepted sockets inherit. Must not throw.
    */
  def listening(port: Int, idleSeconds: Int, writeStallTimeoutMs: Int): Unit = ()

  /** A connection was accepted. */
  def accepted(socket: Socket, idleSeconds: Int): Unit = socket.setKeepAlive(true)

private[fastmcp] object TcpKeepAlive:
  val IntervalSeconds: Int = 10
  val Probes: Int = 6

  def detectionSeconds(idleSeconds: Int): Int = idleSeconds + IntervalSeconds * Probes

  /** For Linux `TCP_USER_TIMEOUT`: how long sent data may stay unacknowledged. The kernel also ends
    * a connection whose client keeps its receive window shut for this long, which must not come
    * before the server's own limit for that.
    */
  def unacknowledgedMs(idleSeconds: Int, writeStallTimeoutMs: Int): Int =
    math.max(detectionSeconds(idleSeconds) * 1000, writeStallTimeoutMs)

  /** Keepalive on the system's own times (two hours of quiet by default on Linux and macOS). */
  object System extends TcpKeepAlive
