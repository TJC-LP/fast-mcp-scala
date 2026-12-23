package com.tjclp.fastmcp
package examples

import java.time.Instant

import zio.*

import com.tjclp.fastmcp.jsonrpc.McpError

/** Events extension (`io.modelcontextprotocol/events`) example, cross-platform: the event type
  * `note.added`, polled by the client or pushed to it, and the tool `add_note` that makes it
  * happen.
  *
  * The cursor is the number of notes read so far. The source is an in-memory list, so a restart
  * forgets it; a real source is a table or an API with positions of its own.
  *
  * Run with `./mill fast-mcp-scala.jvm.runMain com.tjclp.fastmcp.examples.EventsServer`.
  */
object EventsServer extends McpServerApp[Stdio, EventsServer.type]:

  override def name: String = "EventsExampleServer"

  case class AddArgs(@Param("The author") author: String, @Param("The note") text: String)
  case class NoteFilter(@Param("Only notes by this author") author: Option[String])

  /** What identifies the note. The text is left out: payloads should stay minimal. */
  case class NoteAdded(index: Int, author: String)

  private final case class Note(author: String, at: Instant)

  private val notes =
    new java.util.concurrent.atomic.AtomicReference[Vector[Note]](Vector.empty)

  val addNote: McpTool[AddArgs, String] =
    McpTool[AddArgs, String](name = "add_note", description = Some("Add a note")) { args =>
      Clock.instant.map { now =>
        s"Note ${notes.updateAndGet(_ :+ Note(args.author, now)).length} added"
      }
    }

  val noteAdded: McpEvent[NoteFilter, NoteAdded, Any] =
    McpEvent[NoteFilter, NoteAdded]("note.added", "Fires when a note is added")
      .withTitle("Note added")
      .withPollInterval(5.seconds)
      .poll((_, _) => ZIO.succeed(notes.get().length.toString)) { (request, _) =>
        val all = notes.get()
        ZIO
          .fromOption(request.cursor.toIntOption.filter(n => n >= 0 && n <= all.length))
          .orElseFail(McpError.invalidParams("note.added: unknown cursor"))
          .map { from =>
            val found = all.zipWithIndex
              .drop(from)
              .filter((note, _) => request.arguments.author.forall(_ == note.author))
            val page = found.take(request.maxEvents)
            val hasMore = found.length > page.length
            EventBatch(
              page.toList.map { (note, i) =>
                EventOccurrence(s"note-$i", note.at, NoteAdded(i, note.author))
              },
              // Past everything that was looked at, matching or not.
              cursor = page.lastOption.filter(_ => hasMore).fold(all.length)(_._2 + 1).toString,
              hasMore = hasMore
            )
          }
      }
      .pushFromPoll(1.second)

  override def tools: List[McpTool[?, ?]] = List(addNote)
  override def events: List[McpEvent[?, ?, Any]] = List(noteAdded)
