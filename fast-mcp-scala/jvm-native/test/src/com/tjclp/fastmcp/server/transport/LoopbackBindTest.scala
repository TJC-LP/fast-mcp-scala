package com.tjclp.fastmcp
package server.transport

import java.net.{InetAddress, ServerSocket}

import scala.util.Try

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.server.transport.http.SocketHttpServer

/** `HostGuard`'s reading of a bind address against the platform's own (TJC-9390), on the JVM and on
  * Scala Native: whatever `host` the socket layer binds to loopback, the settings either resolve to
  * the automatic guard or are refused at startup. The Bun twin is `JsGuardsAndHeadersTest`.
  */
class LoopbackBindTest extends AnyFunSuite with Matchers:

  /** Whether a listener for `host` ends up on a loopback address here; `None` when it cannot bind. */
  private def bindsLoopback(host: String): Option[Boolean] =
    Try {
      val address = SocketHttpServer.bindAddress(host, 0)
      val server = new ServerSocket()
      try
        server.bind(address)
        HostGuard.isLoopbackAddress(server.getInetAddress.getHostAddress)
      finally server.close()
    }.toOption

  private def refusedAtStartup(settings: McpServerSettings): Boolean =
    HttpRequestGuards.validateSettings(settings).left.exists(_.contains("loopback address"))

  private val literals = List(
    "127.0.0.1", "::1", "[::1]", "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1", "::ffff:7f00:1",
    "::FFFF:7F00:0001", "0:0:0:0:0:ffff:127.0.0.1", "0:0:0:0:0:ffff:7f00:1", "", " ", "127.1",
    "127.0.1", "127.0.0.001", "127.00.0.1", "2130706433", "0x7f.1", "0x7f000001", "0177.0.0.1",
    "017700000001", "127.0.0.1.", "0.0.0.0", "0", "0.0", "::", "[::]", "::ffff:0.0.0.0", "::0"
  )

  test("a literal the platform binds to loopback is guarded, or refused at startup") {
    for host <- literals do
      withClue(s"host = '$host': ") {
        val settings = McpServerSettings(host = host)
        val guarded = settings.hostGuardPolicy.mode == HostGuard.Mode.AutomaticLoopback
        if bindsLoopback(host).contains(true) then
          (guarded || refusedAtStartup(settings)) shouldBe true
        if guarded then bindsLoopback(host) should not be Some(false)
      }
  }

  test("a value that platforms read differently is refused, unless the guard does not depend on it") {
    val ambiguous =
      List("", "  ", "127.1", "2130706433", "0x7f000001", "0177.0.0.1", "127.0.0.1.", "0", "::1::")
    for host <- ambiguous do
      withClue(s"host = '$host': ") {
        val settings = McpServerSettings(host = host)
        refusedAtStartup(settings) shouldBe true
        refusedAtStartup(settings.copy(allowedOrigins = Some(Set("http://localhost:5173")))) shouldBe
          true
        refusedAtStartup(settings.copy(allowedHosts = Some(Set("mcp.example.com")))) shouldBe false
        refusedAtStartup(settings.copy(dnsRebindingProtection = false)) shouldBe false
      }
    for host <- List("0.0.0.0", "::", "192.168.1.20", "fe80::1%en0", "mcp.internal", "10-0-0-1.local") do
      withClue(s"host = '$host': ")(refusedAtStartup(McpServerSettings(host = host)) shouldBe false)
  }

  test("a host that does not resolve is an error, not a listener on every interface") {
    val failure = Try(SocketHttpServer.bindAddress("no-such-host.invalid", 0))
    failure.isFailure shouldBe true
    SocketHttpServer.bindAddress("[::1]", 0).getAddress.isLoopbackAddress shouldBe true
  }

  test("isLoopbackAddress agrees with InetAddress") {
    for address <- List("127.0.0.1", "127.9.9.9", "::1", "10.0.0.1", "0.0.0.0", "::", "fe80::1") do
      withClue(s"$address: ") {
        val platform = InetAddress.getByName(address)
        HostGuard.isLoopbackAddress(platform.getHostAddress) shouldBe platform.isLoopbackAddress
      }
  }
