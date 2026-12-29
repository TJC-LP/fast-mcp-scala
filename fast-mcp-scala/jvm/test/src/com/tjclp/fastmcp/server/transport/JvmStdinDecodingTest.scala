package com.tjclp.fastmcp
package server.transport

import java.io.{ByteArrayInputStream, InputStreamReader}
import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.stream.*

import com.tjclp.fastmcp.server.router.Session

/** `JvmTransportBackend.lenientUtf8`: malformed UTF-8 on stdin becomes U+FFFD, wherever the read
  * chunks end, and never ends the stdio loop. `StdioProcessLifecycleTest` has the same against a
  * real process.
  */
class JvmStdinDecodingTest extends AnyFunSuite with Matchers:

  private def runUnsafe[A](effect: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe(implicit u =>
      Runtime.default.unsafe
        .run(effect.timeoutFail(new RuntimeException("stdin decoding test hung"))(60.seconds))
        .getOrThrowFiberFailure()
    )

  private def bytes(values: Int*): Array[Byte] = values.map(_.toByte).toArray

  private def decoded(chunks: Chunk[Chunk[Byte]]): String =
    runUnsafe(
      ZStream.fromIterable(chunks).flattenChunks.via(JvmTransportBackend.lenientUtf8).runCollect
    ).mkString

  /** What Scala Native's stdin reader makes of the same bytes. */
  private def read(in: Array[Byte]): String =
    val reader = new InputStreamReader(new ByteArrayInputStream(in), UTF_8)
    Iterator.continually(reader.read()).takeWhile(_ >= 0).map(_.toChar).mkString

  private val inputs = List(
    "valid, every length" -> "aé€😀z\n".getBytes(UTF_8),
    "a stray byte" -> ("a".getBytes(UTF_8) ++ bytes(0xff) ++ "b\n".getBytes(UTF_8)),
    "a lone continuation byte" -> bytes(0x80, 'a'),
    "an overlong form" -> bytes(0xc0, 0xaf, 'a'),
    "a surrogate" -> bytes(0xed, 0xa0, 0x80, 'a'),
    "a sequence cut short by text" -> bytes(0xf0, 0x9f, 0x98, 'a', 0xe2, 0x82, '\n'),
    "a sequence cut short by the end" -> bytes('a', 0xf0, 0x9f, 0x98),
    "nothing" -> bytes()
  )

  inputs.foreach { (what, in) =>
    test(s"$what: decoded as a reader decodes it, however it is chunked") {
      for size <- 1 to in.length.max(1) do
        decoded(Chunk.fromIterator(in.grouped(size).map(Chunk.fromArray))) shouldBe read(in)
    }
  }

  test("a byte order mark at the start is dropped, as before") {
    decoded(Chunk(Chunk.fromArray(bytes(0xef)), Chunk.fromArray(bytes(0xbb, 0xbf, 'a')))) shouldBe "a"
  }

  test("frames around malformed ones are answered, one inside an over-long line too") {
    val limits = LimitSettings(maxFrameChars = 512)
    def ping(id: Int, note: Array[Byte]): Array[Byte] =
      s"""{"jsonrpc":"2.0","id":$id,"method":"ping","params":{"note":"""".getBytes(UTF_8) ++ note ++
        "\"}}\n".getBytes(UTF_8)
    val bad = bytes(0xff, 0xe2, 0x82)
    val in = ping(1, Array.emptyByteArray) ++ // answered
      ping(2, bad) ++ // answered: the note holds U+FFFD
      bad ++ "\n".getBytes(UTF_8) ++ // -32700
      ping(3, Array.fill(600)('x'.toByte) ++ bad) ++ // -32700, too long
      ping(4, Array.emptyByteArray)
    for size <- List(1, 7, in.length) do
      val written = runUnsafe(
        for
          router <- McpServer("Utf8", "0.1.0", McpServerSettings(limits = limits)).buildRouter
          session <- Session.makeDrained("utf8", Session.DefaultOutboundCapacity)
          out <- Queue.unbounded[String]
          lines = ZStream
            .fromIterable(in)
            .rechunk(size)
            .via(JvmTransportBackend.lenientUtf8)
            .via(BoundedLines.pipeline(limits.maxFrameChars))
            .filter(MessageLoop.shouldDispatchStdioFrame(_, limits))
          _ <- StdioLoop.run(router, session, lines, line => out.offer(line).unit)
          written <- out.takeAll
        yield written
      )
      List(1, 2, 4).foreach(id => written.count(_.contains(s""""id":$id,"result"""")) shouldBe 1)
      written.count(_.contains(""""code":-32700""")) shouldBe 2
      written.size shouldBe 5
  }
