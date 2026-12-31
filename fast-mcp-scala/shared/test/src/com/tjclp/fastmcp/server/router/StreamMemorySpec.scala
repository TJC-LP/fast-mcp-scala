package com.tjclp.fastmcp.server.router

import java.time.Instant

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.*
import zio.json.ast.Json
import zio.stream.ZStream

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.core.Tasks
import com.tjclp.fastmcp.jsonrpc.{JsonRpcMessage, RequestId}
import com.tjclp.fastmcp.server.transport.MessageLoop
import com.tjclp.fastmcp.testkit.{Eventually, ManualClock}

/** What one request or one stored session can make the server hold (TJC-9388): the bounded reply
  * channel of an HTTP request, the length of correlation handles, what an open stream keeps of its
  * request, and which updates reach a listener. Compiled into the JVM, Scala.js and Scala Native
  * test modules.
  */
class StreamMemorySpec extends AsyncFunSuite:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def run[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    // Not a measure of anything: a wait that never ends fails its test, not the whole run.
    val bounded = effect.timeoutFail(new RuntimeException("the test did not finish"))(60.seconds)
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(bounded))

  private def meta(capabilities: String = "{}", extra: String = ""): String =
    s""""_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":$capabilities$extra}"""

  private def parsed(frame: String): JsonRpcMessage = MessageLoop.parseFrame(frame).merge

  private def request(id: String, method: String, params: String): JsonRpcMessage =
    parsed(s"""{"jsonrpc":"2.0","id":"$id","method":"$method","params":{$params}}""")

  private def frame(router: McpRouter[Any], session: Session, value: String): UIO[String] =
    MessageLoop.handleFrame(router, session, value).map(_.getOrElse(""))

  private def progress(n: Int): JsonRpcMessage =
    JsonRpcMessage.Notification("notifications/progress", Some(Json.Obj("n" -> Json.Num(n))))

  private def drain(channel: ReplyChannel): UIO[Chunk[JsonRpcMessage]] =
    channel.size.flatMap(n => ZIO.foreach(Chunk.fromIterable(0 until n))(_ => channel.take))

  // ---- the reply channel ----

  test("an unread channel sheds progress and log messages at its bound and keeps everything else") {
    val log = JsonRpcMessage.Notification("notifications/message", None)
    val ask = JsonRpcMessage.Request(RequestId.StrId("srv-1"), "elicitation/create", None)
    val changed = JsonRpcMessage.Notification("notifications/tools/list_changed", None)
    val answer = JsonRpcMessage.Success(RequestId.NumId(1), Json.Obj())
    run(for
      channel <- ReplyChannel.make(3)
      _ <- ZIO.foreachDiscard(1 to 1000)(n => channel.offer(progress(n)) *> channel.offer(log))
      full <- channel.size
      kept = List(ask, changed, answer, MessageLoop.CloseSentinel)
      _ <- ZIO.foreachDiscard(kept)(channel.offer)
      _ <- channel.offer(progress(1001))
      _ <- channel.offer(MessageLoop.KeepAliveSentinel)
      all <- drain(channel)
      // Room again.
      _ <- channel.offer(progress(1002))
      after <- drain(channel)
    yield
      assert(full == 3)
      assert(all.toList == List(progress(1), log, progress(2)) ++ kept)
      assert(after.toList == List(progress(1002))))
  }

  test("the bound holds with many fibers sending at once, and no kept message is lost") {
    val answers = (1 to 200).map(n => JsonRpcMessage.Success(RequestId.NumId(n), Json.Obj()))
    run(for
      channel <- ReplyChannel.make(16)
      _ <- ZIO.foreachParDiscard(1 to 64)(n => channel.offer(progress(n)).repeatN(100))
      full <- channel.size
      reader <- channel.take.repeatN(16 + answers.size - 1).fork
      _ <- ZIO.foreachParDiscard(answers)(channel.offer)
      _ <- reader.join
      left <- channel.size
    yield
      assert(full == 16)
      assert(left == 0))
  }

  test("a closed channel holds nothing, ends its reader and interrupts whoever still sends") {
    run(for
      channel <- ReplyChannel.make(4)
      waiting <- channel.next.fork
      _ <- Eventually("the reader waits")(waiting.status.map(_.isSuspended))(identity)
      _ <- channel.shutdown
      ended <- waiting.join
      emitter <- channel.offer(progress(1)).forever.fork
      exit <- emitter.await
      hook <- Ref.make(0)
      _ <- channel.onCutOff(hook.update(_ + 1))
      // It ended by itself: there is no connection left to give up.
      _ <- channel.cutOff
      ran <- hook.get
    yield
      assert(ended.isEmpty)
      assert(exit.isInterrupted)
      assert(ran == 0))
  }

  test("a cut-off releases the unread messages and runs its hook once, registered before or after") {
    run(for
      hook <- Ref.make(0)
      before <- ReplyChannel.make(4)
      _ <- before.onCutOff(hook.update(_ + 1))
      _ <- before.offer(progress(1)).repeatN(2)
      waiting <- before.awaitTaken.fork
      _ <- before.cutOff *> before.cutOff
      _ <- waiting.join
      left <- before.closeAndDrain
      once <- hook.get
      after <- ReplyChannel.make(4)
      _ <- after.cutOff
      _ <- after.onCutOff(hook.update(_ + 1))
      twice <- hook.get
    yield
      assert(left.isEmpty)
      assert(once == 1)
      assert(twice == 2))
  }

  // ---- correlation handles ----

  private val AtBound = "x" * 512
  private val TooLong = "secret" + "x" * 507

  test("a cut-off interrupts the reader: a transport must not take it for the end of the reply") {
    run(for
      channel <- ReplyChannel.make(4)
      // Not blocked in a write: it waits for the next message.
      waiting <- channel.next.fork
      _ <- Eventually("the reader waits")(waiting.status.map(_.isSuspended))(identity)
      _ <- channel.cutOff
      ended <- waiting.await
      // The request releases its channel afterwards; that does not turn it into an ordinary end.
      _ <- channel.shutdown
      later <- channel.next.exit
    yield
      assert(ended.isInterrupted)
      assert(later.isInterrupted))
  }

  test("a string request id over 512 characters is refused in both eras, with a null id and no echo") {
    val server = McpServer("Ids", "1.0.0")
    def ping(id: String) = s"""{"jsonrpc":"2.0","id":"$id","method":"ping"}"""
    def discover(id: String) =
      s"""{"jsonrpc":"2.0","id":"$id","method":"server/discover","params":{${meta()}}}"""
    run(for
      router <- server.buildRouter
      session <- Session.make("ids")
      refused <- ZIO.foreach(List(ping(TooLong), discover(TooLong)))(frame(router, session, _))
      served <- ZIO.foreach(List(ping(AtBound), discover(AtBound)))(frame(router, session, _))
    yield
      refused.foreach { reply =>
        assert(reply.contains("-32600"))
        assert(reply.contains(""""id":null"""))
        assert(!reply.contains("secret"))
      }
      assert(served.forall(reply => reply.contains(AtBound) && reply.contains(""""result""""))))
  }

  test("a progress token over 512 characters is refused before the handler runs, in both eras") {
    run(for
      calls <- Ref.make(0)
      server = McpServer("Tokens", "1.0.0")
      _ <- server.tool(McpTool[ChangeArgs, String](name = "count")(_ => calls.update(_ + 1).as("ok")))
      router <- server.buildRouter
      session <- Session.make("tokens")
      _ <- session.markInitialized
      legacy = (token: String) =>
        s"""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"count","arguments":{},"_meta":{"progressToken":"$token"}}}"""
      modern = (token: String) =>
        s"""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"count","arguments":{},${meta(extra = s""","progressToken":"$token"""")}}}"""
      refused <- ZIO.foreach(List(legacy(TooLong), modern(TooLong)))(frame(router, session, _))
      none <- calls.get
      served <- ZIO.foreach(List(legacy(AtBound), modern(AtBound)))(frame(router, session, _))
      both <- calls.get
    yield
      refused.foreach { reply =>
        assert(reply.contains("-32602"))
        assert(!reply.contains("secret"))
      }
      assert(none == 0)
      assert(both == 2)
      assert(served.forall(_.contains(""""result""""))))
  }

  test("`limits.maxIdChars` moves the bound of ids, tokens and remembered cancellations") {
    def ids(max: Int, length: Int) =
      val id = "y" * length
      val server =
        McpServer("Limits", "1.0.0", McpServerSettings(limits = LimitSettings(maxIdChars = max)))
      val call =
        s"""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"count","arguments":{},"_meta":{"progressToken":"$id"}}}"""
      for
        _ <- server.tool(McpTool[ChangeArgs, String](name = "count")(_ => ZIO.succeed("ok")))
        router <- server.buildRouter
        session <- Session.make("limits")
        _ <- session.markInitialized
        ping <- frame(router, session, s"""{"jsonrpc":"2.0","id":"$id","method":"ping"}""")
        called <- frame(router, session, call)
        _ <- frame(
          router,
          session,
          s"""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":"$id"}}"""
        )
      yield (ping.contains(id), called.contains(""""result""""), session.earlyCancelledIds.size)
    run(for
      raised <- ids(max = 2000, length = 2000)
      above <- ids(max = 2000, length = 2001)
      lowered <- ids(max = 36, length = 37)
    yield
      assert(raised == (true, true, 1))
      assert(above == (false, false, 0))
      assert(lowered == (false, false, 0)))
  }

  test("a response whose id is too long answers nothing, and its id goes no further") {
    val limits = LimitSettings(maxIdChars = 8)
    def parsed(body: String) = MessageLoop.parseFrame(s"""{"jsonrpc":"2.0",$body}""", limits)
    assert(parsed(""""id":"123456789","result":{}""").isLeft)
    assert(
      parsed(""""id":"123456789","error":{"code":1,"message":"m"}""") match
        case Right(JsonRpcMessage.Failure(None, _)) => true
        case _ => false
    )
    assert(
      parsed(""""id":"123456789","method":7""") match
        case Right(JsonRpcMessage.Invalid(None, _)) => true
        case _ => false
    )
    assert(parsed(""""id":"12345678","result":{}""").isRight)
  }

  test("early cancellations: an over-long id is not kept, and an expired one is dropped") {
    val clock = new ManualClock()
    def cancel(id: String) =
      s"""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":"$id"}}"""
    run(for
      router <- McpServer("Cancels", "1.0.0").buildRouterOn(clock)
      session <- Session.makeOn(clock, "cancels")
      _ <- ZIO.foreachDiscard(1 to 64)(n => frame(router, session, cancel(s"$n" * 600)))
      long = session.earlyCancelledIds
      _ <- frame(router, session, cancel("a"))
      _ <- clock.advance((Session.EarlyCancelWindowMs + 1).millis)
      // Dropped by the next write ...
      _ <- frame(router, session, cancel("b"))
      written = session.earlyCancelledIds
      _ <- clock.advance((Session.EarlyCancelWindowMs + 1).millis)
      // ... and by the next read: any request that is registered.
      done <- ZIO.unit.fork
      _ <- session.trackInflight(RequestId.NumId(1), "tools/call", done)
      read = session.earlyCancelledIds
      // A cancellation that overtakes its request still cancels it.
      _ <- frame(router, session, cancel("c"))
      running <- ZIO.never.fork
      _ <- session.trackInflight(RequestId.StrId("c"), "tools/call", running)
      exit <- running.await
    yield
      assert(long.isEmpty)
      assert(written == Vector(RequestId.StrId("b")))
      assert(read.isEmpty)
      assert(exit.isInterrupted))
  }

  // ---- open streams ----

  private val Megabyte = "m" * (1024 * 1024)

  test("subscriptions/listen refuses a request that would keep more than its budget") {
    val server = McpServer("Budget", "1.0.0")
    val filter = """"notifications":{"toolsListChanged":true}"""
    val manyValues = List.fill(300)("1").mkString("[", ",", "]")
    val requests = List(
      s"""$filter,${meta(extra = s""","pad":"$Megabyte"""")}""",
      s"""$filter,${meta(extra = s""","pad":$manyValues""")}""",
      s"""$filter,"inputResponses":{"k":"$Megabyte"},${meta()}""",
      s"""$filter,"requestState":"$Megabyte",${meta()}""",
      s"""$filter,${meta(s"""{"experimental":{"k":"$Megabyte"}}""")}""",
      s""""notifications":{"resourceSubscriptions":["$Megabyte"]},${meta()}"""
    )
    run(for
      router <- server.buildRouter
      session <- Session.make("budget")
      replies <- ZIO.foreach(requests)(params =>
        router.dispatch(session, request("l", "subscriptions/listen", params))
      )
      sent <- session.outbound.size
    yield
      replies.foreach { reply =>
        val text = reply.fold("")(_.toJson)
        assert(text.contains("-32602"))
        assert(text.length < 1000)
      }
      assert(sent == 0)
      assert(server.changeHub.registry.listenerCount == 0))
  }

  test("events/stream refuses a request that would keep more than its budget") {
    val server = McpServer("Budget", "1.0.0")
    val event = McpEvent[ChangeArgs, StreamData]("thing", "A thing").push((_, _) =>
      ZIO.succeed(EventFeed.live(ZStream.never))
    )
    run(for
      _ <- server.event(event)
      router <- server.buildRouter
      session <- Session.make("budget")
      reply <- router.dispatch(
        session,
        request("e", "events/stream", s""""name":"thing",${meta(extra = s""","pad":"$Megabyte"""")}""")
      )
    yield
      val text = reply.fold("")(_.toJson)
      assert(text.contains("-32602"))
      assert(text.length < 1000))
  }

  test("a listen acknowledged for nothing counts towards the caps on a server with default settings") {
    val server = McpServer("Defaults", "1.0.0")
    val cap = McpServerSettings().changeNotifications.maxListenersPerClient
    val quiet = s""""notifications":{},${meta()}"""
    run(for
      router <- server.buildRouter
      session <- Session.makeRequestScoped("defaults", clientKey = Some("10.0.0.1"))
      other <- Session.makeRequestScoped("other", clientKey = Some("10.0.0.2"))
      count = Eventually("listeners")(ZIO.succeed(server.changeHub.registry.listenerCount))
      open <- ZIO.foreach(List.range(0, cap))(n =>
        router.dispatch(session, request(s"q$n", "subscriptions/listen", quiet)).fork
      )
      _ <- count(_ == cap)
      refused <- router.dispatch(session, request("over", "subscriptions/listen", quiet))
      elsewhere <- router.dispatch(other, request("o", "subscriptions/listen", quiet)).fork
      _ <- count(_ == cap + 1)
      // The slots go back, whether the transport or the client ends the request.
      _ <- elsewhere.interrupt
      _ <- router.dispatch(
        session,
        parsed(
          """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":"q0"}}"""
        )
      )
      _ <- count(_ == cap - 1)
      _ <- ZIO.foreachDiscard(open)(_.interrupt)
      _ <- count(_ == 0)
    yield assert(refused.exists(_.toJson.contains("-32003"))))
  }

  /** Run a request with an HTTP reply channel nobody reads. */
  private def unread(router: McpRouter[Any], channel: ReplyChannel, message: JsonRpcMessage) =
    Session
      .makeRequestScoped("unread")
      .flatMap(session => session.runWithSink(channel)(router.dispatch(session, message)).forkDaemon)

  test("a listen stream that is not read is cut off: nothing it was sent is kept") {
    val uris = (1 to 4).map(n => s"test://cut/$n").toList
    val server = McpServer(
      "Cut",
      "1.0.0",
      McpServerSettings(
        limits = LimitSettings(maxOutboundMessages = 2),
        changeNotifications = ChangeNotificationSettings.all
      )
    )
    run(for
      _ <- ZIO.foreachDiscard(uris)(uri => server.resource(McpStaticResource(uri)("x")))
      router <- server.buildRouter
      channel <- ReplyChannel.make(2)
      cut <- Promise.make[Nothing, Unit]
      _ <- channel.onCutOff(cut.succeed(()).unit)
      filter = s""""notifications":{"resourceSubscriptions":${uris.toJson}},${meta()}"""
      reply <- unread(router, channel, request("cut", "subscriptions/listen", filter))
      _ <- Eventually("the listener")(ZIO.succeed(server.changeHub.registry.listenerCount))(_ == 1)
      publisher <- ZIO.foreachDiscard(uris)(server.notifyResourceUpdated).forever.fork
      _ <- cut.await
      _ <- reply.join
      _ <- publisher.interrupt
      left <- channel.closeAndDrain
    yield
      assert(left.isEmpty)
      assert(server.changeHub.registry.listenerCount == 0))
  }

  test("an events stream that is not read is cut off: nothing it was sent is kept") {
    val clock = new ManualClock()
    val server =
      McpServer("Cut", "1.0.0", McpServerSettings(limits = LimitSettings(maxOutboundMessages = 2)))
    val busy = McpEvent[ChangeArgs, StreamData]("busy", "Never quiet").push((_, _) =>
      ZIO.succeed(
        EventFeed.live(ZStream.repeat(EventOccurrence("e", Instant.EPOCH, StreamData("e"))))
      )
    )
    run(for
      _ <- server.event(busy)
      router <- server.buildRouterOn(clock)
      channel <- ReplyChannel.make(2)
      cut <- Promise.make[Nothing, Unit]
      _ <- channel.onCutOff(cut.succeed(()).unit)
      params = s""""name":"busy","heartbeatMs":1000,${meta()}"""
      reply <- unread(router, channel, request("e", "events/stream", params))
      ticking <- (clock.awaitSleeping(20.millis) *> clock.advance(20.millis)).forever.fork
      _ <- cut.await
      _ <- reply.join
      _ <- ticking.interrupt
      left <- channel.closeAndDrain
    yield assert(left.isEmpty))
  }

  // ---- notifications/tasks ----

  private val declaringTasks = s"""{"extensions":{"${Tasks.ExtensionId}":{}}}"""

  test("tasks/update on a finished task tells no listener; an unread listener holds one result") {
    val server = McpServer("Tasks", "1.0.0", McpServerSettings(tasks = TaskSettings(enabled = true)))
    val big = "r" * 10000
    val tool = McpTool[ChangeArgs, String](name = "big")(_ => big).withTaskSupport(TaskSupport.Optional)
    run(for
      _ <- server.tool(tool)
      router <- server.buildRouter
      caller <- Session.make("caller")
      send = (method: String, params: String) =>
        router
          .dispatch(caller, request("c", method, s"$params,${meta(declaringTasks)}"))
          .map(_.fold("")(_.toJson))
      created <- send("tools/call", """"name":"big","arguments":{}""")
      id = """"taskId":"([^"]+)"""".r.findFirstMatchIn(created).map(_.group(1)).getOrElse("")
      _ <- Eventually("the task is done")(send("tasks/get", s""""taskId":"$id""""))(
        _.contains(""""completed"""")
      )
      channel <- ReplyChannel.make(256)
      listen = s""""notifications":{"taskIds":["$id"]},${meta(declaringTasks)}"""
      reply <- unread(router, channel, request("l", "subscriptions/listen", listen))
      acknowledged <- channel.take
      initial <- channel.take
      updates = send("tasks/update", s""""taskId":"$id","inputResponses":{"nope":{}}""")
      acks <- ZIO.foreach(List.range(0, 300))(_ => updates)
      pending = server.changeHub.registry.listeners.map(_.pendingCount).sum
      afterUpdates <- channel.size
      // Changes that are real, with nobody reading: one notification waits, the rest are one topic.
      topic = Topic.task(id)
      _ <- server.changeHub.registry.publish(topic)
      _ <- Eventually("one notification")(channel.size)(_ == 1)
      _ <- server.changeHub.registry.publish(topic).repeatN(300)
      _ <- ZIO.yieldNow.repeatN(100)
      unreadNow <- channel.size
      // Once it is read the listener hears of the later changes.
      _ <- channel.take *> channel.take
      _ <- reply.interrupt
    yield
      assert(acknowledged.toJson.contains(id))
      assert(initial.toJson.contains(big))
      assert(acks.forall(_.contains(""""result"""")))
      assert(pending == 0)
      assert(afterUpdates == 0)
      assert(unreadNow == 1))
  }

  // ---- legacy sessions ----

  test("notifications/initialized interrupted at any step leaves nothing behind its session") {
    val server =
      McpServer("Steps", "1.0.0", McpServerSettings(changeNotifications = ChangeNotificationSettings.all))

    /** Interrupts the fiber it supervises at its `at`-th step. */
    final class InterruptAt(at: Int) extends Supervisor[Unit]:
      val steps = new java.util.concurrent.atomic.AtomicInteger(0)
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
      override def onEffect[E, A](fiber: Fiber.Runtime[E, A], effect: ZIO[?, ?, ?])(implicit
          unsafe: Unsafe
      ): Unit =
        if steps.incrementAndGet() == at then
          val _ = Runtime.default.unsafe.run(fiber.interruptAsFork(FiberId.None))

    val stepping = Runtime(
      Runtime.default.environment,
      Runtime.default.fiberRefs,
      RuntimeFlags.enable(Runtime.default.runtimeFlags)(RuntimeFlag.OpSupervision)
    )
    val initialized = parsed("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")

    def from(router: McpRouter[Any], at: Int): UIO[(Int, List[Int])] =
      for
        session <- Session.make(s"step-$at")
        supervisor = new InterruptAt(at)
        fiber <- ZIO.succeed(
          Unsafe.unsafe(implicit unsafe =>
            stepping.unsafe.fork(router.dispatch(session, initialized).supervised(supervisor))
          )
        )
        _ <- fiber.await
        _ <- session.terminate
        left = server.changeHub.registry.attachedCount
        rest <-
          if supervisor.steps.get() < at then ZIO.succeed((at, Nil)) else from(router, at + 1)
      yield (rest._1, left :: rest._2)

    run(server.buildRouter.flatMap(from(_, 1)).map { (steps, left) =>
      assert(steps > 10)
      assert(left.forall(_ == 0))
    })
  }
