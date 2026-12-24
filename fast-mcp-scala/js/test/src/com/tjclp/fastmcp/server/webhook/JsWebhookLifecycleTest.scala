package com.tjclp.fastmcp.server.webhook

import scala.concurrent.ExecutionContext

import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.ast.Json
import zio.stream.ZStream

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.server.transport.startStatefulHttp
import com.tjclp.fastmcp.testkit.Eventually

/** The Bun handle resumes the stored webhook subscriptions and stops them with `stop()`. */
class JsWebhookLifecycleTest extends AsyncFunSuite:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  test("a stored subscription is served from the start of the handle to its stop()") {
    val secret = "whsec_" + "A" * 43 + "="
    val program = for
      opened <- Promise.make[Nothing, Option[String]]
      closed <- Promise.make[Nothing, Unit]
      event = McpEvent[Unit, Json.Obj]("thing", "A thing").push { (_, ctx) =>
        opened.succeed(ctx.principal) *> ZIO.addFinalizer(closed.succeed(())) *>
          ZIO.succeed(EventFeed.live(ZStream.never))
      }.withWebhook
      store = new WebhookStore:
        // Asynchronous, as a database is.
        def load = Eventually.holds("a pause")(ZIO.succeed(true)) *> ZIO.yieldNow.as(
          List(
            StoredWebhook("sub_1", "alice", "https://hooks.test/", secret, "thing", Json.Obj(), None)
          )
        )
        def save(webhook: StoredWebhook) = ZIO.unit
        def delete(id: String) = ZIO.unit
      server = McpServer(
        "Hooks",
        settings = McpServerSettings(
          port = 0,
          events =
            EventSettings(webhooks = Some(WebhookSettings(_ => ZIO.none).withStore(store)))
        )
      )
      _ <- server.event(event)
      handle <- ZIO.attempt(server.startStatefulHttp())
      principal <- opened.await
      early <- closed.isDone
      _ <- ZIO.attempt(handle.stop())
      _ <- closed.await
    yield assert(principal.contains("alice") && !early)
    Unsafe.unsafe(implicit u =>
      Runtime.default.unsafe.runToFuture(
        program.timeoutFail(new RuntimeException("the test did not finish"))(60.seconds)
      )
    )
  }
