package com.tjclp.fastmcp
package conformance

import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.scalajs.js

import org.scalatest.flatspec.AsyncFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.*

import com.tjclp.fastmcp.server.transport.startStatefulHttp

case class JsEventArgs(region: Option[String])
case class JsEventData(id: String)

/** The Events extension over the Bun HTTP backend on 2026-07-28 (TJC-7022), over a real `Bun.serve`
  * listener. The twin of `EventsHttpHandlerTest`: `Mcp-Name` and `Mcp-Param-*` are checked against
  * the body.
  *
  * Port 28997: no other Scala.js suite uses it.
  */
class JsEventsHttpTest extends AsyncFlatSpec with Matchers:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def fromJsPromise[A](p: js.Promise[A]): Future[A] =
    val promise = Promise[A]()
    val _ = p.`then`[Unit](
      (value: A) => { val _ = promise.trySuccess(value); () },
      (err: scala.Any) =>
        val t = err match
          case th: Throwable => th
          case other => new RuntimeException(String.valueOf(other))
        val _ = promise.tryFailure(t)
        ()
    )
    promise.future

  private val port = 28997

  private val event = McpEvent[JsEventArgs, JsEventData]("incident.created", "An event")
    .withInputSchema(
      ToolInputSchema.unsafeFromJsonString(
        """{"type":"object","properties":{"region":{"type":"string","x-mcp-header":"Region"}}}"""
      )
    )
    .poll((_, _) => ZIO.succeed("0"))((_, _) => ZIO.succeed(EventBatch(Nil, "0")))

  private def post(method: String, params: String, extra: (String, String)*): Future[(Int, String)] =
    val headers = Seq(
      "content-type" -> "application/json",
      "accept" -> "application/json, text/event-stream",
      "mcp-protocol-version" -> "2026-07-28",
      "mcp-method" -> method
    ) ++ extra
    val init = js.Dynamic.literal(
      method = "POST",
      headers = js.Dictionary[String](headers*),
      body =
        s"""{"jsonrpc":"2.0","id":7,"method":"$method","params":{$params"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}"""
    )
    for
      resp <- fromJsPromise(
        js.Dynamic.global
          .fetch(s"http://127.0.0.1:$port/mcp", init)
          .asInstanceOf[js.Promise[js.Dynamic]]
      )
      text <- fromJsPromise(resp.text().asInstanceOf[js.Promise[String]])
    yield (resp.status.asInstanceOf[Int], text)

  "events/list and events/poll (Bun)" should "be served, with Mcp-Name and Mcp-Param checked" in {
    val server = com.tjclp.fastmcp.server
      .McpServer("JsEvents", "0.1.0", McpServerSettings(host = "127.0.0.1", port = port))
    Unsafe.unsafe { implicit u =>
      val _ = Runtime.default.unsafe.run(server.event(event)).getOrThrowFiberFailure()
    }
    val handle = server.startStatefulHttp()
    val params = """"name":"incident.created","arguments":{"region":"us-west1"},"""
    val name = "mcp-name" -> "incident.created"
    val checks =
      for
        list <- post("events/list", "")
        served <- post("events/poll", params, name, "mcp-param-region" -> "us-west1")
        noName <- post("events/poll", params, "mcp-param-region" -> "us-west1")
        noParam <- post("events/poll", params, name)
      yield
        list._1 shouldBe 200
        list._2 should include(""""delivery":["poll"]""")
        served._1 shouldBe 200
        served._2 should include(""""cursor":"0"""")
        List(noName, noParam).foreach { (status, body) =>
          status shouldBe 400
          body should include("-32020")
        }
        succeed
    checks.andThen { case _ => handle.stop() }
  }
