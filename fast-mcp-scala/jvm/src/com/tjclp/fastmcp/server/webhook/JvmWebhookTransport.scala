package com.tjclp.fastmcp.server.webhook

import java.io.{BufferedInputStream, IOException, InputStream}
import java.net.{InetAddress, InetSocketAddress, Proxy, Socket, SocketTimeoutException}
import java.nio.charset.StandardCharsets.{ISO_8859_1, US_ASCII}
import javax.net.ssl.{SSLException, SSLSocket, SSLSocketFactory}

import scala.annotation.tailrec

import zio.*

import com.tjclp.fastmcp.server.webhook.WebhookTransport.{Failure, Response}

/** The JVM's [[WebhookTransport]]: one TLS connection for each request.
  *
  * Not `java.net.http.HttpClient`, which resolves the host by itself: there is no way to give it an
  * address together with the name the certificate has to match.
  */
private[fastmcp] final class JvmWebhookTransport(sslFactory: () => SSLSocketFactory)
    extends WebhookTransport:
  import JvmWebhookTransport.*

  private[fastmcp] def resolve(host: String): Task[List[IpAddress]] =
    ZIO.attemptBlocking(
      InetAddress
        .getAllByName(host)
        .toList
        .flatMap(address => IpAddress.fromBytes(address.getAddress))
    )

  private[fastmcp] def post(
      address: IpAddress,
      url: WebhookUrl,
      headers: List[(String, String)],
      body: Array[Byte],
      timeout: Duration
  ): IO[Failure, Response] =
    ZIO.suspendSucceed {
      // Not a SOCKS proxy from the system properties either: it would do the connecting.
      val socket = new Socket(Proxy.NO_PROXY)
      ZIO
        // A blocked read ignores interruption; closing the socket ends it.
        .attemptBlockingCancelable(exchange(socket, address, url, headers, body, timeout))(
          ZIO.succeed(closeQuietly(socket))
        )
        .refineOrDie {
          case _: SocketTimeoutException => Failure.Timeout
          case _: SSLException => Failure.Tls
          case _: IOException => Failure.Unreachable
        }
    }

  private def exchange(
      socket: Socket,
      address: IpAddress,
      url: WebhookUrl,
      headers: List[(String, String)],
      body: Array[Byte],
      timeout: Duration
  ): Response =
    val millis = math.min(math.max(timeout.toMillis, 1L), Int.MaxValue.toLong).toInt
    try
      socket.connect(
        new InetSocketAddress(InetAddress.getByAddress(url.host, address.bytes.toArray), url.port),
        millis
      )
      socket.setSoTimeout(millis)
      sslFactory().createSocket(socket, url.host, url.port, true) match
        case tls: SSLSocket =>
          val parameters = tls.getSSLParameters
          // Off by default: without it any valid certificate would do for any host.
          parameters.setEndpointIdentificationAlgorithm("HTTPS")
          tls.setSSLParameters(parameters)
          tls.startHandshake()
          val out = tls.getOutputStream
          out.write(requestHead(url, headers, body.length).getBytes(US_ASCII) ++ body)
          out.flush()
          readResponse(new BufferedInputStream(tls.getInputStream))
        case _ => throw new SSLException("the socket factory made a socket without TLS")
    finally closeQuietly(socket)

object JvmWebhookTransport:

  /** The JVM's outgoing HTTPS client for webhooks, with the JVM's default trust store. */
  given webhookInstance: WebhookTransport =
    new JvmWebhookTransport(() =>
      SSLSocketFactory.getDefault match
        case factory: SSLSocketFactory => factory
        case _ => throw new SSLException("no TLS on this JVM")
    )

  private val MaxHeadBytes = 32 * 1024

  private def closeQuietly(socket: Socket): Unit =
    try socket.close()
    catch case _: IOException => ()

  private def requestHead(url: WebhookUrl, headers: List[(String, String)], length: Int): String =
    val lines = List(
      s"POST ${url.target} HTTP/1.1",
      s"Host: ${url.authority}",
      "Connection: close",
      "Accept: application/json",
      s"Content-Length: $length"
    ) ++ headers.map((name, value) => s"$name: $value")
    lines.mkString("", "\r\n", "\r\n\r\n")

  /** Read one HTTP/1.1 response, of whose body as much as is wanted. The connection is not used
    * again, so the rest is left unread.
    */
  private[webhook] def readResponse(in: InputStream): Response =
    @tailrec
    def head(budget: Int): (Int, Map[String, String]) =
      val status = statusOf(line(in, budget))
      val headers = headersOf(in, budget)
      if status >= 200 then (status, headers) else head(budget - 1024)
    val (status, headers) = head(MaxHeadBytes)
    val body =
      try
        if headers.get("transfer-encoding").exists(_.toLowerCase.contains("chunked")) then
          chunked(in, Array.emptyByteArray)
        else
          val length = headers
            .get("content-length")
            .map(
              _.toLongOption.filter(_ >= 0L).getOrElse(throw new IOException("malformed length"))
            )
          in.readNBytes(
            math
              .min(length.getOrElse(Long.MaxValue), WebhookTransport.MaxResponseBytes.toLong)
              .toInt
          )
      // The status is the answer; a body that breaks off is one without the challenge.
      catch case _: IOException => Array.emptyByteArray
    Response(status, body)

  private def statusOf(line: String): Int =
    line.split(" ", 3).toList match
      case version :: code :: _
          if version.startsWith("HTTP/1.") && code.length == 3 && code.forall(_.isDigit) =>
        code.toInt
      case _ => throw new IOException("malformed status line")

  private def headersOf(in: InputStream, budget: Int): Map[String, String] =
    @tailrec
    def go(left: Int, acc: Map[String, String]): Map[String, String] =
      line(in, left) match
        case "" => acc
        case text =>
          val at = text.indexOf(':')
          if at <= 0 then throw new IOException("malformed header")
          go(
            left - text.length - 2,
            acc.updated(text.substring(0, at).toLowerCase, text.substring(at + 1).trim)
          )
    go(budget, Map.empty)

  private def line(in: InputStream, budget: Int): String =
    val out = new java.io.ByteArrayOutputStream()
    @tailrec
    def go(): Unit =
      in.read() match
        case -1 => throw new IOException("the connection was closed")
        case '\n' => ()
        case _ if out.size >= budget => throw new IOException("the response head is too long")
        case byte =>
          out.write(byte)
          go()
    go()
    out.toString(ISO_8859_1).stripSuffix("\r")

  @tailrec
  private def chunked(in: InputStream, acc: Array[Byte]): Array[Byte] =
    val size = line(in, 1024).takeWhile(_ != ';').trim
    val length =
      try java.lang.Long.parseLong(size, 16)
      catch case _: NumberFormatException => throw new IOException("malformed chunk")
    val room = WebhookTransport.MaxResponseBytes - acc.length
    if length <= 0L then acc
    else
      val read = in.readNBytes(math.min(length, room.toLong).toInt)
      if read.length >= room || read.length < length then acc ++ read
      else
        val _ = line(in, 2)
        chunked(in, acc ++ read)
