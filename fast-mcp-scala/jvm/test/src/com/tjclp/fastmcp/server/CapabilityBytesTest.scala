package com.tjclp.fastmcp.server

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.{given, *}
import com.tjclp.fastmcp.core.skills.McpSkill
import com.tjclp.fastmcp.jsonrpc.JsonFields
import com.tjclp.fastmcp.server.router.Session
import com.tjclp.fastmcp.server.transport.MessageLoop

/** The capabilities a server that does not use the change publishers advertises, byte for byte.
  *
  * The expected strings were recorded from the tree BEFORE the publishers existed (1.2.0 plus the
  * unreleased work up to c5730f6) and are compared as text: a server that sets none of
  * `McpServerSettings.changeNotifications` must keep sending exactly these, on `server/discover`
  * (2026-07-28) and on `initialize` (2025-11-25).
  */
class CapabilityBytesTest extends AnyFunSuite with Matchers:

  private case class NoArgs()

  private def runUnsafe[A](effect: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.run(effect).getOrThrowFiberFailure())

  private val modernMeta =
    """"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{},"io.modelcontextprotocol/clientInfo":{"name":"golden","version":"1"}}"""

  private def capabilitiesOf(reply: String): String =
    reply
      .fromJson[Json]
      .toOption
      .flatMap(JsonFields.get(_, "result"))
      .flatMap(JsonFields.get(_, "capabilities"))
      .map(_.toJson)
      .getOrElse(fail(s"no capabilities in: $reply"))

  /** `(server/discover capabilities, initialize capabilities)` of `server`. */
  private def advertised(server: McpServer[Any]): (String, String) =
    val router = runUnsafe(server.buildRouter)
    def ask(frame: String): String =
      val session = runUnsafe(Session.make("golden"))
      runUnsafe(MessageLoop.handleFrame(router, session, frame)).getOrElse(fail("no reply"))
    val discover =
      ask(s"""{"jsonrpc":"2.0","id":1,"method":"server/discover","params":{$modernMeta}}""")
    val initialize = ask(
      """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"golden","version":"1"}}}"""
    )
    (capabilitiesOf(discover), capabilitiesOf(initialize))

  private val tool = McpTool[NoArgs, String](name = "t")(_ => "ok")
  private val prompt = McpPrompt[NoArgs](name = "p")(_ => List(Message(Role.User, TextContent("hi"))))
  private val resource = McpStaticResource(uri = "file:///r.txt")("text")

  private val skill = McpSkill.fromMarkdown(
    skillPath = "acme/golden",
    markdown = "---\nname: golden\ndescription: A skill for the capability goldens.\n---\nBody.\n"
  )

  private def build(settings: McpServerSettings)(
      register: McpServer[Any] => ZIO[Any, Throwable, Any]
  ): McpServer[Any] =
    val server = McpServer("Golden", "1.0.0", settings)
    runUnsafe(register(server))
    server

  private val shapes: List[(String, McpServer[Any], String, String)] = List(
    (
      "nothing registered",
      build(McpServerSettings())(_ => ZIO.unit),
      GoldenEmptyModern,
      GoldenEmptyLegacy
    ),
    (
      "tools only",
      build(McpServerSettings())(_.tool(tool)),
      GoldenToolsModern,
      GoldenToolsLegacy
    ),
    (
      "tools, prompts, resources, logging and tasks",
      build(
        McpServerSettings(loggingEnabled = true, tasks = TaskSettings(enabled = true))
      )(s => s.tool(tool) *> s.prompt(prompt) *> s.resource(resource)),
      GoldenAllModern,
      GoldenAllLegacy
    ),
    (
      "resources with resourcesSubscribe",
      build(McpServerSettings(resourcesSubscribe = true))(_.resource(resource)),
      GoldenSubscribeModern,
      GoldenSubscribeLegacy
    ),
    (
      "a skill",
      build(McpServerSettings())(_.skill(skill)),
      GoldenSkillModern,
      GoldenSkillLegacy
    )
  )

  private def GoldenEmptyModern =
    """{}"""
  private def GoldenEmptyLegacy =
    """{}"""
  private def GoldenToolsModern =
    """{"tools":{}}"""
  private def GoldenToolsLegacy =
    """{"tools":{}}"""
  private def GoldenAllModern =
    """{"logging":{},"prompts":{},"resources":{},"tools":{},"extensions":{"io.modelcontextprotocol/tasks":{}}}"""
  private def GoldenAllLegacy =
    """{"logging":{},"prompts":{},"resources":{},"tools":{},"tasks":{"list":{},"cancel":{},"requests":{"tools":{"call":{}}}}}"""
  private def GoldenSubscribeModern =
    """{"resources":{}}"""
  private def GoldenSubscribeLegacy =
    """{"resources":{"subscribe":true}}"""
  private def GoldenSkillModern =
    """{"resources":{},"extensions":{"io.modelcontextprotocol/skills":{"directoryRead":true}}}"""
  private def GoldenSkillLegacy =
    """{"resources":{},"extensions":{"io.modelcontextprotocol/skills":{"directoryRead":true}}}"""

  shapes.foreach { (name, server, modern, legacy) =>
    test(s"capabilities are unchanged without change notifications: $name") {
      val (discover, initialize) = advertised(server)
      val _ = discover shouldBe modern
      initialize shouldBe legacy
    }
  }
