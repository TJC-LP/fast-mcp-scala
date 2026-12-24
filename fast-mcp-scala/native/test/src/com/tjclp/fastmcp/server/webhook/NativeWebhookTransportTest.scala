package com.tjclp.fastmcp.server.webhook

import java.io.{BufferedReader, InputStreamReader}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import zio.*

import com.tjclp.fastmcp.testkit.TestTls

/** The TLS server is a `python3` process: Scala Native has no server side of TLS. */
class NativeWebhookTransportTest extends WebhookTransportContract:
  import NativeWebhookTransportTest.*

  protected lazy val trusting: WebhookTransport =
    new NativeWebhookTransport(Some(file("cert.pem", TestTls.Certificate).toString))

  protected val standard: WebhookTransport = NativeWebhookTransport.webhookInstance

  protected def server: ZIO[Scope, Throwable, Int] =
    ZIO
      .acquireRelease(ZIO.attemptBlocking {
        new ProcessBuilder(
          "python3",
          "-c",
          Server,
          file("cert.pem", TestTls.Certificate).toString,
          file("key.pem", TestTls.PrivateKey).toString
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
      })(process =>
        ZIO.attemptBlocking {
          process.destroy()
          process.waitFor()
        }.orDie
      )
      .flatMap(process =>
        ZIO.attemptBlocking(
          new BufferedReader(new InputStreamReader(process.getInputStream)).readLine().trim.toInt
        )
      )

object NativeWebhookTransportTest:

  private lazy val directory: Path = Files.createTempDirectory("webhook-tls")

  private def file(name: String, content: String): Path =
    Files.write(directory.resolve(name), content.getBytes(UTF_8))

  private val Server: String =
    """import http.server, ssl, sys, time
      |class Handler(http.server.BaseHTTPRequestHandler):
      |    protocol_version = "HTTP/1.1"
      |    def log_message(self, *args): pass
      |    def reply(self, status, body=b"", headers={}):
      |        self.send_response(status)
      |        for name, value in headers.items(): self.send_header(name, value)
      |        if "Transfer-Encoding" not in headers: self.send_header("Content-Length", str(len(body)))
      |        self.end_headers()
      |        self.wfile.write(body)
      |    def do_POST(self):
      |        body = self.rfile.read(int(self.headers["Content-Length"]))
      |        path = self.path.split("?")[0]
      |        if path == "/echo":
      |            name = getattr(self.connection, "requested_name", None) or ""
      |            text = "|".join([self.headers["Host"], name, self.headers["X-Test"], self.path, ""])
      |            self.reply(200, text.encode() + body)
      |        elif path == "/redirect": self.reply(302, b"", {"Location": "/echo"})
      |        elif path == "/broken": self.reply(503)
      |        elif path == "/large":
      |            chunk = b"3e8\r\n" + b"x" * 1000 + b"\r\n"
      |            self.reply(200, chunk * 100 + b"0\r\n\r\n", {"Transfer-Encoding": "chunked"})
      |        elif path == "/drop":
      |            self.close_connection = True
      |        else: time.sleep(3600)
      |def named(connection, name, context): connection.requested_name = name
      |context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
      |context.load_cert_chain(sys.argv[1], sys.argv[2])
      |context.sni_callback = named
      |class Server(http.server.ThreadingHTTPServer):
      |    daemon_threads = True
      |    def handle_error(self, request, address): pass
      |    def get_request(self):
      |        connection, address = self.socket.accept()
      |        return context.wrap_socket(connection, server_side=True, do_handshake_on_connect=False), address
      |server = Server(("127.0.0.1", 0), Handler)
      |print(server.server_address[1], flush=True)
      |server.serve_forever()
      |""".stripMargin
