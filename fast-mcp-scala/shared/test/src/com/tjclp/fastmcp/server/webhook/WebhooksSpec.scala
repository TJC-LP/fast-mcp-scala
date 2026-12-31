package com.tjclp.fastmcp.server.webhook

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.*
import zio.json.ast.Json
import zio.stream.ZStream

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.core.skills.Sha256
import com.tjclp.fastmcp.jsonrpc.{JsonFields, McpError}
import com.tjclp.fastmcp.server.router.{McpRouter, Session}
import com.tjclp.fastmcp.server.transport.MessageLoop
import com.tjclp.fastmcp.server.webhook.WebhookTransport.{Failure, Response}
import com.tjclp.fastmcp.testkit.{Eventually, ManualClock}

case class HookFilter(only: Option[String], limit: Option[Int])
case class HookData(id: String)

/** Webhook delivery at the router (TJC-7024), against an endpoint the test answers for. Compiled
  * into the JVM, Scala.js and Scala Native test modules; the HTTPS clients have their own tests.
  *
  * Time is a [[ManualClock]]. A request is awaited on the queue the endpoint puts it in; "this was
  * not sent" is shown by causing something later and finding that next.
  */
class WebhooksSpec extends AsyncFunSuite:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def run[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    // Not a measure of anything: a hang fails its test, not the whole run.
    val bounded = effect.disconnect.timeoutFail(new RuntimeException("the test did not finish"))(60.seconds)
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(bounded))

  // ---- the endpoint ----

  private final case class Call(
      address: String,
      headers: Map[String, String],
      body: String,
      reply: Promise[Failure, Response]
  ):
    def id: String = headers("webhook-id")
    def json: Json = body.fromJson[Json].getOrElse(fail(body))
    def field(name: String): Option[Json] = JsonFields.get(json, name)
    def text(name: String): String =
      field(name).collect { case Json.Str(value) => value }.getOrElse(fail(s"$name in $body"))
    def answer(status: Int, body: String = ""): UIO[Unit] =
      reply.succeed(Response(status, body.getBytes(UTF_8))).unit
    def refuse(failure: Failure): UIO[Unit] = reply.fail(failure).unit
    def crash: UIO[Unit] = reply.die(new IllegalArgumentException("a defect")).unit

    /** Whether the header has exactly the signatures of `secrets`. */
    def signedBy(secrets: String*): Boolean =
      headers("webhook-signature") == WebhookSignature.header(
        Sha256.digest,
        secrets.toList.flatMap(WebhookSignature.key),
        id,
        headers("webhook-timestamp").toLong,
        body.getBytes(UTF_8)
      )

  /** A fiber-local value of a request, as its headers are. */
  private val Requests: FiberRef[String] =
    Unsafe.unsafe(implicit unsafe => FiberRef.unsafe.make("none"))

  private val Public = IpAddress.parse("93.184.216.34").toList

  /** `echo`: answer challenges at once, and only count them. */
  private final class Endpoint(
      calls: Queue[Call],
      val addresses: Ref[List[IpAddress]],
      val echo: Ref[Boolean],
      val challenges: Ref[Int],
      // What `Requests` was when a message that is no challenge was sent.
      val sentIn: Ref[List[String]]
  ) extends WebhookTransport:
    def next: UIO[Call] = calls.take

    private[fastmcp] def resolve(host: String): Task[List[IpAddress]] = addresses.get

    private[fastmcp] def post(
        address: IpAddress,
        url: WebhookUrl,
        headers: List[(String, String)],
        body: Array[Byte],
        timeout: Duration
    ): IO[Failure, Response] =
      for
        reply <- Promise.make[Failure, Response]
        call = Call(address.text, headers.toMap, new String(body, UTF_8), reply)
        verification = call.field("type").contains(Json.Str("verification"))
        _ <- challenges.update(_ + 1).when(verification)
        _ <- Requests.get.flatMap(request => sentIn.update(request :: _)).unless(verification)
        automatic <- echo.get.map(_ && verification)
        _ <-
          if automatic then call.answer(200, s"""{"challenge":"${call.text("challenge")}"}""")
          else calls.offer(call)
        response <- reply.await
      yield response

  private val endpoint: UIO[Endpoint] =
    for
      calls <- Queue.unbounded[Call]
      addresses <- Ref.make(Public)
      echo <- Ref.make(true)
      challenges <- Ref.make(0)
      sentIn <- Ref.make(List.empty[String])
    yield new Endpoint(calls, addresses, echo, challenges, sentIn)

  // ---- the source ----

  private type Update = EventUpdate[HookData]

  /** A source the test feeds. Every opening is noted with the cursor and the principal it got. */
  private final class Source(
      queue: Queue[Option[Either[Throwable, Update]]],
      val opened: Queue[(Option[String], Option[String])],
      val closed: Ref[Int],
      // Openings not closed yet: a refresh opens the source too, for a moment.
      val active: Ref[Int],
      val refusal: Ref[Option[Throwable]],
      val defect: Ref[Boolean],
      val messy: Ref[Boolean],
      val start: Ref[EventFeed[HookData]]
  ):
    def emit(update: Update): UIO[Unit] = queue.offer(Some(Right(update))).unit
    def fail(error: Throwable): UIO[Unit] = queue.offer(Some(Left(error))).unit
    def end: UIO[Unit] = queue.offer(None).unit

    val event: McpEvent[HookFilter, HookData, Any] =
      McpEvent[HookFilter, HookData]("thing", "A thing happened").push { (request, ctx) =>
        for
          _ <- ZIO.die(new RuntimeException("a defect")).whenZIO(defect.get)
          _ <- refusal.get.flatMap(ZIO.foreachDiscard(_)(ZIO.fail(_)))
          _ <- opened.offer((request.cursor, ctx.principal))
          _ <- ZIO.acquireRelease(active.update(_ + 1))(_ =>
            closed.update(_ + 1) *> active.update(_ - 1) *>
              ZIO.die(new RuntimeException("cleanup")).whenZIO(messy.get)
          )
          feed <- start.get
        yield feed.copy(updates =
          ZStream.fromQueue(queue, 1).collectWhileSome.mapZIO(ZIO.fromEither(_))
        )
      }.withWebhook

  private def source(cursor: Option[String] = Some("c0"), truncated: Boolean = false): UIO[Source] =
    for
      queue <- Queue.unbounded[Option[Either[Throwable, Update]]]
      opened <- Queue.unbounded[(Option[String], Option[String])]
      closed <- Ref.make(0)
      active <- Ref.make(0)
      refusal <- Ref.make(Option.empty[Throwable])
      defect <- Ref.make(false)
      messy <- Ref.make(false)
      start <- Ref.make(EventFeed[HookData](cursor, ZStream.empty, truncated))
    yield new Source(queue, opened, closed, active, refusal, defect, messy, start)

  private def happened(id: String, cursor: Option[String] = None): Update =
    EventUpdate.Event(EventOccurrence(id, Instant.EPOCH, HookData(id), cursor = cursor))

  // ---- the server ----

  private def secret(byte: Int): String =
    "whsec_" + java.util.Base64.getEncoder.encodeToString(Array.fill(32)(byte.toByte))

  private val Secret = secret(1)
  private val Url = "https://hooks.test/in"

  private final class Client(
      val server: McpServer[Any],
      router: McpRouter[Any],
      val clock: ManualClock,
      session: Session,
      val caller: Ref[Option[String]]
  ):
    def call(method: String, params: String): UIO[Json] =
      router
        .dispatch(
          session,
          MessageLoop
            .parseFrame(
              s"""{"jsonrpc":"2.0","id":"r","method":"$method","params":{$params,"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
            )
            .merge
        )
        .map(_.fold("null")(_.toJson).fromJson[Json].getOrElse(Json.Null))

    def subscribe(
        extra: String = "",
        arguments: String = "{}",
        secret: String = Secret,
        url: String = Url
    ): UIO[Json] =
      val more = if extra.isEmpty then "" else s",$extra"
      call(
        "events/subscribe",
        s""""name":"thing","arguments":$arguments,"delivery":{"mode":"webhook","url":"$url","secret":"$secret"}$more"""
      )

    def unsubscribe(arguments: String = "{}", url: String = Url): UIO[Json] =
      call("events/unsubscribe", s""""name":"thing","arguments":$arguments,"delivery":{"url":"$url"}""")

    def quiet(duration: Duration): UIO[Unit] = clock.awaitSleeping(duration) *> clock.advance(duration)

    /** The reply to a call that waits for a store: ten seconds pass as often as it needs them. */
    def waitedFor(reply: Fiber[Nothing, Json]): Task[Json] =
      reply.join.raceFirst(quiet(10.seconds).forever)

  private def client(
      to: Endpoint,
      events: List[McpEvent[?, ?, Any]],
      configure: WebhookSettings => WebhookSettings = identity
  ): Task[Client] =
    val clock = new ManualClock()
    for
      caller <- Ref.make(Option("alice"))
      // Not the default 5 s, which is a retry delay too: a test waits for one of the two timers.
      settings = configure(WebhookSettings(_ => caller.get)(using to).withRequestTimeout(20.seconds))
      server = McpServer(
        "Hooks",
        "1.0.0",
        McpServerSettings(events = EventSettings(webhooks = Some(settings)))
      )
      _ <- ZIO.foreachDiscard(events)(server.event(_))
      router <- server.buildRouterOn(clock)
      session <- Session.make("hooks")
    yield new Client(server, router, clock, session, caller)

  private def at(json: Json, path: String*): Json =
    path.foldLeft(json)((node, name) => JsonFields.get(node, name).getOrElse(fail(s"$path in $json")))

  private def ok(reply: Json, name: String): Json = at(reply, "result", name)
  private def code(reply: Json): Int = at(reply, "error", "code").as[Int].getOrElse(fail(s"$reply"))
  private def reason(reply: Json): Json = at(reply, "error", "data", "reason")
  private def str(text: String): Json = Json.Str(text)

  // ---- subscribing ----

  test("the endpoint is asked first; then each event is posted, signed, with a safe cursor") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      _ <- to.echo.set(false)
      pending <- c.subscribe().forkDaemon
      opened <- from.opened.take
      challenge <- to.next
      _ <- challenge.answer(200, s"""{"challenge":"${challenge.text("challenge")}"}""")
      reply <- pending.join
      _ <- from.emit(happened("e1", Some("c1")))
      event <- to.next
      _ <- event.answer(204)
    yield
      val id = ok(reply, "id")
      assert(opened == (None, Some("alice")))
      assert(challenge.text("type") == "verification" && challenge.id.startsWith("msg_verification_"))
      assert(challenge.signedBy(Secret) && str(challenge.headers("X-MCP-Subscription-Id")) == id)
      assert(ok(reply, "resultType") == str("complete"))
      assert(ok(reply, "cursor") == str("c0") && ok(reply, "truncated") == Json.Bool(false))
      assert(JsonFields.get(at(reply, "result"), "deliveryStatus").isEmpty)
      assert(event.address == "93.184.216.34" && event.signedBy(Secret))
      assert(event.headers("Content-Type") == "application/json")
      assert(str(event.headers("X-MCP-Subscription-Id")) == id)
      assert(event.id.matches("msg_[0-9a-f]{32}"))
      assert(
        event.body ==
          """{"eventId":"e1","name":"thing","timestamp":"1970-01-01T00:00:00Z","data":{"id":"e1"},"cursor":"c1"}"""
      ))
  }

  test("webhooks need a caller, the setting, and a source") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      _ <- c.caller.set(None)
      anonymous <- c.subscribe()
      anonymousEnd <- c.unsubscribe()
      off = McpServer("Off", "1", McpServerSettings())
      refused <- off.event(from.event).flip.orDieWith(_ => new AssertionError("registered"))
      sourceless <- c.server
        .event(McpEvent[HookFilter, HookData]("other", "No source").withWebhook)
        .flip.orDieWith(_ => new AssertionError("registered"))
      plain = McpEvent[HookFilter, HookData]("plain", "Poll only").poll((_, _) => ZIO.succeed("c"))(
        (_, _) => ZIO.succeed(EventBatch(Nil, "c"))
      )
      _ <- off.event(plain)
      router <- off.buildRouterOn(new ManualClock())
      session <- Session.make("off")
      without = new Client(off, router, new ManualClock(), session, c.caller)
      missing <- without.subscribe()
    yield
      assert(code(anonymous) == -32024 && code(anonymousEnd) == -32024)
      assert(refused.getMessage.contains("EventSettings.webhooks"))
      assert(sourceless.getMessage.contains("withWebhook"))
      assert(code(missing) == -32601))
  }

  test("a malformed request is refused before anything is opened or sent, and keeps the secret") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      plain <- c.subscribe(url = "http://hooks.test/in")
      weak <- c.subscribe(secret = "whsec_c2hvcnQ=")
      mode <- c.call(
        "events/subscribe",
        s""""name":"thing","delivery":{"url":"$Url","secret":"$Secret"}"""
      )
      none <- c.call("events/subscribe", """"name":"thing"""")
      ttl <- c.subscribe(""""ttlMs":0""")
      arguments <- c.subscribe(arguments = """{"limit":"x"}""")
      unknown <- c.call(
        "events/subscribe",
        s""""name":"nope","delivery":{"mode":"webhook","url":"$Url","secret":"$Secret"}"""
      )
      opened <- from.opened.size
      challenges <- to.challenges.get
    yield
      assert(List(plain, weak, mode, none, ttl, arguments).map(code).distinct == List(-32602))
      assert(!weak.toJson.contains("c2hvcnQ"))
      assert(code(unknown) == -32023)
      assert(opened == 0 && challenges == 0))
  }

  test("an endpoint that does not confirm gets nothing, and the client a category only") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withMaxSubscriptions(1, 1))
      _ <- to.echo.set(false)
      attempt = (answer: Call => UIO[Unit]) =>
        // One caller has only so many attempts a minute.
        c.clock.advance(1.minute) *> c.subscribe().forkDaemon.flatMap(reply => to.next.flatMap(answer) *> reply.join)
      wrong <- attempt(_.answer(200, """{"challenge":"guess"}"""))
      noJson <- attempt(_.answer(200, "secret page"))
      broken <- attempt(_.answer(503, "stack trace"))
      redirect <- attempt(_.answer(302))
      down <- attempt(_.refuse(Failure.Unreachable))
      tls <- attempt(_.refuse(Failure.Tls))
      slow <- attempt(_ => c.quiet(20.seconds))
      closed <- from.closed.get
      // Each failure gave its slot back: there is only one.
      good <- attempt(call => call.answer(200, s"""{"challenge":"${call.text("challenge")}"}"""))
    yield
      val all = List(wrong, noJson, broken, redirect, down, tls, slow)
      assert(all.map(code).distinct == List(-32027))
      assert(
        all.map(reason) == List(
          "challenge_failed",
          "challenge_failed",
          "http_5xx",
          "http_4xx",
          "connection_refused",
          "tls_error",
          "timeout"
        ).map(str)
      )
      assert(!all.exists(r => r.toJson.contains("stack trace") || r.toJson.contains("secret page")))
      assert(closed == 7)
      assert(ok(good, "truncated") == Json.Bool(false)))
  }

  test("a confirmation nested deeper than any parser should follow is a wrong one") {
    val half = WebhookTransport.MaxResponseBytes / 2
    val bodies = List(
      "[" * half + "]" * half,
      "[" * (2 * half),
      """{"a":""" * (WebhookTransport.MaxResponseBytes / 5),
      """{"challenge":""" * 1000 + "1" + "}" * 1000
    )
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      _ <- to.echo.set(false)
      refused <- ZIO.foreach(bodies)(body =>
        c.subscribe().forkDaemon.flatMap(reply => to.next.flatMap(_.answer(200, body)) *> reply.join)
      )
      _ <- to.echo.set(true)
      good <- c.subscribe()
    yield
      assert(refused.map(code).distinct == List(-32027))
      assert(refused.map(reason).distinct == List(str("challenge_failed")))
      assert(ok(good, "cursor") == str("c0")))
  }

  test("who may not subscribe is refused before the endpoint hears of it") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withAllowedUrls(_.startsWith("https://hooks.test/")))
      elsewhere <- c.subscribe(url = "https://hooks.test.evil.test/")
      _ <- from.refusal.set(Some(McpError.forbidden("not yours")))
      denied <- c.subscribe()
      challenges <- to.challenges.get
    yield
      assert(code(elsewhere) == -32024 && code(denied) == -32024)
      assert(challenges == 0))
  }

  // ---- addresses ----

  test("the address is checked for every request, so a name cannot be pointed inside later") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      inside = IpAddress.parse("10.0.0.1").toList
      _ <- to.addresses.set(inside)
      refused <- c.subscribe()
      _ <- to.addresses.set(inside ++ Public)
      subscribed <- c.subscribe()
      _ <- to.addresses.set(inside)
      _ <- from.emit(happened("e1", Some("c1")))
      _ <- c.clock.awaitSleeping(5.seconds)
      _ <- to.addresses.set(IpAddress.parse("2606:4700::1").toList ++ inside ++ Public)
      _ <- c.clock.advance(5.seconds)
      first <- to.next
      _ <- first.refuse(Failure.Unreachable)
      second <- to.next
      _ <- second.answer(200)
    yield
      assert(code(refused) == -32027 && reason(refused) == str("connection_refused"))
      assert(ok(subscribed, "cursor") == str("c0"))
      // IPv4 first, then the next one, and never the private one.
      assert(first.address == "93.184.216.34" && second.address == "2606:4700:0:0:0:0:0:1")
      assert(first.id == second.id))
  }

  test("private addresses are delivered to when the server says so") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withPrivateAddresses)
      reply <- c.subscribe(url = "https://127.0.0.1:8443/in")
      _ <- from.emit(happened("e1"))
      call <- to.next
    yield
      assert(ok(reply, "cursor") == str("c0"))
      assert(call.address == "127.0.0.1"))
  }

  // ---- delivery ----

  test("events are retried one by one, and no cursor passes one that is still open") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      _ <- c.subscribe()
      _ <- from.emit(happened("e1", Some("c1")))
      one <- to.next
      _ <- from.emit(happened("e2", Some("c2")))
      two <- to.next
      _ <- two.answer(200)
      _ <- Eventually("the second is settled")(c.subscribe())(
        at(_, "result", "deliveryStatus", "lastDeliveryAt") != Json.Null
      )
      _ <- one.answer(500)
      _ <- c.clock.awaitSleeping(5.seconds)
      open <- c.subscribe()
      _ <- c.clock.advance(5.seconds)
      again <- to.next
      _ <- again.answer(200)
      settled <- Eventually("the expected state")(c.subscribe())(ok(_, "cursor") == str("c2"))
      _ <- from.emit(happened("e3", Some("c3")))
      three <- to.next
    yield
      assert(one.text("cursor") == "c1" && two.text("cursor") == "c0")
      assert(ok(open, "cursor") == str("c0"))
      assert(at(open, "result", "deliveryStatus", "lastError") == str("http_5xx"))
      assert(again.id == one.id && again.body == one.body && again.signedBy(Secret))
      assert(at(settled, "result", "deliveryStatus", "lastError") == Json.Null)
      assert(three.text("cursor") == "c3" && three.id != one.id))
  }

  test("410 and 413 are final, and an event is given up after the last retry") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withRetryDelays(List(1.second)))
      _ <- c.subscribe()
      deliver = (id: String, status: Int) =>
        from.emit(happened(id, Some(id))) *> to.next.tap(_.answer(status))
      gone <- deliver("e1", 410)
      large <- deliver("e2", 413)
      first <- deliver("e3", 404)
      _ <- c.quiet(1.second)
      last <- to.next
      _ <- last.answer(404)
      done <- Eventually("the expected state")(c.subscribe())(ok(_, "cursor") == str("e3"))
    yield
      assert(List(gone, large, first).map(_.text("eventId")) == List("e1", "e2", "e3"))
      assert(last.id == first.id)
      assert(at(done, "result", "deliveryStatus", "active") == Json.Bool(true))
      assert(at(done, "result", "deliveryStatus", "lastError") == str("http_4xx")))
  }

  test("a defect of the HTTPS client is a failed attempt") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      _ <- c.subscribe()
      _ <- from.emit(happened("e1", Some("c1")))
      one <- to.next
      _ <- one.crash
      _ <- c.quiet(5.seconds)
      again <- to.next
      _ <- again.answer(200)
      _ <- Eventually("the cursor moves on")(c.subscribe())(ok(_, "cursor") == str("c1"))
    yield assert(again.id == one.id))
  }

  test("the source is read no further than the endpoint keeps up") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withMaxInFlight(2))
      _ <- c.subscribe()
      _ <- ZIO.foreachDiscard(List("e1", "e2", "e3"))(id => from.emit(happened(id)))
      calls <- to.next <*> to.next
      _ <- calls._2.answer(200)
      third <- to.next
    yield
      assert(Set(calls._1, calls._2).map(_.text("eventId")) == Set("e1", "e2"))
      assert(third.text("eventId") == "e3"))
  }

  test("events accepted behind one that is open neither stop delivery nor move the cursor") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withMaxInFlight(2))
      _ <- c.subscribe()
      _ <- from.emit(happened("e0", Some("c-open")))
      open <- to.next
      later <- ZIO.foreach((1 to 200).toList)(n =>
        from.emit(happened(s"e$n", Some(s"c$n"))) *> to.next.tap(_.answer(200))
      )
      _ <- open.answer(200)
      _ <- Eventually("everything is settled")(c.subscribe())(ok(_, "cursor") == str("c200"))
    yield assert(later.map(_.text("cursor")).distinct == List("c0")))
  }

  // ---- refreshing ----

  test("a refresh is the same subscription: new lifetime, new secret, no second challenge") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      first <- c.subscribe(arguments = """{"only":"x","limit":10}""")
      again <- c.subscribe(
        """"cursor":"ancient"""",
        arguments = """{"limit":1.0e1,"only":"x"}""",
        secret = secret(2)
      )
      other <- c.subscribe(arguments = """{"only":"y"}""")
      _ <- from.opened.take
      _ <- from.opened.take
      challenges <- to.challenges.get
      _ <- from.emit(happened("e1"))
      rotating <- to.next
      _ <- rotating.answer(200)
    yield
      assert(ok(first, "id") == ok(again, "id") && ok(first, "id") != ok(other, "id"))
      assert(at(again, "result", "deliveryStatus", "active") == Json.Bool(true))
      assert(challenges == 1)
      // Either of the two subscriptions took the event from the one queue they share here.
      val own = str(rotating.headers("X-MCP-Subscription-Id")) == ok(first, "id")
      assert(if own then rotating.signedBy(secret(2), Secret) else rotating.signedBy(Secret)))
  }

  test("the old secret signs along for ten minutes") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      _ <- c.subscribe()
      _ <- c.subscribe(secret = secret(2))
      _ <- from.emit(happened("e1"))
      both <- to.next
      _ <- both.answer(200)
      _ <- c.clock.advance(10.minutes)
      _ <- from.emit(happened("e2"))
      one <- to.next
    yield
      assert(both.signedBy(secret(2), Secret))
      assert(one.signedBy(secret(2))))
  }

  test("the server decides the lifetime, and a subscription nobody refreshes ends") {
    def millis(before: Instant, reply: Json): Long =
      val until = Instant.parse(ok(reply, "refreshBefore").as[String].getOrElse(fail(s"$reply")))
      until.toEpochMilli - before.toEpochMilli
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withTtl(default = 10.minutes, min = 1.minute, max = 1.hour))
      now <- Clock.instant
      standard <- c.subscribe()
      long <- c.subscribe(""""ttlMs":999999999""")
      unlimited <- c.subscribe(""""ttlMs":null""")
      short <- c.subscribe(""""ttlMs":5""")
      _ <- c.clock.awaitSleeping(1.minute)
      _ <- c.clock.advance(59.seconds)
      _ <- c.subscribe(""""ttlMs":120000""")
      _ <- c.clock.awaitSleeping(2.minutes)
      _ <- c.clock.advance(119.seconds)
      alive <- from.active.get
      _ <- c.clock.advance(1.second)
      _ <- Eventually("the expected state")(from.active.get)(_ == 0)
      gone <- c.unsubscribe()
    yield
      // The wall clock moves on while the test runs, by less than the distance between the grants.
      val grants = List(standard, long, unlimited, short).map(millis(now, _))
      val expected = List(600_000L, 3_600_000L, 3_600_000L, 60_000L)
      assert(grants.zip(expected).forall((granted, base) => granted >= base && granted < base + 60_000L))
      assert(alive == 1)
      assert(code(gone) == -32023 && at(gone, "error", "data", "kind") == str("subscription")))
  }

  // ---- ending ----

  test("unsubscribing stops delivery at once, and is the owner's to do") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      _ <- c.subscribe()
      _ <- c.caller.set(Some("mallory"))
      foreign <- c.unsubscribe()
      _ <- c.caller.set(Some("alice"))
      _ <- from.emit(happened("e1"))
      _ <- to.next
      done <- c.unsubscribe()
      closed <- from.closed.get
      sleepers = c.clock.sleepers
      twice <- c.unsubscribe()
    yield
      assert(code(foreign) == -32023)
      assert(at(done, "result", "resultType") == str("complete"))
      // Returned only when the request under way, its retries and the expiry are gone.
      assert(closed == 1 && sleepers == 0)
      assert(code(twice) == -32023))
  }

  test("an error of the source that ends the subscription is told to the endpoint") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      _ <- c.subscribe()
      _ <- from.fail(McpError.forbidden("Access revoked"))
      last <- to.next
      _ <- last.answer(500)
      _ <- c.quiet(5.seconds)
      again <- to.next
      _ <- again.answer(200)
      gone <- c.unsubscribe()
    yield
      assert(last.body == """{"type":"terminated","error":{"code":-32024,"message":"Access revoked"}}""")
      assert(last.id.startsWith("msg_terminated_") && last.signedBy(Secret) && again.id == last.id)
      assert(code(gone) == -32023))
  }

  test("a refresh asks the source again whether the caller may subscribe") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      _ <- c.subscribe()
      // Not a refusal: the subscription is not affected.
      _ <- from.refusal.set(Some(new RuntimeException("busy")))
      busy <- c.subscribe()
      _ <- from.refusal.set(Some(McpError.forbidden("Access revoked")))
      refused <- c.subscribe()
      last <- to.next
      gone <- c.unsubscribe()
      active <- from.active.get
    yield
      assert(at(busy, "result", "deliveryStatus", "active") == Json.Bool(true))
      assert(code(refused) == -32024)
      assert(last.text("type") == "terminated" && at(last.json, "error", "code") == Json.Num(-32024))
      assert(code(gone) == -32023 && active == 0))
  }

  test("a source that ends or fails otherwise is opened again where it stopped") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      _ <- c.subscribe(""""cursor":"c-1"""")
      first <- from.opened.take
      _ <- from.emit(happened("e1", Some("c1")))
      one <- to.next
      _ <- from.end
      _ <- c.quiet(1.second)
      second <- from.opened.take
      _ <- from.fail(new RuntimeException("the upstream is down"))
      _ <- c.quiet(5.seconds)
      third <- from.opened.take
      closed <- from.closed.get
      _ <- from.emit(happened("e2", Some("c2")))
      two <- to.next
    yield
      assert(List(first, second, third).map(_._1) == List(Some("c-1"), Some("c1"), Some("c1")))
      assert(closed == 2)
      assert(one.text("eventId") == "e1" && two.text("eventId") == "e2")
      // The first is still under way, whatever happened to the source.
      assert(two.text("cursor") == "c0"))
  }

  // ---- gaps ----

  test("a gap is told once everything before it is settled, or else at the next refresh") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withRetryDelays(Nil))
      _ <- c.subscribe()
      _ <- from.emit(happened("e1", Some("c1")))
      one <- to.next
      _ <- from.emit(EventUpdate.Gap("c5"))
      _ <- from.emit(EventUpdate.Gap("c6"))
      _ <- from.emit(happened("e7", Some("c7")))
      _ <- one.answer(200)
      gap <- to.next
      _ <- gap.answer(500)
      seven <- to.next
      _ <- seven.answer(200)
      missed <- Eventually("the expected state")(c.subscribe())(ok(_, "cursor") == str("c7"))
      told <- c.subscribe()
    yield
      assert(gap.body == """{"type":"gap","cursor":"c5"}""" && gap.id.startsWith("msg_gap_"))
      assert(seven.text("cursor") == "c7")
      assert(ok(told, "truncated") == Json.Bool(false))
      // Eventually may ask more than once: only its first answer has the flag.
      assert(ok(missed, "cursor") == str("c7")))
  }

  test("a gap that could not be told shows in the refresh") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withRetryDelays(Nil))
      _ <- c.subscribe()
      _ <- from.emit(EventUpdate.Gap("c5"))
      gap <- to.next
      _ <- gap.answer(500)
      // Sent after the gap was given up.
      _ <- from.emit(happened("e6", Some("c6")))
      _ <- to.next
      first <- c.subscribe()
      second <- c.subscribe()
    yield
      assert(ok(first, "truncated") == Json.Bool(true) && ok(first, "cursor") == str("c5"))
      assert(ok(second, "truncated") == Json.Bool(false)))
  }

  test("a source that starts late says so in the reply, and not again") {
    run(for
      to <- endpoint
      from <- source(Some("c9"), truncated = true)
      c <- client(to, List(from.event))
      reply <- c.subscribe(""""cursor":"c1"""")
      _ <- from.emit(EventUpdate.Gap("c9"))
      _ <- from.emit(happened("e", Some("c10")))
      next <- to.next
    yield
      assert(ok(reply, "truncated") == Json.Bool(true) && ok(reply, "cursor") == str("c9"))
      assert(next.text("eventId") == "e"))
  }

  // ---- suspension ----

  test("after an hour of failures delivery is suspended until the client refreshes") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withRetryDelays(Nil))
      _ <- c.subscribe()
      _ <- ZIO.foreachDiscard(1 to 100)(n =>
        from.emit(happened(s"e$n", Some(s"c$n"))) *> to.next.flatMap(_.answer(500))
      )
      _ <- Eventually("the expected state")(ZIO.succeed(c.server.webhooks.flatMap(_.cursors.headOption.flatten)))(
        _.contains("c100")
      )
      _ <- from.emit(happened("late", Some("c101")))
      status <- c.subscribe()
      resumed <- to.next
      _ <- resumed.answer(200)
      after <- Eventually("the expected state")(c.subscribe())(ok(_, "cursor") == str("c101"))
    yield
      assert(at(status, "result", "deliveryStatus", "active") == Json.Bool(false))
      assert(at(status, "result", "deliveryStatus", "lastError") == str("http_5xx"))
      assert(resumed.text("eventId") == "late")
      assert(at(after, "result", "deliveryStatus", "active") == Json.Bool(true)))
  }

  // ---- limits ----

  test("subscriptions are limited, for one caller and in all") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withMaxSubscriptions(2, 1))
      first <- c.subscribe()
      own <- c.subscribe(arguments = """{"only":"x"}""")
      refresh <- c.subscribe()
      _ <- c.caller.set(Some("bob"))
      bob <- c.subscribe()
      _ <- c.caller.set(Some("carol"))
      full <- c.subscribe()
      _ <- c.caller.set(Some("alice"))
      _ <- c.unsubscribe()
      _ <- c.caller.set(Some("carol"))
      room <- c.subscribe()
      challenges <- to.challenges.get
    yield
      assert(ok(first, "id") == ok(refresh, "id") && ok(first, "id") != ok(bob, "id"))
      assert(List(own, full).map(code) == List(-32025, -32025))
      assert(at(own, "error", "data").toJson == """{"limit":"subscriptions","max":1}""")
      assert(at(full, "error", "data").toJson == """{"limit":"subscriptions","max":2}""")
      assert(ok(room, "cursor") == str("c0"))
      // One caller's verification is not another's.
      assert(challenges == 3))
  }

  test("an address gets ten verifications a minute, and one caller does not use them up for the others") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      as = (who: String, n: Int) => c.caller.set(Some(who)) *> c.subscribe(url = s"https://$who.test/$n")
      alice <- ZIO.foreach((1 to 20).toList)(as("alice", _))
      bob <- ZIO.foreach((1 to 5).toList)(as("bob", _))
      carol <- as("carol", 1)
      full <- to.challenges.get
      // Another address, and the same one behind another name.
      _ <- to.addresses.set(IpAddress.parse("93.184.216.35").toList)
      elsewhere <- as("carol", 2)
      _ <- to.addresses.set(Public)
      _ <- c.clock.advance(59_999.millis)
      early <- as("carol", 3)
      _ <- c.clock.advance(1.milli)
      later <- as("carol", 3)
      again <- as("alice", 20)
    yield
      val limits = (replies: List[Json]) =>
        replies.filter(JsonFields.get(_, "error").isDefined).map(at(_, "error", "data").toJson)
      assert(limits(alice) == List.fill(15)("""{"limit":"verifications","max":5}"""))
      assert(limits(bob) == Nil)
      assert(limits(List(carol, early)) == List.fill(2)("""{"limit":"verifications","max":10}"""))
      assert(full == 10)
      assert(limits(List(elsewhere, later, again)) == Nil))
  }

  test("each address that is connected to counts, and one that is refused as written does not") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      inside <- ZIO.foreach((1 to 30).toList)(n => c.subscribe(url = s"https://10.0.0.$n/"))
      untouched = c.server.webhooks.map(_.verifications)
      _ <- to.addresses.set(List("93.184.216.34", "93.184.216.35", "10.0.0.1").flatMap(IpAddress.parse))
      _ <- to.echo.set(false)
      pending <- c.subscribe().forkDaemon
      _ <- to.next.flatMap(_.refuse(Failure.Unreachable))
      _ <- to.next.flatMap(_.refuse(Failure.Unreachable))
      reply <- pending.join
    yield
      assert(inside.map(code).distinct == List(-32027))
      assert(inside.map(reason).distinct == List(str("connection_refused")))
      assert(untouched.contains(0))
      assert(code(reply) == -32027)
      // The caller and two addresses.
      assert(c.server.webhooks.map(_.verifications).contains(3)))
  }

  test("one caller is allowed five verifications a minute, however many names it has for an address") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      _ <- to.echo.set(false)
      failing <- to.next.flatMap(_.answer(404)).forever.forkDaemon
      replies <- ZIO.foreach((1 to 20).toList)(n => c.subscribe(url = s"https://n$n.wild.test/"))
      _ <- failing.interrupt
      challenges <- to.challenges.get
    yield
      val (sent, refused) = replies.partition(code(_) == -32027)
      assert(sent.size == 5 && challenges == 5 && refused.size == 15)
      assert(
        refused.map(at(_, "error", "data").toJson).distinct ==
          List("""{"limit":"verifications","max":5}""")
      )
      assert(refused.map(code).distinct == List(-32025)))
  }

  test("the verification limits are settings") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withVerificationLimits(perPrincipal = 12, perAddress = 15))
      as = (who: String, n: Int) => c.caller.set(Some(who)) *> c.subscribe(url = s"https://$who.test/$n")
      alice <- ZIO.foreach((1 to 14).toList)(as("alice", _))
      bob <- ZIO.foreach((1 to 5).toList)(as("bob", _))
    yield
      val refused = (replies: List[Json]) =>
        replies.filter(JsonFields.get(_, "error").isDefined).map(at(_, "error", "data").toJson)
      assert(refused(alice) == List.fill(2)("""{"limit":"verifications","max":12}"""))
      assert(refused(bob) == List.fill(2)("""{"limit":"verifications","max":15}"""))
      val bad = List((0, 10), (5, 0), (11, 10))
      assert(
        bad.forall((caller, address) =>
          scala.util.Try(WebhookSettings(_ => ZIO.none)(using to).withVerificationLimits(caller, address)).isFailure
        )
      ))
  }

  test("a trusted URL is not challenged") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withTrustedUrls(_.startsWith("https://hooks.test/")))
      reply <- c.subscribe()
      challenges <- to.challenges.get
    yield
      assert(ok(reply, "cursor") == str("c0"))
      assert(challenges == 0))
  }

  /** An object with about as many values as one frame may have. */
  private val Largest: String =
    List.fill(15)(List.fill(4096)("1").mkString("[", ",", "]")).mkString("""{"only":"x","more":[""", ",", "]}")

  test("a subscription larger than allowed is refused before anything is done for it") {
    run(for
      to <- endpoint
      from <- source()
      store <- Ref.make(Map.empty[String, StoredWebhook]).map(new Memory(_))
      c <- client(to, List(from.event), _.withStore(store))
      reply <- c.subscribe(arguments = Largest)
      cursor <- c.subscribe(s""""cursor":"${"c" * 200_000}"""")
      opened <- from.opened.size
      challenges <- to.challenges.get
      saved <- store.saved.get
    yield
      assert(List(reply, cursor).map(code) == List(-32602, -32602))
      assert(opened == 0 && challenges == 0 && saved.isEmpty)
      assert(c.server.webhooks.map(_.retainedBytes).contains(0L)))
  }

  test("what subscriptions keep is limited for one caller and in all, and given back however they end") {
    val filter = (n: Int) => s"""{"only":"${n.toString * 1000}"}"""
    run(for
      to <- endpoint
      from <- source()
      store <- Ref.make(Map.empty[String, StoredWebhook]).map(new Memory(_))
      // Each of these is between 2000 and 3000 bytes.
      c <- client(to, List(from.event), _.withStore(store).withMaxSubscriptionBytes(3000L, 6000L, 9000L))
      engine <- ZIO.fromOption(c.server.webhooks).orElseFail(new AssertionError("off"))
      as = (who: String, n: Int) => c.caller.set(Some(who)) *> c.subscribe(arguments = filter(n))
      alice <- ZIO.foreach(List(1, 2, 3))(as("alice", _))
      refreshed <- as("alice", 1)
      bob <- ZIO.foreach(List(1, 2))(as("bob", _))
      full = engine.retainedBytes
      openings <- from.opened.size
      // Unsubscribed, expired, never verified, and refused at a refresh.
      _ <- c.caller.set(Some("alice"))
      _ <- c.unsubscribe(arguments = filter(1))
      after = engine.retainedBytes
      _ <- c.clock.awaitSleepers(2)
      _ <- c.clock.advance(1.hour)
      _ <- Eventually("the others expire")(ZIO.succeed(engine.retainedBytes))(_ == 0L)
      _ <- to.echo.set(false)
      unverified <- as("alice", 4).forkDaemon.flatMap(r => to.next.flatMap(_.answer(404)) *> r.join)
      _ <- to.echo.set(true)
      failed = engine.retainedBytes
      _ <- as("alice", 5)
      _ <- from.refusal.set(Some(McpError.forbidden("no")))
      _ <- as("alice", 5)
      _ <- to.next.flatMap(_.answer(200))
      _ <- Eventually("the refused one is gone")(ZIO.succeed(engine.retainedBytes))(_ == 0L)
      // Resumed ones are charged too, and stopping gives everything back.
      _ <- from.refusal.set(None)
      _ <- as("alice", 6)
      one = engine.retainedBytes
      _ <- engine.start *> engine.stop
      stopped = engine.retainedBytes
      _ <- engine.start
      _ <- to.next
      resumed = engine.retainedBytes
    yield
      val limits = (replies: List[Json]) =>
        replies.filter(JsonFields.get(_, "error").isDefined).map(at(_, "error", "data").toJson)
      assert(limits(alice) == List("""{"limit":"subscriptionBytes","max":6000}"""))
      assert(limits(bob) == List("""{"limit":"subscriptionBytes","max":9000}"""))
      assert(ok(refreshed, "id") == ok(alice.head, "id"))
      assert(full > 6000L && full <= 9000L && after < full && after > 0L)
      // Three subscriptions and a refresh: nothing was opened for the two that were refused.
      assert(openings == 4)
      assert(code(unverified) == -32027 && failed == 0L)
      assert(one > 0L && stopped == 0L && resumed == one))
  }

  // ---- telling of the end ----

  test("the end is told a limited number of times, whatever happened before it") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withRetryDelays(List(1.second)))
      engine <- ZIO.fromOption(c.server.webhooks).orElseFail(new AssertionError("off"))
      _ <- c.subscribe()
      twice = to.next.flatMap(_.answer(500)) *> c.quiet(1.second) *> to.next.tap(_.answer(500))
      // One failure less than suspends the subscription, and one that nobody answers yet.
      _ <- ZIO.foreachDiscard(1 to 49)(n => from.emit(happened(s"e$n", Some(s"c$n"))) *> twice)
      _ <- from.emit(happened("e50", Some("c50"))) *> to.next.flatMap(_.answer(500))
      _ <- c.clock.awaitSleeping(1.second)
      _ <- from.fail(McpError.forbidden("Access revoked"))
      last <- twice
      _ <- Eventually("no fiber is left")(ZIO.succeed(engine.underWay))(_ == 0)
      _ <- Eventually("nothing is charged")(ZIO.succeed(engine.retainedBytes))(_ == 0L)
    yield
      assert(last.text("type") == "terminated")
      assert(c.clock.sleepers == 0))
  }

  test("those being told of their end still count, and keep nothing of the request that ended them") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withMaxSubscriptions(2, 2))
      engine <- ZIO.fromOption(c.server.webhooks).orElseFail(new AssertionError("off"))
      filter = (n: Int) => s"""{"only":"$n"}"""
      ended <- ZIO.foreach((1 to 6).toList)(n =>
        for
          made <- c.subscribe(arguments = filter(n))
          _ <- from.refusal.set(Some(McpError.forbidden("no")))
          _ <- Requests.locally("a request")(c.subscribe(arguments = filter(n)))
          _ <- from.refusal.set(None)
          call <- ZIO.when(JsonFields.get(made, "result").isDefined)(to.next)
        yield (made, call, engine.underWay)
      )
      sentIn <- to.sentIn.get
      _ <- ZIO.foreachDiscard(ended.flatMap(_._2))(_.answer(200))
      _ <- Eventually("both are told")(ZIO.succeed(engine.retainedBytes))(_ == 0L)
      room <- c.subscribe(arguments = filter(9))
    yield
      val (made, refused) = ended.map(_._1).partition(JsonFields.get(_, "result").isDefined)
      assert(made.size == 2 && refused.map(code).distinct == List(-32025))
      assert(ended.map(_._3).max == 2)
      assert(sentIn == List("none", "none"))
      assert(ok(room, "cursor") == str("c0")))
  }

  // ---- polling ----

  test("webhookFromPoll asks the poll source, without offering push") {
    val event = McpEvent[HookFilter, HookData]("thing", "Polled")
      .webhookFromPoll(10.seconds)
      .poll((_, _) => ZIO.succeed("0")) { (request, ctx) =>
        val next = (request.cursor.toInt + 1).toString
        ZIO.succeed(
          EventBatch(
            List(EventOccurrence(s"${ctx.principal.mkString}$next", Instant.EPOCH, HookData(next))),
            next
          )
        )
      }
    run(for
      to <- endpoint
      c <- client(to, List(event))
      reply <- c.subscribe()
      _ <- c.quiet(10.seconds)
      first <- to.next
    yield
      assert(event.delivery.map(_.wireName) == List("poll", "webhook"))
      assert(ok(reply, "cursor") == str("0"))
      assert(first.text("eventId") == "alice1" && first.text("cursor") == "1"))
  }

  // ---- the store ----

  private final class Memory(val saved: Ref[Map[String, StoredWebhook]]) extends WebhookStore:
    def load: Task[List[StoredWebhook]] = saved.get.map(_.values.toList)
    def save(webhook: StoredWebhook): Task[Unit] = saved.update(_.updated(webhook.id, webhook))
    def delete(id: String): Task[Unit] = saved.update(_ - id)

  test("with a store a subscription may have no expiry, and survives the server") {
    run(for
      to <- endpoint
      from <- source()
      store <- Ref.make(Map.empty[String, StoredWebhook]).map(new Memory(_))
      before <- client(to, List(from.event), _.withStore(store))
      reply <- before.subscribe(""""ttlMs":null""")
      _ <- ZIO.foreachDiscard(before.server.webhooks)(e => e.start *> e.stop)
      kept <- store.saved.get
      _ <- from.opened.takeAll
      _ <- from.start.update(_.copy(cursor = Some("now")))
      after <- client(to, List(from.event), _.withStore(store))
      _ <- ZIO.foreachDiscard(after.server.webhooks)(_.start)
      opened <- from.opened.take
      gap <- to.next
      _ <- gap.answer(200)
      _ <- from.emit(happened("e1", Some("c1")))
      event <- to.next
      _ <- event.answer(200)
      challenges <- to.challenges.get
      _ <- after.unsubscribe()
      left <- store.saved.get
    yield
      assert(ok(reply, "refreshBefore") == Json.Null)
      assert(kept.keySet.map(str) == Set(ok(reply, "id")))
      assert(!kept.values.mkString.contains(Secret))
      assert(opened == (None, Some("alice")))
      // What happened while the server was down is not known: the client is told.
      assert(gap.body == """{"type":"gap","cursor":"now"}""" && gap.signedBy(Secret))
      assert(event.text("eventId") == "e1" && str(event.headers("X-MCP-Subscription-Id")) == ok(reply, "id"))
      assert(challenges == 1)
      assert(left.isEmpty))
  }

  test("nothing is left running when the server stops while it is starting") {
    run(for
      to <- endpoint
      from <- source()
      store <- Ref.make(Map.empty[String, StoredWebhook]).map(new Memory(_))
      stored = StoredWebhook("sub_a", "alice", Url, Secret, "thing", Json.Obj(), None)
      _ <- ZIO.foreachDiscard(1 to 20)(n => store.save(stored.copy(id = s"sub_$n")))
      c <- client(to, List(from.event), _.withStore(store))
      engine <- ZIO.fromOption(c.server.webhooks).orElseFail(new AssertionError("off"))
      left <- ZIO.foreach((1 to 50).toList)(_ =>
        engine.start *> engine.stop *> from.active.get.map(_ + engine.cursors.size)
      )
      saved <- store.saved.get
      stopped <- c.subscribe()
    yield
      assert(left.filter(_ != 0) == Nil && saved.size == 20)
      assert(code(stopped) == -32603))
  }

  test("a stored subscription to a URL that is not allowed any more is not resumed") {
    run(for
      to <- endpoint
      from <- source()
      store <- Ref.make(Map.empty[String, StoredWebhook]).map(new Memory(_))
      allowed = StoredWebhook("sub_a", "alice", Url, Secret, "thing", Json.Obj(), None)
      _ <- store.save(allowed)
      _ <- store.save(allowed.copy(id = "sub_b", url = "https://gone.test/"))
      c <- client(
        to,
        List(from.event),
        _.withStore(store).withAllowedUrls(_.startsWith("https://hooks.test/"))
      )
      engine <- ZIO.fromOption(c.server.webhooks).orElseFail(new AssertionError("off"))
      _ <- engine.start
      gap <- to.next
      live = engine.cursors.size
      saved <- store.saved.get
    yield
      assert(gap.headers("X-MCP-Subscription-Id") == "sub_a" && live == 1)
      assert(saved.size == 2))
  }

  test("a server that serves before its store answers: retried, and ended by stop") {
    run(for
      to <- endpoint
      from <- source()
      asked <- Queue.unbounded[Promise[Throwable, List[StoredWebhook]]]
      store = new WebhookStore:
        def load: Task[List[StoredWebhook]] =
          Promise.make[Throwable, List[StoredWebhook]].flatMap(p => asked.offer(p) *> p.await)
        def save(webhook: StoredWebhook): Task[Unit] = ZIO.unit
        def delete(id: String): Task[Unit] = ZIO.unit
      stored = StoredWebhook("sub_a", "alice", Url, Secret, "thing", Json.Obj(), None)
      c <- client(to, List(from.event), _.withStore(store))
      engine <- ZIO.fromOption(c.server.webhooks).orElseFail(new AssertionError("off"))
      _ <- engine.startInBackground
      first <- asked.take
      _ <- first.fail(new RuntimeException("not yet"))
      _ <- c.clock.awaitSleeping(1.second)
      // The failure does not keep clients from subscribing.
      other <- c.subscribe(arguments = """{"only":"x"}""")
      _ <- c.clock.advance(1.second)
      second <- asked.take
      _ <- second.succeed(List(stored))
      gap <- to.next
      _ <- engine.stop
      ended <- from.active.get
      // Stopped while the store is being read.
      _ <- engine.startInBackground
      third <- asked.take
      _ <- engine.stop
      _ <- third.succeed(List(stored))
      left <- from.active.get
    yield
      assert(ok(other, "cursor") == str("c0"))
      assert(gap.headers("X-MCP-Subscription-Id") == "sub_a")
      assert(ended == 0 && left == 0 && engine.cursors.isEmpty))
  }

  test("what ends while the store is being read is not resumed from it") {
    run(for
      to <- endpoint
      from <- source()
      memory <- Ref.make(Map.empty[String, StoredWebhook]).map(new Memory(_))
      // Two subscriptions as an earlier server stored them.
      before <- client(to, List(from.event), _.withStore(memory))
      kept <- before.subscribe(arguments = """{"only":"kept"}""")
      _ <- before.subscribe(arguments = """{"only":"unseen"}""")
      _ <- before.subscribe(arguments = """{"only":"renewed"}""")
      again <- before.subscribe(arguments = """{"only":"again"}""")
      _ <- ZIO.foreachDiscard(before.server.webhooks)(e => e.start *> e.stop)
      _ <- memory.saved.update(all =>
        all.map((id, w) =>
          id -> (if str(id) == ok(again, "id") then w.copy(expiresAt = Some(Instant.EPOCH)) else w)
        )
      )
      asked <- Promise.make[Nothing, Unit]
      answer <- Promise.make[Nothing, Unit]
      slow = new WebhookStore:
        def load: Task[List[StoredWebhook]] =
          memory.load <* asked.succeed(()) <* answer.await
        def save(webhook: StoredWebhook): Task[Unit] = memory.save(webhook)
        def delete(id: String): Task[Unit] = memory.delete(id)
      c <- client(to, List(from.event), _.withStore(slow))
      engine <- ZIO.fromOption(c.server.webhooks).orElseFail(new AssertionError("off"))
      _ <- engine.startInBackground
      _ <- asked.await
      unseen <- c.unsubscribe("""{"only":"unseen"}""")
      _ <- c.subscribe(arguments = """{"only":"renewed"}""")
      renewed <- c.unsubscribe("""{"only":"renewed"}""")
      _ <- c.subscribe(arguments = """{"only":"again"}""")
      _ <- answer.succeed(())
      gap <- to.next
      // From when everything is resumed, an unknown subscription is unknown again.
      _ <- Eventually("resumed")(c.unsubscribe("""{"only":"unseen"}"""))(r =>
        JsonFields.get(r, "error").isDefined
      )
      left <- memory.saved.get
    yield
      assert(List(unseen, renewed).forall(at(_, "result", "resultType") == str("complete")))
      assert(str(gap.headers("X-MCP-Subscription-Id")) == ok(kept, "id"))
      assert(engine.cursors.size == 2 && left.keySet.map(str) == Set(ok(kept, "id"), ok(again, "id"))))
  }

  test("a store and a rule that throw harm one subscription only") {
    run(for
      to <- endpoint
      from <- source()
      expired = StoredWebhook(
        "sub_x",
        "alice",
        Url,
        Secret,
        "thing",
        Json.Obj(),
        Some(Instant.EPOCH)
      )
      odd = expired.copy(id = "sub_y", url = "https://hooks.test/odd", expiresAt = None)
      good = odd.copy(id = "sub_z", url = Url)
      store = new WebhookStore:
        def load: Task[List[StoredWebhook]] = ZIO.succeed(List(expired, odd, good))
        def save(webhook: StoredWebhook): Task[Unit] =
          if webhook.url.endsWith("/full") then throw new RuntimeException("save") else ZIO.unit
        def delete(id: String): Task[Unit] = ZIO.die(new RuntimeException("delete"))
      c <- client(
        to,
        List(from.event),
        _.withStore(store)
          .withMaxSubscriptions(2, 2)
          .withAllowedUrls(url =>
            if url.endsWith("/odd") then throw new RuntimeException("rule") else true
          )
      )
      engine <- ZIO.fromOption(c.server.webhooks).orElseFail(new AssertionError("off"))
      _ <- engine.start
      gap <- to.next
      // Resuming is over all the same: what is unknown is said to be.
      _ <- Eventually("resumed")(c.unsubscribe("""{"only":"none"}"""))(r =>
        JsonFields.get(r, "error").exists(e => JsonFields.get(e, "code").contains(Json.Num(-32023)))
      )
      refused <- c.subscribe(url = "https://hooks.test/odd")
      // Each of these gives its slot back, although nothing can be deleted.
      full <- ZIO.foreach(List(1, 2, 3))(_ => c.subscribe(url = "https://hooks.test/full"))
      room <- c.subscribe(url = "https://hooks.test/room")
    yield
      assert(gap.headers("X-MCP-Subscription-Id") == "sub_z")
      assert(code(refused) == -32024)
      assert(full.map(code).distinct == List(-32603))
      assert(ok(room, "cursor") == str("c0")))
  }

  test("a source that throws when it is opened again is tried once more") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event))
      _ <- c.subscribe()
      _ <- from.opened.take
      _ <- from.defect.set(true)
      _ <- from.end
      _ <- c.quiet(1.second)
      _ <- c.clock.awaitSleeping(5.seconds)
      _ <- from.defect.set(false)
      _ <- c.clock.advance(5.seconds)
      _ <- from.opened.take
      _ <- from.emit(happened("e1", Some("c1")))
      call <- to.next
    yield assert(call.text("eventId") == "e1"))
  }

  test("a source whose cleanup throws is opened again, and costs no slot") {
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withMaxSubscriptions(1, 1))
      _ <- from.messy.set(true)
      _ <- to.echo.set(false)
      refused <- ZIO.foreach(List(1, 2)) { _ =>
        c.subscribe().forkDaemon.flatMap(reply => to.next.flatMap(_.answer(404)) *> reply.join)
      }
      _ <- to.echo.set(true)
      subscribed <- c.subscribe()
      refreshed <- c.subscribe()
      _ <- from.opened.takeAll
      _ <- from.end
      _ <- c.quiet(1.second)
      _ <- from.opened.take
      _ <- from.emit(happened("e1", Some("c1")))
      call <- to.next
      _ <- c.unsubscribe()
      again <- c.subscribe()
    yield
      assert(refused.map(code) == List(-32027, -32027))
      assert(List(subscribed, refreshed, again).forall(ok(_, "id") != Json.Null))
      assert(call.text("eventId") == "e1"))
  }

  test("a store that does not answer has failed, and unsubscribing stops delivery all the same") {
    run(for
      to <- endpoint
      from <- source()
      hangs <- Ref.make(false)
      released <- Promise.make[Nothing, Unit]
      deleted <- Ref.make(0)
      store = new WebhookStore:
        def load: Task[List[StoredWebhook]] = ZIO.succeed(Nil)
        // As a blocking driver does: it cannot be interrupted, and what comes after it waits.
        def save(webhook: StoredWebhook): Task[Unit] =
          released.await.uninterruptible.whenZIO(hangs.get).unit
        def delete(id: String): Task[Unit] = deleted.update(_ + 1)
      c <- client(to, List(from.event), _.withStore(store))
      _ <- c.subscribe()
      _ <- hangs.set(true)
      refresh <- c.subscribe(secret = secret(2)).forkDaemon.flatMap(c.waitedFor)
      _ <- from.emit(happened("e1"))
      call <- to.next
      _ <- call.answer(200)
      unsubscribed <- c.unsubscribe().forkDaemon.flatMap(c.waitedFor)
      active <- from.active.get
      early <- deleted.get
      _ <- released.succeed(())
      // The delete that was given up is still made.
      _ <- Eventually.holds("the delete")(deleted.get.map(_ == 1))
      again <- c.unsubscribe()
      late <- deleted.get
      gone <- c.unsubscribe()
    yield
      assert(code(refresh) == -32603 && code(unsubscribed) == -32603)
      // The refresh failed as a whole: the old secret still signs.
      assert(call.signedBy(Secret))
      assert(active == 0 && early == 0)
      assert(at(again, "result") != Json.Null && late == 2 && code(gone) == -32023))
  }

  test("a save that comes after its limit is still undone") {
    run(for
      to <- endpoint
      from <- source()
      begun <- Promise.make[Nothing, Unit]
      late <- Promise.make[Nothing, Unit]
      done <- Ref.make(List.empty[String])
      store = new WebhookStore:
        def load: Task[List[StoredWebhook]] = ZIO.succeed(Nil)
        def save(webhook: StoredWebhook): Task[Unit] =
          (begun.succeed(()) *> late.await *> done.update(_ :+ "save")).uninterruptible
        def delete(id: String): Task[Unit] = done.update(_ :+ "delete")
      c <- client(to, List(from.event), _.withStore(store))
      refused <- c.subscribe().forkDaemon.flatMap(begun.await *> c.waitedFor(_))
      before <- done.get
      _ <- late.succeed(())
      _ <- Eventually.holds("the delete after the save")(done.get.map(_.size == 2))
      after <- done.get
    yield
      assert(code(refused) == -32603)
      assert(before.isEmpty && after == List("save", "delete")))
  }

  test("a stored subscription that no longer fits is ended, an expired one dropped") {
    run(for
      to <- endpoint
      from <- source()
      store <- Ref.make(Map.empty[String, StoredWebhook]).map(new Memory(_))
      stored = StoredWebhook("sub_a", "alice", Url, Secret, "removed", Json.Obj(), None)
      _ <- store.save(stored)
      _ <- store.save(stored.copy(id = "sub_b", event = "thing", expiresAt = Some(Instant.EPOCH)))
      c <- client(to, List(from.event), _.withStore(store))
      _ <- ZIO.foreachDiscard(c.server.webhooks)(_.start)
      last <- to.next
      left <- Eventually("both are deleted")(store.saved.get)(_.isEmpty)
    yield
      assert(at(last.json, "error", "code") == Json.Num(-32023))
      assert(at(last.json, "error", "data", "kind") == str("event"))
      assert(last.headers("X-MCP-Subscription-Id") == "sub_a")
      assert(left.isEmpty))
  }

  test("a store that fails refuses the subscription and leaves nothing behind") {
    val broken = new WebhookStore:
      def load: Task[List[StoredWebhook]] = ZIO.succeed(Nil)
      def save(webhook: StoredWebhook): Task[Unit] = ZIO.fail(new RuntimeException("disk full"))
      def delete(id: String): Task[Unit] = ZIO.unit
    run(for
      to <- endpoint
      from <- source()
      c <- client(to, List(from.event), _.withStore(broken))
      reply <- c.subscribe()
      closed <- from.closed.get
      gone <- c.unsubscribe()
    yield
      assert(code(reply) == -32603 && !reply.toJson.contains("disk full"))
      assert(closed == 1 && code(gone) == -32023))
  }
