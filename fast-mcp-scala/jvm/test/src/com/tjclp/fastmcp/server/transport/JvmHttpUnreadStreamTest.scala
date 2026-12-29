package com.tjclp.fastmcp
package server.transport

import java.io.IOException
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.http.{Server as ZServer, *}
import zio.json.*

import com.tjclp.fastmcp.server.*
import com.tjclp.fastmcp.server.transport.JvmTransportBackend.given
import com.tjclp.fastmcp.testkit.Eventually

/** A client on a real socket that opens a stream and never reads it, against zio-http (TJC-9388):
  * the server gives the stream up and closes the connection under the write that is waiting for the
  * client.
  */
class JvmHttpUnreadStreamTest extends AnyFunSuite with Matchers:

  private def runUnsafe[A](effect: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(effect).getOrThrowFiberFailure())

  private def closedByServer(keepAlive: Option[java.time.Duration]): Unit =
    // Long URIs: a round of updates is about 64 KB, so the socket buffers fill in a few rounds.
    val uris = (1 to 8).map(n => s"test://$n/" + "u" * 8000).toList
    val server = McpServer(
      "Unread",
      "0.1.0",
      McpServerSettings(
        limits = LimitSettings(maxOutboundMessages = 4),
        changeNotifications = ChangeNotificationSettings.all,
        keepAliveInterval = keepAlive
      )
    )
    val body =
      s"""{"jsonrpc":"2.0","id":"l","method":"subscriptions/listen","params":{"notifications":{"resourceSubscriptions":${uris.toJson}},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
    runUnsafe(
      ZIO
        .scoped {
          for
            _ <- ZIO.foreachDiscard(uris)(uri => server.resource(McpStaticResource(uri)("x")))
            router <- server.buildRouter
            app <- JvmHttpBackend.httpRoutes(router, server.settings, ZEnvironment.empty)
            port <- ZServer.install(app)
            socket <- ZIO.acquireRelease(ZIO.attemptBlocking {
              val socket = new Socket()
              socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000)
              val head = s"POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                "Content-Type: application/json\r\nAccept: application/json, text/event-stream\r\n" +
                "MCP-Protocol-Version: 2026-07-28\r\nMcp-Method: subscriptions/listen\r\n" +
                s"Content-Length: ${body.length}\r\n\r\n"
              socket.getOutputStream.write((head + body).getBytes(StandardCharsets.UTF_8))
              socket
            })(socket => ZIO.succeed(socket.close()))
            listeners = ZIO.succeed(server.changeHub.registry.listenerCount)
            _ <- Eventually("the listener is registered")(listeners)(_ == 1)
            _ <- Eventually("the unread stream was given up")(
              ZIO.foreachDiscard(uris)(server.notifyResourceUpdated) *> listeners
            )(_ == 0)
            // The client still has not read a byte. A write to a connection the server closed is
            // answered with a reset, which fails a later write. Counted, not only timed: an open
            // connection ends too once enough stray bytes have been taken for a request line.
            writes <- Ref.make(0)
            _ <- Eventually.holds("the connection is closed")(
              writes.updateAndGet(_ + 1).flatMap { n =>
                ZIO
                  .attemptBlocking(socket.getOutputStream.write(' '))
                  .foldZIO(
                    { case _: IOException => ZIO.succeed(true) },
                    _ =>
                      if n < 1000 then ZIO.succeed(false)
                      else ZIO.fail(new AssertionError("the connection is still open"))
                  )
              }
            )
          yield ()
        }
        .provide(ZServer.defaultWithPort(0))
    )

  test("zio-http closes the connection of a stream its client does not read") {
    closedByServer(keepAlive = None)
  }

  test("zio-http closes it with a heartbeat merged into the stream too") {
    closedByServer(keepAlive = Some(java.time.Duration.ofSeconds(5)))
  }
