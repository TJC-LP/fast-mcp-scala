package com.tjclp.fastmcp
package server.transport.http

import java.util.concurrent.atomic.AtomicReference

import com.tjclp.fastmcp.core.McpEvents
import com.tjclp.fastmcp.server.McpServerSettings
import com.tjclp.fastmcp.server.router.Methods
import com.tjclp.fastmcp.server.transport.HttpRequestGuards

/** The event streams each peer address holds, for a backend with a connection ceiling
  * (`ConnectionSettings.maxStreamsPerClient`): such a stream may say nothing for as long as its
  * client likes, so without a share per client one of them could take every connection.
  *
  * Counted are the requests that are streams by nature, which the request head tells: a request is
  * refused before anything ran for it.
  */
private[fastmcp] final class StreamSlots(settings: McpServerSettings, maxConnections: Int):
  private val held = new AtomicReference(Map.empty[String, Int])
  private val max = settings.connections.streamsPerClient(maxConnections)

  /** Whether `request` opens a stream that lives until its client leaves. */
  def counts(request: HttpRequest): Boolean =
    request.method match
      case "GET" => HttpRequestGuards.pathMatches(request.path, settings)
      case "POST" => request.header("mcp-method").map(_.trim).exists(StreamSlots.StreamMethods)
      case _ => false

  /** Take a slot for `peer`; pair a `true` with [[release]]. */
  @scala.annotation.tailrec
  def acquire(peer: String): Boolean =
    val current = held.get()
    val count = current.getOrElse(peer, 0)
    if count >= max then false
    else if held.compareAndSet(current, current.updated(peer, count + 1)) then true
    else acquire(peer)

  def release(peer: String): Unit =
    val _ = held.updateAndGet { current =>
      val left = current.getOrElse(peer, 1) - 1
      if left <= 0 then current - peer else current.updated(peer, left)
    }

private[fastmcp] object StreamSlots:

  private val StreamMethods = Set(Methods.SubscriptionsListen, McpEvents.MethodStream)

  val Refused: HttpReply.Json =
    StreamableHttpHandler.transportError(503, "Too many open event streams from this client")
