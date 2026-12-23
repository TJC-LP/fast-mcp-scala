package com.tjclp.fastmcp.server.router

import java.time.Instant

import zio.*
import zio.json.ast.Json
import zio.stream.ZStream

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.jsonrpc.{McpError, McpErrorCarrier}
import com.tjclp.fastmcp.server.{McpContext, ServerClock}

/** Opens the source of an event type for one subscription. Shared by the two deliveries the server
  * starts by itself: `events/stream` ([[EventStreams]]) and webhooks.
  */
private[fastmcp] final class EventFeeds[R](registry: EventRegistry[R], clock: ServerClock):
  import EventFeeds.*

  /** Open `source` for one subscription. The feed lets go of what it holds when the scope closes.
    */
  def open(
      event: McpEvent[?, ?, R],
      source: McpEvent.PushSource[R],
      arguments: Json.Obj,
      cursor: Option[String],
      floor: Option[Instant],
      context: McpContext
  ): ZIO[R & Scope, Throwable, Feed[R]] =
    source match
      case own: McpEvent.PushSource.Feed[R] =>
        own
          .open(arguments, registry.decodeContext, cursor, floor, context)
          .map(feed => Feed(feed.cursor, feed.truncated, feed.updates))
      case polling: McpEvent.PushSource.Polling =>
        polled(event, arguments, cursor, floor, polling.every, context)

  // ---- a poll source, asked by the server ----

  private def polled(
      event: McpEvent[?, ?, R],
      arguments: Json.Obj,
      start: Option[String],
      floor: Option[Instant],
      every: Duration,
      context: McpContext
  ): ZIO[R, Throwable, Feed[R]] =

    def fetch(cursor: String, floor: Option[Instant]) =
      registry.fetch(event, arguments, cursor, event.maxEvents, floor, context)

    def next(state: Polling): ZIO[R, Throwable, Option[(Chunk[EventUpdate[Json.Obj]], Polling)]] =
      clock.sleep(state.delay) *>
        fetch(state.cursor, state.floor)
          .map { batch =>
            val gap =
              if batch.truncated then Chunk(EventUpdate.Gap(startOf(batch, state.cursor)))
              else Chunk.empty
            Some((gap ++ updatesOf(batch), after(batch, state.floor)))
          }
          .catchSome {
            // The poll after a failed one starts where the failed one did.
            case error if !endsSubscription(error) =>
              ZIO.some((Chunk(EventUpdate.Problem(error)), state.copy(delay = every)))
          }

    def after(batch: EventBatch[Json.Obj], floor: Option[Instant]) =
      val delay =
        if batch.hasMore then Duration.Zero
        // A source may ask to be left alone for longer, not to be asked more often.
        else batch.nextPoll.fold(every)(recommended => recommended.max(every))
      // Once the backlog is read, what comes is newer than any floor.
      Polling(batch.cursor, floor.filter(_ => batch.hasMore), delay)

    def feed(
        cursor: String,
        truncated: Boolean,
        first: Chunk[EventUpdate[Json.Obj]],
        state: Polling
    ) =
      Feed(Some(cursor), truncated, ZStream.fromChunk(first) ++ ZStream.unfoldChunkZIO(state)(next))

    start match
      case None =>
        registry
          .position(event, arguments, context)
          .map(cursor => feed(cursor, false, Chunk.empty, Polling(cursor, None, every)))
      case Some(cursor) =>
        // Read before the stream is confirmed: a cursor the source refuses is an error reply, and
        // a gap is reported with the confirmation.
        fetch(cursor, floor).map(batch =>
          feed(startOf(batch, cursor), batch.truncated, updatesOf(batch), after(batch, floor))
        )

private[fastmcp] object EventFeeds:

  /** An open source: [[EventFeed]] with the environment of a poll source. */
  final case class Feed[-R](
      cursor: Option[String],
      truncated: Boolean,
      updates: ZStream[R, Throwable, EventUpdate[Json.Obj]]
  )

  private final case class Polling(cursor: String, floor: Option[Instant], delay: Duration)

  /** The position a batch was read from. A source that could not start at the cursor it was given
    * says where it is AFTER the batch, and that may only be handed out once the batch is delivered.
    */
  private def startOf(batch: EventBatch[?], asked: String): String =
    if batch.events.isEmpty then batch.cursor else asked

  /** The events of a batch. The position after the batch belongs to the last one. */
  private def updatesOf(batch: EventBatch[Json.Obj]): Chunk[EventUpdate[Json.Obj]] =
    val events = Chunk.fromIterable(batch.events)
    events.lastOption match
      case None => Chunk(EventUpdate.Position(batch.cursor))
      case Some(last) =>
        (events.dropRight(1) :+ last.copy(cursor = Some(batch.cursor))).map(EventUpdate.Event(_))

  private val TerminalCodes: Set[Int] = Set(
    ErrorCodes.InvalidParams,
    ErrorCodes.NotFound,
    ErrorCodes.Forbidden,
    ErrorCodes.Unsupported
  )

  /** Whether a failure of the source ends the subscription, and not only this stream. Only an error
    * the author chose does: an exception that happens to be mapped to `-32602` does not.
    */
  def endsSubscription(error: Throwable): Boolean =
    error match
      case e: McpError => TerminalCodes.contains(e.code)
      case c: McpErrorCarrier => TerminalCodes.contains(c.toMcpError.code)
      case _ => false
