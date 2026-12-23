package com.tjclp.fastmcp.server.webhook

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, IOException}
import java.net.{InetAddress, SocketException}
import java.nio.charset.StandardCharsets.{ISO_8859_1, US_ASCII}
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.security.{KeyFactory, KeyStore}
import java.util.Base64
import javax.net.ssl.*

import scala.jdk.CollectionConverters.*

import zio.*

import com.tjclp.fastmcp.testkit.TestTls

class JvmWebhookTransportTest extends WebhookTransportContract:
  import JvmWebhookTransportTest.*

  protected val trusting: WebhookTransport =
    new JvmWebhookTransport(() => context.getSocketFactory)

  protected val standard: WebhookTransport = JvmWebhookTransport.webhookInstance

  protected def server: ZIO[Scope, Throwable, Int] =
    ZIO
      .acquireRelease(ZIO.attemptBlocking {
        val socket =
          context.getServerSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val thread = new Thread(() => serve(socket.asInstanceOf[SSLServerSocket]))
        thread.setDaemon(true)
        thread.start()
        socket
      })(socket => ZIO.attemptBlocking(socket.close()).orDie)
      .map(_.getLocalPort)

  test("a malformed response is no defect") {
    def read(text: String) =
      val response = JvmWebhookTransport.readResponse(new ByteArrayInputStream(text.getBytes(US_ASCII)))
      (response.status, response.body.length)
    List("Content-Length: -1", "Content-Length: x", "Transfer-Encoding: chunked").foreach(header =>
      assert(read(s"HTTP/1.1 200 OK\r\n$header\r\n\r\n-5\r\nbody") == (200, 0))
    )
    List("", "garbage\r\n\r\n", "HTTP/1.1 9999 x\r\n\r\n", "HTTP/1.1 200 OK\r\n: x\r\n\r\n")
      .foreach(text => assertThrows[IOException](read(text)))
    succeed
  }

object JvmWebhookTransportTest:

  @SuppressWarnings(Array("org.wartremover.warts.Null")) // an empty KeyStore is loaded from null
  private lazy val context: SSLContext =
    val certificate = CertificateFactory
      .getInstance("X.509")
      .generateCertificate(new ByteArrayInputStream(TestTls.Certificate.getBytes(US_ASCII)))
    val der = Base64.getMimeDecoder.decode(
      TestTls.PrivateKey.linesIterator.filterNot(_.startsWith("-----")).mkString
    )
    val algorithm = certificate.getPublicKey.getAlgorithm
    val key = KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(der))
    val password = "test".toCharArray
    val store = KeyStore.getInstance("PKCS12")
    store.load(null, password)
    store.setKeyEntry("hooks", key, password, Array(certificate))
    store.setCertificateEntry("authority", certificate)
    val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    keys.init(store, password)
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    trust.init(store)
    val made = SSLContext.getInstance("TLS")
    made.init(keys.getKeyManagers, trust.getTrustManagers, new java.security.SecureRandom())
    made

  private def serve(socket: SSLServerSocket): Unit =
    try
      while true do
        val connection = socket.accept().asInstanceOf[SSLSocket]
        val thread = new Thread(() =>
          try answer(connection)
          catch case _: IOException => connection.close()
        )
        thread.setDaemon(true)
        thread.start()
    catch case _: SocketException => ()

  private def answer(connection: SSLSocket): Unit =
    val in = connection.getInputStream
    def line(): String =
      val out = new ByteArrayOutputStream()
      Iterator.continually(in.read()).takeWhile(b => b != '\n' && b >= 0).foreach(out.write(_))
      out.toString(ISO_8859_1).stripSuffix("\r")
    val target = line().split(" ").lift(1).getOrElse(throw new IOException("no request"))
    val headers = Iterator
      .continually(line())
      .takeWhile(_.nonEmpty)
      .map { header =>
        val at = header.indexOf(':')
        header.take(at).toLowerCase -> header.drop(at + 1).trim
      }
      .toMap
    val body = in.readNBytes(headers("content-length").toInt)
    def reply(head: String, content: Array[Byte]): Unit =
      connection.getOutputStream.write(s"HTTP/1.1 $head\r\n\r\n".getBytes(US_ASCII) ++ content)
      connection.close()
    target.takeWhile(_ != '?') match
      case "/echo" =>
        val names = connection.getSession match
          case session: ExtendedSSLSession =>
            session.getRequestedServerNames.asScala.collect { case n: SNIHostName => n.getAsciiName }
          case _ => Nil
        val text = s"${headers("host")}|${names.mkString}|${headers("x-test")}|$target|"
        val content = text.getBytes(US_ASCII) ++ body
        reply(s"200 OK\r\nContent-Length: ${content.length}", content)
      case "/redirect" => reply("302 Found\r\nLocation: /echo\r\nContent-Length: 0", Array.empty)
      case "/broken" => reply("503 Unavailable\r\nContent-Length: 0", Array.empty)
      case "/large" =>
        val chunk = "3e8\r\n" + "x" * 1000 + "\r\n"
        reply(
          "200 OK\r\nTransfer-Encoding: chunked",
          (chunk * 100 + "0\r\n\r\n").getBytes(US_ASCII)
        )
      case "/drop" => connection.close()
      case _ =>
        val _ = in.read()
