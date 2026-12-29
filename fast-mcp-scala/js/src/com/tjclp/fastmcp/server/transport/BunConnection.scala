package com.tjclp.fastmcp
package server.transport

import scala.scalajs.js

import zio.*

import com.tjclp.fastmcp.interop.ZioJsPromise
import com.tjclp.fastmcp.server.{ConnectionSettings, McpServerSettings, ServerClock}

/** The connection of one request on Bun and how long it may go on without progress
  * (`McpServerSettings.connections`).
  *
  * Bun has one timer per connection. The listener's `idleTimeout` arms it for the time a request
  * head takes, and `server.timeout(request, seconds)` resets it while the request runs: `0` stops
  * it, and any other value closes the connection once nothing moved on it for that long. What was
  * set last also holds after the reply, until the next request on the connection. So each step of a
  * request says here what is being waited for: the server ([[waiting]]) or the client. Bun counts
  * in seconds and fires within about four of the time asked for.
  *
  * @param server
  *   the Bun `Server`; `undefined` for a request made without one
  */
private[transport] final class BunConnection(
    server: js.Dynamic,
    request: js.Dynamic,
    settings: ConnectionSettings
):
  import BunConnection.*

  private def closeAfter(seconds: Int): Unit =
    // The call is lost on a request whose connection is gone already.
    val _ = scala.util.Try(server.timeout(request, seconds))

  private val idle = seconds(settings.idleTimeout)
  private val stall = seconds(settings.writeStallTimeout)

  /** The server has the next move: a handler runs, or an event stream has nothing to send. */
  def waiting(): Unit = closeAfter(0)

  /** Bytes of an event stream are on their way to the client. */
  def writing(): Unit = closeAfter(stall)

  /** An event stream has ended: its last bytes, and then the next request, are up to the client. */
  def streamed(): Unit = closeAfter(math.min(idle, stall))

  /** A whole reply of `chars` characters is handed over. One that fits the socket's buffer cannot
    * stall, so the time is the idle one.
    */
  def replying(chars: Int): Unit = if chars <= BufferedChars then closeAfter(idle) else streamed()

  /** Close unless the client reads on at once. */
  def endStalled(): Unit = closeAfter(1)

  /** The request's body as text, given `requestReadTimeout` plus one second per 4 KiB of it. */
  def readBody(declaredLength: Option[Long], maxBytes: Int, clock: ServerClock): Task[String] =
    val stream = request.body
    if declaredLength.exists(_ <= SmallBodyBytes) || js.isUndefined(stream) || stream == null then
      // Read whole, without a look at how it comes in: the time its bytes earn is given up front,
      // which for so few of them is at most 16 seconds.
      val time = settings.requestReadTimeout.plusMillis(earnedMs(declaredLength.getOrElse(0L)))
      within(time, clock)(
        ZioJsPromise.fromJsPromise(request.text().asInstanceOf[js.Promise[String]])
      )
    else readChunks(stream.getReader(), maxBytes, clock)

  /** A larger body, chunk by chunk: each extends the time, up to what the largest body earns. */
  private def readChunks(reader: js.Dynamic, maxBytes: Int, clock: ServerClock): Task[String] =
    val started = clock.monotonicMs()
    val allowance = settings.requestReadTimeout.toMillis
    val chunks = js.Array[js.Any]()
    def loop(received: Long): Task[Unit] =
      ZIO.suspendSucceed {
        val deadline = started + allowance + earnedMs(math.min(received, maxBytes.toLong))
        val left = math.min(deadline - clock.monotonicMs(), settings.idleTimeout.toMillis)
        within(Duration.fromMillis(math.max(left, 0L)), clock)(
          ZioJsPromise.fromJsPromise(reader.read().asInstanceOf[js.Promise[js.Dynamic]])
        ).flatMap { next =>
          if next.done.asInstanceOf[Boolean] then ZIO.unit
          else
            val _ = chunks.push(next.value)
            loop(received + next.value.length.asInstanceOf[Int])
        }
      }
    loop(0L) *> ZioJsPromise.fromJsPromise(
      js.Dynamic
        .newInstance(js.Dynamic.global.Blob)(chunks)
        .text()
        .asInstanceOf[js.Promise[String]]
    )

  private def within[A](time: Duration, clock: ServerClock)(read: Task[A]): Task[A] =
    read.raceFirst(clock.sleep(time) *> ZIO.fail(ReadTimeout))

private[transport] object BunConnection:

  /** The request did not arrive in time (408). */
  case object ReadTimeout
      extends Exception("Request was not received in time")
      with scala.util.control.NoStackTrace

  /** The longest time Bun's timer can be set to. */
  private val MaxSeconds = 255

  private val SmallBodyBytes = 64L * 1024

  /** What a socket's send buffer takes without its client reading, on any platform. */
  private val BufferedChars = 32 * 1024

  /** As on the socket backend: 4 KiB buy a second. */
  private def earnedMs(bytes: Long): Long = bytes * 1000L / (4 * 1024L)

  /** `timeout` in Bun's whole seconds. */
  def seconds(timeout: java.time.Duration): Int =
    math.min((timeout.toMillis + 999L) / 1000L, MaxSeconds.toLong).toInt
