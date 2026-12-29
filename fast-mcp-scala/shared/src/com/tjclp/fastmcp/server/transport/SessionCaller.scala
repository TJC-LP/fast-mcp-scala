package com.tjclp.fastmcp
package server.transport

import zio.*

import com.tjclp.fastmcp.server.{McpContext, McpServerSettings}
import com.tjclp.fastmcp.server.router.{RequestHeaders, Session}

/** Who may use a stored legacy session (`McpServerSettings.sessionPrincipal`), shared by the
  * [[http.StreamableHttpHandler]] and Bun.
  */
private[fastmcp] enum SessionCaller:

  /** The server does not name callers: whoever holds a session id may use the session. */
  case Anyone

  /** The caller of this request. */
  case Named(name: String)

  /** The server names callers and could not name this one. */
  case Unknown

  def owns(session: Session): Boolean =
    this match
      case Anyone => true
      case Named(name) => session.principal.contains(name)
      case Unknown => false

  /** What a session opened by this caller keeps. */
  def principal: Option[String] =
    this match
      case Named(name) => Some(name)
      case _ => None

private[fastmcp] object SessionCaller:

  /** 403 for an `initialize` whose caller has no name. Later requests get the unknown-session 404.
    */
  val Refused: HttpRequestGuards.Rejection =
    HttpRequestGuards.Rejection(403, "The caller could not be identified")

  /** Name the caller of a request from its allow-listed headers. `header` is the gates' joined
    * lookup, as for `McpContext.header`. A failure or a defect of the author's function is logged
    * and leaves the caller unknown.
    */
  def identify(settings: McpServerSettings, header: String => Option[String]): UIO[SessionCaller] =
    settings.sessionPrincipal match
      case None => ZIO.succeed(Anyone)
      case Some(name) =>
        val allow = RequestHeaders.normalise(settings.contextHeaders)
        ZIO
          .suspend(name(McpContext.forHeaders(RequestHeaders.capture(allow, header))))
          .foldCauseZIO(
            cause =>
              ZIO
                .logWarningCause("sessionPrincipal failed; the request is refused", cause)
                .as(Unknown),
            named => ZIO.succeed(named.filter(_.nonEmpty).fold(Unknown)(Named(_)))
          )
