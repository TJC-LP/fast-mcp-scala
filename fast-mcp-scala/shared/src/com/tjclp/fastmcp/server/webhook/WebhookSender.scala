package com.tjclp.fastmcp.server.webhook

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant

import zio.*

import com.tjclp.fastmcp.server.{ServerClock, WebhookSettings}

/** Sends one signed request to a callback URL. The address is chosen, checked and connected to for
  * every request anew: a name that was fine at the last one may point inside the network at this
  * one.
  */
private[fastmcp] final class WebhookSender(
    settings: WebhookSettings,
    clock: ServerClock,
    sha256: Array[Byte] => Array[Byte]
):
  import WebhookSender.*

  /** `connecting` is asked before each connection, with the address it goes to. */
  def send[E](
      url: WebhookUrl,
      subscriptionId: String,
      keys: List[Chunk[Byte]],
      messageId: String,
      body: String,
      connecting: IpAddress => IO[E, Unit] = (_: IpAddress) => ZIO.unit
  ): IO[ErrorCategory | E, WebhookTransport.Response] =
    val bytes = body.getBytes(UTF_8)
    for
      now <- Clock.instant
      timestamp = now.getEpochSecond
      headers = List(
        "Content-Type" -> "application/json",
        "webhook-id" -> messageId,
        "webhook-timestamp" -> timestamp.toString,
        "webhook-signature" -> WebhookSignature.header(sha256, keys, messageId, timestamp, bytes),
        "X-MCP-Subscription-Id" -> subscriptionId
      )
      response <- addresses(url)
        .flatMap(post(_, url, headers, bytes, connecting))
        .raceFirst(clock.sleep(settings.requestTimeout) *> ZIO.fail(ErrorCategory.Timeout))
    yield response

  /** Fails as [[send]] would when the URL names an address instead of a host, and it is not one
    * that may be connected to.
    */
  def checkLiteral(url: WebhookUrl): IO[ErrorCategory, Unit] =
    ZIO.foreachDiscard(url.address)(address => permitted(url, List(address)))

  /** Where `url` may be connected to, IPv4 first. */
  private def addresses(url: WebhookUrl): IO[ErrorCategory, List[IpAddress]] =
    for
      all <- url.address match
        case Some(address) => ZIO.succeed(List(address))
        case None =>
          settings.transport
            .resolve(url.host)
            .orElseFail(ErrorCategory.ConnectionRefused)
      allowed <- permitted(url, all)
    yield (allowed.filter(_.isV4) ++ allowed.filterNot(_.isV4)).take(MaxAddresses)

  private def permitted(
      url: WebhookUrl,
      all: List[IpAddress]
  ): IO[ErrorCategory, List[IpAddress]] =
    val allowed = all.filter(address => settings.privateAddresses || address.isGlobal)
    for
      // The client is told the same as when nothing listens there: it must not learn what names
      // mean inside this network.
      _ <- ZIO
        .logWarning(
          s"webhook delivery to '${url.host}' refused: it has no globally routable address " +
            "(WebhookSettings.withPrivateAddresses)"
        )
        .when(all.nonEmpty && allowed.isEmpty)
      _ <- ZIO.fail(ErrorCategory.ConnectionRefused).when(allowed.isEmpty)
    yield allowed

  private def post[E](
      addresses: List[IpAddress],
      url: WebhookUrl,
      headers: List[(String, String)],
      body: Array[Byte],
      connecting: IpAddress => IO[E, Unit]
  ): IO[ErrorCategory | E, WebhookTransport.Response] =
    addresses match
      case Nil => ZIO.fail(ErrorCategory.ConnectionRefused)
      case address :: rest =>
        connecting(address) *> settings.transport
          .post(address, url, headers, body, settings.requestTimeout)
          // Whatever an endpoint can provoke is a failed attempt: a delivery that died would never
          // be settled, and hold back the cursor for good.
          .catchAllDefect(defect =>
            ZIO.logError(s"webhook request to '${url.host}' failed: $defect") *>
              ZIO.fail(WebhookTransport.Failure.Unreachable)
          )
          .catchAll {
            case WebhookTransport.Failure.Unreachable => post(rest, url, headers, body, connecting)
            case WebhookTransport.Failure.Timeout => ZIO.fail(ErrorCategory.Timeout)
            case WebhookTransport.Failure.Tls => ZIO.fail(ErrorCategory.TlsError)
          }

private[fastmcp] object WebhookSender:

  /** How many addresses of one host are tried for one request. */
  private val MaxAddresses = 3

  /** All a client is ever told about its endpoint. */
  enum ErrorCategory(val wireName: String):
    case ConnectionRefused extends ErrorCategory("connection_refused")
    case Timeout extends ErrorCategory("timeout")
    case TlsError extends ErrorCategory("tls_error")
    case Http4xx extends ErrorCategory("http_4xx")
    case Http5xx extends ErrorCategory("http_5xx")
    case ChallengeFailed extends ErrorCategory("challenge_failed")

  def isSuccess(status: Int): Boolean = status >= 200 && status < 300

  /** The category of a response that is no success. The protocol has none for a redirect, which is
    * not followed: like a 4xx, it is the endpoint's configuration that has to change.
    */
  def categoryOf(status: Int): ErrorCategory =
    if status >= 500 then ErrorCategory.Http5xx else ErrorCategory.Http4xx

  /** The health of a subscription's endpoint. `lastError` and `failedSince` are of the failures
    * since the last delivery.
    */
  final case class Status(
      lastDeliveryAt: Option[Instant] = None,
      lastError: Option[ErrorCategory] = None,
      failedSince: Option[Instant] = None
  )
