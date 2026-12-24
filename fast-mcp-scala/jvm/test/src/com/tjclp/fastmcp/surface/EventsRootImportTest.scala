package com.tjclp.fastmcp.surface

import scala.compiletime.testing.typeCheckErrors

import org.scalatest.funsuite.AnyFunSuite

/** The `docs/events.md` snippets, compiled as ordinary code with the root import alone: a case class
  * declared inside `typeCheckErrors` cannot be derived under `-Xcheck-macros`.
  */
object EventsGuideSnippet:
  import com.tjclp.fastmcp.{*, given}
  import zio.*
  import zio.stream.ZStream

  case class IncidentFilter(@Param("Only this severity") severity: Option[String])
  case class Incident(id: String, severity: String)

  trait IncidentLog:
    def position: Task[String]
    def after(cursor: String, severity: Option[String], max: Int): Task[EventBatch[Incident]]

  def incidentCreated(log: IncidentLog): McpEvent[IncidentFilter, Incident, Any] =
    McpEvent[IncidentFilter, Incident]("incident.created", "Fires when an incident is created")
      .withTitle("Incident created")
      .withPollInterval(10.seconds)
      .poll((_, _) => log.position) { (request, _) =>
        log.after(request.cursor, request.arguments.severity, request.maxEvents)
      }

  def program(log: IncidentLog): ZIO[Any, Throwable, Unit] =
    val server = McpServer("Incidents")
    server.event(incidentCreated(log)) *> server.runStdio()

  case class Created(id: String, at: java.time.Instant, severity: String)

  def pushed(created: Hub[Created]): McpEvent[IncidentFilter, Incident, Any] =
    McpEvent[IncidentFilter, Incident]("incident.created", "Fires when an incident is created")
      .push { (subscription, _) =>
        ZStream.fromHubScoped(created).map { incidents =>
          EventFeed.live(
            incidents
              .filter(i => subscription.arguments.severity.forall(_ == i.severity))
              .map(i => EventOccurrence(i.id, i.at, Incident(i.id, i.severity)))
          )
        }
      }

  def both(log: IncidentLog): McpEvent[IncidentFilter, Incident, Any] =
    incidentCreated(log).pushFromPoll(2.seconds)

  def hooks(log: IncidentLog): ZIO[Any, Throwable, Unit] =
    val server = McpServer(
      "Incidents",
      settings = McpServerSettings(
        contextHeaders = Set("x-user"),
        events = EventSettings(webhooks =
          Some(
            WebhookSettings(ctx => ZIO.succeed(ctx.header("x-user")))
              .withAllowedUrls(_.startsWith("https://hooks.example.com/"))
          )
        )
      )
    )
    server.event(incidentCreated(log).webhookFromPoll(10.seconds)) *> server.runHttp()

  trait Store

  val needsStore: McpEvent[Unit, Incident, Store] =
    McpEvent[Unit, Incident]("store.changed", "An event whose source needs an environment")
      .poll((_, _) => ZIO.serviceWith[Store](_ => "0"))((_, _) => ZIO.succeed(EventBatch(Nil, "0")))

class EventsRootImportTest extends AnyFunSuite:
  import EventsGuideSnippet.*

  test("the event type of docs/events.md is built with the root import alone") {
    val log = new IncidentLog:
      def position = zio.ZIO.succeed("0")
      def after(cursor: String, severity: Option[String], max: Int) =
        zio.ZIO.succeed(com.tjclp.fastmcp.EventBatch(Nil, cursor))
    assert(incidentCreated(log).name == "incident.created")
    assert(both(log).delivery.map(_.wireName) == List("poll", "push"))
    assert(both(log).withWebhook.delivery.map(_.wireName) == List("poll", "push", "webhook"))
  }

  test("an event source that needs an environment does not register on a server without it") {
    val withStore = typeCheckErrors("""
      import com.tjclp.fastmcp.{*, given}
      McpServer.typed[Store]("S").event(needsStore)
    """)
    val without = typeCheckErrors("""
      import com.tjclp.fastmcp.{*, given}
      McpServer("S").event(needsStore)
    """)
    assert(
      withStore.map(_.message) == Nil && without.exists(_.message.contains("Store")),
      without.map(_.message)
    )
  }

  test("a payload that is not a JSON object does not compile") {
    val tuple = typeCheckErrors("""
      import com.tjclp.fastmcp.{*, given}
      McpEvent[Unit, (String, Int)]("e", "An event")
    """)
    val list = typeCheckErrors("""
      import com.tjclp.fastmcp.{*, given}
      McpEvent[Unit, List[Int]]("e", "An event")
    """)
    assert(tuple.exists(_.message.contains("A tuple cannot be the payload")), tuple.map(_.message))
    assert(list.exists(_.message.contains("always a JSON object")), list.map(_.message))
  }
