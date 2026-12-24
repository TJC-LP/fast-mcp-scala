package com.tjclp.fastmcp.server.webhook

import org.scalatest.funsuite.AnyFunSuite
import zio.*
import zio.json.ast.Json
import zio.stream.ZStream

import com.tjclp.fastmcp.{*, given}

/** `runHttp()` resumes the stored webhook subscriptions and stops them when it ends. */
class WebhookLifecycleTest extends AnyFunSuite:

  private val nowhere = new WebhookTransport:
    private[fastmcp] def resolve(host: String) = ZIO.succeed(Nil)
    private[fastmcp] def post(
        address: IpAddress,
        url: WebhookUrl,
        headers: List[(String, String)],
        body: Array[Byte],
        timeout: Duration
    ) = ZIO.fail(WebhookTransport.Failure.Unreachable)

  test("a stored subscription is served from the start of runHttp() to its end") {
    val program = for
      opened <- Promise.make[Nothing, Option[String]]
      closed <- Promise.make[Nothing, Unit]
      deleted <- Ref.make(false)
      event = McpEvent[Unit, Json.Obj]("thing", "A thing").push { (_, ctx) =>
        opened.succeed(ctx.principal) *> ZIO.addFinalizer(closed.succeed(())) *>
          ZIO.succeed(EventFeed.live(ZStream.never))
      }.withWebhook
      secret = "whsec_" + "A" * 43 + "="
      store = new WebhookStore:
        def load = ZIO.succeed(
          List(
            StoredWebhook("sub_1", "alice", "https://hooks.test/", secret, "thing", Json.Obj(), None)
          )
        )
        def save(webhook: StoredWebhook) = ZIO.unit
        def delete(id: String) = deleted.set(true)
      settings = WebhookSettings(_ => ZIO.none)(using nowhere).withStore(store)
      server = McpServer(
        "Hooks",
        settings = McpServerSettings(port = 0, events = EventSettings(webhooks = Some(settings)))
      )
      _ <- server.event(event)
      running <- server.runHttp().forkDaemon
      principal <- opened.await
      early <- closed.isDone
      _ <- running.interrupt
      late <- closed.isDone
      gone <- deleted.get
    yield (principal, early, late, gone)
    val outcome = Unsafe.unsafe(implicit u =>
      Runtime.default.unsafe
        .run(program.timeoutFail(new RuntimeException("the test did not finish"))(60.seconds))
        .getOrThrowFiberFailure()
    )
    assert(outcome == (Some("alice"), false, true, false))
  }
