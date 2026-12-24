package com.tjclp.fastmcp.server.webhook

import scala.scalajs.js
import scala.scalajs.js.JSConverters.*
import scala.scalajs.js.typedarray.{Int8Array, Uint8Array}

import zio.*

import com.tjclp.fastmcp.facades.node.{NodeDns, NodeHttps}
import com.tjclp.fastmcp.server.webhook.WebhookTransport.{Failure, Response}

/** The [[WebhookTransport]] of Bun and Node.js, on `node:https`: unlike `fetch` it takes an address
  * and the server name separately, and follows no redirect.
  *
  * @param ca
  *   the certificate authorities to trust instead of the runtime's own
  */
private[fastmcp] final class JsWebhookTransport(ca: Option[String]) extends WebhookTransport:
  import JsWebhookTransport.*

  private[fastmcp] def resolve(host: String): Task[List[IpAddress]] =
    ZIO.async { done =>
      NodeDns.lookup(
        host,
        js.Dynamic.literal(all = true),
        (error, addresses) =>
          done(
            addresses.toOption match
              case Some(found) if error == null =>
                ZIO.succeed(found.toList.flatMap(entry => IpAddress.parse(entry.address)))
              case _ => ZIO.fail(new java.io.IOException(s"cannot resolve $host"))
          )
      )
    }

  private[fastmcp] def post(
      address: IpAddress,
      url: WebhookUrl,
      headers: List[(String, String)],
      body: Array[Byte],
      timeout: Duration
  ): IO[Failure, Response] =
    ZIO.asyncInterrupt { done =>
      // The empty name for an address: it is no valid TLS server name, and the certificate is then
      // checked against the address itself.
      val options = js.Dynamic.literal(
        host = address.text,
        port = url.port,
        servername = if url.address.isDefined then "" else url.host,
        method = "POST",
        path = url.target,
        // A connection of its own: a pooled one may lead to an address checked long ago.
        agent = false,
        headers = (List(
          "Host" -> url.authority,
          "Accept" -> "application/json",
          "Content-Length" -> body.length.toString
        ) ++ headers).toMap.toJSDictionary
      )
      ca.foreach(pem => options.updateDynamic("ca")(pem))
      val request = NodeHttps.request(
        options.asInstanceOf[js.Object],
        response =>
          val received = Array.newBuilder[Byte]
          def answer(): Unit =
            done(
              ZIO.succeed(
                Response(
                  response.statusCode,
                  received.result().take(WebhookTransport.MaxResponseBytes)
                )
              )
            )
          response.on(
            "data",
            chunk =>
              if received.knownSize < WebhookTransport.MaxResponseBytes then
                val bytes = chunk.asInstanceOf[Uint8Array]
                received ++= new Int8Array(bytes.buffer, bytes.byteOffset, bytes.length).toArray
          )
          // Whichever comes first; `done` counts once.
          response.on("end", _ => answer())
          response.on("error", _ => answer())
          response.on("close", _ => answer())
      )
      request.on("error", error => done(ZIO.fail(failureOf(error))))
      request.end(
        new Uint8Array(js.typedarray.byteArray2Int8Array(body).buffer)
      )
      Left(ZIO.succeed(request.destroy()))
    }

object JsWebhookTransport:

  /** The outgoing HTTPS client for webhooks of Bun and Node.js, with the runtime's trust store. */
  given webhookInstance: WebhookTransport = new JsWebhookTransport(None)

  /** The errors of a connection; what else can go wrong before a response is TLS. */
  private val NetworkCodes: Set[String] = Set(
    "ECONNREFUSED",
    "ECONNRESET",
    "ECONNABORTED",
    "EHOSTUNREACH",
    "EHOSTDOWN",
    "ENETUNREACH",
    "ENETDOWN",
    "EADDRNOTAVAIL",
    "EPIPE",
    "ConnectionRefused",
    "ConnectionClosed",
    "FailedToOpenSocket"
  )

  private def failureOf(error: js.Any): Failure =
    val code = error.asInstanceOf[js.Dynamic].code
    if js.typeOf(code) != "string" then Failure.Unreachable
    else
      code.asInstanceOf[String] match
        case "ETIMEDOUT" => Failure.Timeout
        case known if NetworkCodes(known) || known.startsWith("HPE_") => Failure.Unreachable
        case _ => Failure.Tls
