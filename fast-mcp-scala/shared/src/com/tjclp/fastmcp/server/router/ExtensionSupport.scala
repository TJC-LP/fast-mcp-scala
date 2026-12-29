package com.tjclp.fastmcp.server.router

import zio.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.{McpApps, McpEvents, Tasks}
import com.tjclp.fastmcp.core.wire.{ClientCapabilities, ServerCapabilities, Skills}
import com.tjclp.fastmcp.jsonrpc.{JsonFields, McpError}
import com.tjclp.fastmcp.server.{HandlerFailure, McpContext, McpExtension}

/** What every extension shares, the built-in ones (Tasks, Skills, Apps, Events) and the registered
  * ones ([[com.tjclp.fastmcp.server.McpExtension]]): the declaration under
  * `capabilities.extensions`, the "did the client declare it" check, the `-32021` refusal, and the
  * checks a registration must pass.
  */
private[fastmcp] object ExtensionSupport:

  /** Identifiers the library declares itself; a registered extension cannot take them. */
  val BuiltinIds: Set[String] =
    Set(Tasks.ExtensionId, Skills.ExtensionId, McpApps.ExtensionId, McpEvents.ExtensionId)

  /** Every request method the library can serve, whether or not this server registers it: a
    * built-in is wired only when its content exists (`tools/list` appears with the first tool), and
    * capabilities are derived from the wired names, so an extension must never own one.
    */
  val BuiltinMethods: Set[String] = Set(
    Methods.ServerDiscover,
    Methods.Initialize,
    Methods.Ping,
    Methods.ToolsList,
    Methods.ToolsCall,
    Methods.ResourcesList,
    Methods.ResourcesRead,
    Methods.ResourcesTemplatesList,
    Methods.ResourcesSubscribe,
    Methods.ResourcesUnsubscribe,
    Methods.PromptsList,
    Methods.PromptsGet,
    Methods.CompletionComplete,
    Methods.LoggingSetLevel,
    Methods.SubscriptionsListen,
    Methods.SkillsList,
    Methods.SkillsGet,
    Methods.ResourcesDirectoryRead,
    Tasks.MethodTasksGet,
    Tasks.MethodTasksUpdate,
    Tasks.MethodTasksList,
    Tasks.MethodTasksCancel,
    Tasks.MethodTasksResult
  ) ++ EventRegistry.Methods

  // ---- identifiers and method names (character scans: no regex on Scala Native / Scala.js) ----

  private def isLetter(c: Char): Boolean = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
  private def isDigit(c: Char): Boolean = c >= '0' && c <= '9'
  private def isAlphanumeric(c: Char): Boolean = isLetter(c) || isDigit(c)

  private def validLabel(label: String): Boolean =
    label.nonEmpty && isLetter(label.charAt(0)) && isAlphanumeric(label.charAt(label.length - 1)) &&
      label.forall(c => isAlphanumeric(c) || c == '-')

  private def validName(name: String): Boolean =
    name.nonEmpty && isAlphanumeric(name.charAt(0)) &&
      isAlphanumeric(name.charAt(name.length - 1)) &&
      name.forall(c => isAlphanumeric(c) || c == '-' || c == '_' || c == '.')

  /** `prefix` cut at every dot, empty labels kept. */
  private def labels(prefix: String): List[String] =
    val dot = prefix.indexOf('.')
    if dot < 0 then List(prefix)
    else prefix.substring(0, dot) :: labels(prefix.substring(dot + 1))

  def validateId(id: String): Either[String, Unit] =
    val slash = id.indexOf('/')
    if slash <= 0 then
      Left(s"extension identifier '$id' must be vendor-prefix/name (for example com.example/echo)")
    else
      val prefix = id.substring(0, slash)
      val name = id.substring(slash + 1)
      if !labels(prefix).forall(validLabel) then
        Left(
          s"extension identifier '$id': the prefix must be dot-separated labels that start with " +
            "a letter, end with a letter or digit and contain only letters, digits and hyphens"
        )
      else if !validName(name) then
        Left(
          s"extension identifier '$id': the name must start and end with a letter or digit and " +
            "contain only letters, digits, '-', '_' and '.'"
        )
      else Right(())

  /** A method name travels in the `Mcp-Method` HTTP header, so it is visible ASCII. */
  def validateMethodName(name: String): Either[String, Unit] =
    if name.isEmpty then Left("an extension method name must not be empty")
    else if !name.forall(c => c > ' ' && c < 127) then
      Left(s"extension method '$name' must be visible ASCII without spaces")
    else if name.startsWith("notifications/") || name.startsWith("rpc.") then
      Left(s"extension method '$name' is in a reserved namespace (notifications/, rpc.)")
    else Right(())

  /** Why `extension` cannot join `registered`, if it cannot. */
  def registrationProblem(
      registered: Iterable[McpExtension[?]],
      extension: McpExtension[?]
  ): Option[String] =
    val id = extension.id
    if BuiltinIds.contains(id) then
      Some(s"extension '$id' is built into fast-mcp-scala and cannot be registered")
    else if registered.exists(_.id == id) then Some(s"extension '$id' is already registered")
    else
      extension.methodNames.iterator
        .map { method =>
          if BuiltinMethods.contains(method) then
            Some(s"extension '$id': method '$method' is a built-in MCP method")
          else
            registered
              .find(_.methodNames.contains(method))
              .map(other => s"extension '$id': method '$method' belongs to extension '${other.id}'")
        }
        .collectFirst { case Some(problem) => problem }

  // ---- declarations ----

  /** `capabilities` with `id -> settings` added to its extension map. */
  def declare(capabilities: ServerCapabilities, id: String, settings: Json): ServerCapabilities =
    capabilities.copy(extensions =
      Some(capabilities.extensions.getOrElse(Map.empty[String, Json]) + (id -> settings))
    )

  /** The `capabilities.extensions` member for `declarations`: absent when there are none, never an
    * empty object.
    */
  def declarationMap(declarations: List[(String, Json)]): Option[Map[String, Json]] =
    if declarations.isEmpty then None else Some(declarations.toMap)

  /** The declarations of registered extensions, in registration order. */
  def declarations(extensions: Iterable[McpExtension[?]]): List[(String, Json)] =
    extensions.iterator.map(e => e.id -> (e.declaration: Json)).toList

  // ---- the client's side ----

  /** The settings a client declared for `id`, as it sent them. */
  def clientSettings(capabilities: Option[ClientCapabilities], id: String): Option[Json] =
    capabilities.flatMap(_.extensions).flatMap(_.get(id))

  /** Whether the client declared `id` at all, whatever it put there (the Tasks rule). */
  def declared(capabilities: ClientCapabilities, id: String): Boolean =
    capabilities.extensions.exists(_.contains(id))

  /** Whether the client declared `id` at the revision the server implements (SEP-3392): both sides
    * state the same `revision` string, or neither states one.
    */
  def enabled(
      capabilities: Option[ClientCapabilities],
      id: String,
      revision: Option[String]
  ): Boolean =
    clientSettings(capabilities, id).exists { settings =>
      JsonFields.get(settings, "revision") match
        case None => revision.isEmpty
        case Some(Json.Str(value)) => revision.contains(value)
        case Some(_) => false
    }

  /** `-32021` naming an extension: `data.requiredCapabilities.extensions[id]`, the shape SEP-2663
    * ("Capability Negotiation") shows for Tasks.
    */
  def missingClientExtension(id: String, settings: Json = Json.Obj()): McpError =
    McpError.missingRequiredClientCapability(
      Json.Obj("extensions" -> Json.Obj(id -> settings))
    )

  // ---- request handlers ----

  /** The router entries of the registered extensions. A method a built-in owns is left out, so a
    * list that skipped [[registrationProblem]] still cannot shadow one.
    */
  def requestHandlers[R](extensions: Iterable[McpExtension[R]]): Map[String, RequestHandler[R]] =
    requestHandlers(extensions, None)

  /** [[requestHandlers]] whose handlers can publish change notifications through their
    * `McpContext`.
    */
  def requestHandlers[R](
      extensions: Iterable[McpExtension[R]],
      changeHub: Option[ChangeHub]
  ): Map[String, RequestHandler[R]] =
    extensions.iterator.flatMap { extension =>
      extension.handlers.iterator.collect {
        case (name, handler) if !BuiltinMethods.contains(name) =>
          name -> requestHandler(extension, handler, changeHub)
      }
    }.toMap

  private def requestHandler[R](
      extension: McpExtension[R],
      handler: McpExtension.Handler[R],
      changeHub: Option[ChangeHub]
  ): RequestHandler[R] =
    // What the client must send: the identifier, with the revision when the server has one.
    val required: Json = extension.revision match
      case None => Json.Obj()
      case Some(value) => Json.Obj("revision" -> Json.Str(value))
    (session, params) =>
      for
        modern <- session.currentRequestContext
        // The gate comes before anything is decoded, so the answer does not depend on the params.
        // Legacy sessions (no request context) are not gated, as for Tasks.
        _ <- ZIO
          .fail(missingClientExtension(extension.id, required))
          .when(
            extension.clientRequired && modern.exists(context =>
              !enabled(Some(context.clientCapabilities), extension.id, extension.revision)
            )
          )
        context <- contextFor(session, params, changeHub)
        result <- HandlerFailure.forReply(s"A method of extension '${extension.id}'")(
          handler(params, context)
        )
      yield result

  /** The [[McpContext]] an extension's handler gets for the current request, on either path. */
  def contextFor(session: Session, params: Json, changeHub: Option[ChangeHub]): UIO[McpContext] =
    for
      modern <- session.currentRequestContext
      legacyInfo <- session.clientInfo
      legacyCapabilities <- session.clientCapabilities
      headers <- RequestHeaders.current
      legacyMeta =
        if modern.isDefined then None
        else JsonFields.get(params, "_meta").collect { case Json.Obj(fields) => fields.toMap }
    yield McpContext.forRequest(
      session,
      modern.flatMap(_.clientInfo).orElse(legacyInfo),
      modern.map(_.clientCapabilities).orElse(legacyCapabilities),
      modern.map(_.meta).orElse(legacyMeta),
      modern.flatMap(_.requestState),
      headers,
      changeHub
    )
