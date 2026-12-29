package com.tjclp.fastmcp
package server.transport

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import io.netty.buffer.{ByteBuf, Unpooled}
import io.netty.channel.*
import io.netty.channel.epoll.{Epoll, EpollChannelOption, EpollServerSocketChannel}
import io.netty.channel.kqueue.{KQueue, KQueueServerSocketChannel}
import io.netty.channel.socket.nio.{NioChannelOption, NioServerSocketChannel, NioSocketChannel}
import io.netty.channel.unix.IntegerUnixChannelOption
import io.netty.handler.codec.http.*
import zio.http.netty.ChannelType

import com.tjclp.fastmcp.server.ConnectionSettings
import com.tjclp.fastmcp.server.transport.http.{
  SocketHttpServer,
  StreamableHttpHandler,
  TcpKeepAlive
}

/** What zio-http does not offer for its connections: the timeouts and the ceiling of
  * [[ConnectionSettings]], and TCP keepalive. (`Server.Config.idleTimeout` is a read timeout: it
  * closes a connection while a slow tool call or a quiet event stream runs on it.)
  *
  * It hooks in where zio-http lets an application supply the listening channel
  * (`zio.http.netty.server.manual`): each accepted connection passes through that channel's
  * pipeline before zio-http's own handlers are added to it.
  */
private[transport] object NettyConnections:

  /** The ceiling when `ConnectionSettings.maxConnections` is unset. */
  val DefaultMaxConnections: Int = 4096

  def maxConnections(settings: ConnectionSettings): Int =
    settings.maxConnections.getOrElse(DefaultMaxConnections)

  /** The factory of the listening channel, for the channel type zio-http builds its event loops for
    * (`AUTO` picks as zio-http does). `full` is called when the ceiling is reached, once.
    */
  def channelFactory(
      channelType: ChannelType,
      settings: ConnectionSettings,
      maxBodyBytes: Int,
      full: () => Unit
  ): ChannelFactory[ServerChannel] =
    // One arm per type: in a native image, where the type is pinned to NIO, no other transport
    // class may be initialized.
    def epoll = (new EpollServerSocketChannel(): ServerChannel, epollOptions(settings))
    def kqueue = (new KQueueServerSocketChannel(): ServerChannel, kqueueOptions(settings))
    def nio =
      val channel = new NioServerSocketChannel()
      // NIO accepts a batch before it hands over the first: one at a time keeps the ceiling exact.
      channel.config.getRecvByteBufAllocator[RecvByteBufAllocator] match
        case batches: MaxMessagesRecvByteBufAllocator =>
          val _ = batches.maxMessagesPerRead(1)
        case _ => ()
      (channel: ServerChannel, nioOptions(settings))
    () =>
      val (channel, options) = channelType match
        case ChannelType.NIO => nio
        case ChannelType.EPOLL => epoll
        case ChannelType.KQUEUE => kqueue
        case _ if Epoll.isAvailable => epoll
        case _ if KQueue.isAvailable => kqueue
        case _ => nio
      val _ = channel.pipeline.addLast(new Acceptor(settings, maxBodyBytes, options, full))
      channel

  /** Bytes sent ahead of a finished reply that are held before the watch stops reading. */
  private val MaxEarlyBytes = 64 * 1024

  private type Options = List[(ChannelOption[Integer], Integer)]

  private def epollOptions(settings: ConnectionSettings): Options =
    List(
      EpollChannelOption.TCP_KEEPIDLE -> settings.tcpKeepAliveIdleSeconds,
      EpollChannelOption.TCP_KEEPINTVL -> TcpKeepAlive.IntervalSeconds,
      EpollChannelOption.TCP_KEEPCNT -> TcpKeepAlive.Probes,
      EpollChannelOption.TCP_USER_TIMEOUT ->
        TcpKeepAlive.unacknowledgedMs(
          settings.tcpKeepAliveIdleSeconds,
          settings.writeStallTimeout.toMillis.toInt
        )
    )

  /** macOS: `IPPROTO_TCP` and its option numbers, which netty does not name. */
  private def kqueueOptions(settings: ConnectionSettings): Options =
    List(
      new IntegerUnixChannelOption("TCP_KEEPALIVE", 6, 0x10) -> settings.tcpKeepAliveIdleSeconds,
      new IntegerUnixChannelOption("TCP_KEEPINTVL", 6, 0x101) -> TcpKeepAlive.IntervalSeconds,
      new IntegerUnixChannelOption("TCP_KEEPCNT", 6, 0x102) -> TcpKeepAlive.Probes
    )

  private def nioOptions(settings: ConnectionSettings): Options =
    JvmKeepAlive
      .times(settings.tcpKeepAliveIdleSeconds)
      .map((option, value) => NioChannelOption.of(option) -> value)

  /** Counts connections and equips each. At the ceiling the listener stops accepting, so further
    * clients wait in the kernel's backlog, as on the socket backend.
    */
  private final class Acceptor(
      settings: ConnectionSettings,
      maxBodyBytes: Int,
      options: Options,
      full: () => Unit
  ) extends ChannelInboundHandlerAdapter:
    private val max = maxConnections(settings)
    private val open = new AtomicInteger(0)
    private val reported = new AtomicBoolean(false)

    override def channelRead(ctx: ChannelHandlerContext, msg: Any): Unit =
      msg match
        case child: Channel =>
          val listener = ctx.channel
          if open.incrementAndGet() >= max then
            val _ = listener.config.setAutoRead(false)
            if reported.compareAndSet(false, true) then full()
          val _ = child.closeFuture.addListener((_: ChannelFuture) =>
            if open.decrementAndGet() < max && !listener.eventLoop.isShuttingDown then
              listener.eventLoop.execute { () =>
                if open.get < max && !listener.config.isAutoRead then
                  val _ = listener.config.setAutoRead(true)
              }
          )
          // netty turns accepting back on by itself a second after a failed accept.
          if open.get > max then
            val _ = child.unsafe.closeForcibly()
          else
            val _ = child.config.setOption(ChannelOption.SO_KEEPALIVE, java.lang.Boolean.TRUE)
            options.foreach((option, value) => child.config.setOption(option, value))
            val _ = child.pipeline.addLast(new ConnectionWatch(settings, maxBodyBytes))
            val _ = ctx.fireChannelRead(child)
        case other =>
          val _ = ctx.fireChannelRead(other)

  /** Ends one connection that makes no progress. Everything here runs on the connection's event
    * loop. It is the first handler of the pipeline, where it sees the bytes that arrive;
    * [[Messages]] sees the requests and replies behind the HTTP codec. A check a few times per
    * timeout, at most once a second, decides from what they recorded:
    *   - bytes wait for the client and none was taken for `writeStallTimeout`: closed;
    *   - a request is on the connection, however long its handler or its event stream stays quiet:
    *     left alone;
    *   - a request has begun to arrive and is not complete by its deadline, or no byte of it came
    *     for `idleTimeout`: 408, closed. The deadline is that of the socket backend: it moves with
    *     every byte, up to what the largest request could earn;
    *   - nothing at all for `idleTimeout`: closed.
    *
    * It also notices on the NIO transport that the client of an event stream has left. zio-http
    * stops reading a connection while it streams a reply on it, and NIO, unlike epoll and kqueue,
    * reports a closed connection only to a read. Each check therefore reads once; what a client
    * sent ahead (the next request) is held back until zio-http reads again.
    */
  private final class ConnectionWatch(settings: ConnectionSettings, maxBodyBytes: Int)
      extends ChannelDuplexHandler:
    private val idleNanos = settings.idleTimeout.toNanos
    private val requestNanos = settings.requestReadTimeout.toNanos
    private val stallNanos = settings.writeStallTimeout.toNanos

    private val creditNanos =
      (SocketHttpServer.MaxHeadBytes.toLong + maxBodyBytes) * SocketHttpServer.RequestNanosPerByte

    private val checkNanos =
      math.max(
        10_000_000L,
        math.min(1_000_000_000L, List(idleNanos, requestNanos, stallNanos).min / 4)
      )

    private var inFlight = 0
    private var receiving = false

    /** The request being received was answered on its head (413): its end starts nothing. */
    private var answeredEarly = false

    /** The last byte received, or the last request or reply that ended. */
    private var idleSince = java.lang.System.nanoTime()
    private var deadline = 0L
    private var latestDeadline = 0L

    /** The first unwritten message, how much of it is written, and since when neither changed. */
    private var blockedOn: Option[AnyRef] = None
    private var blockedAt = 0L
    private var blockedSince = 0L
    private var timedOut = false

    private var early = Vector.empty[ByteBuf]

    override def channelRegistered(ctx: ChannelHandlerContext): Unit =
      // zio-http's handlers are in place by now. The aggregator is always among them
      // (`disableRequestStreaming`), and in front of it a request is seen before its body is.
      val pipeline = ctx.pipeline
      Option(pipeline.context(classOf[HttpObjectAggregator])).foreach { aggregator =>
        val _ = pipeline.addBefore(aggregator.name, "fastmcp-messages", new Messages)
      }
      val timer = ctx.executor.scheduleWithFixedDelay(
        () => check(ctx),
        checkNanos,
        checkNanos,
        TimeUnit.NANOSECONDS
      )
      val _ = ctx.channel.closeFuture.addListener((_: ChannelFuture) =>
        val _ = timer.cancel(false)
      )
      val _ = ctx.fireChannelRegistered()

    override def channelRead(ctx: ChannelHandlerContext, msg: Any): Unit =
      msg match
        case bytes: ByteBuf if watchesByReading(ctx) => early = early :+ bytes
        case _ => received(ctx, msg)

    /** zio-http, or netty for it, wants to read on. */
    override def read(ctx: ChannelHandlerContext): Unit =
      if early.nonEmpty then
        val held = early
        early = Vector.empty
        held.foreach(received(ctx, _))
        val _ = ctx.fireChannelReadComplete()
      val _ = ctx.read()

    /** A client that is gone (keepalive gave it up, a reset) is no failure of the server, which is
      * what zio-http would log it as.
      */
    override def exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable): Unit =
      cause match
        case _: java.io.IOException =>
          val _ = ctx.close()
        case other =>
          val _ = ctx.fireExceptionCaught(other)

    override def handlerRemoved(ctx: ChannelHandlerContext): Unit =
      early.foreach { bytes =>
        val _ = bytes.release()
      }
      early = Vector.empty

    private def watchesByReading(ctx: ChannelHandlerContext): Boolean =
      inFlight > 0 && !ctx.channel.config.isAutoRead && ctx.channel.isInstanceOf[NioSocketChannel]

    private def received(ctx: ChannelHandlerContext, msg: Any): Unit =
      idleSince = java.lang.System.nanoTime()
      msg match
        case bytes: ByteBuf if receiving =>
          deadline = math.min(
            deadline + bytes.readableBytes * SocketHttpServer.RequestNanosPerByte,
            latestDeadline
          )
        case _: ByteBuf =>
          receiving = true
          startRequestClock()
        case _ => ()
      val _ = ctx.fireChannelRead(msg)

    private def startRequestClock(): Unit =
      deadline = java.lang.System.nanoTime() + requestNanos
      latestDeadline = deadline + creditNanos

    private def requestReceived(): Unit =
      receiving = false
      if answeredEarly then answeredEarly = false else inFlight += 1
      idleSince = java.lang.System.nanoTime()

    private def replied(): Unit =
      if inFlight > 0 then inFlight -= 1 else answeredEarly = receiving
      idleSince = java.lang.System.nanoTime()
      // What arrived behind a request that was being served counts from now.
      if inFlight == 0 && receiving && !answeredEarly then startRequestClock()

    private def check(ctx: ChannelHandlerContext): Unit =
      if watchesByReading(ctx) && early.map(_.readableBytes).sum < MaxEarlyBytes then
        val _ = ctx.read()
      val now = java.lang.System.nanoTime()
      Option(ctx.channel.unsafe.outboundBuffer).filterNot(_.isEmpty) match
        case Some(unwritten) =>
          val message = Option(unwritten.current: AnyRef)
          val written = unwritten.currentProgress
          // By identity: is it still the same message that waits?
          val same = message.zip(blockedOn).exists(_ eq _) && written == blockedAt
          if !same then
            blockedOn = message
            blockedAt = written
            blockedSince = now
          else if now - blockedSince > stallNanos then
            val _ = ctx.channel.close()
          idleSince = now
        case None =>
          blockedOn = None
          if inFlight == 0 && !timedOut then
            if receiving then
              if now > deadline || now - idleSince > idleNanos then
                timedOut = true
                requestTimeout(ctx)
            else if now - idleSince > idleNanos then
              val _ = ctx.channel.close()

    private def requestTimeout(ctx: ChannelHandlerContext): Unit =
      val body = Unpooled.copiedBuffer(
        StreamableHttpHandler.transportError(408, "Request was not received in time").body,
        java.nio.charset.StandardCharsets.UTF_8
      )
      val reply =
        new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.REQUEST_TIMEOUT, body)
      val _ = reply.headers
        .set(HttpHeaderNames.CONTENT_TYPE, "application/json")
        .set(HttpHeaderNames.CONTENT_LENGTH, body.readableBytes)
        .set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE)
      Option(ctx.pipeline.context(classOf[Messages])) match
        case Some(codec) =>
          val _ = codec.writeAndFlush(reply).addListener(ChannelFutureListener.CLOSE)
        case None =>
          val _ = reply.release()
          val _ = ctx.channel.close()

    /** Between the HTTP codec and everything behind it. */
    private final class Messages extends ChannelDuplexHandler:

      override def channelRead(ctx: ChannelHandlerContext, msg: Any): Unit =
        msg match
          case _: LastHttpContent => requestReceived()
          case _ => ()
        val _ = ctx.fireChannelRead(msg)

      override def write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise): Unit =
        msg match
          case interim: HttpResponse if interim.status.codeClass == HttpStatusClass.INFORMATIONAL =>
            ()
          case _: LastHttpContent => replied()
          case _ => ()
        val _ = ctx.write(msg, promise)
