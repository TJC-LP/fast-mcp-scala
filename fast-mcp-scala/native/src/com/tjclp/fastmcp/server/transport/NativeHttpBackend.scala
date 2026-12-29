package com.tjclp.fastmcp
package server.transport

import scala.annotation.experimental

import zio.*

import com.tjclp.fastmcp.server.transport.http.SocketHttpServer

/** Scala Native [[HttpTransportBackend]] — streamable HTTP over `java.net.ServerSocket`
  * ([[SocketHttpBackend]]) with session ids from `/dev/urandom` via [[NativeTransportBackend]].
  * zio-http has no Scala Native artifacts (upstream support is 4.x-milestoned, zio-http#2526), so
  * this hand-rolled backend is what makes `McpServerApp[Http]` and `runHttp()` compile and link on
  * this platform. Plaintext HTTP/1.1 only (`javax.net.ssl` is absent from the javalib): terminate
  * TLS at a proxy.
  *
  * ZIO signal handlers and shutdown hooks are silent no-ops on Scala Native, so a long-running
  * listener has no graceful SIGTERM path: the OS default action ends the process, which is fine for
  * a stateless-on-the-wire MCP server.
  *
  * Request fibers are kept out of ZIO's `Fiber.roots` registry (`trackFiberRoots = false`):
  * registering a fiber allocates a `java.lang.ref.WeakReference`, and Scala Native 0.5's
  * weak-reference registry does not reclaim those at request rates — under sustained load the heap
  * grew by gigabytes per minute. The cost is that `Fiber.roots` / fiber dumps do not list in-flight
  * HTTP requests on this platform.
  *
  * EXPERIMENTAL, and marked `@experimental` so that using it is a deliberate choice: a program that
  * serves HTTP on Scala Native — `McpServerApp[Http]`, or `runHttp()` — compiles only with the
  * `-experimental` compiler flag (or from a definition that is itself `@experimental`). Stdio
  * programs never reference this object and are unaffected. The two Scala Native 0.5.12 runtime
  * defects that introduced the marker (an allocator race that aborted the process under concurrent
  * payloads of 8 KiB and up, scala-native#4916, and unreclaimed weak references) are fixed in
  * 0.5.13, and this library builds against 0.5.14. The marker stays because the server is not yet
  * production-ready: plaintext only, no orderly shutdown on SIGTERM (ZIO's signal handlers are
  * no-ops on Scala Native), and no long-running or fault-injection testing on this platform. See
  * docs/transports.md, "The socket backend".
  */
@experimental(
  "HTTP on Scala Native is experimental: it is plaintext only, SIGTERM ends the process without draining requests, and it has not had long-running or fault-injection testing (see docs/transports.md, \"The socket backend\"). Compile with -experimental to use it."
)
object NativeHttpBackend
    extends SocketHttpBackend(
      NativeTransportBackend,
      trackFiberRoots = false,
      keepAlive = NativeKeepAlive
    ):

  /** A Scala Native HTTP backend with non-default limits — experimental like this object, and with
    * the fiber-roots registration off like it. This is the only way to configure the socket backend
    * on Scala Native: its constructor is internal precisely so that no stable code can build one
    * without the `-experimental` opt-in or with the registration on.
    */
  def withSettings(
      maxConnections: Int = SocketHttpServer.DefaultMaxConnections,
      idleTimeout: Duration = 60.seconds,
      requestReadTimeout: Duration = 60.seconds,
      writeStallTimeout: Duration = 30.seconds
  ): SocketHttpBackend =
    new SocketHttpBackend(
      NativeTransportBackend,
      SocketHttpBackend.limits(maxConnections, idleTimeout, requestReadTimeout, writeStallTimeout),
      trackFiberRoots = false,
      keepAlive = NativeKeepAlive
    )
