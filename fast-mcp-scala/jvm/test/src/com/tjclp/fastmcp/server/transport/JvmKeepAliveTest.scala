package com.tjclp.fastmcp
package server.transport

import java.net.{InetAddress, InetSocketAddress, ServerSocket, Socket, SocketOption}
import java.util.concurrent.atomic.AtomicReference

import scala.jdk.CollectionConverters.*

import io.netty.bootstrap.ServerBootstrap
import io.netty.channel.{Channel, ChannelInitializer, ChannelOption, MultiThreadIoEventLoopGroup}
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.nio.NioChannelOption
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.http.netty.ChannelType

import com.tjclp.fastmcp.server.ConnectionSettings
import com.tjclp.fastmcp.server.transport.http.TcpKeepAlive
import com.tjclp.fastmcp.testkit.Await

/** Accepted sockets get TCP keepalive with the library's times on both JVM backends. What the
  * kernel does with it (a client that vanishes is given up after two minutes) needs a network that
  * can be cut; docs/transports.md, "Connection limits", says how it was checked.
  */
class JvmKeepAliveTest extends AnyFunSuite with Matchers:

  // Not the default, so that a value that is not passed on shows.
  private val Idle = 90

  /** By name, as the library looks them up. */
  private val expected = Map(
    "TCP_KEEPIDLE" -> Idle,
    "TCP_KEEPINTERVAL" -> TcpKeepAlive.IntervalSeconds,
    "TCP_KEEPCOUNT" -> TcpKeepAlive.Probes
  )

  private def options(supported: java.util.Set[SocketOption[?]]): Map[String, SocketOption[?]] =
    supported.asScala.filter(option => expected.contains(option.name)).map(o => o.name -> o).toMap

  test("the platforms this library is developed and deployed on let a socket have the times") {
    val os = java.lang.System.getProperty("os.name")
    assume(os == "Linux" || os == "Mac OS X")
    JvmKeepAlive.times(Idle).map((option, value) => option.name -> value.intValue).toMap shouldBe expected
  }

  test("the socket backend's accepted sockets") {
    val listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
    val client = new Socket(listener.getInetAddress, listener.getLocalPort)
    val accepted = listener.accept()
    try
      JvmKeepAlive.accepted(accepted, Idle)
      accepted.getKeepAlive shouldBe true
      options(accepted.supportedOptions).foreach { (name, option) =>
        accepted.getOption(option) shouldBe Integer.valueOf(expected(name))
      }
    finally List(client, accepted, listener).foreach(_.close())
  }

  test("the zio-http backend's accepted connections") {
    val group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())
    val child = new AtomicReference(Option.empty[Channel])
    val watch: ChannelInitializer[Channel] = new ChannelInitializer[Channel]:
      override def initChannel(channel: Channel): Unit = child.set(Some(channel))
    try
      val listener = new ServerBootstrap()
        .group(group)
        .channelFactory(
          NettyConnections.channelFactory(
            ChannelType.NIO,
            ConnectionSettings(tcpKeepAliveIdle = java.time.Duration.ofSeconds(Idle.toLong)),
            1024,
            () => ()
          )
        )
        .childHandler(watch)
        .bind(new InetSocketAddress(InetAddress.getLoopbackAddress, 0))
        .sync()
        .channel
      val port = listener.localAddress.asInstanceOf[InetSocketAddress].getPort
      val client = new Socket(InetAddress.getLoopbackAddress, port)
      try
        val config = Await.until("a connection is accepted")(child.get)(_.isDefined).map(_.config)
        config.map(_.getOption(ChannelOption.SO_KEEPALIVE)) shouldBe
          Some(java.lang.Boolean.TRUE)
        JvmKeepAlive.times(Idle).foreach { (option, value) =>
          config.map(_.getOption(NioChannelOption.of(option))) shouldBe Some(value)
        }
      finally client.close()
    finally
      val _ = group.shutdownGracefully(0, 5, java.util.concurrent.TimeUnit.SECONDS).sync()
  }
