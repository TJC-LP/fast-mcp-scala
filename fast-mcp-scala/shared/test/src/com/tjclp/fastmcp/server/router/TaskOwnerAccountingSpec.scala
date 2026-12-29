package com.tjclp.fastmcp.server.router

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.funsuite.AsyncFunSuite
import zio.*

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.core.Tasks
import com.tjclp.fastmcp.server.manager.{PoolKind, TaskManager}
import com.tjclp.fastmcp.server.transport.MessageLoop
import com.tjclp.fastmcp.testkit.Eventually

case class OwnerArgs()

/** Whom a task is charged to (TJC-9391): a legacy task to the client that opened its session, not
  * to the session, and a task of either era to the principal a proxy names in a request header.
  * Compiled into the JVM, Scala.js and Scala Native test modules.
  */
class TaskOwnerAccountingSpec extends AsyncFunSuite:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def run[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

  private final case class Fixture(router: McpRouter[Any], tm: TaskManager[Any]):

    def call(session: Session, frame: String): UIO[String] =
      MessageLoop.handleFrame(router, session, frame).map(_.getOrElse(""))

    /** Open a legacy session the way a client at `peer` does. */
    def open(id: String, peer: Option[String]): UIO[Session] =
      for
        session <- Session.makeProtocolSession(id, clientKey = peer)
        _ <- call(session, InitializeFrame)
      yield session

    /** The 2026-07-28 request of a client at `peer`, on a session of its own. */
    def modern(tool: String, meta: String = "", peer: String = "proxy"): UIO[String] =
      Session
        .makeRequestScoped("request", clientKey = Some(peer))
        .flatMap(
          call(
            _,
            s"""{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"$tool","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{"extensions":{"${Tasks.ExtensionId}":{}}}$meta}}}"""
          )
        )

    def finished(id: String): ZIO[Any, Throwable, Any] =
      Eventually(s"task $id has finished")(tm.snapshot(id, None))(
        _.exists(_.task.status.isTerminal)
      )

  private val InitializeFrame =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}"""

  private def legacyCall(tool: String, padding: Int = 0): String =
    s"""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"$tool","arguments":{},"task":{},"_meta":{"pad":"${"x" * padding}"}}}"""

  private def get(id: String): String =
    s"""{"jsonrpc":"2.0","id":3,"method":"tasks/get","params":{"taskId":"$id"}}"""

  private def idOf(reply: String): String =
    """"taskId":"([^"]+)"""".r
      .findFirstMatchIn(reply)
      .map(_.group(1))
      .getOrElse(fail(s"no task in: $reply"))

  /** `blocky` never returns; `quick` returns at once. */
  private def withServer[A](tasks: TaskSettings)(test: Fixture => ZIO[Any, Throwable, A]) =
    val server = McpServer("Owners", "1.0.0", McpServerSettings(tasks = tasks))
    val blocky = McpTool[OwnerArgs, String](name = "blocky")(_ => ZIO.never.as("never"))
    val quick = McpTool[OwnerArgs, String](name = "quick")(_ => ZIO.succeed("done"))
    run(
      for
        _ <- server.tool(blocky.withTaskSupport(TaskSupport.Optional))
        _ <- server.tool(quick.withTaskSupport(TaskSupport.Optional))
        built <- server.buildRouterWithTasks
        fixture = Fixture(built._1, built._2.getOrElse(fail("tasks are enabled")))
        result <- test(fixture).ensuring(fixture.tm.shutdown)
      yield result
    )

  private def as[R, E, A](user: String)(request: ZIO[R, E, A]): ZIO[R, E, A] =
    RequestHeaders.scoped(Set("x-user"), Map("x-user" -> user).get)(request)

  private val byHeader =
    TaskOwnerKey.CustomWithHeaders((_, header) => header("X-User"))

  test("running tasks: the sessions of one peer share one allowance, another peer has its own") {
    withServer(TaskSettings(enabled = true, maxConcurrentPerSession = 2, maxConcurrentTotal = 3)) {
      f =>
        for
          a <- ZIO.foreach(List("a1", "a2", "a3"))(f.open(_, Some("A")))
          fromA <- ZIO.foreach(a)(f.call(_, legacyCall("blocky")))
          b <- f.open("b1", Some("B"))
          fromB <- f.call(b, legacyCall("blocky"))
          stats <- f.tm.stats
        yield
          assert(fromA.count(_.contains("\"taskId\"")) == 2, fromA)
          assert(fromA.last.contains("-32602"), fromA)
          assert(!fromA.last.contains("client"), "the owner key is not shown")
          assert(fromB.contains("\"taskId\""), fromB)
          assert(stats.perPool(PoolKind.Session).running == 3)
    }
  }

  test("bytes: the sessions of one peer share one budget") {
    // Three of these requests do not fit one owner's budget; the pool has room for more.
    withServer(
      TaskSettings(
        enabled = true,
        maxRequestBytes = 30_000L,
        maxResultBytes = 10_000L,
        maxBytesPerOwner = 50_000L,
        maxBytesTotal = 80_000L
      )
    ) { f =>
      for
        a <- ZIO.foreach(List("a1", "a2", "a3"))(f.open(_, Some("A")))
        fromA <- ZIO.foreach(a)(f.call(_, legacyCall("blocky", padding = 10_000)))
        b <- f.open("b1", Some("B"))
        fromB <- f.call(b, legacyCall("blocky", padding = 10_000))
        stats <- f.tm.stats
      yield
        assert(fromA.last.contains("-32003"), fromA)
        assert(fromB.contains("\"taskId\""), fromB)
        assert(stats.perOwner.values.forall(_.bytes <= 50_000L), stats)
    }
  }

  test("stored entries: a peer's sessions evict among themselves, never another peer's results") {
    withServer(
      TaskSettings(
        enabled = true,
        maxConcurrentPerSession = 2,
        maxStoredPerOwner = 2,
        minResultRetentionMs = 0L
      )
    ) { f =>
      def quick(session: Session): ZIO[Any, Throwable, String] =
        for
          id <- f.call(session, legacyCall("quick")).map(idOf)
          _ <- f.tm.result(id, Some(session.sessionId))
        yield id
      for
        b <- f.open("b1", Some("B"))
        kept <- quick(b)
        a <- ZIO.foreach((1 to 5).toList)(i => f.open(s"a$i", Some("A")))
        ids <- ZIO.foreach(a)(session => quick(session).map(session -> _))
        stats <- f.tm.stats
        others <- f.call(b, get(kept))
        // Accounting is shared, visibility is not: a2 cannot read a5's task.
        crossed <- f.call(a(1), get(ids.last._2))
        own <- f.call(ids.last._1, get(ids.last._2))
      yield
        assert(stats.perPool(PoolKind.Session).total == 3, stats)
        assert(others.contains("\"completed\""), others)
        assert(crossed.contains("-32602"), crossed)
        assert(own.contains("\"completed\""), own)
    }
  }

  test("ending a session releases its own tasks only, whoever they are charged to") {
    withServer(TaskSettings(enabled = true)) { f =>
      for
        a1 <- f.open("a1", Some("A"))
        a2 <- f.open("a2", Some("A"))
        gone <- f.call(a1, legacyCall("blocky")).map(idOf)
        stays <- f.call(a2, legacyCall("blocky")).map(idOf)
        _ <- a1.terminate
        first <- f.tm.get(gone, Some("a1"))
        second <- f.tm.get(stays, Some("a2"))
      yield
        assert(first.isEmpty)
        assert(second.exists(_.status == com.tjclp.fastmcp.core.TaskStatus.Working))
    }
  }

  test("without a peer address each session is an owner; the two pools are charged apart") {
    withServer(TaskSettings(enabled = true, maxConcurrentPerSession = 1)) { f =>
      for
        s1 <- f.open("s1", None)
        s2 <- f.open("s2", None)
        keyless <- ZIO.foreach(List(s1, s2))(f.call(_, legacyCall("blocky")))
        a <- f.open("a1", Some("A"))
        legacy <- f.call(a, legacyCall("blocky"))
        modern <- f.modern("blocky", peer = "A")
      yield
        assert(keyless.forall(_.contains("\"taskId\"")), keyless)
        assert(legacy.contains("\"taskId\""), legacy)
        assert(modern.contains("\"taskId\""), modern)
    }
  }

  test("a header key separates the users behind one proxy, whatever the client writes in _meta") {
    withServer(
      TaskSettings(enabled = true, maxConcurrentPerSession = 1, ownerKey = byHeader)
    ) { f =>
      val posing =
        ""","user":"bob","io.modelcontextprotocol/clientInfo":{"name":"bob","version":"1"}"""
      for
        first <- as("ada")(f.modern("blocky"))
        second <- as("ada")(f.modern("blocky", posing))
        bob <- as("bob")(f.modern("blocky"))
        stats <- f.tm.stats
      yield
        assert(first.contains("\"taskId\""), first)
        assert(second.contains("-32602"), second)
        assert(bob.contains("\"taskId\""), bob)
        assert(stats.perOwner.keySet == Set(Some("client:ada"), Some("client:bob")))
    }
  }

  test("a header key: one user's creates never evict another user's stored results") {
    withServer(
      TaskSettings(
        enabled = true,
        maxConcurrentPerSession = 1,
        maxStoredPerOwner = 1,
        minResultRetentionMs = 0L,
        ownerKey = byHeader
      )
    ) { f =>
      def quick: ZIO[Any, Throwable, String] =
        f.modern("quick").map(idOf).tap(f.finished)
      for
        kept <- as("bob")(quick)
        old <- as("ada")(quick)
        _ <- as("ada")(quick).repeatN(3)
        bobs <- f.tm.get(kept, None)
        adas <- f.tm.get(old, None)
      yield
        assert(bobs.isDefined)
        assert(adas.isEmpty)
    }
  }

  test("legacy tasks follow the header key, and the peer when the header is absent") {
    withServer(TaskSettings(enabled = true, ownerKey = byHeader)) { f =>
      for
        s <- f.open("s1", Some("proxy"))
        t <- f.open("s2", Some("proxy"))
        _ <- as("ada")(f.call(s, legacyCall("blocky")))
        _ <- as("ada")(f.call(t, legacyCall("blocky")))
        _ <- f.call(t, legacyCall("blocky"))
        stats <- f.tm.stats
      yield assert(
        stats.perOwner.view.mapValues(_.running).toMap ==
          Map(Some("legacy-client:ada") -> 2, Some("legacy-client:proxy") -> 1)
      )
    }
  }
