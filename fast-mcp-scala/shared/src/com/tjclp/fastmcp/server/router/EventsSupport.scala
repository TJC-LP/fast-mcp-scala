package com.tjclp.fastmcp.server.router

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec

import zio.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.jsonrpc.{JsonFields, McpError}
import com.tjclp.fastmcp.server.McpContext
import com.tjclp.fastmcp.server.skills.SkillCursor
import com.tjclp.fastmcp.server.transport.HttpHeaderValidation

/** The event types of one server (Events extension). Read at each request, like the managers. */
private[fastmcp] final class EventRegistry[R](
    decodeContext: McpDecodeContext,
    pageSize: Int = EventRegistry.PageSize
):
  import EventRegistry.Entry

  private val entries = new AtomicReference[Map[String, Entry[R]]](Map.empty)

  def nonEmpty: Boolean = entries.get().nonEmpty

  def get(name: String): Option[Entry[R]] = entries.get().get(name)

  def inputSchemaOf(name: String): Option[Json] = get(name).map(_.inputSchema)

  /** Add an event type, or say why it cannot be added. Check and insertion are one step. */
  def register(event: McpEvent[?, ?, R]): Either[String, Unit] =
    EventRegistry.problem(event) match
      case Some(problem) => Left(problem)
      case None =>
        val entry = new Entry[R](event)
        @tailrec
        def insert(): Either[String, Unit] =
          val current = entries.get()
          if current.contains(event.name) then Left(s"event '${event.name}' is already registered")
          else if entries.compareAndSet(current, current.updated(event.name, entry)) then Right(())
          else insert()
        insert()

  /** `events/list`: one page, by name. A cursor belongs to the list it was issued for. */
  def list(params: Json): IO[McpError, Json] =
    val all = entries.get().values.toList.sortBy(_.event.name)
    val fingerprint =
      SkillCursor.fingerprint(McpEvents.MethodList, "", 0L, all.map(_.event.name))
    val offset = JsonFields.get(params, "cursor") match
      case None | Some(Json.Null) => Right(0)
      case Some(Json.Str(raw)) =>
        SkillCursor.decode(raw, McpEvents.MethodList, fingerprint, all.length)
      case Some(_) => Left(EventRegistry.invalid(McpEvents.MethodList, "`cursor` must be a string"))
    ZIO.fromEither(offset).map { start =>
      val end = math.min(start + pageSize, all.length)
      val next =
        if end < all.length then
          Chunk(
            "nextCursor" -> Json.Str(
              SkillCursor.encode(McpEvents.MethodList, fingerprint, end).value
            )
          )
        else Chunk.empty
      Json.Obj(
        Chunk[(String, Json)](
          "events" -> Json.Arr(all.slice(start, end).map(_.descriptor)*)
        ) ++ next
      )
    }

  /** `events/poll`: the events of one subscription after its cursor. */
  def poll(params: Json, context: McpContext): ZIO[R, McpError, Json] =
    for
      request <- ZIO.fromEither(EventRegistry.PollRequest.decode(params))
      entry <- ZIO
        .fromOption(get(request.name))
        .orElseFail(McpError.notFound(s"Unknown event: ${request.name}", Some("event")))
      source <- ZIO
        .fromOption(entry.event.pollSource)
        .orElseFail(
          McpError.unsupported(
            s"Event '${request.name}' does not offer poll delivery",
            "deliveryMode",
            Some(Json.Str(EventDeliveryMode.Poll.wireName))
          )
        )
      _ <- ZIO.foreachDiscard(entry.validator.validate(request.arguments))(reason =>
        ZIO.fail(
          McpError.invalidParams(s"Invalid arguments for event '${request.name}': $reason")
        )
      )
      result <- request.cursor match
        case None =>
          source
            .start(request.arguments, decodeContext, context)
            .mapBoth(
              McpError.fromThrowable,
              cursor => EventRegistry.pollResult(entry.event, EventBatch(Nil, cursor))
            )
        case Some(cursor) => fetch(entry.event, source, request, cursor, context)
    yield result

  private def fetch(
      event: McpEvent[?, ?, R],
      source: McpEvent.PollSource[R],
      request: EventRegistry.PollRequest,
      cursor: String,
      context: McpContext
  ): ZIO[R, McpError, Json] =
    for
      now <- Clock.instant
      notBefore = request.maxAgeMs.map(age =>
        // `age` is not negative, so the difference cannot overflow; time starts at the epoch.
        Instant.ofEpochMilli(math.max(0L, now.toEpochMilli - age))
      )
      maxEvents = request.maxEvents.fold(event.maxEvents)(asked =>
        math.min(asked, event.maxEvents.toLong).toInt
      )
      batch <- source
        .fetch(
          request.arguments,
          decodeContext,
          new McpEvent.Window(cursor, maxEvents, notBefore),
          context
        )
        .mapError(McpError.fromThrowable)
      // The batch cannot be cut here: its cursor is the position after ALL of it, and the client
      // would never see the rest.
      _ <- ZIO
        .fail(
          McpError.internalError(
            s"event '${event.name}': the source returned ${batch.events.length} events for " +
              s"maxEvents = $maxEvents"
          )
        )
        .when(batch.events.lengthCompare(maxEvents) > 0)
      recent = notBefore.fold(batch.events)(floor =>
        batch.events.filterNot(_.timestamp.isBefore(floor))
      )
      skipped = recent.length < batch.events.length
    yield EventRegistry.pollResult(
      event,
      batch.copy(events = recent, truncated = batch.truncated || skipped)
    )

private[fastmcp] object EventRegistry:

  val PageSize: Int = 100

  /** The `events/` methods whose `Mcp-Name` header is `params.name`. `events/list` has none. */
  private val NamedMethods: Set[String] = Set(
    McpEvents.MethodPoll,
    McpEvents.MethodStream,
    McpEvents.MethodSubscribe,
    McpEvents.MethodUnsubscribe
  )

  def isNamedMethod(method: String): Boolean = NamedMethods.contains(method)

  /** Every method name the extension owns. */
  val Methods: Set[String] = NamedMethods + McpEvents.MethodList

  final class Entry[R](val event: McpEvent[?, ?, R]):
    val inputSchema: Json = event.inputSchema.toAst
    val validator: JsonSchemaValidator = JsonSchemaValidator.compile(inputSchema)

    val descriptor: Json = Json.Obj(
      Chunk[(String, Json)]("name" -> Json.Str(event.name)) ++
        event.title.map(title => "title" -> Json.Str(title)) ++
        Chunk[(String, Json)](
          "description" -> Json.Str(event.description),
          "delivery" -> Json.Arr(event.delivery.map(mode => Json.Str(mode.wireName))*),
          "inputSchema" -> inputSchema,
          "payloadSchema" -> event.payloadSchema
        ) ++
        event.meta.map(meta => "_meta" -> Json.Obj(Chunk.fromIterable(meta)))
    )

  /** What the server declares under `capabilities.extensions`, on 2026-07-28 only: the extension is
    * not defined for earlier revisions. `listChanged` is absent: no such notification is sent.
    */
  val declaration: (String, Json) = McpEvents.ExtensionId -> Json.Obj()

  private def problem(event: McpEvent[?, ?, ?]): Option[String] =
    val schema = event.inputSchema.toAst
    if event.name.isEmpty then Some("an event must have a name")
    else if event.description.isEmpty then Some(s"event '${event.name}' must have a description")
    else if event.delivery.isEmpty then
      Some(s"event '${event.name}' has no delivery mode: attach a source with `poll`")
    else if !JsonFields.get(schema, "type").contains(Json.Str("object")) then
      Some(s"event '${event.name}': the root of inputSchema must have the type \"object\"")
    // The macro refuses these at compile time; a hand-written `McpSchema` is trusted there.
    else if JsonFields.get(event.payloadSchema, "type").exists(_ != Json.Str("object")) then
      Some(s"event '${event.name}': the payload must be a JSON object, as a case class is")
    else
      HttpHeaderValidation
        .annotationProblem(schema)
        .map(reason => s"event '${event.name}': $reason")

  def invalid(method: String, reason: String): McpError =
    McpError.invalidParams(s"$method: $reason")

  final case class PollRequest(
      name: String,
      arguments: Json.Obj,
      cursor: Option[String],
      maxAgeMs: Option[Long],
      maxEvents: Option[Long]
  )

  object PollRequest:

    def decode(params: Json): Either[McpError, PollRequest] =
      def fail(reason: String) = Left(invalid(McpEvents.MethodPoll, reason))

      def integer(key: String, minimum: Long): Either[McpError, Option[Long]] =
        JsonFields.get(params, key) match
          case None => Right(None)
          case Some(Json.Num(value))
              if BigDecimal(value).isValidLong && value.longValue >= minimum =>
            Right(Some(value.longValue))
          case Some(_) => fail(s"`$key` must be an integer of at least $minimum")

      for
        name <- JsonFields.get(params, "name") match
          case Some(Json.Str(value)) => Right(value)
          case _ => fail("`name` must be a string")
        arguments <- JsonFields.get(params, "arguments") match
          case None => Right(Json.Obj())
          case Some(value: Json.Obj) => Right(value)
          case Some(_) => fail("`arguments` must be a JSON object")
        // Absent is the same as null: start from now.
        cursor <- JsonFields.get(params, "cursor") match
          case None | Some(Json.Null) => Right(None)
          case Some(Json.Str(value)) => Right(Some(value))
          case Some(_) => fail("`cursor` must be a string or null")
        maxAgeMs <- integer("maxAgeMs", 0L)
        maxEvents <- integer("maxEvents", 1L)
      yield PollRequest(name, arguments, cursor, maxAgeMs, maxEvents)

  private def pollResult(event: McpEvent[?, ?, ?], batch: EventBatch[Json.Obj]): Json =
    val nextPollMs = math.max(0L, batch.nextPoll.getOrElse(event.pollInterval).toMillis)
    Json.Obj(
      "events" -> Json.Arr(batch.events.map(occurrence(event.name, _))*),
      "cursor" -> Json.Str(batch.cursor),
      "truncated" -> Json.Bool(batch.truncated),
      "hasMore" -> Json.Bool(batch.hasMore),
      "nextPollMs" -> Json.Num(java.math.BigDecimal.valueOf(nextPollMs))
    )

  /** An `EventOccurrence`. A poll carries the cursor at the response level, not here. */
  private def occurrence(name: String, event: EventOccurrence[Json.Obj]): Json =
    Json.Obj(
      Chunk[(String, Json)](
        "eventId" -> Json.Str(event.eventId),
        "name" -> Json.Str(name),
        "timestamp" -> Json.Str(event.timestamp.toString),
        "data" -> event.data
      ) ++ event.meta.map(meta => "_meta" -> Json.Obj(Chunk.fromIterable(meta)))
    )

  def requestHandlers[R](
      registry: EventRegistry[R],
      changeHub: Option[ChangeHub]
  ): Map[String, RequestHandler[R]] =
    Map(
      McpEvents.MethodList -> ((_, params) => registry.list(params)),
      McpEvents.MethodPoll -> ((session, params) =>
        ExtensionSupport.contextFor(session, params, changeHub).flatMap(registry.poll(params, _))
      )
    )
