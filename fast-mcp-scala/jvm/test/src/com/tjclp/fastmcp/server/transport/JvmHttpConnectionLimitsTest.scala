package com.tjclp.fastmcp
package server.transport

import com.tjclp.fastmcp.server.McpServerSettings
import com.tjclp.fastmcp.server.router.McpRouter

/** The connection limits on zio-http, on the netty transport it picks for this machine. */
class JvmHttpConnectionLimitsTest extends ConnectionLimitsContract(JvmHttpBackend)

/** The same on the NIO transport, the one a GraalVM native image has. */
class JvmHttpNioConnectionLimitsTest extends ConnectionLimitsContract(NioHttpBackend)

private object NioHttpBackend extends HttpTransportBackend:

  override def serveHttp[R](
      router: McpRouter[R],
      settings: McpServerSettings
  ): zio.ZIO[R, Throwable, Unit] =
    // Read when the listener is built. A suite that starts one meanwhile runs on NIO too.
    zio.ZIO.succeed(java.lang.System.setProperty("fastmcp.http.channelType", "nio")) *>
      JvmHttpBackend
        .serveHttp(router, settings)
        .ensuring(zio.ZIO.succeed(java.lang.System.clearProperty("fastmcp.http.channelType")))
