package com.tjclp.fastmcp.server.webhook

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64

import scala.util.Try

import zio.Chunk

/** The symmetric `v1` signature of Standard Webhooks. */
private[fastmcp] object WebhookSignature:

  private val SecretPrefix = "whsec_"
  private val BlockBytes = 64

  /** The key bytes of a `whsec_` secret of 24 to 64 bytes; `None` for anything else. */
  def key(secret: String): Option[Chunk[Byte]] =
    Option
      .when(secret.startsWith(SecretPrefix))(secret.substring(SecretPrefix.length))
      .filter(_.forall(_ < 128))
      .flatMap(encoded => Try(Base64.getDecoder.decode(encoded)).toOption)
      .filter(bytes => bytes.length >= 24 && bytes.length <= 64)
      .map(Chunk.fromArray)

  /** The `webhook-signature` header: one signature for each key. */
  def header(
      sha256: Array[Byte] => Array[Byte],
      keys: List[Chunk[Byte]],
      messageId: String,
      timestamp: Long,
      body: Array[Byte]
  ): String =
    val signed = s"$messageId.$timestamp.".getBytes(UTF_8) ++ body
    keys
      .map(key => "v1," + Base64.getEncoder.encodeToString(hmac(sha256, key.toArray, signed)))
      .mkString(" ")

  /** HMAC (RFC 2104) with SHA-256. */
  def hmac(
      sha256: Array[Byte] => Array[Byte],
      key: Array[Byte],
      message: Array[Byte]
  ): Array[Byte] =
    val block = (if key.length > BlockBytes then sha256(key) else key).padTo(BlockBytes, 0.toByte)
    val inner = sha256(block.map(b => (b ^ 0x36).toByte) ++ message)
    sha256(block.map(b => (b ^ 0x5c).toByte) ++ inner)

  /** Equality whose duration does not tell where two strings differ. */
  def constantTimeEquals(a: String, b: String): Boolean =
    val (x, y) = (a.getBytes(UTF_8), b.getBytes(UTF_8))
    x.length == y.length && x.indices.foldLeft(0)((acc, i) => acc | (x(i) ^ y(i))) == 0
