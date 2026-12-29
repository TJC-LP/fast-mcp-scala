package com.tjclp.fastmcp
package server.transport

import zio.*
import zio.http.*
import zio.http.netty.server.ServerEventLoopGroups
import zio.http.netty.{ChannelType, NettyConfig}
import zio.stream.*

import com.tjclp.fastmcp.server.McpServerSettings
import com.tjclp.fastmcp.server.router.McpRouter
import com.tjclp.fastmcp.server.transport.http.{
  HttpReply,
  HttpRequest,
  SseFrame,
  StreamSlots,
  StreamableHttpHandler
}

/** JVM [[HttpTransportBackend]] — ZIO HTTP (Netty). Pure ZIO: the native router is ZIO, so `R`
  * flows straight through `Server.serve` and the user's `.provide(...)`. No `Unsafe`, no runtime
  * capture, no Mono.
  *
  * Every streamable-HTTP decision — the header gates, the body and session caps, session minting
  * and eviction, request→SSE, the 2026-07-28 stateless path — lives in the shared
  * [[StreamableHttpHandler]]; this object is the zio-http adapter around it (request →
  * [[HttpRequest]], [[HttpReply]] → `Response`) plus the Netty channel-type pinning GraalVM native
  * images need. The same handler backs the netty-free socket backend (`SocketHttpBackend`) over
  * `java.net.ServerSocket`.
  *
  * Split from [[JvmTransportBackend]] so stdio-only programs (and their GraalVM native images)
  * never reference zio-http or Netty.
  */
object JvmHttpBackend extends HttpTransportBackend:

  override def serveHttp[R](
      router: McpRouter[R],
      settings: McpServerSettings
  ): ZIO[R, Throwable, Unit] =
    // Capture the environment ZIO-natively and thread it into each handler via provideEnvironment,
    // so Routes stay `Routes[Any]` — Server.serve then needs only `Server`, avoiding the generic-R
    // HasNoScope constraint. No Unsafe, no runtime capture.
    // zio-http percent-decodes the request path before the handler compares it.
    StreamableHttpHandler.validateSettings(settings, decodedPaths = true) *>
      ZIO.environment[R].flatMap { env =>
        StreamableHttpHandler.make(router, settings, JvmTransportBackend.randomId()).flatMap {
          mcp =>
            // The idle-session sweeper is forked here (scoped to the server's lifetime), NOT in
            // httpRoutes — tests drive httpRoutes directly and must not leak a sweeper fiber each.
            ZIO.scoped {
              mcp.evictIdleSessions.forkScoped *> serve(routes(mcp, env, settings), settings)
            }
        }
      }

  /** Build the HTTP routes, allocating a fresh handler (and, unless stateless, session store).
    * Exposed to tests so specs can drive requests through `routes.runZIO(...)` in-memory, without
    * binding a TCP port.
    */
  private[fastmcp] def httpRoutes[R](
      router: McpRouter[R],
      settings: McpServerSettings,
      env: ZEnvironment[R]
  ): UIO[Routes[Any, Response]] =
    StreamableHttpHandler
      .make(router, settings, JvmTransportBackend.randomId())
      .map(routes(_, env, settings))

  /** Netty channel type: `AUTO` (epoll/kqueue when available) on a normal JVM — today's zio-http
    * default — but `NIO` inside a GraalVM native image, where `AUTO`'s runtime transport probing
    * (epoll/kqueue/io_uring) is exactly the code path closed-world analysis can't tolerate.
    * `-Dfastmcp.http.channelType=nio|epoll|kqueue|auto` overrides either default.
    */
  private[transport] def channelTypeFor(
      configured: Option[String],
      inNativeImage: Boolean
  ): ChannelType =
    configured.map(_.trim.toLowerCase(java.util.Locale.ROOT)) match
      case Some("nio") => ChannelType.NIO
      case Some("epoll") => ChannelType.EPOLL
      case Some("kqueue") => ChannelType.KQUEUE
      case Some("auto") => ChannelType.AUTO
      case _ => if inNativeImage then ChannelType.NIO else ChannelType.AUTO

  /** Full [[NettyConfig]] for [[serve]]: the channel type pinned on BOTH event-loop groups.
    * NettyConfig.channelType covers the worker group and the channel factory, but the boss (accept)
    * group carries its own nested config (NettyConfig.bossGroup) — zio-http's ServerEventLoopGroups
    * builds it separately. An unpinned boss group probes epoll/kqueue at runtime, which crashes
    * native images (FFM shared arenas in netty's cleanup) and then fails channel registration with
    * "incompatible event loop type".
    */
  private[transport] def nettyConfigFor(ct: ChannelType): NettyConfig =
    val base = NettyConfig.default.channelType(ct)
    base.bossGroup(base.bossGroup.copy(channelType = ct))

  private def resolveChannelType(): ChannelType =
    channelTypeFor(
      sys.props.get("fastmcp.http.channelType"),
      // Set to "buildtime"/"runtime" by the native-image builder/binary; absent on a normal JVM.
      sys.props.contains("org.graalvm.nativeimage.imagecode")
    )

  private def serve(
      routes: Routes[Any, Response],
      settings: McpServerSettings
  ): ZIO[Any, Throwable, Unit] =
    // `disableRequestStreaming(n)` installs netty's HttpObjectAggregator with `n` as its cap: bodies
    // above `maxRequestBodyBytes` (declared or chunked) are answered 413 on the wire before the
    // handler runs, and any other body is in memory before a gate judges the request.
    // The first-party checks in `postGate` / `bodyTooLarge` give the same verdict on
    // paths with no aggregator in front (in-memory route tests).
    val config = Server.Config.default
      .binding(settings.host, settings.port)
      .disableRequestStreaming(settings.maxRequestBodyBytes)
    val netty = nettyConfigFor(resolveChannelType())
    val listener = ZLayer(ZIO.runtime[Any].map { runtime =>
      NettyConnections.channelFactory(
        netty.channelType,
        settings.connections,
        settings.maxRequestBodyBytes,
        full = () =>
          Unsafe.unsafe { implicit u =>
            val _ = runtime.unsafe.fork(
              ZIO.logWarning(
                s"HTTP listener: ${NettyConnections.maxConnections(settings.connections)} connections " +
                  "are open (connections.maxConnections); further clients wait. Not logged again."
              )
            )
          }
      )
    })
    ZIO
      .scoped(run(routes, config))
      .provideLayer(
        ZLayer.make[Driver](
          ZLayer.succeed(config),
          ZLayer.succeed(netty),
          ServerEventLoopGroups.live,
          listener,
          zio.http.netty.server.manual
        )
      )

  /** `Server.serve`, whose layers cannot be given a listening channel, on the driver itself: the
    * same log lines, and at the end of the scope the listener closes, then requests in flight get
    * `gracefulShutdownTimeout`, then the event loops stop.
    */
  private def run(
      routes: Routes[Any, Response],
      config: Server.Config
  ): ZIO[Driver & Scope, Throwable, Nothing] =
    for
      driver <- ZIO.service[Driver]
      _ <- ZIO.logInfo("Starting the server...")
      inFlight <- Ref.make(Option.empty[java.util.concurrent.atomic.LongAdder])
      _ <- ZIO.addFinalizer(
        inFlight.get
          .map(_.fold(0L)(_.longValue))
          .repeat(
            Schedule
              .identity[Long]
              .zip(Schedule.elapsed)
              .untilOutput((running, waited) =>
                running == 0L || waited > config.gracefulShutdownTimeout
              ) && Schedule.fixed(10.millis)
          )
      )
      _ <- driver.addApp(routes, ZEnvironment.empty)
      started <- driver.start
        .tapErrorCause(cause => ZIO.logErrorCause("Failed to start server", cause))
        .orDie
      _ <- inFlight.set(Some(started.inFlightRequests))
      _ <- ZIO.logInfo("Server started")
      never <- ZIO.never
    yield never

  // ---------------------------------------------------------------------------
  // zio-http adapter: ONE catch-all route that funnels every request into the shared handler
  // behind `guarded`. Path and method are judged there (`StreamableHttpHandler.handle`), not by
  // zio-http's router: its path codec also matches `/mcp/`, and with per-method routes a PUT or an
  // OPTIONS on the endpoint was answered 404 without ever meeting the Host/Origin guard. Routed
  // this way the zio-http backend gives the same 404 / 403 / 405 as the socket backend and Bun.
  // ---------------------------------------------------------------------------

  private def routes[R](
      mcp: StreamableHttpHandler[R],
      env: ZEnvironment[R],
      settings: McpServerSettings
  ): Routes[Any, Response] =
    val streams = new StreamSlots(settings, NettyConnections.maxConnections(settings.connections))
    Routes(
      Method.ANY / trailing -> Handler.scoped[Any](handler { (_: Path, request: Request) =>
        guarded {
          val req = toRequest(request)
          holdingSlot(streams, req)(mcp.handle(req).provideEnvironment(env)).flatMap(respond)
        }
      })
    )

  /** `reply`, with one of its client's stream slots held until the request is over if it opens an
    * event stream.
    */
  private def holdingSlot(streams: StreamSlots, req: HttpRequest)(
      reply: UIO[HttpReply]
  ): URIO[Scope, HttpReply] =
    req.clientKey.filter(_ => streams.counts(req)) match
      case None => reply
      case Some(peer) =>
        ZIO
          .acquireRelease(ZIO.succeed(streams.acquire(peer)))(taken =>
            ZIO.succeed(if taken then streams.release(peer))
          )
          .flatMap(taken => if taken then reply else ZIO.succeed(StreamSlots.Refused))

  /** Render a reply, tying a streamed one to the request it answers. zio-http gives every request a
    * `Scope` that it closes when the request is over — after the response body has been written, or
    * when the connection goes away first, in which case the fiber that would have run the body is
    * interrupted and may never have started it. Closing the scope that way abandons the reply at
    * once (`HttpReply.Sse.abandon`: a no-op for a stream that did start, whose own finalizers ran),
    * so a session's GET slot or a request's dispatch is not kept for the handler's unstarted-reply
    * bound. A scope that closes normally leaves the reply alone: the in-memory route tests close it
    * before they read the body.
    *
    * The scope is looked up only for a streamed reply; every other reply is rendered directly.
    */
  private def respond(reply: HttpReply): URIO[Scope, Response] =
    reply match
      case sse: HttpReply.Sse =>
        ZIO
          .addFinalizerExit(exit => if exit.isSuccess then ZIO.unit else sse.abandon)
          .as(toResponse(sse))
          // Registered or not at all: once registered, the response is on its way out.
          .uninterruptible
      case other => ZIO.succeed(toResponse(other))

  /** First-party error boundary ([[StreamableHttpHandler.guardedWith]]) rendered as a zio-http
    * `Response`: any non-interrupt Cause becomes a JSON-RPC 500 with a fixed message; the full
    * cause is logged server-side only. Interrupts (client disconnect) keep zio-http's own 408 path.
    * `effect` is by-name so a synchronous throw while the handler effect is BUILT (the eager header
    * gates, the request adaptation) is caught too — parity with the Bun boundary.
    */
  private[fastmcp] def guarded[R](effect: => URIO[R, Response]): URIO[R, Response] =
    StreamableHttpHandler.guardedWith[R, Response](
      toResponse(
        StreamableHttpHandler.transportError(500, HttpRequestGuards.InternalErrorMessage)
      )
    )(effect)

  private def toRequest(request: Request): HttpRequest =
    HttpRequest(
      method = request.method.name,
      path = request.url.path.encode,
      header = name => request.rawHeader(name),
      gateHeader = gateHeader(request),
      body = request.body.asString,
      // The TCP peer address as seen by netty (`None` for in-memory `routes.runZIO` requests).
      clientKey = request.remoteAddress.map(_.getHostAddress),
      // One entry per field line: zio-http keeps a repeated header as separate entries.
      headerNames = () => request.headers.iterator.map(_.headerName.toString),
      // zio-http does not say which local address a connection arrived on, only where it came from.
      onLoopback = request.remoteAddress.exists(a => HostGuard.isLoopbackPeer(a.getHostAddress))
    )

  /** Header lookup for the gates: a header sent more than once is seen as its `", "`-joined value
    * (what Bun's `Headers.get` returns), so a duplicated `Host`/`Origin` fails the origin parser
    * closed (403) on every backend instead of only the first value being checked.
    */
  private def gateHeader(req: Request)(name: String): Option[String] =
    val values = req.headers.iterator
      .filter(_.headerName.equalsIgnoreCase(name))
      .map(_.renderedValue)
      .toList
    if values.isEmpty then None else Some(values.mkString(", "))

  private def toResponse(reply: HttpReply): Response =
    val base = reply match
      case HttpReply.Empty(status, _) =>
        Response.status(Status.fromInt(status))
      case HttpReply.Json(status, body, _) =>
        Response.json(body).status(Status.fromInt(status))
      case HttpReply.Body(status, body, contentType, _, headOnly) =>
        // To a HEAD: no body, and the Content-Length the GET's body has.
        if headOnly then
          Response(
            Status.fromInt(status),
            Headers(
              Header.Custom("content-type", contentType),
              Header.Custom(
                "content-length",
                body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toString
              )
            ),
            Body.empty
          )
        else
          Response(
            Status.fromInt(status),
            Headers(Header.Custom("content-type", contentType)),
            Body.fromString(body)
          )
      case HttpReply.SseComplete(_, frame) =>
        // The whole body is known: a fixed-length response with the content type an SSE stream
        // carries, instead of zio-http's chunked stream body.
        Response(
          Status.Ok,
          Headers(Header.ContentType(MediaType.text.`event-stream`)),
          Body.fromString(frame.encode)
        )
      case sse @ HttpReply.Sse(_, frames, keepAlive) =>
        val events =
          endingConnection(
            sse,
            withKeepAlive(frames.map(f => ServerSentEvent(f.data, eventType = f.event)), keepAlive)
          )
        sse.opening match
          case None => Response.fromServerSentEvents(events)
          case Some(opening) => openedStream(opening, events)
    reply.headers.foldLeft(base) { case (resp, (name, value)) =>
      resp.addHeader(Header.Custom(name, value))
    }

  /** `events`, whose connection is closed when the reply is cut off (`HttpReply.Sse.onCutOff`).
    * zio-http runs the response body on one fiber that waits for the client in each write, and it
    * closes the connection when that fiber is interrupted.
    */
  private def endingConnection(
      sse: HttpReply.Sse,
      events: ZStream[Any, Nothing, ServerSentEvent[String]]
  ): ZStream[Any, Nothing, ServerSentEvent[String]] =
    ZStream.unwrap(
      currentFiber.flatMap(writer =>
        sse
          .onCutOff(ZIO.foreachDiscard(writer)(StreamableHttpHandler.signalInterrupt(_)))
          .as(events)
      )
    )

  /** The calling fiber. ZIO tells a fiber its id only, and `Fiber.roots`, which could be searched
    * for it, is only weakly consistent; a supervisor is handed the fiber itself when it suspends,
    * which `yieldNow` makes it do.
    */
  private def currentFiber: UIO[Option[Fiber.Runtime[?, ?]]] =
    ZIO.suspendSucceed {
      val seen = new java.util.concurrent.atomic.AtomicReference(Option.empty[Fiber.Runtime[?, ?]])
      val capture = new Supervisor[Unit]:
        def value(implicit trace: Trace): UIO[Unit] = ZIO.unit
        def onStart[R, E, A](
            environment: ZEnvironment[R],
            effect: ZIO[R, E, A],
            parent: Option[Fiber.Runtime[Any, Any]],
            fiber: Fiber.Runtime[E, A]
        )(implicit unsafe: Unsafe): Unit = ()
        def onEnd[R, E, A](value: Exit[E, A], fiber: Fiber.Runtime[E, A])(implicit
            unsafe: Unsafe
        ): Unit = ()
        override def onSuspend[E, A](fiber: Fiber.Runtime[E, A])(implicit unsafe: Unsafe): Unit =
          seen.set(Some(fiber))
      ZIO.yieldNow.supervised(capture) *> ZIO.succeed(seen.get())
    }

  /** A streamed reply that starts with an opening event (`HttpReply.Sse.opening`: the `retry`
    * announcement of a legacy stream when `McpServerSettings.sseRetryInterval` is set). It is the
    * response `Response.fromServerSentEvents(events)` builds — same status, same content type, the
    * events and the heartbeat encoded by the same zio-http codec — with the opening event written
    * ahead of them:
    *   - ahead of the heartbeat merge, whose first ping is due the moment the stream starts, so the
    *     body always begins with the opening event;
    *   - by [[SseFrame.encode]], as on the socket backend and on Bun: `retry: <ms>` and a blank
    *     line. zio-http's `ServerSentEvent` cannot produce those bytes: it writes an event without
    *     payload as an empty `data:` line (followed by the `retry` line), and a client that reads
    *     an empty `data:` line dispatches an empty event.
    * A reply without an opening event never comes here.
    */
  private def openedStream(
      opening: SseFrame,
      events: ZStream[Any, Nothing, ServerSentEvent[String]]
  ): Response =
    val codec = ServerSentEvent.defaultBinaryCodec[String]
    val body = ZStream.succeed(opening.encode) ++ events.map(codec.encode(_).asString)
    Response
      .fromServerSentEvents(ZStream.empty: ZStream[Any, Nothing, ServerSentEvent[String]])
      .copy(body = Body.fromCharSequenceStreamChunked(body))

  /** Merge a heartbeat into an SSE stream so proxies / idle timeouts don't kill long-quiet
    * connections. The `ping` event type is ignored by conforming clients (the TS SDK only parses
    * `message` events). zio-http 3.11.4 can write an SSE comment frame (a `data` string starting
    * with `:` is emitted verbatim, no `data:` prefix), but the heartbeat keeps the `ping` event
    * shape it has had since zio-http 3.4.0 (which had no comment support) so the wire is unchanged
    * across the bump. Halts with the data stream.
    */
  private def withKeepAlive(
      sse: ZStream[Any, Nothing, ServerSentEvent[String]],
      keepAlive: Option[Duration]
  ): ZStream[Any, Nothing, ServerSentEvent[String]] =
    keepAlive match
      case None => sse
      case Some(interval) =>
        val pings = ZStream.repeatWithSchedule(
          ServerSentEvent[String]("", eventType = Some("ping")),
          Schedule.spaced(interval)
        )
        sse.mergeHaltLeft(pings)

  /** The JVM HTTP seam, in the impl object so it's exportable. `ExportsJvm` re-exports this so
    * `import com.tjclp.fastmcp.*` puts an `HttpTransportBackend` in scope and `runHttp()` /
    * `McpServerApp[Http, ...]` resolve.
    */
  given httpInstance: HttpTransportBackend = this
