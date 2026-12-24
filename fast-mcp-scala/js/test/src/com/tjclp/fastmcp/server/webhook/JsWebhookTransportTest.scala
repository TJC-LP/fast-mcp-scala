package com.tjclp.fastmcp.server.webhook

import scala.scalajs.js
import scala.scalajs.js.annotation.JSImport

import zio.*

import com.tjclp.fastmcp.testkit.TestTls

class JsWebhookTransportTest extends WebhookTransportContract:
  import JsWebhookTransportTest.*

  protected val trusting: WebhookTransport = new JsWebhookTransport(Some(TestTls.Certificate))

  protected val standard: WebhookTransport = JsWebhookTransport.webhookInstance

  protected def server: ZIO[Scope, Throwable, Int] =
    ZIO
      .acquireRelease(ZIO.async[Any, Throwable, js.Dynamic] { done =>
        val options = js.Dynamic.literal(key = TestTls.PrivateKey, cert = TestTls.Certificate)
        val made = HttpsServer.createServer(options, answer)
        made.listen(0, "127.0.0.1", (() => done(ZIO.succeed(made))): js.Function0[Unit])
      })(made =>
        ZIO.async[Any, Nothing, Unit] { done =>
          made.close((() => done(ZIO.unit)): js.Function0[Unit])
          made.closeAllConnections()
        }
      )
      .map(_.address().port.asInstanceOf[Int])

object JsWebhookTransportTest:

  @js.native @JSImport("node:https", JSImport.Namespace)
  private object HttpsServer extends js.Object:
    def createServer(
        options: js.Object,
        handler: js.Function2[js.Dynamic, js.Dynamic, Unit]
    ): js.Dynamic = js.native

  private val answer: js.Function2[js.Dynamic, js.Dynamic, Unit] = (request, response) =>
    var body = ""
    request.setEncoding("utf8")
    request.on("data", ((chunk: String) => body += chunk): js.Function1[String, Unit])
    request.on(
      "end",
      (() =>
        val target = request.url.asInstanceOf[String]
        target.takeWhile(_ != '?') match
          case "/echo" =>
            response.end(
              s"${request.headers.host}|${request.socket.servername}|${request.headers.selectDynamic("x-test")}|$target|$body"
            )
          case "/redirect" =>
            response.writeHead(302, js.Dynamic.literal(Location = "/echo"))
            response.end()
          case "/broken" =>
            response.writeHead(503)
            response.end()
          case "/large" =>
            (1 to 100).foreach(_ => response.write("x" * 1000))
            response.end()
          case "/drop" => request.socket.destroy()
          case _ => ()
      ): js.Function0[Any]
    )
