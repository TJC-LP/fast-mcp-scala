package com.tjclp.fastmcp
package server.transport

import java.net.Socket

import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.posix.netinet.in
import scala.scalanative.posix.sys.socket
import scala.scalanative.posix.sys.socketOps.*
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

import com.tjclp.fastmcp.server.transport.http.TcpKeepAlive

/** [[TcpKeepAlive]] on Scala Native. Its javalib can turn keepalive on but not set the times, and
  * keeps the socket's descriptor to itself. The times are therefore set once on the listening
  * socket, found by its port among this process's descriptors, and every accepted socket inherits
  * them from it. macOS does not pass the idle time on, so there it is set on each accepted socket,
  * found the same way.
  */
private[transport] object NativeKeepAlive extends TcpKeepAlive:

  /** Descriptors looked at. A new one gets the lowest free number. */
  private val Descriptors = Range(0, 64 * 1024)

  private val MacIdle = 0x10 // TCP_KEEPALIVE

  override def listening(port: Int, idleSeconds: Int, writeStallTimeoutMs: Int): Unit =
    val times = options(idleSeconds, writeStallTimeoutMs)
    if times.nonEmpty then
      descriptorsOf(port).foreach { fd =>
        val _ = set(fd, socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
        times.foreach((option, value) => set(fd, in.IPPROTO_TCP, option, value))
      }

  override def accepted(connection: Socket, idleSeconds: Int): Unit =
    super.accepted(connection, idleSeconds)
    if LinktimeInfo.isMac then
      Descriptors
        .find(fd => localPort(fd) == connection.getLocalPort && peerPort(fd) == connection.getPort)
        .foreach { fd =>
          val _ = set(fd, in.IPPROTO_TCP, MacIdle, idleSeconds)
        }

  /** TCP option numbers and values; posixlib does not name these options. */
  private def options(idleSeconds: Int, writeStallTimeoutMs: Int): List[(Int, Int)] =
    if LinktimeInfo.isLinux then
      List(
        4 -> idleSeconds, // TCP_KEEPIDLE
        5 -> TcpKeepAlive.IntervalSeconds, // TCP_KEEPINTVL
        6 -> TcpKeepAlive.Probes, // TCP_KEEPCNT
        18 -> TcpKeepAlive.unacknowledgedMs(idleSeconds, writeStallTimeoutMs) // TCP_USER_TIMEOUT
      )
    else if LinktimeInfo.isMac then
      List(
        MacIdle -> idleSeconds,
        0x101 -> TcpKeepAlive.IntervalSeconds, // TCP_KEEPINTVL
        0x102 -> TcpKeepAlive.Probes // TCP_KEEPCNT
      )
    else Nil

  private def set(fd: Int, level: Int, option: Int, value: Int): Int =
    val held = stackalloc[CInt]()
    !held = value
    socket.setsockopt(fd, level, option, held.asInstanceOf[Ptr[Byte]], sizeof[CInt].toUInt)

  /** The value of a TCP option of `fd` (test seam). */
  private[transport] def tcpOption(fd: Int, option: Int): Int =
    val held = stackalloc[CInt]()
    val length = stackalloc[socket.socklen_t]()
    !length = sizeof[CInt].toUInt
    if socket.getsockopt(fd, in.IPPROTO_TCP, option, held.asInstanceOf[Ptr[Byte]], length) == 0
    then !held
    else -1

  /** This process's sockets whose local port is `port`. */
  private[transport] def descriptorsOf(port: Int): List[Int] =
    Descriptors.filter(localPort(_) == port).toList

  private def localPort(fd: Int): Int = portOf(socket.getsockname(fd, _, _))
  private def peerPort(fd: Int): Int = portOf(socket.getpeername(fd, _, _))

  /** The port of the address `read` fills in; -1 for what is no connected or bound TCP/IP socket.
    */
  private def portOf(read: (Ptr[socket.sockaddr], Ptr[socket.socklen_t]) => CInt): Int =
    val address = stackalloc[socket.sockaddr_storage]()
    val length = stackalloc[socket.socklen_t]()
    !length = sizeof[socket.sockaddr_storage].toUInt
    if read(address.asInstanceOf[Ptr[socket.sockaddr]], length) != 0 then -1
    else
      val family = address.ss_family.toInt
      if family != socket.AF_INET && family != socket.AF_INET6 then -1
      else
        // A `sockaddr_in` and a `sockaddr_in6` both hold the port, big-endian, in bytes 2 and 3.
        val bytes = address.asInstanceOf[Ptr[Byte]]
        (bytes(2) & 0xff) << 8 | (bytes(3) & 0xff)
