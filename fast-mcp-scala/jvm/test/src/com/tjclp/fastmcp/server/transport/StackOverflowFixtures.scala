package com.tjclp.fastmcp
package server.transport

import zio.*
import zio.json.*

import com.tjclp.fastmcp.{*, given}

/** Subprocess fixture for [[StackOverflowProcessTest]]: handlers that recurse with the length of
  * the text they are given, in every place where user code runs. `args`: `stdio`, or `http` /
  * `socket` and a port.
  */
object StackOverflowApp extends ZIOAppDefault:

  /** One stack frame per character; a regular expression with a repeated group does the same. */
  def depth(text: String, from: Int = 0): Int =
    if from == text.length then 0 else 1 + depth(text, from + 1)

  @Tool(name = Some("sync"))
  def sync(text: String): Int = depth(text)

  @Tool(name = Some("building"))
  def building(text: String): ZIO[Any, Throwable, Int] =
    val n = depth(text)
    ZIO.succeed(n)

  @Tool(name = Some("step"))
  def step(text: String): ZIO[Any, Throwable, Int] = ZIO.yieldNow.map(_ => depth(text))

  @Tool(name = Some("forked"))
  def forked(text: String): ZIO[Any, Throwable, Int] =
    ZIO.foreachPar(1 to 4)(_ => ZIO.attempt(depth(text))).map(_.sum / 4)

  @Tool(name = Some("blocking"))
  def blocking(text: String): ZIO[Any, Throwable, Int] = ZIO.attemptBlocking(depth(text))

  @Tool(name = Some("callback"))
  def callback(text: String): ZIO[Any, Throwable, Int] =
    ZIO.async(done => done(ZIO.succeed(depth(text) + depth(text))))

  /** Lets one call in at a time, so it answers only while every failed call has let go. */
  private val permit = Unsafe.unsafe(implicit u => Semaphore.unsafe.make(1))

  @Tool(name = Some("guarded"))
  def guarded(text: String): ZIO[Any, Throwable, Int] =
    permit.withPermit(ZIO.yieldNow *> ZIO.attempt(depth(text)))

  @Tool(name = Some("out-of-memory"))
  def outOfMemory(): String = throw new OutOfMemoryError("thrown by the test")

  @Prompt(name = Some("prompt"))
  def prompt(text: String): String = depth(text).toString

  case class Text(text: String)

  object Text:
    given JsonCodec[Text] = DeriveJsonCodec.gen[Text]

  private val rawDefinition = ToolDefinition("raw", None, ToolInputSchema.default)

  private val event = McpEvent[Text, Text]("event", "Recurses when polled")
    .poll((text, _) => ZIO.succeed(depth(text.text).toString))((_, _) =>
      ZIO.succeed(EventBatch(Nil, "0"))
    )

  override def run: ZIO[ZIOAppArgs & Scope, Any, Any] =
    getArgs.flatMap { args =>
      val port = args.lift(1).fold(0)(_.toInt)
      val server = McpServer("StackOverflow", "0.1.0", McpServerSettings(port = port))
      for
        _ <- ZIO.attempt(server.scanAnnotations[StackOverflowApp.type])
        _ <- server.tool(McpTool[Text, Int](name = "typed")(in => depth(in.text)))
        _ <- server.tool(
          McpTool[Text, Int](name = "typed-step")(in => ZIO.unit.map(_ => depth(in.text)))
        )
        _ <- server.tool[Any](
          rawDefinition,
          (arguments: Map[String, Any], _: Option[McpContext]) =>
            ZIO.succeed(depth(arguments("text").toString).toString)
        )
        _ <- server.resourceTemplate[Any](
          ResourceDefinition(
            "deep://{text}",
            None,
            None,
            arguments = Some(List(ResourceArgument("text", None)))
          ),
          (_: Map[String, String]) => ZIO.unit.map(_ => depth("x" * 1_000_000).toString)
        )
        _ <- server.completion[Any]((request, _) =>
          ZIO.succeed(com.tjclp.fastmcp.core.wire.Completion(List(depth(request.argument.value).toString)))
        )
        _ <- server.extension(
          McpExtension("com.example/deep").method("com.example/deep") {
            (in: Text, _: McpContext) => ZIO.succeed(depth(in.text))
          }
        )
        _ <- server.event(event)
        _ <- args.headOption match
          case Some("http") => server.runHttp()
          case Some("socket") => server.runHttp()(using JvmSocketHttpBackend.httpInstance)
          case _ => server.runStdio()
      yield ()
    }
