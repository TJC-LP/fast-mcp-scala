package com.tjclp.fastmcp
package server

import java.time.Duration

import scala.concurrent.ExecutionContext

import org.scalatest.funsuite.AsyncFunSuite

/** `McpServerSettings.connections`: what it accepts, and the share of the ceiling one client gets.
  * The limits themselves are pinned on real sockets (`ConnectionLimitsContract`,
  * `JsConnectionLimitsTest`).
  */
class ConnectionSettingsSpec extends AsyncFunSuite:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  test("a timeout that is not one, and a count below one, are refused when the settings are built") {
    val bad = List[() => ConnectionSettings](
      () => ConnectionSettings(idleTimeout = Duration.ZERO),
      () => ConnectionSettings(requestReadTimeout = Duration.ofMillis(-1)),
      () => ConnectionSettings(writeStallTimeout = Duration.ofNanos(999_999)),
      () => ConnectionSettings(idleTimeout = Duration.ofDays(40)),
      () => ConnectionSettings(maxConnections = Some(0)),
      () => ConnectionSettings(maxStreamsPerClient = Some(0)),
      () => ConnectionSettings(tcpKeepAliveIdle = Duration.ofMillis(999)),
      () => ConnectionSettings(tcpKeepAliveIdle = Duration.ofSeconds(32768))
    )
    assert(bad.map(build => scala.util.Try(build()).isFailure) == bad.map(_ => true))
  }

  test("a client's streams leave a connection for others, unless told otherwise") {
    val automatic = ConnectionSettings()
    assert(List(256, 4096, 4, 3, 2).map(automatic.streamsPerClient) == List(192, 3072, 3, 2, 1))
    // One connection cannot be shared.
    assert(automatic.streamsPerClient(1) == 1)
    assert(ConnectionSettings(maxStreamsPerClient = Some(9)).streamsPerClient(4) == 9)
  }
