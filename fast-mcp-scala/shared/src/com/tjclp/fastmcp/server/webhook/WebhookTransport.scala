package com.tjclp.fastmcp.server.webhook

import scala.annotation.implicitNotFound

import zio.*

/** The outgoing HTTPS client webhooks are delivered with. Every platform has one, given by the root
  * import: a TLS socket on the JVM, `node:https` on Bun, libcurl on Scala Native.
  *
  * It is asked for by [[com.tjclp.fastmcp.server.WebhookSettings]] and by nothing else, so a server
  * without webhooks neither contains nor links a client.
  *
  * It cannot be implemented outside the library: the server's protection against requests to
  * internal addresses rests on what an implementation does and does not do.
  */
@implicitNotFound(
  "Webhook delivery needs the platform's HTTPS client: import com.tjclp.fastmcp.{*, given}"
)
trait WebhookTransport:

  /** Every address of `host`. */
  private[fastmcp] def resolve(host: String): Task[List[IpAddress]]

  /** POST to `address`, whatever the host resolves to by now. The TLS server name and the name the
    * certificate must be valid for are those of `url`. An implementation follows no redirect, uses
    * no proxy, and gives up by itself some time after `timeout`; the caller stops waiting sooner.
    */
  private[fastmcp] def post(
      address: IpAddress,
      url: WebhookUrl,
      headers: List[(String, String)],
      body: Array[Byte],
      timeout: Duration
  ): IO[WebhookTransport.Failure, WebhookTransport.Response]

private[fastmcp] object WebhookTransport:

  /** As much of a response body as is read. Only the answer to a challenge is looked at. */
  val MaxResponseBytes: Int = 16 * 1024

  enum Failure:
    /** No connection, or it broke before there was a response. */
    case Unreachable
    case Timeout
    case Tls

  final case class Response(status: Int, body: Array[Byte])
