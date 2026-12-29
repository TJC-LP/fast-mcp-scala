package com.tjclp.fastmcp
package server.transport

import java.net.{Socket, SocketOption}

import com.tjclp.fastmcp.server.transport.http.TcpKeepAlive

/** [[TcpKeepAlive]] on the JVM. The options are looked up by name among those the platform's
  * sockets support (JDK: Linux, macOS and recent Windows), so that nothing here needs the `jdk.net`
  * module.
  */
private[transport] object JvmKeepAlive extends TcpKeepAlive:

  private lazy val supported: java.util.Set[SocketOption[?]] =
    val probe = new Socket()
    try probe.supportedOptions()
    finally probe.close()

  /** The keepalive times this platform lets a socket have. */
  def times(idleSeconds: Int): List[(SocketOption[Integer], Integer)] =
    List(
      "TCP_KEEPIDLE" -> idleSeconds,
      "TCP_KEEPINTERVAL" -> TcpKeepAlive.IntervalSeconds,
      "TCP_KEEPCOUNT" -> TcpKeepAlive.Probes
    ).flatMap { (name, value) =>
      supported.stream
        .filter(option => option.name == name && option.`type` == classOf[Integer])
        .findFirst
        .map(option => List((option.asInstanceOf[SocketOption[Integer]], Integer.valueOf(value))))
        .orElse(Nil)
    }

  override def accepted(socket: Socket, idleSeconds: Int): Unit =
    socket.setKeepAlive(true)
    times(idleSeconds).foreach((option, value) => socket.setOption(option, value))
