package com.tjclp.fastmcp
package server

import zio.*
import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.jsonrpc.McpError
import com.tjclp.fastmcp.server.router.ExtensionSupport

/** An MCP extension (SEP-2133): an identifier, the settings object the server declares under
  * `capabilities.extensions[id]`, and the request methods the extension adds.
  *
  * {{{
  *   case class EchoParams(text: String) derives JsonCodec
  *   case class EchoResult(text: String) derives JsonCodec
  *
  *   val echo = McpExtension("com.example/echo").requiringClient
  *     .method("com.example/echo") { (p: EchoParams, _: McpContext) =>
  *       ZIO.succeed(EchoResult(p.text))
  *     }
  *
  *   server.extension(echo) *> server.runStdio()
  * }}}
  *
  * A value of this class is immutable; every builder method returns a new one. Register it with
  * [[McpServerCore.extension]] or list it in [[McpServerApp.extensions]], before the server runs.
  *
  * @tparam R
  *   the ZIO environment its method handlers need. An extension that needs less than the server
  *   provides registers on that server; one that needs more does not compile.
  */
final class McpExtension[-R] private (
    /** The extension identifier, `vendor-prefix/name`. */
    val id: String,
    /** The settings object without `revision`; see [[declaration]] for what goes on the wire. */
    val settings: Json.Obj,
    /** The revision of the extension this server implements (SEP-3392); `None` is the initial one.
      */
    val revision: Option[String],
    /** Whether the extension's methods answer `-32021` to a 2026-07-28 request that does not
      * declare the extension.
      */
    val clientRequired: Boolean,
    private[fastmcp] val handlers: Vector[(String, McpExtension.Handler[R])]
):

  /** The names of the request methods this extension serves, in registration order. */
  def methodNames: List[String] = handlers.map(_._1).toList

  /** What the server declares under `capabilities.extensions[id]`: [[settings]], plus `revision`
    * when the extension has one.
    */
  def declaration: Json.Obj =
    revision match
      case None => settings
      case Some(value) => Json.Obj(settings.fields :+ ("revision" -> Json.Str(value)))

  /** Replace the settings object. It must not contain `revision`: use [[withRevision]]. Throws
    * `IllegalArgumentException` when it does.
    */
  def withSettings(settings: Json.Obj): McpExtension[R] =
    McpExtension.requireValid(McpExtension.validateSettings(settings))
    new McpExtension(id, settings, revision, clientRequired, handlers)

  /** State the revision of the extension this server implements. It is declared as
    * `settings.revision`, and a client is taken to have declared the extension only when it
    * declares the same revision (see [[enabledFor]]). Throws `IllegalArgumentException` for an
    * empty string.
    */
  def withRevision(revision: String): McpExtension[R] =
    McpExtension.requireValid(McpExtension.validateRevision(revision))
    new McpExtension(id, settings, Some(revision), clientRequired, handlers)

  /** Require the client to declare this extension: on a 2026-07-28 request that does not, every
    * method of the extension answers `-32021` with `data.requiredCapabilities.extensions[id]`.
    * Requests on a legacy (initialize-based) session are not gated; a handler that needs the
    * declaration there checks [[enabledFor]].
    */
  def requiringClient: McpExtension[R] =
    new McpExtension(id, settings, revision, clientRequired = true, handlers)

  /** Add a request method. `params` is decoded into `P` (an absent `params` decodes as `{}`; a
    * failure is `-32602`), the handler's result is encoded with `JsonEncoder[A]` and completed like
    * every result of the protocol revision in use. An [[com.tjclp.fastmcp.jsonrpc.McpError]] it
    * fails with is sent as it is; any other failure is logged, and the client gets a fixed text.
    *
    * Throws `IllegalArgumentException` for a name that is empty, contains anything but visible
    * ASCII, is in a reserved namespace (`notifications/`, `rpc.`) or is already a method of this
    * extension. Collisions with built-in methods and with other extensions are refused when the
    * extension is registered.
    */
  def method[R1, P, A](name: String)(
      handler: (P, McpContext) => ZIO[R1, Throwable, A]
  )(using decoder: JsonDecoder[P], encoder: JsonEncoder[A]): McpExtension[R & R1] =
    McpExtension.requireValid(
      ExtensionSupport.validateMethodName(name).flatMap { _ =>
        Either.cond(
          !handlers.exists(_._1 == name),
          (),
          s"extension '$id' already has a method '$name'"
        )
      }
    )
    val erased: McpExtension.Handler[R1] = (params, ctx) =>
      val input = params match
        case Json.Null => Json.Obj()
        case other => other
      decoder.fromJsonAST(input) match
        case Left(err) => ZIO.fail(McpError.invalidParams(s"$name: $err"))
        case Right(decoded) =>
          handler(decoded, ctx).flatMap { result =>
            encoder.toJsonAST(result) match
              case Right(json) => ZIO.succeed(json)
              case Left(err) =>
                ZIO.fail(McpError.internalError(s"$name: the result could not be encoded: $err"))
          }
    new McpExtension[R & R1](id, settings, revision, clientRequired, handlers :+ (name -> erased))

  /** Whether the client of this request declared the extension at the revision this server
    * implements, on either protocol path. SEP-3392: an absent `revision` is the initial revision,
    * so the two sides agree only when both state the same string or neither states one; a
    * `revision` that is not a string never matches.
    */
  def enabledFor(ctx: McpContext): Boolean =
    ExtensionSupport.enabled(ctx.getClientCapabilities, id, revision)

  /** The settings the client declared for this extension, when [[enabledFor]] holds. */
  def clientSettings(ctx: McpContext): Option[Json] =
    ctx.clientExtension(id).filter(_ => enabledFor(ctx))

  override def toString: String =
    s"McpExtension($id, methods = ${methodNames.mkString("[", ", ", "]")})"

object McpExtension:

  /** An extension method after its codecs were applied: params in, result out. */
  private[fastmcp] type Handler[-R] = (Json, McpContext) => ZIO[R, Throwable, Json]

  /** An extension with no methods yet. Throws `IllegalArgumentException` for an identifier that is
    * not `vendor-prefix/name` (see [[validateId]]) and for settings that contain `revision`.
    */
  def apply(id: String, settings: Json.Obj = Json.Obj()): McpExtension[Any] =
    requireValid(validateId(id).flatMap(_ => validateSettings(settings)))
    new McpExtension[Any](id, settings, None, clientRequired = false, Vector.empty)

  /** Check an extension identifier: `vendor-prefix/name`, with the rules of `_meta` keys and a
    * mandatory prefix. The prefix is dot-separated labels, each starting with a letter, ending with
    * a letter or digit, with letters, digits and hyphens between; the name starts and ends with a
    * letter or digit, with letters, digits, `-`, `_` and `.` between. `Left` says what is wrong.
    */
  def validateId(id: String): Either[String, Unit] = ExtensionSupport.validateId(id)

  private def validateSettings(settings: Json.Obj): Either[String, Unit] =
    Either.cond(
      !settings.fields.exists(_._1 == "revision"),
      (),
      "extension settings must not contain `revision`: state it with withRevision"
    )

  private def validateRevision(revision: String): Either[String, Unit] =
    Either.cond(revision.nonEmpty, (), "an extension revision must not be empty")

  private def requireValid(check: Either[String, Unit]): Unit =
    check match
      case Left(reason) => throw new IllegalArgumentException(reason)
      case Right(()) => ()
