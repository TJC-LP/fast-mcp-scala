package com.tjclp.fastmcp.server.router

import java.time.Instant

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.*
import zio.json.ast.Json
import zio.stream.ZStream

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.jsonrpc.{JsonRpcMessage, McpError}
import com.tjclp.fastmcp.server.transport.MessageLoop
import com.tjclp.fastmcp.testkit.ManualClock

case class StreamFilter(only: Option[String])
case class StreamData(id: String)

/** `events/stream` at the router (TJC-7023): the messages of a stream and their order, heartbeats,
  * how a stream ends, push on top of a poll source, the caps, and `notifications/events/list_changed`.
  * Compiled into the JVM, Scala.js and Scala Native test modules.
  *
  * Time is a [[ManualClock]]. A message is awaited on the queue it is written to; "this was not sent"
  * is shown by causing something later and finding that next.
  */
class EventStreamsSpec extends AsyncFunSuite:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def run[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    // Not a measure of anything: a stream that never ends fails its test, not the whole run.
    val bounded = effect.timeoutFail(new RuntimeException("the test did not finish"))(60.seconds)
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(bounded))

  private type Update = EventUpdate[StreamData]

  /** A source the test feeds: `None` ends it, `Left` fails it. */
  private final class Source(queue: Queue[Option[Either[Throwable, Update]]], val closed: Ref[Int]):
    def emit(update: Update): UIO[Unit] = queue.offer(Some(Right(update))).unit
    def fail(error: Throwable): UIO[Unit] = queue.offer(Some(Left(error))).unit
    def end: UIO[Unit] = queue.offer(None).unit

    def updates: ZStream[Any, Throwable, Update] =
      ZStream.fromQueue(queue, 1).collectWhileSome.mapZIO(ZIO.fromEither(_))

    def event(cursor: Option[String], truncated: Boolean = false): McpEvent[StreamFilter, StreamData, Any] =
      McpEvent[StreamFilter, StreamData]("thing", "A thing happened").push { (_, _) =>
        ZIO.acquireRelease(ZIO.unit)(_ => closed.update(_ + 1)).as(EventFeed(cursor, updates, truncated))
      }

  private val source: UIO[Source] =
    Queue
      .unbounded[Option[Either[Throwable, Update]]]
      .zipWith(Ref.make(0))(new Source(_, _))

  private def happened(
      id: String,
      cursor: Option[String] = None,
      at: Instant = Instant.EPOCH
  ): Update = EventUpdate.Event(EventOccurrence(id, at, StreamData(id), cursor = cursor))

  private def request(id: String, params: String, method: String = "events/stream"): JsonRpcMessage =
    MessageLoop
      .parseFrame(
        s"""{"jsonrpc":"2.0","id":"$id","method":"$method","params":{$params,"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
      )
      .merge

  /** One connection to a server on a clock of its own. */
  private final class Client(
      val server: McpServer[Any],
      val router: McpRouter[Any],
      val clock: ManualClock,
      val session: Session
  ):
    def next: UIO[String] = session.outbound.take.map(_.toJson)

    def call(id: String, params: String, method: String = "events/stream"): UIO[String] =
      router.dispatch(session, request(id, params, method)).map(_.fold("(no reply)")(_.toJson))

    def open(id: String = "s", params: String = """"name":"thing""""): UIO[Fiber[Nothing, String]] =
      call(id, params).forkDaemon

    def quiet(duration: Duration): UIO[Unit] = clock.awaitSleeping(duration) *> clock.advance(duration)

  private def client(
      settings: EventSettings,
      events: McpEvent[?, ?, Any]*
  ): Task[Client] =
    val clock = new ManualClock()
    val server = McpServer("Streams", "1.0.0", McpServerSettings(events = settings))
    for
      _ <- ZIO.foreachDiscard(events)(server.event(_))
      router <- server.buildRouterOn(clock)
      session <- Session.make("streams")
    yield new Client(server, router, clock, session)

  private def notification(name: String, fields: String, id: String = "s"): String =
    val members = if fields.isEmpty then "" else s"$fields,"
    s"""{"jsonrpc":"2.0","method":"notifications/events/$name","params":{$members"_meta":{"io.modelcontextprotocol/subscriptionId":"$id"}}}"""

  private def active(cursor: String, truncated: Boolean = false, heartbeatMs: Long = 30000): String =
    notification("active", s""""cursor":$cursor,"truncated":$truncated,"heartbeatMs":$heartbeatMs""")

  private def event(id: String, cursor: String, at: Instant = Instant.EPOCH): String =
    notification(
      "event",
      s""""eventId":"$id","name":"thing","timestamp":"$at","data":{"id":"$id"},"cursor":$cursor"""
    )

  private def closedWell(reply: String): Boolean =
    reply.contains(""""resultType":"complete"""") &&
      reply.contains(""""io.modelcontextprotocol/subscriptionId":"s"""") && reply.contains(""""id":"s"""")

  // ---- the stream ----

  test("a stream is confirmed first, then carries each event with its cursor and the request id") {
    run(for
      from <- source
      c <- client(EventSettings(), from.event(Some("c0")))
      reply <- c.open()
      confirmed <- c.next
      _ <- from.emit(happened("e1", Some("c1")))
      first <- c.next
      // No cursor of its own: the last position known, never one that is ahead.
      _ <- from.emit(happened("e2"))
      second <- c.next
      _ <- from.end
      last <- reply.join
      released <- from.closed.get
    yield
      assert(confirmed == active("\"c0\""))
      assert(first == event("e1", "\"c1\""))
      assert(second == event("e2", "\"c1\""))
      assert(closedWell(last))
      assert(released == 1))
  }

  test("an event type without replay reports null cursors everywhere") {
    run(for
      from <- source
      c <- client(EventSettings(), from.event(None))
      reply <- c.open()
      confirmed <- c.next
      _ <- from.emit(happened("e1"))
      first <- c.next
      _ <- c.quiet(30.seconds)
      beat <- c.next
      _ <- reply.interrupt
    yield
      assert(confirmed == active("null"))
      assert(first == event("e1", "null"))
      assert(beat == notification("heartbeat", """"cursor":null""")))
  }

  test("an occurrence's _meta is kept beside the subscription id, which it cannot replace") {
    run(for
      from <- source
      c <- client(EventSettings(), from.event(None))
      reply <- c.open()
      _ <- c.next
      _ <- from.emit(
        EventUpdate.Event(
          EventOccurrence(
            "e",
            Instant.EPOCH,
            StreamData("e"),
            Some(Map("k" -> Json.Bool(true), ChangeHub.SubscriptionIdKey -> Json.Str("forged")))
          )
        )
      )
      sent <- c.next
      _ <- reply.interrupt
    yield
      assert(sent.contains(""""k":true"""))
      assert(sent.contains(""""io.modelcontextprotocol/subscriptionId":"s""""))
      assert(!sent.contains("forged")))
  }

  test("what the client asks for reaches the source: arguments, cursor, maxAgeMs") {
    run(for
      seen <- Queue.unbounded[(Option[String], Option[String], Boolean)]
      recording = McpEvent[StreamFilter, StreamData]("thing", "A thing").push { (subscription, _) =>
        seen
          .offer(
            (subscription.arguments.only, subscription.cursor, subscription.notBefore.isDefined)
          )
          .as(EventFeed(Some("c"), ZStream.empty))
      }
      c <- client(EventSettings(), recording)
      _ <- c.call("a", """"name":"thing","arguments":{"only":"x"},"cursor":"c9","maxAgeMs":1000""")
      // maxAgeMs means nothing without a cursor.
      _ <- c.call("b", """"name":"thing","cursor":null,"maxAgeMs":1000""")
      calls <- seen.takeAll
    yield assert(calls == Chunk((Some("x"), Some("c9"), true), (None, None, false))))
  }

  // ---- heartbeats ----

  test("a heartbeat is sent after a quiet interval, with the position checked so far") {
    run(for
      from <- source
      c <- client(EventSettings(), from.event(Some("c0")))
      reply <- c.open()
      _ <- c.next
      // An event 20 s in puts the heartbeat off to 50 s.
      _ <- c.clock.awaitSleeping(30.seconds) *> c.clock.advance(20.seconds)
      _ <- from.emit(happened("e1", Some("c1")))
      _ <- c.next
      _ <- c.clock.advance(10.seconds)
      // The timer that woke at 30 s went back to sleep for the 20 s that are left.
      _ <- c.quiet(20.seconds)
      first <- c.next
      // A position is not a message: the next heartbeat carries it.
      _ <- from.emit(EventUpdate.Position("c2"))
      _ <- from.emit(EventUpdate.Problem(new RuntimeException("seen")))
      problem <- c.next
      _ <- c.quiet(30.seconds)
      second <- c.next
      _ <- reply.interrupt
    yield
      assert(first == notification("heartbeat", """"cursor":"c1""""))
      assert(problem.contains("notifications/events/error"))
      assert(second == notification("heartbeat", """"cursor":"c2"""")))
  }

  test("the suggested heartbeat interval is granted within the server's bounds") {
    def granted(settings: EventSettings, heartbeat: String) =
      for
        from <- source
        c <- client(settings, from.event(None))
        reply <- c.open(params = s""""name":"thing"$heartbeat""")
        confirmed <- c.next
        _ <- reply.interrupt
      yield confirmed
    run(for
      default <- granted(EventSettings(), "")
      asked <- granted(EventSettings(), ""","heartbeatMs":15000""")
      low <- granted(EventSettings(), ""","heartbeatMs":1""")
      high <- granted(EventSettings(), s""","heartbeatMs":${Long.MaxValue}""")
      own <- granted(EventSettings(heartbeat = java.time.Duration.ofSeconds(5)), "")
    yield assert(
      List(default, asked, low, high, own) ==
        List(30000L, 15000L, 1000L, 60000L, 5000L).map(ms => active("null", heartbeatMs = ms))
    ))
  }

  // ---- refusals ----

  test("a subscription that is not valid is an error reply, and nothing is streamed") {
    val refusing = McpEvent[Unit, StreamData]("refusing", "An event")
      .push((_, _) => ZIO.fail(McpError.forbidden("not yours")))
    val polled = McpEvent[Unit, StreamData]("polled", "An event")
      .poll((_, _) => ZIO.succeed("0"))((_, _) => ZIO.succeed(EventBatch(Nil, "0")))
    val asking = McpEvent[Unit, StreamData]("asking", "An event").push { (_, ctx) =>
      ctx.listRoots().as(EventFeed(None, ZStream.empty))
    }
    val bad = List(
      """"name":"nope"""" -> "-32023",
      """"name":"refusing"""" -> "-32024",
      """"name":"polled"""" -> """-32026,"message":"Event 'polled' does not offer push delivery","data":{"feature":"deliveryMode","value":"push"}""",
      """"name":"asking"""" -> "-32021",
      """"name":1""" -> "-32602",
      """"name":"thing","arguments":{"only":1}""" -> "-32602",
      """"name":"thing","heartbeatMs":0""" -> "-32602",
      """"name":"thing","heartbeatMs":1.5""" -> "-32602",
      """"name":"thing","cursor":1""" -> "-32602",
      """"name":"thing","maxAgeMs":-1""" -> "-32602"
    )
    run(for
      from <- source
      c <- client(EventSettings(), from.event(None), refusing, polled, asking)
      replies <- ZIO.foreach(bad)((params, _) => c.call("x", params))
      pushOnly <- c.call("y", """"name":"thing"""", "events/poll")
      // With the capability declared there is still no way to ask from a stream.
      asked <- c.router
        .dispatch(
          c.session,
          MessageLoop
            .parseFrame(
              """{"jsonrpc":"2.0","id":"w","method":"events/stream","params":{"name":"asking","_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{"roots":{}}}}}"""
            )
            .merge
        )
        .map(_.fold("(no reply)")(_.toJson))
      sent <- c.session.outbound.size
      listed <- c.call("z", """"cursor":null""", "events/list")
    yield
      replies.zip(bad).foreach { case (reply, (params, code)) =>
        assert(reply.contains(s""""code":$code"""), s"$params: $reply")
      }
      assert(pushOnly.contains("""-32026"""))
      assert(asked.contains(""""code":-32603"""), asked)
      assert(sent == 0)
      assert(listed.contains(""""delivery":["push"]"""))
      assert(listed.contains(""""delivery":["poll"]""")))
  }

  // ---- how a stream ends ----

  test("an error that revokes the subscription is sent as terminated, then the stream is closed") {
    run(for
      from <- source
      c <- client(EventSettings(), from.event(Some("c0")))
      reply <- c.open()
      _ <- c.next
      _ <- from.fail(McpError.forbidden("Access revoked"))
      ended <- c.next
      last <- reply.join
    yield
      assert(
        ended == notification("terminated", """"error":{"code":-32024,"message":"Access revoked"}""")
      )
      assert(closedWell(last)))
  }

  test("any other failure is an error, and closes the stream without ending the subscription") {
    val failures = List(new RuntimeException("down"), new IllegalArgumentException("bug"))
    run(ZIO.foreach(failures) { failure =>
      for
        from <- source
        c <- client(EventSettings(), from.event(Some("c0")))
        reply <- c.open()
        _ <- c.next
        _ <- from.fail(failure)
        ended <- c.next
        last <- reply.join
      yield
        assert(ended.contains("notifications/events/error"), ended)
        assert(closedWell(last))
    }.as(succeed))
  }

  test("a problem the source recovers from is reported, and the stream goes on") {
    run(for
      from <- source
      c <- client(EventSettings(), from.event(None))
      reply <- c.open()
      _ <- c.next
      _ <- from.emit(EventUpdate.Problem(new RuntimeException("Gmail API 503")))
      problem <- c.next
      _ <- from.emit(happened("e1"))
      after <- c.next
      _ <- reply.interrupt
    yield
      assert(
        problem == notification("error", """"error":{"code":-32603,"message":"Internal error"}""")
      )
      assert(after == event("e1", "null")))
  }

  test("notifications/cancelled ends the stream without a reply and releases the source") {
    run(for
      from <- source
      c <- client(EventSettings(maxStreams = 1), from.event(None))
      reply <- c.open()
      _ <- c.next
      _ <- MessageLoop.handleFrame(
        c.router,
        c.session,
        """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":"s"}}"""
      )
      last <- reply.join
      released <- from.closed.get
      // Its place is free again.
      again <- c.open()
      confirmed <- c.next
      _ <- again.interrupt
    yield
      assert(last == "(no reply)")
      assert(released == 1)
      assert(confirmed == active("null")))
  }

  test("the end of stdin ends the stream without a reply") {
    run(for
      from <- source
      c <- client(EventSettings(), from.event(None))
      reply <- c.open()
      _ <- c.next
      _ <- c.session.closeInbound
      last <- reply.join
      released <- from.closed.get
    yield assert(last == "(no reply)" && released == 1))
  }

  // ---- gaps ----

  test("a gap is a new confirmation with truncated, reported once until the next event") {
    run(for
      from <- source
      c <- client(EventSettings(), from.event(Some("c0")))
      reply <- c.open()
      _ <- c.next
      _ <- from.emit(EventUpdate.Gap("c5"))
      first <- c.next
      _ <- from.emit(EventUpdate.Gap("c6"))
      _ <- from.emit(happened("e7", Some("c7")))
      event7 <- c.next
      _ <- from.emit(EventUpdate.Gap("c8"))
      second <- c.next
      _ <- reply.interrupt
    yield
      assert(first == active("\"c5\"", truncated = true))
      assert(event7 == event("e7", "\"c7\""))
      assert(second == active("\"c8\"", truncated = true)))
  }

  test("events older than maxAgeMs are not replayed, and the client learns of the gap") {
    run(for
      from <- source
      now <- Clock.instant
      c <- client(EventSettings(), from.event(Some("c0")))
      reply <- c.open(params = """"name":"thing","cursor":"c0","maxAgeMs":3600000""")
      confirmed <- c.next
      _ <- from.emit(happened("old1", Some("c1")))
      _ <- from.emit(happened("old2", Some("c2")))
      _ <- from.emit(happened("new", Some("c3"), now))
      gap <- c.next
      recent <- c.next
      _ <- reply.interrupt
    yield
      assert(confirmed == active("\"c0\""))
      assert(gap == active("\"c1\"", truncated = true))
      assert(recent == event("new", "\"c3\"", now)))
  }

  // ---- push from a poll source ----

  /** A log whose cursor is the number of entries read; `fail` makes the next poll fail. */
  private final class Log(entries: Ref[Vector[String]], failing: Ref[Option[Throwable]]):
    def add(id: String): UIO[Unit] = entries.update(_ :+ id)
    def failNext(error: Throwable): UIO[Unit] = failing.set(Some(error))

    val event: McpEvent[Unit, StreamData, Any] =
      McpEvent[Unit, StreamData]("thing", "A thing happened")
        .withMaxEvents(2)
        // The order of the two does not matter.
        .pushFromPoll(5.seconds)
        .poll((_, _) => entries.get.map(_.length.toString)) { (request, _) =>
          for
            failure <- failing.getAndSet(None)
            _ <- ZIO.foreachDiscard(failure)(ZIO.fail(_))
            all <- entries.get
            // Anything but a number stands for a position that fell out of retention.
            from = request.cursor.toIntOption
            page = all.zipWithIndex.drop(from.getOrElse(0)).take(request.maxEvents)
            end = from.getOrElse(0) + page.length
          yield EventBatch(
            page.toList.map((id, _) => EventOccurrence(id, Instant.EPOCH, StreamData(id))),
            end.toString,
            hasMore = end < all.length,
            truncated = from.isEmpty
          )
        }

  private def log(ids: String*): UIO[Log] =
    Ref.make(ids.toVector).zipWith(Ref.make(Option.empty[Throwable]))(new Log(_, _))

  test("pushFromPoll starts from now and pushes what each poll finds") {
    run(for
      entries <- log("a", "b")
      c <- client(EventSettings(), entries.event)
      listed <- c.call("l", """"cursor":null""", "events/list")
      reply <- c.open()
      confirmed <- c.next
      _ <- entries.add("c") *> entries.add("d") *> entries.add("e")
      _ <- c.quiet(5.seconds)
      // Two pages, the second without waiting. Only the end of a page has a position of its own.
      sent <- c.next.replicateZIO(3)
      _ <- entries.failNext(new RuntimeException("db down"))
      _ <- c.quiet(5.seconds)
      problem <- c.next
      _ <- entries.add("f")
      _ <- c.quiet(5.seconds)
      later <- c.next
      _ <- entries.failNext(McpError.forbidden("Access revoked"))
      _ <- c.quiet(5.seconds)
      ended <- c.next
      last <- reply.join
    yield
      assert(listed.contains(""""delivery":["poll","push"]"""))
      assert(confirmed == active("\"2\""))
      assert(sent.toList == List(event("c", "\"2\""), event("d", "\"4\""), event("e", "\"5\"")))
      assert(problem == notification("error", """"error":{"code":-32603,"message":"Internal error"}"""))
      assert(later == event("f", "\"6\""))
      assert(ended.contains("notifications/events/terminated"))
      assert(closedWell(last)))
  }

  test("pushFromPoll resumes after the client's cursor, and reports one that is out of retention") {
    run(for
      entries <- log("a", "b", "c")
      c <- client(EventSettings(), entries.event)
      reply <- c.open(params = """"name":"thing","cursor":"1"""")
      resumed <- c.next.replicateZIO(3)
      _ <- reply.interrupt
      lost <- c.open(params = """"name":"thing","cursor":"gone"""")
      fresh <- c.next.replicateZIO(4)
      _ <- lost.interrupt
      _ <- entries.failNext(McpError.invalidParams("not a cursor of mine"))
      refused <- c.call("x", """"name":"thing","cursor":"1"""")
    yield
      assert(resumed.toList == List(active("\"1\""), event("b", "\"1\""), event("c", "\"3\"")))
      // Until the first page is delivered the old cursor is the only one that loses nothing.
      assert(
        fresh.toList == List(
          active("\"gone\"", truncated = true),
          event("a", "\"gone\""),
          event("b", "\"2\""),
          event("c", "\"3\"")
        )
      )
      assert(refused.contains("-32602")))
  }

  test("a quiet poll moves the cursor of the next heartbeat") {
    val moving = Ref.make(0).map { calls =>
      McpEvent[Unit, StreamData]("thing", "An event")
        .poll((_, _) => ZIO.succeed("0"))((_, _) =>
          calls.updateAndGet(_ + 1).map(n => EventBatch(Nil, n.toString))
        )
        .pushFromPoll(20.seconds)
    }
    run(for
      event <- moving
      c <- client(EventSettings(), event)
      reply <- c.open()
      _ <- c.next
      // The heartbeat timer too: one that parks after an advance would sleep from the new reading.
      _ <- c.clock.awaitSleeping(30.seconds)
      _ <- c.quiet(20.seconds)
      // Back asleep: the first poll is over, and its position was handed on before.
      _ <- c.clock.awaitSleeping(20.seconds)
      _ <- c.clock.advance(10.seconds)
      beat <- c.next
      _ <- reply.interrupt
    yield assert(beat == notification("heartbeat", """"cursor":"1"""")))
  }

  // ---- bounds ----

  test("streams are capped per server and per client, with -32025") {
    def refusedBy(settings: EventSettings) =
      for
        from <- source
        c <- client(settings, from.event(None))
        first <- c.open("one")
        _ <- c.next
        second <- c.call("two", """"name":"thing"""")
        _ <- first.interrupt
      yield second
    run(for
      server <- refusedBy(EventSettings(maxStreams = 1))
      perClient <- refusedBy(EventSettings(maxStreamsPerClient = 1))
    yield List(server, perClient).foldLeft(succeed) { (_, reply) =>
      assert(reply.contains("-32025"))
      assert(reply.contains(""""data":{"limit":"subscriptions","max":1}"""))
    })
  }

  test("the caps are the server's, whichever of its transports a stream was opened on") {
    run(for
      from <- source
      c <- client(EventSettings(maxStreams = 1), from.event(None))
      first <- c.open("one")
      _ <- c.next
      // A second transport of the same server: a router and a session of its own.
      router <- c.server.buildRouterOn(c.clock)
      session <- Session.make("elsewhere")
      second <- router.dispatch(session, request("two", """"name":"thing""""))
      _ <- first.interrupt
    yield assert(second.exists(_.toJson.contains("-32025"))))
  }

  test("a client that stops reading its reply stream is waited for, then let go") {
    val limits = LimitSettings(maxOutboundMessages = 2)
    val clock = new ManualClock()
    run(for
      from <- source
      server = McpServer("Slow", "1.0.0", McpServerSettings(limits = limits))
      _ <- server.event(from.event(None))
      router <- server.buildRouterOn(clock)
      session <- Session.makeRequestScoped("slow")
      sink <- Queue.unbounded[JsonRpcMessage]
      reply <- session
        .runWithSink(sink)(
          router.dispatch(session, request("s", """"name":"thing","heartbeatMs":1000"""))
        )
        .forkDaemon
      _ <- ZIO.foreachDiscard(List("e1", "e2", "e3"))(id => from.emit(happened(id)))
      // The confirmation and e1 fill the backlog; e2 waits for room and gets it.
      _ <- clock.awaitSleeping(20.millis)
      first <- sink.take
      _ <- clock.advance(20.millis)
      _ <- clock.awaitSleeping(20.millis)
      // e3 waits for a heartbeat interval in vain.
      _ <- (clock.awaitSleeping(20.millis) *> clock.advance(20.millis)).repeatN(60).fork
      last <- reply.join
      rest <- sink.takeAll
    yield
      assert(first.toJson.contains("notifications/events/active"))
      assert(rest.map(_.toJson).toList == List(event("e1", "null"), event("e2", "null")))
      assert(last.exists(message => closedWell(message.toJson))))
  }

  // ---- notifications/events/list_changed ----

  test("events.listChanged is declared, acknowledged and published by registration") {
    run(for
      from <- source
      on <- client(EventSettings(listChanged = true))
      discover <- on.call("d", """"x":1""", "server/discover")
      listed <- on.call("l", """"x":1""", "events/list")
      filter = """"notifications":{"eventsListChanged":true}"""
      reply <- on.call("n", filter, "subscriptions/listen").forkDaemon
      acknowledged <- on.next
      _ <- on.server.event(from.event(None))
      changed <- on.next
      _ <- on.server.notifyEventsListChanged
      again <- on.next
      _ <- reply.interrupt
      off <- client(EventSettings(), from.event(None))
      offReply <- off.call("n", filter, "subscriptions/listen").forkDaemon
      declined <- off.next
      _ <- offReply.interrupt
    yield
      assert(discover.contains(""""io.modelcontextprotocol/events":{"listChanged":true}"""))
      assert(listed.contains(""""events":[]"""))
      assert(acknowledged.contains(""""notifications":{"eventsListChanged":true}"""))
      assert(changed == notification("list_changed", "", "n"))
      assert(again == changed)
      assert(declined.contains(""""notifications":{}""")))
  }

  // ---- registration ----

  test("pushFromPoll without a poll source is refused, as are settings that make no sense") {
    val bare = McpEvent[Unit, StreamData]("bare", "An event").pushFromPoll(1.second)
    val second = java.time.Duration.ofSeconds(1)
    assertThrows[IllegalArgumentException](bare.pushFromPoll(Duration.Zero))
    assertThrows[IllegalArgumentException](EventSettings(heartbeat = second.multipliedBy(61)))
    assertThrows[IllegalArgumentException](EventSettings(minHeartbeat = java.time.Duration.ZERO))
    assertThrows[IllegalArgumentException](EventSettings(maxStreams = 0))
    assertThrows[IllegalArgumentException](EventSettings(maxStreamsPerClient = 0))
    run(McpServer("S").event(bare).either.map { result =>
      assert(result.left.exists(_.getMessage.contains("needs a source attached with `poll`")))
    })
  }

  test("a push source can need an environment, beside the one its poll source needs") {
    val both: McpEvent[Unit, StreamData, Int & String] =
      McpEvent[Unit, StreamData]("thing", "An event")
        .poll((_, _) => ZIO.serviceWith[Int](_.toString))((_, _) =>
          ZIO.succeed(EventBatch(Nil, "0"))
        )
        .push((_, _) => ZIO.serviceWith[String](name => EventFeed(Some(name), ZStream.empty)))
    val server = McpServer.typed[Int & String]("S")
    run(
      (for
        _ <- server.event(both)
        router <- server.buildRouter
        session <- Session.make("env")
        _ <- router.dispatch(session, request("s", """"name":"thing""""))
        confirmed <- session.outbound.take
      yield assert(confirmed.toJson == active("\"db\"")))
        .provide(ZLayer.succeed(1), ZLayer.succeed("db"))
    )
  }
