package com.tjclp.fastmcp.server.webhook

import java.nio.charset.StandardCharsets.UTF_8

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.compatible.Assertion
import org.scalatest.funsuite.AsyncFunSuite
import zio.*

import com.tjclp.fastmcp.server.webhook.WebhookTransport.{Failure, Response}
import com.tjclp.fastmcp.testkit.TestTls

/** What every platform's HTTPS client for webhooks does, against a TLS server on this machine with
  * the certificate of [[TestTls]]. The server answers by path:
  *
  *   - `/echo`: 200, `Host`, the TLS server name, `X-Test`, the path and the body, joined with `|`
  *   - `/redirect`: 302 to `/echo`
  *   - `/large`: 200 and 100,000 bytes, chunked; `/broken`: 503
  *   - `/drop`: closes the connection; `/silent`: never answers
  */
abstract class WebhookTransportContract extends AsyncFunSuite:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  /** The client with [[TestTls.Certificate]] as its only authority. */
  protected def trusting: WebhookTransport

  /** The client a server gets. */
  protected def standard: WebhookTransport

  /** The port of a new server. */
  protected def server: ZIO[Scope, Throwable, Int]

  private val Loopback = IpAddress.parse("127.0.0.1").getOrElse(fail("an address"))

  private def run(effect: ZIO[Scope, Throwable, Assertion]): Future[Assertion] =
    val bounded =
      ZIO.scoped(effect).timeoutFail(new RuntimeException("the test did not finish"))(60.seconds)
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(bounded))

  private def post(
      client: WebhookTransport,
      port: Int,
      target: String,
      host: String = TestTls.Host
  ): UIO[Either[Failure, Response]] =
    val url = WebhookUrl.parse(s"https://$host:$port$target").fold(fail(_), identity)
    client
      .post(Loopback, url, List("X-Test" -> "yes"), "h\u00e9llo".getBytes(UTF_8), 30.seconds)
      .either

  private def text(response: Either[Failure, Response]): String =
    response.fold(e => fail(e.toString), r => s"${r.status} ${new String(r.body, UTF_8)}")

  test("a request goes to the given address under the name of the URL") {
    run(for
      port <- server
      reply <- post(trusting, port, "/echo?a=%20b")
    yield assert(
      text(reply) == s"200 ${TestTls.Host}:$port|${TestTls.Host}|yes|/echo?a=%20b|h\u00e9llo"
    ))
  }

  test("the certificate has to be for the name, and from a trusted authority") {
    run(for
      port <- server
      name <- post(trusting, port, "/echo", host = "other.test")
      address <- post(trusting, port, "/echo", host = "127.0.0.1")
      authority <- post(standard, port, "/echo")
    yield assert(List(name, address, authority).forall(_ == Left(Failure.Tls)), (name, address, authority)))
  }

  test("a redirect is an answer, not an instruction") {
    run(for
      port <- server
      reply <- post(trusting, port, "/redirect")
      broken <- post(trusting, port, "/broken")
    yield assert(reply.map(_.status) == Right(302) && broken.map(_.status) == Right(503)))
  }

  test("a long response is cut") {
    run(for
      port <- server
      reply <- post(trusting, port, "/large")
    yield assert(
      reply.map(r => (r.status, r.body.length, r.body.forall(_ == 'x'))) ==
        Right((200, WebhookTransport.MaxResponseBytes, true))
    ))
  }

  test("no server and no answer are told apart from bad TLS") {
    run(for
      port <- server
      dropped <- post(trusting, port, "/drop")
      // The scope is closed: nothing listens there any more.
      closed <- ZIO.scoped(server)
      refused <- post(trusting, closed, "/echo")
    yield assert(dropped == Left(Failure.Unreachable) && refused == Left(Failure.Unreachable)))
  }

  test("a request nobody answers can be given up") {
    run(for
      port <- server
      silent <- post(trusting, port, "/silent").timeout(300.millis)
      reply <- post(trusting, port, "/echo")
    yield assert(silent.isEmpty && reply.isRight))
  }

  test("a name is resolved to all its addresses, or fails") {
    run(for
      found <- standard.resolve("localhost")
      missing <- standard.resolve("nowhere.invalid").either
    yield assert(
      found.nonEmpty && !found.exists(_.isGlobal) && missing.fold(_ => true, _.isEmpty)
    ))
  }
