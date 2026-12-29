package com.tjclp.fastmcp.server.webhook

import java.nio.charset.StandardCharsets.UTF_8

import scala.concurrent.ExecutionContext

import org.scalatest.funsuite.AsyncFunSuite
import zio.Chunk
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.skills.Sha256
import com.tjclp.fastmcp.testkit.ManualClock

/** The parts webhook security rests on: which addresses and URLs are accepted, the signature, and
  * what identifies a subscription. On all three platforms.
  */
class WebhookPartsSpec extends AsyncFunSuite:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def global(text: String): Boolean =
    IpAddress.parse(text).getOrElse(fail(s"$text is an address")).isGlobal

  test("addresses that are not globally reachable are recognised, at the edges of their blocks") {
    val refused = List(
      "0.0.0.0", "0.255.255.255", "10.0.0.1", "10.255.255.255", "100.64.0.0", "100.127.255.255",
      "127.0.0.1", "127.255.255.255", "169.254.169.254", "172.16.0.0", "172.31.255.255",
      "192.0.0.8", "192.0.2.1", "192.88.99.1", "192.168.0.0", "192.168.255.255", "198.18.0.1",
      "198.19.255.255", "198.51.100.7", "203.0.113.9", "224.0.0.1", "239.255.255.255", "240.0.0.1",
      "255.255.255.255", "::", "::1", "::ffff:8.8.8.8", "::ffff:127.0.0.1", "::7f00:1",
      "64:ff9b::a00:1", "64:ff9b::127.0.0.1", "64:ff9b:1::808:808", "100::1", "2001::1",
      "2001:db8::1", "2002:7f00:1::", "3fff::1", "fc00::1", "fdff::1", "fe80::1", "fec0::1",
      "ff02::1", "4000::1"
    )
    val allowed = List(
      "1.1.1.1", "9.255.255.255", "11.0.0.0", "100.63.255.255", "100.128.0.0", "126.255.255.255",
      "128.0.0.0", "169.253.255.255", "169.255.0.0", "172.15.255.255", "172.32.0.0",
      "192.167.255.255", "192.169.0.0", "198.17.255.255", "198.20.0.0", "223.255.255.255",
      "2606:4700::1111", "2001:200::1", "2003::1", "64:ff9b::8.8.8.8"
    )
    assert(refused.filter(global) == Nil)
    assert(allowed.filterNot(global) == Nil)
  }

  test("only strict address text is an address") {
    val malformed = List(
      "", "1.2.3", "1.2.3.4.5", "1.2.3.256", "01.2.3.4", "1.2.3.4 ", "0x7f.0.0.1", "1..2.3", ":",
      ":::", "1::2::3", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8:9", "12345::", "fe80::1%en0", "g::1",
      "1.2.3.4::", "::1.2.3", "1:2:3:4:5:6:7::8"
    )
    assert(malformed.filter(IpAddress.parse(_).isDefined) == Nil)
    assert(IpAddress.parse("2001:DB8::1.2.3.4").map(_.text).contains("2001:db8:0:0:0:0:102:304"))
    assert(IpAddress.parse("10.0.0.255").map(_.text).contains("10.0.0.255"))
  }

  test("a callback URL is taken apart the one way it can be read") {
    def parts(raw: String) =
      WebhookUrl.parse(raw).map(u => (u.host, u.port, u.target, u.authority))
    assert(parts("https://hooks.test") == Right(("hooks.test", 443, "/", "hooks.test")))
    assert(
      parts("HTTPS://Hooks.Test:8443/a/b?c=d&e=%20") ==
        Right(("hooks.test", 8443, "/a/b?c=d&e=%20", "hooks.test:8443"))
    )
    assert(parts("https://hooks.test?x") == Right(("hooks.test", 443, "/?x", "hooks.test")))
    assert(parts("https://1.2.3.4:443/") == Right(("1.2.3.4", 443, "/", "1.2.3.4")))
    assert(
      parts("https://[2606:4700::1]:9/x") ==
        Right(("2606:4700:0:0:0:0:0:1", 9, "/x", "[2606:4700:0:0:0:0:0:1]:9"))
    )
    val refused = List(
      "", "hooks.test", "http://hooks.test/", "https:/hooks.test", "https://", "https:///x",
      "https://user@hooks.test/", "https://user:pw@hooks.test/", "https://hooks.test#f",
      "https://hooks.test/a b", "https://hooks.test/\r\nX: y", "https://hooks.test\\@evil.test/",
      "https://hooks.test:0/", "https://hooks.test:65536/", "https://hooks.test:/",
      "https://hooks.test:8x/", "https://hooks..test/", "https://.test/", "https://hooks.test./",
      "https://-a.test/", "https://127.1/", "https://2130706433/", "https://0x7f.1/",
      "https://[::1", "https://[::1]x/", "https://[1.2.3.4]/", "https://[fe80::1%25en0]/",
      "https://b\u00fccher.test/", "https://hooks.test/" + "a" * 2048
    )
    assert(refused.filter(WebhookUrl.parse(_).isRight) == Nil)
  }

  test("the signature is the one of Standard Webhooks") {
    // The example of the Standard Webhooks reference libraries.
    val key = WebhookSignature.key("whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw")
    val header = WebhookSignature.header(
      Sha256.digest,
      key.toList,
      "msg_p5jXN8AQM9LWM0D4loKWxJek",
      1614265330L,
      """{"test": 2432232314}""".getBytes(UTF_8)
    )
    assert(header == "v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=")
  }

  test("HMAC-SHA256 agrees with RFC 4231") {
    def hex(bytes: Array[Byte]) = bytes.map(b => f"${b & 0xff}%02x").mkString
    assert(
      hex(WebhookSignature.hmac(Sha256.digest, "Jefe".getBytes(UTF_8), "what do ya want for nothing?".getBytes(UTF_8))) ==
        "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"
    )
    // Test case 6: a key longer than a block.
    assert(
      hex(
        WebhookSignature.hmac(
          Sha256.digest,
          Array.fill(131)(0xaa.toByte),
          "Test Using Larger Than Block-Size Key - Hash Key First".getBytes(UTF_8)
        )
      ) == "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54"
    )
  }

  test("a secret is whsec_ and 24 to 64 bytes of base64") {
    def secret(bytes: Int) =
      "whsec_" + java.util.Base64.getEncoder.encodeToString(Array.fill(bytes)(7.toByte))
    assert(List(24, 32, 64).forall(n => WebhookSignature.key(secret(n)).exists(_.length == n)))
    assert(
      List(secret(23), secret(65), "", "whsec_", secret(32).drop(6), secret(32) + "!", "whsec_\u00e9" + "a" * 40)
        .filter(WebhookSignature.key(_).isDefined) == Nil
    )
  }

  test("equal arguments have one canonical text, different ones do not share it") {
    def text(json: String) = CanonicalJson.text(json.fromJson[Json].getOrElse(fail(json)))
    assert(
      text("""{"b":[1.0,{"y":null,"x":100}],"a":0.0}""") == text("""{ "a":0,"b":[1,{"x":1e2,"y":null}] }""")
    )
    val different = List("1", "\"1\"", "\"#1\"", "\"##1\"", "[1]", "[1,1]", "0", "-1", "null", "{}", "[]", """{"a":null}""", "true")
    assert(different.map(text).distinct.length == different.length)
  }

  test("the watermark never passes an open event, and an event may carry its own position") {
    val start = Watermark(Some("c0"))
    val (a, one) = start.add(Some("c1"))
    val (b, two) = one.add(Some("c2"))
    assert(two.head.contains("c2") && two.cursor.contains("c0"))
    assert(two.cursorFor(a).contains("c1") && two.cursorFor(b).contains("c0"))
    val later = two.settle(b).pass(Some("c3")).pass(Some("c4")).pass(None)
    assert(later.cursor.contains("c0") && later.head.contains("c4"))
    assert(later.settle(a).cursor.contains("c4"))
    assert(Watermark(None).add(None)._2.settle(0L).cursor.isEmpty)
  }

  test("the watermark keeps at most one settled entry next to each open one") {
    val (first, start) = Watermark(Some("c0")).add(Some("open"))
    // Thousands accepted behind one open event.
    val many = (1 to 5000).foldLeft(start) { (mark, n) =>
      val (id, added) = mark.add(Some(s"c$n"))
      val settled = added.settle(id)
      assert(added.size <= 3 && settled.size == 2)
      assert(settled.cursor.contains("c0") && settled.head.contains(s"c$n"))
      settled
    }
    assert(many.settle(first).cursor.contains("c5000") && many.settle(first).size == 0)
  }

  test("several open events are settled in any order without losing a position or passing one") {
    val inFlight = 4
    val random = new scala.util.Random(7)
    // The open events, oldest first, as (id, number); compared with the rule itself.
    val last = (1 to 4000).foldLeft((Watermark(Some("c0")), Vector.empty[(Long, Int)])) {
      case ((mark, open), n) =>
        val (id, added) = mark.add(Some(s"c$n"))
        val all = open :+ (id, n)
        val (next, left) =
          if all.size < inFlight && random.nextBoolean() then (added, all)
          else
            val (done, _) = all(random.nextInt(all.size))
            (added.settle(done), all.filterNot(_._1 == done))
        assert(next.size <= 2 * inFlight + 1)
        assert(next.cursor.contains(s"c${left.headOption.fold(n)(_._2 - 1)}"))
        assert(next.head.contains(s"c$n"))
        (next, left)
    }
    val end = last._2.reverse.foldLeft(last._1)((mark, entry) => mark.settle(entry._1))
    assert(end.cursor.contains("c4000") && end.size == 0)
  }

  test("a destination is an IPv4 address or an IPv6 /64, also behind the NAT64 prefix") {
    def destination(text: String) = IpAddress.parse(text).map(_.destination.text)
    assert(destination("8.8.8.8").contains("8.8.8.8"))
    assert(destination("64:ff9b::8.8.8.8").contains("8.8.8.8"))
    assert(destination("2606:4700:1:2:3:4:5:6") == destination("2606:4700:1:2::1"))
    assert(destination("2606:4700:1:2::1") != destination("2606:4700:1:3::1"))
  }

  test("the ledger is bounded, whoever fills it, and empties as time passes") {
    val clock = new ManualClock()
    val ledger = new VerificationLedger(clock)
    def address(n: Int) =
      IpAddress.fromBytes(Array(93, (n >> 16).toByte, (n >> 8).toByte, n.toByte)).getOrElse(fail("address"))
    // One caller, however often it asks.
    assert((1 to 1000).count(_ => ledger.caller("alice").isRight) == VerificationLedger.MaxPerCaller)
    assert(ledger.size == VerificationLedger.MaxPerCaller)
    val made = (1 to 20_000).count(n => ledger.connection(address(n)).isRight)
    assert(ledger.size == VerificationLedger.MaxEntries && made == ledger.size - VerificationLedger.MaxPerCaller)
    assert(ledger.caller("bob").isLeft)
    clock.advanceMs(60_000L)
    assert((1 to 11).count(_ => ledger.connection(address(1)).isRight) == VerificationLedger.MaxPerDestination)
    assert(ledger.size == VerificationLedger.MaxPerDestination)
  }
