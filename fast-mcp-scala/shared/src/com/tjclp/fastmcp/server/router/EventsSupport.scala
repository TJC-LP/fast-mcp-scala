package com.tjclp.fastmcp.server.router

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec

import zio.*
import zio.json.ast.Json

import com.tjclp.fastmcp.codec.JsonLimits
import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.jsonrpc.{JsonFields, McpError}
import com.tjclp.fastmcp.server.{EventSettings, HandlerFailure, McpContext}
import com.tjclp.fastmcp.server.skills.SkillCursor
import com.tjclp.fastmcp.server.transport.HttpHeaderValidation
import com.tjclp.fastmcp.server.webhook.{WebhookSignature, WebhookSubscriptions, WebhookUrl}

/** The event types of one server (Events extension). Read at each request, like the managers. */
private[fastmcp] final class EventRegistry[R](
    private[router] val decodeContext: McpDecodeContext,
    pageSize: Int = EventRegistry.PageSize,
    settings: EventSettings = EventSettings()
):
  import EventRegistry.Entry

  private val entries = new AtomicReference[Map[String, Entry[R]]](Map.empty)

  /** The server tells its clients when the event types change. */
  val listChanged: Boolean = settings.listChanged

  /** The open `events/stream` requests, used for its admission only. Here and not in
    * [[EventStreams]], because a router is built per run and the caps are the server's.
    */
  val openStreams: ListenerRegistry =
    new ListenerRegistry(settings.maxStreams, settings.maxStreamsPerClient)

  /** The extension's settings, declared under `capabilities.extensions` on 2026-07-28 only: the
    * extension is not defined for earlier revisions. An absent `listChanged` means false.
    */
  def declaration: Json =
    if listChanged then Json.Obj("listChanged" -> Json.Bool(true)) else Json.Obj()

  def nonEmpty: Boolean = entries.get().nonEmpty

  def get(name: String): Option[Entry[R]] = entries.get().get(name)

  /** Per event type, what its `inputSchema` declares and the server does not enforce. */
  def unenforced: Map[String, List[String]] =
    entries.get().transform((_, entry) => entry.validator.unenforced)

  def inputSchemaOf(name: String): Option[Json] = get(name).map(_.inputSchema)

  /** Add an event type, or say why it cannot be added. Check and insertion are one step. */
  def register(event: McpEvent[?, ?, R]): Either[String, Unit] =
    EventRegistry.problem(event, settings.webhooks.isDefined) match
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

  /** The event type a request names, once the arguments of the request were found valid for it. */
  private[fastmcp] def resolve(
      name: String,
      arguments: Json.Obj,
      mode: EventDeliveryMode
  ): IO[McpError, McpEvent[?, ?, R]] =
    for
      entry <- ZIO
        .fromOption(get(name))
        .orElseFail(McpError.notFound(s"Unknown event: $name", Some("event")))
      _ <- ZIO
        .fail(
          McpError.unsupported(
            s"Event '$name' does not offer ${mode.wireName} delivery",
            "deliveryMode",
            Some(Json.Str(mode.wireName))
          )
        )
        .unless(entry.event.delivery.contains(mode))
      problem = Option
        .when(JsonLimits.repeatsMember(arguments))("an object has two members of the same name")
        .orElse(entry.validator.validate(arguments))
      _ <- ZIO.foreachDiscard(problem)(reason =>
        ZIO.fail(McpError.invalidParams(s"Invalid arguments for event '$name': $reason"))
      )
    yield entry.event

  /** `events/poll`: the events of one subscription after its cursor. */
  def poll(params: Json, context: McpContext): ZIO[R, McpError, Json] =
    for
      request <- ZIO.fromEither(EventRegistry.PollRequest.decode(params))
      event <- resolve(request.name, request.arguments, EventDeliveryMode.Poll)
      batch <- request.cursor match
        case None => position(event, request.arguments, context).map(EventBatch(Nil, _))
        case Some(cursor) =>
          val maxEvents = request.maxEvents.fold(event.maxEvents)(asked =>
            math.min(asked, event.maxEvents.toLong).toInt
          )
          EventRegistry
            .floor(request.maxAgeMs)
            .flatMap(floor =>
              HandlerFailure.forReply(s"The source of event '${event.name}'")(
                fetch(event, request.arguments, cursor, maxEvents, floor, context)
              )
            )
    yield EventRegistry.pollResult(event, batch)

  private def pollSource(event: McpEvent[?, ?, R]): IO[McpError, McpEvent.PollSource[R]] =
    ZIO
      .fromOption(event.pollSource)
      .orElseFail(McpError.internalError(s"event '${event.name}' has no poll source"))

  /** Where the event type's poll source is now. */
  private[router] def position(
      event: McpEvent[?, ?, R],
      arguments: Json.Obj,
      context: McpContext
  ): ZIO[R, McpError, String] =
    pollSource(event).flatMap(source =>
      HandlerFailure.forReply(s"The source of event '${event.name}'")(
        source.start(arguments, decodeContext, context)
      )
    )

  /** What the event type's poll source has after `cursor`, without the events before `notBefore`.
    * Fails with what the source failed with.
    */
  private[router] def fetch(
      event: McpEvent[?, ?, R],
      arguments: Json.Obj,
      cursor: String,
      maxEvents: Int,
      notBefore: Option[Instant],
      context: McpContext
  ): ZIO[R, Throwable, EventBatch[Json.Obj]] =
    for
      source <- pollSource(event)
      batch <- HandlerFailure.guarded(
        source.fetch(
          arguments,
          decodeContext,
          new McpEvent.Window(cursor, maxEvents, notBefore),
          context
        )
      )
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
    yield batch.copy(events = recent, truncated = batch.truncated || skipped)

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

  /** `maxAgeMs` as the instant before which nothing is replayed. */
  private[fastmcp] def floor(maxAgeMs: Option[Long]): UIO[Option[Instant]] =
    Clock.instant.map(now =>
      // The age is not negative, so the difference cannot overflow; time starts at the epoch.
      maxAgeMs.map(age => Instant.ofEpochMilli(math.max(0L, now.toEpochMilli - age)))
    )

  private def problem(event: McpEvent[?, ?, ?], webhooks: Boolean): Option[String] =
    val schema = event.inputSchema.toAst
    if event.name.isEmpty then Some("an event must have a name")
    else if event.description.isEmpty then Some(s"event '${event.name}' must have a description")
    else if event.delivery.isEmpty then
      Some(s"event '${event.name}' has no delivery mode: attach a source with `poll` or `push`")
    else if event.pollSource.isEmpty && event.pushSource.exists {
        case _: McpEvent.PushSource.Polling => true
        case _ => false
      }
    then Some(s"event '${event.name}': `pushFromPoll` needs a source attached with `poll`")
    else if event.webhook.isDefined && event.webhookFeed.isEmpty then
      Some(
        s"event '${event.name}': `withWebhook` needs a source attached with `push` or " +
          "`pushFromPoll`, and `webhookFromPoll` one attached with `poll`"
      )
    else if event.webhook.isDefined && !webhooks then
      Some(
        s"event '${event.name}' offers webhook delivery, and the server has no " +
          "EventSettings.webhooks"
      )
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
      val reader = new ParamsReader(McpEvents.MethodPoll, params)
      for
        name <- reader.name
        arguments <- reader.arguments
        cursor <- reader.cursor
        maxAgeMs <- reader.integer("maxAgeMs", 0L)
        maxEvents <- reader.integer("maxEvents", 1L)
      yield PollRequest(name, arguments, cursor, maxAgeMs, maxEvents)

  final case class StreamRequest(
      name: String,
      arguments: Json.Obj,
      cursor: Option[String],
      maxAgeMs: Option[Long],
      heartbeatMs: Option[Long]
  )

  object StreamRequest:

    def decode(params: Json): Either[McpError, StreamRequest] =
      val reader = new ParamsReader(McpEvents.MethodStream, params)
      for
        name <- reader.name
        arguments <- reader.arguments
        cursor <- reader.cursor
        maxAgeMs <- reader.integer("maxAgeMs", 0L)
        heartbeatMs <- reader.integer("heartbeatMs", 1L)
      yield StreamRequest(name, arguments, cursor, maxAgeMs, heartbeatMs)

  final case class SubscribeRequest(
      name: String,
      arguments: Json.Obj,
      cursor: Option[String],
      maxAgeMs: Option[Long],
      url: WebhookUrl,
      secret: String,
      key: Chunk[Byte],
      ttl: SubscribeRequest.Ttl
  )

  object SubscribeRequest:

    /** The lifetime a client suggests. */
    enum Ttl:
      case Default
      case Unlimited
      case Millis(value: Long)

    def decode(params: Json): Either[McpError, SubscribeRequest] =
      val reader = new ParamsReader(McpEvents.MethodSubscribe, params)
      for
        name <- reader.name
        arguments <- reader.arguments
        cursor <- reader.cursor
        maxAgeMs <- reader.integer("maxAgeMs", 0L)
        delivery <- reader.delivery
        _ <- JsonFields.get(delivery, "mode") match
          case Some(Json.Str(mode)) if mode == EventDeliveryMode.Webhook.wireName => Right(())
          case _ => reader.fail("`delivery.mode` must be \"webhook\"")
        url <- reader.callback(delivery)
        // Neither the secret nor what is wrong with it goes into a message.
        secret <- JsonFields.get(delivery, "secret") match
          case Some(Json.Str(text)) =>
            WebhookSignature
              .key(text)
              .map(text -> _)
              .toRight(invalid(McpEvents.MethodSubscribe, SecretRule))
          case _ => reader.fail(SecretRule)
        ttl <- JsonFields.get(params, "ttlMs") match
          case Some(Json.Null) => Right(Ttl.Unlimited)
          case _ => reader.integer("ttlMs", 1L).map(_.fold(Ttl.Default)(Ttl.Millis(_)))
      yield SubscribeRequest(name, arguments, cursor, maxAgeMs, url, secret._1, secret._2, ttl)

    private val SecretRule =
      "`delivery.secret` must be \"whsec_\" and the base64 of 24 to 64 random bytes"

  final case class UnsubscribeRequest(name: String, arguments: Json.Obj, url: WebhookUrl)

  object UnsubscribeRequest:

    def decode(params: Json): Either[McpError, UnsubscribeRequest] =
      val reader = new ParamsReader(McpEvents.MethodUnsubscribe, params)
      for
        name <- reader.name
        arguments <- reader.arguments
        delivery <- reader.delivery
        url <- reader.callback(delivery)
      yield UnsubscribeRequest(name, arguments, url)

  /** The params the subscription requests share. */
  private final class ParamsReader(method: String, params: Json):
    def fail(reason: String): Either[McpError, Nothing] = Left(invalid(method, reason))

    def delivery: Either[McpError, Json.Obj] =
      JsonFields.get(params, "delivery") match
        case Some(value: Json.Obj) => Right(value)
        case _ => fail("`delivery` must be a JSON object")

    def callback(delivery: Json.Obj): Either[McpError, WebhookUrl] =
      JsonFields.get(delivery, "url") match
        case Some(Json.Str(raw)) =>
          WebhookUrl.parse(raw).left.map(reason => invalid(method, s"`delivery.url` $reason"))
        case _ => fail("`delivery.url` must be a string")

    def name: Either[McpError, String] =
      JsonFields.get(params, "name") match
        case Some(Json.Str(value)) => Right(value)
        case _ => fail("`name` must be a string")

    def arguments: Either[McpError, Json.Obj] =
      JsonFields.get(params, "arguments") match
        case None => Right(Json.Obj())
        case Some(value: Json.Obj) => Right(value)
        case Some(_) => fail("`arguments` must be a JSON object")

    /** Absent is the same as null: start from now. */
    def cursor: Either[McpError, Option[String]] =
      JsonFields.get(params, "cursor") match
        case None | Some(Json.Null) => Right(None)
        case Some(Json.Str(value)) => Right(Some(value))
        case Some(_) => fail("`cursor` must be a string or null")

    def integer(key: String, minimum: Long): Either[McpError, Option[Long]] =
      JsonFields.get(params, key) match
        case None => Right(None)
        case Some(Json.Num(value)) if BigDecimal(value).isValidLong && value.longValue >= minimum =>
          Right(Some(value.longValue))
        case Some(_) => fail(s"`$key` must be an integer of at least $minimum")

  private def pollResult(event: McpEvent[?, ?, ?], batch: EventBatch[Json.Obj]): Json =
    val nextPollMs = math.max(0L, batch.nextPoll.getOrElse(event.pollInterval).toMillis)
    Json.Obj(
      "events" -> Json.Arr(batch.events.map(occurrence(event.name, _))*),
      "cursor" -> Json.Str(batch.cursor),
      "truncated" -> Json.Bool(batch.truncated),
      "hasMore" -> Json.Bool(batch.hasMore),
      "nextPollMs" -> Json.Num(java.math.BigDecimal.valueOf(nextPollMs))
    )

  /** The members of an `EventOccurrence` but its `cursor` and `_meta`: a poll carries the cursor at
    * the response level, a push notification adds both.
    */
  private[fastmcp] def occurrenceFields(
      name: String,
      event: EventOccurrence[Json.Obj]
  ): Chunk[(String, Json)] =
    Chunk(
      "eventId" -> Json.Str(event.eventId),
      "name" -> Json.Str(name),
      "timestamp" -> Json.Str(event.timestamp.toString),
      "data" -> event.data
    )

  private def occurrence(name: String, event: EventOccurrence[Json.Obj]): Json =
    Json.Obj(
      occurrenceFields(name, event) ++
        event.meta.map(meta => "_meta" -> Json.Obj(Chunk.fromIterable(meta)))
    )

  def requestHandlers[R](
      registry: EventRegistry[R],
      streams: EventStreams[R],
      webhooks: Option[WebhookSubscriptions[R]],
      changeHub: Option[ChangeHub]
  ): Map[String, RequestHandler[R]] =
    /** The context of a request, with who sent it when the server can tell. */
    def context(session: Session, params: Json): IO[McpError, McpContext] =
      ExtensionSupport
        .contextFor(session, params, changeHub)
        .flatMap(context =>
          webhooks.fold(ZIO.succeed(context))(
            _.principalOf(context).map(context.withPrincipal(_))
          )
        )
    Map[String, RequestHandler[R]](
      McpEvents.MethodList -> ((_, params) => registry.list(params)),
      McpEvents.MethodPoll -> ((session, params) =>
        context(session, params).flatMap(registry.poll(params, _))
      ),
      McpEvents.MethodStream -> ((session, params) =>
        context(session, params).flatMap(streams.serve(session, params, _))
      )
    ) ++ webhooks.fold(Map.empty[String, RequestHandler[R]])(engine =>
      Map[String, RequestHandler[R]](
        McpEvents.MethodSubscribe -> ((session, params) =>
          context(session, params).flatMap(ctx => engine.subscribe(params, ctx.principal))
        ),
        McpEvents.MethodUnsubscribe -> ((session, params) =>
          context(session, params).flatMap(ctx => engine.unsubscribe(params, ctx.principal))
        )
      )
    )
