package com.tjclp.fastmcp
package server.transport

import java.net.{InetAddress, ServerSocket, Socket}

import scala.scalanative.meta.LinktimeInfo

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.tjclp.fastmcp.server.transport.http.TcpKeepAlive

/** Accepted sockets get the keepalive times, inherited from the listener where the system does that
  * (the JVM twin is `JvmKeepAliveTest`).
  */
class NativeKeepAliveTest extends AnyFunSuite with Matchers:

  test("the listener and accepted sockets have the TCP keepalive times") {
    val listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
    val port = listener.getLocalPort
    NativeKeepAlive.listening(port, idleSeconds = 90, writeStallTimeoutMs = 30_000)
    val client = new Socket(InetAddress.getLoopbackAddress, port)
    val accepted = listener.accept()
    try
      NativeKeepAlive.accepted(accepted, idleSeconds = 90)
      accepted.getKeepAlive shouldBe true
      val (idle, interval, probes) = if LinktimeInfo.isLinux then (4, 5, 6) else (0x10, 0x101, 0x102)
      val sockets = NativeKeepAlive.descriptorsOf(port)
      sockets should have size 2 // the listener and the accepted socket
      sockets.foreach { fd =>
        NativeKeepAlive.tcpOption(fd, idle) shouldBe 90
        NativeKeepAlive.tcpOption(fd, interval) shouldBe TcpKeepAlive.IntervalSeconds
        NativeKeepAlive.tcpOption(fd, probes) shouldBe TcpKeepAlive.Probes
      }
    finally List(client, accepted, listener).foreach(_.close())
  }
