package com.tjclp.fastmcp.examples

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.*

import com.tjclp.fastmcp.{given, *}
import com.tjclp.fastmcp.server.router.Session
import com.tjclp.fastmcp.server.transport.MessageLoop

/** The shipped [[AppsServer]] example builds, declares `io.modelcontextprotocol/ui`, serves its
  * view and links both tools to it.
  */
class AppsServerExampleTest extends AnyFunSuite with Matchers:

  private def runUnsafe[A](effect: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.run(effect).getOrThrowFiberFailure())

  private val meta =
    """"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{"extensions":{"io.modelcontextprotocol/ui":{"mimeTypes":["text/html;profile=mcp-app"]}}}}"""

  test("AppsServer serves a view, two tools that point at it, and the declaration") {
    val core = runUnsafe(AppsServer.buildCore)
    val server = core.asInstanceOf[McpServer[Any]]
    val router = runUnsafe(server.buildRouter)
    def send(method: String, params: String = ""): String =
      val own = if params.isEmpty then "" else params + ","
      runUnsafe(
        Session
          .make("apps-example")
          .flatMap(
            MessageLoop.handleFrame(
              router,
              _,
              s"""{"jsonrpc":"2.0","id":1,"method":"$method","params":{$own$meta}}"""
            )
          )
      ).getOrElse(fail("no reply"))

    send("server/discover") should include(""""extensions":{"io.modelcontextprotocol/ui":{}}""")
    val tools = send("tools/list")
    tools should include(""""_meta":{"ui":{"resourceUri":"ui://counter/view"}}""")
    tools should include(""""_meta":{"ui":{"resourceUri":"ui://counter/view","visibility":["app"]}}""")
    send("resources/list") should include(""""mimeType":"text/html;profile=mcp-app"""")
    val read = send("resources/read", """"uri":"ui://counter/view"""")
    read should include("<!DOCTYPE html>")
    read should include(""""_meta":{"ui":{"prefersBorder":true}}""")
    val shown = send("tools/call", """"name":"show_counter","arguments":{"start":4}""")
    shown should include(""""structuredContent":{"count":4}""")
    val more = send("tools/call", """"name":"increment_counter","arguments":{"count":4}""")
    more should include(""""structuredContent":{"count":5}""")
  }
