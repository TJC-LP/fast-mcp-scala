package com.tjclp.fastmcp.server.router

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.{*, given}
import com.tjclp.fastmcp.core.{LoggingLevel, ProgressToken, Tasks}
import com.tjclp.fastmcp.core.skills.McpSkill
import com.tjclp.fastmcp.jsonrpc.{JsonRpcMessage, RequestId}
import com.tjclp.fastmcp.server.transport.MessageLoop
import com.tjclp.fastmcp.testkit.Eventually

case class ChangeArgs()

/** The change publishers at the router (TJC-7021): what `subscriptions/listen` acknowledges and
  * delivers on MCP 2026-07-28, what a legacy session receives, which capabilities are advertised,
  * the listener bounds and the cleanup of the registry. Compiled into the JVM, Scala.js and Scala
  * Native test modules.
  *
  * Nothing here waits for time to pass. A message is awaited on the queue it is written to; "this
  * was not sent" is shown by sending something after it and finding that next.
  */
class ChangeNotificationsSpec extends AsyncFunSuite:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def run[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

  private val AllOn = McpServerSettings(changeNotifications = ChangeNotificationSettings.all)

  private val tool = McpTool[ChangeArgs, String](name = "first")(_ => "ok")
  private val laterTool = McpTool[ChangeArgs, String](name = "later")(_ => "ok")

  private val prompt =
    McpPrompt[ChangeArgs](name = "greet")(_ => List(Message(Role.User, TextContent("hi"))))

  private val ResourceA = "test://a"
  private val ResourceB = "test://b"

  private val skill = McpSkill.fromMarkdown(
    skillPath = "acme/notify",
    markdown = "---\nname: notify\ndescription: A skill used by the change tests.\n---\nBody.\n"
  )

  /** A server with one tool, one prompt and two resources. */
  private def serverWith(settings: McpServerSettings): ZIO[Any, Throwable, McpServer[Any]] =
    val server = McpServer("Changes", "1.0.0", settings)
    (server.tool(tool) *> server.prompt(prompt) *>
      server.resource(McpStaticResource(ResourceA)("a")) *>
      server.resource(McpStaticResource(ResourceB)("b"))).as(server)

  private def meta(capabilities: String = "{}"): String =
    s""""_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":$capabilities}"""

  private def parsed(frame: String): JsonRpcMessage = MessageLoop.parseFrame(frame).merge

  private def listen(id: String, filter: String, capabilities: String = "{}"): JsonRpcMessage =
    parsed(
      s"""{"jsonrpc":"2.0","id":"$id","method":"subscriptions/listen","params":{"notifications":$filter,${meta(capabilities)}}}"""
    )

  private def frame(router: McpRouter[Any], session: Session, value: String): UIO[String] =
    MessageLoop.handleFrame(router, session, value).map(_.getOrElse(""))

  private val InitializeFrame =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}"""

  private val InitializedFrame = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""

  /** Open a listener on a session of its own and return it with its acknowledgement. */
  private def open(
      router: McpRouter[Any],
      id: String,
      filter: String,
      capabilities: String = "{}"
  ): UIO[(Session, Fiber.Runtime[Nothing, Option[JsonRpcMessage]], String)] =
    for
      session <- Session.make(s"listen-$id")
      fiber <- router.dispatch(session, listen(id, filter, capabilities)).forkDaemon
      acknowledgement <- session.outbound.take
    yield (session, fiber, acknowledgement.toJson)

  private def next(session: Session): UIO[String] = session.outbound.take.map(_.toJson)

  private def listeners(server: McpServer[Any]): Int = server.changeHub.registry.listenerCount

  private def awaitListeners(server: McpServer[Any], count: Int): ZIO[Any, Throwable, Int] =
    Eventually(s"$count listeners registered")(ZIO.succeed(listeners(server)))(_ == count)

  // ---- capabilities ----

  test("every flag advertises its capability on server/discover and on initialize") {
    run {
      for
        server <- serverWith(AllOn)
        router <- server.buildRouter
        session <- Session.make("caps")
        discover <- frame(
          router,
          session,
          s"""{"jsonrpc":"2.0","id":1,"method":"server/discover","params":{${meta()}}}"""
        )
        legacy <- Session.make("caps-legacy")
        initialize <- frame(router, legacy, InitializeFrame)
      yield
        assert(discover.contains(""""tools":{"listChanged":true}"""))
        assert(discover.contains(""""prompts":{"listChanged":true}"""))
        assert(discover.contains(""""resources":{"subscribe":true,"listChanged":true}"""))
        assert(initialize.contains(""""tools":{"listChanged":true}"""))
        assert(initialize.contains(""""prompts":{"listChanged":true}"""))
        assert(initialize.contains(""""resources":{"subscribe":true,"listChanged":true}"""))
    }
  }

  test("one flag advertises one capability; the legacy resourcesSubscribe stays legacy-only") {
    run {
      for
        server <- serverWith(
          McpServerSettings(
            resourcesSubscribe = true,
            changeNotifications = ChangeNotificationSettings(prompts = true)
          )
        )
        router <- server.buildRouter
        session <- Session.make("caps")
        discover <- frame(
          router,
          session,
          s"""{"jsonrpc":"2.0","id":1,"method":"server/discover","params":{${meta()}}}"""
        )
        legacy <- Session.make("caps-legacy")
        initialize <- frame(router, legacy, InitializeFrame)
      yield
        assert(discover.contains(""""tools":{}"""))
        assert(discover.contains(""""prompts":{"listChanged":true}"""))
        assert(discover.contains(""""resources":{}"""))
        assert(initialize.contains(""""resources":{"subscribe":true}"""))
    }
  }

  test("a legacy session with no out-of-request channel is not told to expect notifications") {
    run {
      for
        server <- serverWith(AllOn)
        router <- server.buildRouter
        // What Bun HTTP and the legacy stateless adapter build: nothing reads its channel.
        session <- Session.makeRequestScoped("no-reader")
        initialize <- frame(router, session, InitializeFrame)
        _ <- frame(router, session, InitializedFrame)
      yield
        assert(initialize.contains(""""tools":{}"""))
        assert(initialize.contains(""""prompts":{}"""))
        assert(initialize.contains(""""resources":{}"""))
        assert(server.changeHub.registry.attachedCount == 0)
    }
  }

  test("a server that starts empty with a flag on declares the kind and lists what comes later") {
    run {
      val server = McpServer(
        "Empty",
        "1.0.0",
        McpServerSettings(changeNotifications = ChangeNotificationSettings(tools = true))
      )
      for
        router <- server.buildRouter
        session <- Session.make("empty")
        list = s"""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{${meta()}}}"""
        before <- frame(router, session, list)
        (listening, fiber, _) <- open(router, "empty", """{"toolsListChanged":true}""")
        _ <- server.tool(laterTool)
        notification <- next(listening)
        after <- frame(router, session, list)
        _ <- fiber.interrupt
      yield
        assert(router.modernCapabilities.tools.flatMap(_.listChanged).contains(true))
        assert(router.modernCapabilities.prompts.isEmpty)
        assert(before.contains(""""tools":[]"""))
        assert(notification.contains("notifications/tools/list_changed"))
        assert(after.contains(""""name":"later""""))
    }
  }

  // ---- 2026-07-28: subscriptions/listen ----

  test("the acknowledgement names what the server honours, and only that") {
    run {
      for
        server <- serverWith(
          McpServerSettings(changeNotifications =
            ChangeNotificationSettings(tools = true, resourceSubscriptions = true)
          )
        )
        router <- server.buildRouter
        (_, fiber, acknowledgement) <- open(
          router,
          "ack",
          s"""{"toolsListChanged":true,"promptsListChanged":true,"resourcesListChanged":true,"resourceSubscriptions":["$ResourceA","test://unknown","$ResourceA"]}"""
        )
        _ <- fiber.interrupt
      yield
        assert(acknowledgement.contains("notifications/subscriptions/acknowledged"))
        assert(
          acknowledgement.contains(
            s""""notifications":{"toolsListChanged":true,"resourceSubscriptions":["$ResourceA"]}"""
          )
        )
        assert(acknowledgement.contains(""""io.modelcontextprotocol/subscriptionId":"ack""""))
    }
  }

  test("a list-changed notification reaches the streams that asked for it, with their id") {
    run {
      for
        server <- serverWith(AllOn)
        router <- server.buildRouter
        (tools, toolsFiber, _) <- open(router, "tools", """{"toolsListChanged":true}""")
        (prompts, promptsFiber, _) <- open(router, "prompts", """{"promptsListChanged":true}""")
        _ <- server.notifyToolsListChanged
        toolsFirst <- next(tools)
        // The prompts stream got nothing for the tools change: its next message is its own.
        _ <- server.notifyPromptsListChanged
        promptsFirst <- next(prompts)
        _ <- server.notifyResourcesListChanged
        _ <- server.notifyToolsListChanged
        toolsSecond <- next(tools)
        _ <- toolsFiber.interrupt *> promptsFiber.interrupt
      yield
        assert(
          toolsFirst ==
            """{"jsonrpc":"2.0","method":"notifications/tools/list_changed","params":{"_meta":{"io.modelcontextprotocol/subscriptionId":"tools"}}}"""
        )
        assert(
          promptsFirst ==
            """{"jsonrpc":"2.0","method":"notifications/prompts/list_changed","params":{"_meta":{"io.modelcontextprotocol/subscriptionId":"prompts"}}}"""
        )
        assert(toolsSecond == toolsFirst)
    }
  }

  test("a resource update reaches the streams that named that URI") {
    run {
      for
        server <- serverWith(AllOn)
        router <- server.buildRouter
        (a, aFiber, _) <- open(router, "a", s"""{"resourceSubscriptions":["$ResourceA"]}""")
        _ <- server.notifyResourceUpdated(ResourceB)
        _ <- server.notifyResourceUpdated(ResourceA)
        first <- next(a)
        _ <- aFiber.interrupt
      yield assert(
        first ==
          s"""{"jsonrpc":"2.0","method":"notifications/resources/updated","params":{"_meta":{"io.modelcontextprotocol/subscriptionId":"a"},"uri":"$ResourceA"}}"""
      )
    }
  }

  test("registration after startup publishes: tools, prompts, resources, skills") {
    run {
      for
        server <- serverWith(AllOn)
        router <- server.buildRouter
        (session, fiber, _) <- open(
          router,
          "all",
          """{"toolsListChanged":true,"promptsListChanged":true,"resourcesListChanged":true}"""
        )
        _ <- server.tool(laterTool)
        afterTool <- next(session)
        _ <- server.prompt(
          McpPrompt[ChangeArgs](name = "later")(_ => List(Message(Role.User, TextContent("x"))))
        )
        afterPrompt <- next(session)
        _ <- server.resource(McpStaticResource("test://later")("later"))
        afterResource <- next(session)
        _ <- server.skill(skill)
        afterSkill <- next(session)
        _ <- server.removeSkills(List(skill.root.render))
        afterRemoval <- next(session)
        _ <- fiber.interrupt
      yield
        assert(afterTool.contains("notifications/tools/list_changed"))
        assert(afterPrompt.contains("notifications/prompts/list_changed"))
        assert(afterResource.contains("notifications/resources/list_changed"))
        assert(afterSkill.contains("notifications/resources/list_changed"))
        assert(afterRemoval.contains("notifications/resources/list_changed"))
    }
  }

  test("a handler publishes through its McpContext") {
    run {
      val server = McpServer("Context", "1.0.0", AllOn)
      val touch = McpTool[ChangeArgs, String](name = "touch").contextual { (_, context) =>
        ZIO.foreachDiscard(context)(_.notifyResourceUpdated(ResourceA)).as("touched")
      }
      for
        _ <- server.tool(touch) *> server.resource(McpStaticResource(ResourceA)("a"))
        router <- server.buildRouter
        (session, fiber, _) <- open(router, "ctx", s"""{"resourceSubscriptions":["$ResourceA"]}""")
        caller <- Session.make("caller")
        _ <- frame(
          router,
          caller,
          s"""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"touch","arguments":{},${meta()}}}"""
        )
        update <- next(session)
        _ <- fiber.interrupt
      yield assert(update.contains("notifications/resources/updated"))
    }
  }

  test("without the settings nothing is acknowledged, registered or published") {
    run {
      for
        server <- serverWith(McpServerSettings())
        router <- server.buildRouter
        (session, fiber, acknowledgement) <- open(
          router,
          "off",
          s"""{"toolsListChanged":true,"resourceSubscriptions":["$ResourceA"]}"""
        )
        _ <- server.notifyToolsListChanged *> server.notifyResourceUpdated(ResourceA)
        _ <- server.tool(laterTool)
        sent <- session.outbound.size
        _ <- fiber.interrupt
      yield
        assert(acknowledgement.contains(""""notifications":{}"""))
        assert(listeners(server) == 0)
        assert(sent == 0)
    }
  }

  // ---- bounds ----

  test("a topic is pending once however often it is published") {
    val pending = new PendingTopics
    val marks = (1 to 1000).map(_ => pending.mark(Topic.ToolsList))
    val alsoMarked = pending.mark(Topic.resource(ResourceA))
    assert(marks.count(identity) == 1)
    assert(alsoMarked)
    assert(pending.takeAll().toList == List(Topic.ToolsList, Topic.resource(ResourceA)))
    assert(pending.isEmpty)
  }

  test("a listener nobody reads holds one pending entry per topic") {
    run {
      for
        server <- serverWith(AllOn)
        // A session whose channel has two slots and no reader: the stdio policy, back-pressure.
        session <- Session.makeDrained("stuck", outboundCapacity = 2)
        router <- server.buildRouter
        fiber <- router
          .dispatch(
            session,
            listen("stuck", s"""{"toolsListChanged":true,"resourceSubscriptions":["$ResourceA"]}""")
          )
          .forkDaemon
        _ <- awaitListeners(server, 1)
        listener = server.changeHub.registry.listeners.head
        // The acknowledgement and one notification fill the channel; the next one finds it full.
        _ <- server.notifyToolsListChanged
        _ <- Eventually("the channel is full")(session.outbound.size)(_ == 2)
        // (A queue counts a waiting offer: two buffered, and the forwarder's write that waits.)
        _ <- server.notifyToolsListChanged
        _ <- Eventually("the forwarder is waiting for the writer")(session.outbound.size)(_ == 3)
        // 500 changes of two things while the forwarder waits: every publisher returns.
        _ <- (server.notifyToolsListChanged *> server.notifyResourceUpdated(ResourceA)).repeatN(249)
        pending = listener.pendingCount
        buffered <- session.outbound.size
        _ <- fiber.interrupt
        _ <- awaitListeners(server, 0)
      yield
        assert(pending == 2)
        assert(buffered == 3)
    }
  }

  test("a client that stops reading its HTTP stream has its subscription ended at the bound") {
    run {
      val uris = (1 to 6).map(n => s"test://bound/$n").toList
      val server = McpServer(
        "Bound",
        "1.0.0",
        McpServerSettings(
          limits = LimitSettings(maxOutboundMessages = 4),
          changeNotifications = ChangeNotificationSettings.all
        )
      )
      for
        _ <- ZIO.foreachDiscard(uris)(uri => server.resource(McpStaticResource(uri)("x")))
        router <- server.buildRouter
        session <- Session.makeRequestScoped("request-bound")
        // The reply queue of an HTTP request, which nothing takes from.
        sink <- Queue.unbounded[JsonRpcMessage]
        fiber <- session
          .runWithSink(sink)(
            router.dispatch(
              session,
              listen("bound", s"""{"resourceSubscriptions":${uris.toJson}}""")
            )
          )
          .forkDaemon
        awaitSize = (n: Int) => Eventually(s"$n messages in the reply queue")(sink.size)(_ == n)
        _ <- awaitSize(1) // the acknowledgement
        _ <- server.notifyResourceUpdated(uris(0)) *> awaitSize(2)
        _ <- server.notifyResourceUpdated(uris(1)) *> awaitSize(3)
        _ <- server.notifyResourceUpdated(uris(2)) *> awaitSize(4)
        // Four unread messages: the next change ends the subscription instead of adding to them.
        _ <- server.notifyResourceUpdated(uris(3))
        reply <- fiber.join
        size <- sink.size
      yield
        val json = reply.map(_.toJson).getOrElse("")
        assert(json.contains(""""resultType":"complete""""))
        assert(json.contains(""""io.modelcontextprotocol/subscriptionId":"bound""""))
        assert(size == 4)
        assert(listeners(server) == 0)
    }
  }

  test("listeners are bounded per client and per server, and a closed one frees its place") {
    run {
      val settings = McpServerSettings(changeNotifications =
        ChangeNotificationSettings.all.copy(maxListeners = 3, maxListenersPerClient = 2)
      )
      def openAs(router: McpRouter[Any], client: String, id: String) =
        for
          session <- Session.make(s"s-$id", clientKey = Some(client))
          fiber <- router.dispatch(session, listen(id, """{"toolsListChanged":true}""")).forkDaemon
        yield (session, fiber)
      for
        server <- serverWith(settings)
        router <- server.buildRouter
        (_, a1) <- openAs(router, "a", "a1")
        (_, a2) <- openAs(router, "a", "a2")
        _ <- awaitListeners(server, 2)
        (a3Session, a3) <- openAs(router, "a", "a3")
        perClient <- a3.join
        a3Sent <- a3Session.outbound.size
        (_, b1) <- openAs(router, "b", "b1")
        _ <- awaitListeners(server, 3)
        (_, c1) <- openAs(router, "c", "c1")
        perServer <- c1.join
        // One of client a's streams closes: client c is admitted in its place.
        _ <- a1.interrupt
        _ <- awaitListeners(server, 2)
        (_, c2) <- openAs(router, "c", "c2")
        _ <- awaitListeners(server, 3)
        _ <- a2.interrupt *> b1.interrupt *> c2.interrupt
        _ <- awaitListeners(server, 0)
      yield
        val refusedClient = perClient.map(_.toJson).getOrElse("")
        val refusedServer = perServer.map(_.toJson).getOrElse("")
        assert(refusedClient.contains(""""code":-32003"""))
        assert(refusedClient.contains("maxListenersPerClient"))
        // Refused before the acknowledgement: nothing was sent on that subscription.
        assert(a3Sent == 0)
        assert(refusedServer.contains(""""code":-32003"""))
        assert(refusedServer.contains("maxListeners"))
    }
  }

  test("resource URIs beyond the per-request bounds are left out of the acknowledgement") {
    run {
      val uris = (1 to 5).map(n => s"test://many/$n").toList
      val server = McpServer(
        "Many",
        "1.0.0",
        McpServerSettings(
          limits = LimitSettings(maxSubscriptionsPerSession = 3),
          changeNotifications =
            ChangeNotificationSettings.all.copy(maxSubscribedChars = 2 * uris.head.length)
        )
      )
      for
        _ <- ZIO.foreachDiscard(uris)(uri => server.resource(McpStaticResource(uri)("x")))
        router <- server.buildRouter
        (_, fiber, acknowledgement) <- open(
          router,
          "many",
          s"""{"resourceSubscriptions":${uris.toJson}}"""
        )
        _ <- fiber.interrupt
      yield assert(
        acknowledgement.contains(s""""resourceSubscriptions":${uris.take(2).toJson}}""")
      )
    }
  }

  // ---- cleanup ----

  test("a listener leaves the registry when cancelled and at stdin EOF, without a reply") {
    run {
      for
        server <- serverWith(AllOn)
        router <- server.buildRouter
        (cancelled, cancelledFiber, _) <- open(router, "gone", """{"toolsListChanged":true}""")
        _ <- awaitListeners(server, 1)
        _ <- router.dispatch(
          cancelled,
          parsed(
            """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":"gone"}}"""
          )
        )
        cancelledReply <- cancelledFiber.join
        _ <- awaitListeners(server, 0)
        (eof, eofFiber, _) <- open(router, "eof", """{"toolsListChanged":true}""")
        _ <- awaitListeners(server, 1)
        _ <- eof.closeInbound
        eofReply <- eofFiber.join
        _ <- awaitListeners(server, 0)
        // A change published now reaches nobody and the publisher returns.
        _ <- server.notifyToolsListChanged
      yield
        assert(cancelledReply.isEmpty)
        assert(eofReply.isEmpty)
    }
  }

  test("ending every listener answers each request with the graceful-closure result") {
    run {
      for
        server <- serverWith(AllOn)
        router <- server.buildRouter
        (_, fiber, _) <- open(router, "closing", """{"toolsListChanged":true}""")
        _ <- awaitListeners(server, 1)
        _ <- server.changeHub.registry.endAll(Listener.End.Graceful)
        reply <- fiber.join
        _ <- awaitListeners(server, 0)
      yield
        val json = reply.map(_.toJson).getOrElse("")
        assert(json.contains(""""id":"closing""""))
        assert(json.contains(""""resultType":"complete""""))
        assert(json.contains(""""io.modelcontextprotocol/subscriptionId":"closing""""))
    }
  }

  // ---- legacy sessions ----

  private def legacySession(router: McpRouter[Any], id: String): UIO[Session] =
    for
      session <- Session.make(id)
      _ <- frame(router, session, InitializeFrame)
      _ <- frame(router, session, InitializedFrame)
    yield session

  test("a legacy session receives list-changed notifications once it is initialized") {
    run {
      for
        server <- serverWith(AllOn)
        router <- server.buildRouter
        early <- Session.make("early")
        _ <- frame(router, early, InitializeFrame)
        // Not yet `notifications/initialized`: nothing may be sent.
        _ <- server.notifyToolsListChanged
        earlySent <- early.outbound.size
        session <- legacySession(router, "legacy")
        _ <- server.notifyToolsListChanged
        tools <- next(session)
        _ <- server.notifyPromptsListChanged
        prompts <- next(session)
        _ <- server.notifyResourcesListChanged
        resources <- next(session)
      yield
        assert(earlySent == 0)
        assert(tools == """{"jsonrpc":"2.0","method":"notifications/tools/list_changed"}""")
        assert(prompts == """{"jsonrpc":"2.0","method":"notifications/prompts/list_changed"}""")
        assert(resources == """{"jsonrpc":"2.0","method":"notifications/resources/list_changed"}""")
    }
  }

  test("a repeated notifications/initialized attaches the session once") {
    run {
      for
        server <- serverWith(AllOn)
        router <- server.buildRouter
        session <- legacySession(router, "repeated")
        _ <- frame(router, session, InitializedFrame).repeatN(99)
        _ <- server.notifyToolsListChanged
        first <- next(session)
        _ <- server.notifyPromptsListChanged
        second <- next(session)
      yield
        assert(server.changeHub.registry.attachedCount == 1)
        assert(session.outboundClosedHookCount == 1)
        // One receiver: each change arrives once.
        assert(first.contains("notifications/tools/list_changed"))
        assert(second.contains("notifications/prompts/list_changed"))
    }
  }

  test("a server that starts without skills serves the ones published later when enabled") {
    run {
      val server = McpServer(
        "LateSkills",
        "1.0.0",
        McpServerSettings(
          // Declared up front: the Skills methods are routed at startup or not at all.
          skills = SkillSettings(enabled = true),
          changeNotifications = ChangeNotificationSettings(resources = true)
        )
      )
      for
        router <- server.buildRouter
        (session, fiber, _) <- open(router, "skills", """{"resourcesListChanged":true}""")
        _ <- server.skill(skill)
        changed <- next(session)
        caller <- Session.make("caller")
        listed <- frame(
          router,
          caller,
          s"""{"jsonrpc":"2.0","id":9,"method":"skills/list","params":{${meta()}}}"""
        )
        _ <- fiber.interrupt
      yield
        assert(changed.contains("notifications/resources/list_changed"))
        assert(listed.contains(""""name":"notify""""))
    }
  }

  test("resources/subscribe subscribers get notifications/resources/updated for their URIs") {
    run {
      def subscription(method: String, uri: String): String =
        s"""{"jsonrpc":"2.0","id":5,"method":"resources/$method","params":{"uri":"$uri"}}"""
      for
        // The setting 1.0 had: legacy `resources/subscribe`, and no list-changed notification.
        server <- serverWith(McpServerSettings(resourcesSubscribe = true))
        router <- server.buildRouter
        session <- legacySession(router, "subscriber")
        other <- legacySession(router, "other")
        _ <- frame(router, session, subscription("subscribe", ResourceA))
        _ <- frame(router, session, subscription("subscribe", ResourceB))
        _ <- server.notifyToolsListChanged
        _ <- server.notifyResourceUpdated(ResourceA)
        first <- next(session)
        _ <- frame(router, session, subscription("unsubscribe", ResourceA))
        _ <- server.notifyResourceUpdated(ResourceA)
        _ <- server.notifyResourceUpdated(ResourceB)
        second <- next(session)
        otherSent <- other.outbound.size
      yield
        assert(
          first ==
            s"""{"jsonrpc":"2.0","method":"notifications/resources/updated","params":{"uri":"$ResourceA"}}"""
        )
        assert(second.contains(s""""uri":"$ResourceB""""))
        assert(otherSent == 0)
    }
  }

  test("a legacy notification goes out of request, never on a request's own reply stream") {
    run {
      val server = McpServer("OutOfRequest", "1.0.0", AllOn)
      val register = McpTool[ChangeArgs, String](name = "register").contextual { (_, _) =>
        server.notifyToolsListChanged.as("registered")
      }
      for
        _ <- server.tool(register)
        router <- server.buildRouter
        session <- legacySession(router, "out-of-request")
        // The call runs inside a per-request sink, as on a streamable-HTTP POST.
        sink <- Queue.unbounded[JsonRpcMessage]
        _ <- session.runWithSink(sink)(
          frame(
            router,
            session,
            """{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"register","arguments":{}}}"""
          )
        )
        notification <- next(session)
        onReplyStream <- sink.size
      yield
        assert(notification.contains("notifications/tools/list_changed"))
        assert(onReplyStream == 0)
    }
  }

  test("a legacy session is detached when it is terminated or its channel closes") {
    run {
      for
        server <- serverWith(AllOn)
        router <- server.buildRouter
        terminated <- legacySession(router, "terminated")
        closed <- legacySession(router, "closed")
        attached = server.changeHub.registry.attachedCount
        _ <- terminated.terminate
        afterTerminate = server.changeHub.registry.attachedCount
        _ <- closed.closeOutbound
        afterClose = server.changeHub.registry.attachedCount
        // Publishing to nobody, and while a session goes away, completes normally.
        racing <- legacySession(router, "racing")
        publishing <- server.notifyToolsListChanged.repeatN(200).fork
        _ <- racing.terminate
        exit <- publishing.await
      yield
        assert(attached == 2)
        assert(afterTerminate == 1)
        assert(afterClose == 0)
        assert(exit.isSuccess)
        assert(server.changeHub.registry.attachedCount == 0)
    }
  }

  test("a publisher is not held by a legacy session whose channel is full") {
    run {
      for
        server <- serverWith(AllOn)
        router <- server.buildRouter
        // The stdio policy with a writer that has stopped: two slots, back-pressure.
        session <- Session.makeDrained("full", outboundCapacity = 2)
        _ <- frame(router, session, InitializeFrame)
        _ <- frame(router, session, InitializedFrame)
        both = server.notifyToolsListChanged *> server.notifyPromptsListChanged
        _ <- both
        _ <- Eventually("the channel is full")(session.outbound.size)(_ == 2)
        // A thousand changes with nobody reading: every publisher returns. The channel holds its
        // two and one write waits for the writer (a queue counts a waiting offer).
        _ <- both.repeatN(499)
        _ <- Eventually("one write is waiting")(session.outbound.size)(_ == 3)
        // The reader comes back: the first two, then each kind once more for all that followed.
        first <- next(session)
        second <- next(session)
        third <- next(session)
        fourth <- next(session)
        _ <- session.closeOutbound
      yield
        assert(first.contains("notifications/tools/list_changed"))
        assert(second.contains("notifications/prompts/list_changed"))
        assert(third.contains("notifications/tools/list_changed"))
        assert(fourth.contains("notifications/prompts/list_changed"))
    }
  }

  // ---- notifications/tasks ----

  test("notifications/tasks reports the status of the tasks a declaring client names") {
    run {
      val tasks = s"""{"extensions":{"${Tasks.ExtensionId}":{}}}"""
      val server = McpServer(
        "Tasks",
        "1.0.0",
        McpServerSettings(tasks = TaskSettings(enabled = true))
      )
      for
        release <- Promise.make[Nothing, Unit]
        _ <- server.tool(
          McpTool[ChangeArgs, String](name = "wait")
            .contextual { (_, context) =>
              // Progress and log from a task body: neither may reach a listen stream.
              ZIO.foreachDiscard(context)(ctx =>
                ctx.sendProgress(ProgressToken.StringToken("p"), 1.0) *>
                  ctx.sendLogMessage(LoggingLevel.Info, Json.Str("working"))
              ) *> release.await.as("done")
            }
            .withTaskSupport(TaskSupport.Optional)
        )
        router <- server.buildRouter
        caller <- Session.make("caller")
        created <- frame(
          router,
          caller,
          s"""{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"wait","arguments":{},${meta(tasks)}}}"""
        )
        taskId = """"taskId":"([^"]+)"""".r.findFirstMatchIn(created).map(_.group(1)).getOrElse("")
        (session, fiber, acknowledgement) <- open(
          router,
          "tasks",
          s"""{"taskIds":["$taskId","no-such-task"]}""",
          tasks
        )
        working <- next(session)
        _ <- release.succeed(())
        completed <- next(session)
        _ <- fiber.interrupt
      yield
        assert(taskId.nonEmpty)
        assert(acknowledgement.contains(s""""notifications":{"taskIds":["$taskId"]}"""))
        assert(working.contains(""""method":"notifications/tasks""""))
        assert(working.contains(s""""taskId":"$taskId""""))
        assert(working.contains(""""status":"working""""))
        assert(working.contains(""""io.modelcontextprotocol/subscriptionId":"tasks""""))
        // The next message is the terminal status: no progress or log message came between.
        assert(completed.contains(""""method":"notifications/tasks""""))
        assert(completed.contains(""""status":"completed""""))
        assert(completed.contains(""""result":"""))
    }
  }
