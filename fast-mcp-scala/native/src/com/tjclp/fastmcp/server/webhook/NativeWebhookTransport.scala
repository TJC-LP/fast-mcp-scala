package com.tjclp.fastmcp.server.webhook

import java.net.InetAddress

import scala.scalanative.libc.string.memcpy
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

import zio.*

import com.tjclp.fastmcp.server.webhook.WebhookTransport.{Failure, Response}

/** The Scala Native [[WebhookTransport]], on libcurl. A program links against it (`-lcurl`) only
  * when it uses this object, which nothing but `WebhookSettings` does.
  *
  * @param caFile
  *   a PEM file with the certificate authorities to trust instead of libcurl's own
  */
private[fastmcp] final class NativeWebhookTransport(caFile: Option[String])
    extends WebhookTransport:
  import NativeWebhookTransport.*

  private[fastmcp] def resolve(host: String): Task[List[IpAddress]] =
    ZIO.attemptBlocking(
      InetAddress
        .getAllByName(host)
        .toList
        .flatMap(address => IpAddress.fromBytes(address.getAddress))
    )

  // The call cannot be interrupted: `timeout` bounds how long it goes on after the caller left.
  private[fastmcp] def post(
      address: IpAddress,
      url: WebhookUrl,
      headers: List[(String, String)],
      body: Array[Byte],
      timeout: Duration
  ): IO[Failure, Response] =
    ZIO
      .attemptBlocking(perform(address, url, headers, body, timeout))
      .orDie
      .disconnect
      .flatMap(ZIO.fromEither(_))

  private def perform(
      address: IpAddress,
      url: WebhookUrl,
      headers: List[(String, String)],
      body: Array[Byte],
      timeout: Duration
  ): Either[Failure, Response] =
    initialised
    val handle = curl.curl_easy_init()
    if handle == null then Left(Failure.Unreachable)
    else
      try
        Zone {
          def set(option: CInt, value: String): Unit =
            require(curl.curl_easy_setopt(handle, option, toCString(value)) == 0, s"curl $option")
          def number(option: CInt, value: Long): Unit =
            require(
              curl.curl_easy_setopt(handle, option, value.toSize) == 0,
              s"curl option $option"
            )
          def list(entries: List[String]): Ptr[Byte] =
            entries.foldLeft(null.asInstanceOf[Ptr[Byte]])((acc, entry) =>
              curl.curl_slist_append(acc, toCString(entry))
            )
          val host = if url.address.exists(!_.isV4) then s"[${url.host}]" else url.host
          val target = if address.isV4 then address.text else s"[${address.text}]"
          // `HOST:PORT:CONNECT-TO-HOST:CONNECT-TO-PORT`: the name stays what TLS and `Host` use.
          val connectTo = list(List(s"$host:${url.port}:$target:${url.port}"))
          val headerList = list(
            // An empty `Expect` keeps curl from waiting for a `100 Continue`.
            ("Accept: application/json" :: "Expect:" :: Nil) ++
              headers.map((name, value) => s"$name: $value")
          )
          try
            val payload = alloc[Byte](body.length.toCSize + 1.toCSize)
            body.indices.foreach(i => payload(i) = body(i))
            // The bytes received so far, and how many there are.
            val received = alloc[Received]()
            received._1 = 0.toCSize
            received._2 = alloc[Byte](WebhookTransport.MaxResponseBytes.toCSize)

            set(Url, s"https://$host:${url.port}${url.target}")
            set(Protocols, "https")
            // Empty, not absent: absent is the proxy of the environment.
            set(ProxyUrl, "")
            // As written: `/a/../b` is not this client's to change.
            number(PathAsIs, 1L)
            number(FollowLocation, 0L)
            number(NoSignal, 1L)
            number(TimeoutMs, math.max(timeout.toMillis, 1L))
            number(FreshConnect, 1L)
            number(ForbidReuse, 1L)
            number(SslVerifyPeer, 1L)
            number(SslVerifyHost, 2L)
            caFile.foreach(set(CaInfo, _))
            number(Post, 1L)
            number(PostFieldSize, body.length.toLong)
            val pointers = List(
              curl.curl_easy_setopt(handle, ConnectTo, connectTo),
              curl.curl_easy_setopt(handle, HttpHeader, headerList),
              curl.curl_easy_setopt(handle, PostFields, payload),
              curl.curl_easy_setopt(handle, WriteFunction, CFuncPtr.toPtr(onBody)),
              curl.curl_easy_setopt(handle, WriteData, received)
            )
            require(pointers.forall(_ == 0), "curl")

            curl.curl_easy_perform(handle) match
              case code if code == 0 || (code == WriteError && statusOf(handle) > 0) =>
                val bytes = new Array[Byte](received._1.toInt)
                bytes.indices.foreach(i => bytes(i) = !(received._2 + i))
                Right(Response(statusOf(handle), bytes))
              case TimedOut => Left(Failure.Timeout)
              case code if TlsErrors(code) => Left(Failure.Tls)
              case _ => Left(Failure.Unreachable)
          finally
            curl.curl_slist_free_all(connectTo)
            curl.curl_slist_free_all(headerList)
        }
      finally curl.curl_easy_cleanup(handle)

object NativeWebhookTransport:

  /** The Scala Native HTTPS client for webhooks: libcurl, with its trust store. Using it links the
    * program against libcurl.
    */
  given webhookInstance: WebhookTransport = new NativeWebhookTransport(None)

  private type Received = CStruct2[CSize, Ptr[Byte]]

  // Not thread-safe in older versions, hence once and before anything else.
  private lazy val initialised: Unit =
    val _ = curl.curl_global_init(3L.toSize)

  /** Keeps what there is room for and says it took everything, so that the transfer goes on. */
  private val onBody: CFuncPtr4[Ptr[Byte], CSize, CSize, Ptr[Received], CSize] =
    CFuncPtr4.fromScalaFunction { (data, size, count, received) =>
      val offered = size * count
      val room = WebhookTransport.MaxResponseBytes.toCSize - received._1
      val taken = if offered < room then offered else room
      if taken > 0.toCSize then
        val _ = memcpy(received._2 + received._1, data, taken)
        received._1 = received._1 + taken
      offered
    }

  private def statusOf(handle: Ptr[Byte]): Int =
    val status = stackalloc[CLong]()
    !status = 0.toSize
    val _ = curl.curl_easy_getinfo(handle, ResponseCode, status)
    (!status).toInt

  // curl.h: CURLoption
  private val PostFieldSize = 60
  private val Post = 47
  private val FollowLocation = 52
  private val FreshConnect = 74
  private val ForbidReuse = 75
  private val SslVerifyPeer = 64
  private val SslVerifyHost = 81
  private val NoSignal = 99
  private val TimeoutMs = 155
  private val PathAsIs = 234
  private val WriteData = 10001
  private val Url = 10002
  private val ProxyUrl = 10004
  private val PostFields = 10015
  private val HttpHeader = 10023
  private val CaInfo = 10065
  private val ConnectTo = 10243
  private val Protocols = 10318 // CURLOPT_PROTOCOLS_STR, 7.85.0
  private val WriteFunction = 20011
  // curl.h: CURLINFO, CURLcode
  private val ResponseCode = 0x200002
  private val WriteError = 23
  private val TimedOut = 28
  private val TlsErrors: Set[Int] = Set(35, 53, 54, 58, 59, 60, 64, 66, 77, 80, 82, 83, 90, 91, 98)

@link("curl")
@extern
private object curl:
  def curl_global_init(flags: CLong): CInt = extern
  def curl_easy_init(): Ptr[Byte] = extern
  def curl_easy_cleanup(handle: Ptr[Byte]): Unit = extern
  def curl_easy_setopt(handle: Ptr[Byte], option: CInt, args: Any*): CInt = extern
  def curl_easy_getinfo(handle: Ptr[Byte], info: CInt, args: Any*): CInt = extern
  def curl_slist_append(list: Ptr[Byte], text: CString): Ptr[Byte] = extern
  def curl_slist_free_all(list: Ptr[Byte]): Unit = extern
  @blocking def curl_easy_perform(handle: Ptr[Byte]): CInt = extern
