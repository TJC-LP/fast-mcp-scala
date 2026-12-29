package com.tjclp.fastmcp.server.router

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.Fnv1a
import com.tjclp.fastmcp.core.wire.ClientCapabilities

/** The key that ties an MRTR answer to its question ([[Session.nextInputRequestKey]]): distinct
  * questions never share its hash, and it is the same on every platform and every replay.
  */
class InputRequestKeySpec extends AsyncFunSuite:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private val Method = "elicitation/create"

  private def question(target: String): Json = Json.Obj("message" -> Json.Str(s"Delete $target"))

  /** The keys one attempt of a handler asking `questions` in this order gets. */
  private def keys(questions: Json*): Future[List[String]] =
    val attempt =
      for
        session <- Session.make("keys")
        context = RequestContext("2026-07-28", ClientCapabilities(), None, None, Map.empty, Map.empty, None)
        asked <- session.rebindRequest(context)(
          ZIO.foreach(questions.toList)(q => session.nextInputRequestKey(Method, Some(q)))
        )
      yield asked
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(attempt))

  private def hashPart(key: String): String = key.split('-')(1)

  test("two questions that collide under FNV-1a get keys that differ in their hash") {
    val harmless = question("pUlg4IipvTi")
    val harmful = question("k8DMZRzwafc")
    def fnv(q: Json): String = Fnv1a.hex64(Method + "\n" + q.toJson)
    assert(fnv(harmless) == fnv(harmful), "the pair must collide for this test to mean anything")
    for
      asked <- keys(harmless, harmful)
      swapped <- keys(harmful, harmless)
    yield
      assert(hashPart(asked(0)) != hashPart(asked(1)))
      assert(swapped == asked.reverse, "the key depends on the order the questions were asked in")
  }

  test("text with an unpaired surrogate does not share the key of its UTF-8 substitute") {
    val lone = new String(Array(0xd800.toChar))
    keys(question(s"a$lone"), question("a?"), question("a\ufffd")).map { asked =>
      assert(asked.map(hashPart).distinct.size == 3)
    }
  }

  test("the key is the SHA-256 of the question, with an occurrence number for repeats") {
    keys(question("a"), question("a"), question("b")).map { asked =>
      val a = "7d83db4e9eb398cc990ce3e92c1ea791ce33e4138fcd297b58191f5794dad487"
      assert(asked.take(2) == List(s"input-$a-1", s"input-$a-2"))
      assert(asked(2).endsWith("-1") && hashPart(asked(2)) != a)
    }
  }
