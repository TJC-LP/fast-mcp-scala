package com.tjclp.fastmcp.server.webhook

import zio.Chunk

/** An IPv4 (4 bytes) or IPv6 (16 bytes) address. */
private[fastmcp] final case class IpAddress private (bytes: Chunk[Byte]):

  def isV4: Boolean = bytes.length == 4

  /** The address in the form every client library reads. IPv6 is written without `::`. */
  def text: String =
    if isV4 then bytes.map(b => (b & 0xff).toString).mkString(".")
    else
      bytes
        .grouped(2)
        .map(pair => Integer.toHexString(((pair(0) & 0xff) << 8) | (pair(1) & 0xff)))
        .mkString(":")

  /** Whether the bits of `prefix`, written as an address and a length, begin this address. */
  private def in(prefix: IpAddress, length: Int): Boolean =
    prefix.bytes.length == bytes.length &&
      (0 until length).forall { bit =>
        val mask = 0x80 >> (bit % 8)
        (bytes(bit / 8) & mask) == (prefix.bytes(bit / 8) & mask)
      }

  /** Whether the address is globally reachable per the IANA special-purpose address registries.
    * Where a registry entry has exceptions the whole block is refused: none of them is a place a
    * webhook endpoint lives.
    *
    * IPv6 is an allow-list: only `2000::/3` is assigned as global unicast. That leaves out the
    * loopback, link-local, unique-local, multicast and IPv4-mapped ranges without naming them. The
    * one exception is the NAT64 prefix, through which an IPv6-only network reaches IPv4: the
    * address inside it decides.
    */
  def isGlobal: Boolean =
    if isV4 then !IpAddress.Special4.exists((prefix, length) => in(prefix, length))
    else if in(IpAddress.Nat64, 96) then new IpAddress(bytes.drop(12)).isGlobal
    else
      in(IpAddress.Global6, 3) &&
      !IpAddress.Special6.exists((prefix, length) => in(prefix, length))

  /** What is counted as one destination: an IPv4 address, also one written behind the NAT64 prefix,
    * or an IPv6 /64, which is as little as anybody is given.
    */
  def destination: IpAddress =
    if isV4 then this
    else if in(IpAddress.Nat64, 96) then new IpAddress(bytes.drop(12))
    else new IpAddress(bytes.take(8) ++ Chunk.fill(8)(0.toByte))

private[fastmcp] object IpAddress:

  def fromBytes(bytes: Array[Byte]): Option[IpAddress] =
    Option.when(bytes.length == 4 || bytes.length == 16)(new IpAddress(Chunk.fromArray(bytes)))

  /** Strict: four decimal numbers without leading zeros, or RFC 4291 text without a zone. */
  def parse(text: String): Option[IpAddress] =
    if text.contains(':') then parse6(text) else parse4(text).map(new IpAddress(_))

  private def parse4(text: String): Option[Chunk[Byte]] =
    val parts = Chunk.fromArray(text.split("\\.", -1))
    val numbers = parts.flatMap(part =>
      Option
        .when(
          part.nonEmpty && part.length <= 3 && part.forall(isDigit) &&
            (part.length == 1 || part.charAt(0) != '0')
        )(part.toInt)
        .filter(_ <= 255)
    )
    Option.when(parts.length == 4 && numbers.length == 4)(numbers.map(_.toByte))

  private def isDigit(c: Char): Boolean = c >= '0' && c <= '9'

  private def parse6(text: String): Option[IpAddress] =
    // The last four bytes may be written as an IPv4 address: only at the end of the whole text.
    def groups(part: String, atEnd: Boolean): Option[Chunk[Byte]] =
      if part.isEmpty then Some(Chunk.empty)
      else
        val all = part.split(":", -1).toList
        all.zipWithIndex.foldLeft(Option(Chunk.empty[Byte])) { case (acc, (group, index)) =>
          acc.flatMap { done =>
            if group.contains('.') && atEnd && index == all.length - 1 then
              parse4(group).map(done ++ _)
            else if group.nonEmpty && group.length <= 4 &&
              group.forall(c => Character.digit(c, 16) >= 0 && c < 128)
            then
              val value = Integer.parseInt(group, 16)
              Some(done ++ Chunk((value >> 8).toByte, value.toByte))
            else None
          }
        }
    val bytes = text.indexOf("::") match
      case -1 => groups(text, atEnd = true).filter(_.length == 16)
      case at =>
        for
          head <- groups(text.substring(0, at), atEnd = false)
          tail <- groups(text.substring(at + 2), atEnd = true)
          // `::` stands for at least one group.
          if head.length + tail.length <= 14
        yield head ++ Chunk.fill(16 - head.length - tail.length)(0.toByte) ++ tail
    bytes.map(new IpAddress(_))

  private def blocks(entries: (String, Int)*): List[(IpAddress, Int)] =
    entries.toList.flatMap((text, length) => parse(text).map(_ -> length))

  private val Special4: List[(IpAddress, Int)] = blocks(
    "0.0.0.0" -> 8,
    "10.0.0.0" -> 8,
    "100.64.0.0" -> 10,
    "127.0.0.0" -> 8,
    "169.254.0.0" -> 16,
    "172.16.0.0" -> 12,
    "192.0.0.0" -> 24,
    "192.0.2.0" -> 24,
    "192.88.99.0" -> 24,
    "192.168.0.0" -> 16,
    "198.18.0.0" -> 15,
    "198.51.100.0" -> 24,
    "203.0.113.0" -> 24,
    "224.0.0.0" -> 4, // multicast
    "240.0.0.0" -> 4 // reserved, and the broadcast address
  )

  private val Special6: List[(IpAddress, Int)] = blocks(
    "2001::" -> 23, // IETF protocol assignments, among them Teredo
    "2001:db8::" -> 32,
    "2002::" -> 16, // 6to4: carries an IPv4 address of the sender's choice
    "3fff::" -> 20
  )

  private val Global6: IpAddress = new IpAddress(0x20.toByte +: Chunk.fill(15)(0.toByte))

  private val Nat64: IpAddress =
    new IpAddress(Chunk[Byte](0, 0x64, 0xff.toByte, 0x9b.toByte) ++ Chunk.fill(12)(0.toByte))
