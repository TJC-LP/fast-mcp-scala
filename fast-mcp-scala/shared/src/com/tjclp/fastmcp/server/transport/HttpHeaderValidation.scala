package com.tjclp.fastmcp.server.transport

import java.nio.charset.StandardCharsets
import java.util.Base64

import scala.util.Try

import zio.json.ast.Json

import com.tjclp.fastmcp.jsonrpc.{JsonFields, JsonRpcMessage, McpError}
import com.tjclp.fastmcp.server.router.EventRegistry

/** 2026-07-28 Streamable HTTP header/body consistency checks. Header lookup is supplied by the
  * platform backend so the security-sensitive comparison logic is identical on JVM and Bun.
  */
private[fastmcp] object HttpHeaderValidation:
  private val EncodedPrefix = "=?base64?"
  private val EncodedSuffix = "?="
  private val MaxSafeInteger = BigDecimal("9007199254740991")

  /** Canonical spelling of the version header, as [[repeatedHeader]] reports it. */
  val ProtocolVersionHeader = "MCP-Protocol-Version"

  private val ParamPrefix = "mcp-param-"

  /** The routing header that occurs more than once among `names` — every header name of one request
    * as received (any case, one entry per field line) — or `None`. The routing headers are the ones
    * the header/body checks read: `MCP-Protocol-Version`, `Mcp-Method`, `Mcp-Name` and every
    * `Mcp-Param-*`.
    *
    * Each of them carries exactly one value, so a second occurrence is never legitimate; and the
    * lookup the checks use returns one occurrence only, so a second one would go unread while an
    * intermediary may have acted on it. The request is refused whatever the values and their order.
    * A repeated `MCP-Protocol-Version` is reported first: it decides which protocol revision's
    * rules apply at all.
    *
    * One pass, and no allocation for a request that carries at most one `Mcp-Param-*` header.
    */
  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  def repeatedHeader(names: Iterator[String]): Option[String] =
    var versions = 0
    var methods = 0
    var nameHeaders = 0
    var firstParam = ""
    var moreParams: Option[scala.collection.mutable.HashSet[String]] = None
    var repeatedParam = ""
    while names.hasNext do
      val name = names.next()
      val length = name.length
      if length == 20 && name.equalsIgnoreCase("mcp-protocol-version") then versions += 1
      else if length == 10 && name.equalsIgnoreCase("mcp-method") then methods += 1
      else if length == 8 && name.equalsIgnoreCase("mcp-name") then nameHeaders += 1
      else if length >= ParamPrefix.length &&
        name.regionMatches(true, 0, ParamPrefix, 0, ParamPrefix.length)
      then
        val key = asciiLower(name)
        if firstParam.isEmpty then firstParam = key
        else if key == firstParam then repeatedParam = key
        else
          val seen = moreParams.getOrElse {
            val created = scala.collection.mutable.HashSet.empty[String]
            moreParams = Some(created)
            created
          }
          if !seen.add(key) then repeatedParam = key
    if versions > 1 then Some(ProtocolVersionHeader)
    else if methods > 1 then Some("Mcp-Method")
    else if nameHeaders > 1 then Some("Mcp-Name")
    else if repeatedParam.nonEmpty then
      Some("Mcp-Param-" + repeatedParam.substring(ParamPrefix.length))
    else None

  /** The header-mismatch error (`-32020`) for a routing header that was sent more than once. */
  def repeatedHeaderError(name: String): McpError =
    McpError.headerMismatch(s"Header mismatch: $name must not be sent more than once")

  /** ASCII-only lower-casing: header names are ASCII, and a locale-sensitive fold could make two
    * spellings of one name compare different.
    */
  private def asciiLower(s: String): String =
    if s.forall(c => c < 'A' || c > 'Z') then s
    else s.map(c => if c >= 'A' && c <= 'Z' then (c + 32).toChar else c)

  def validate(
      request: JsonRpcMessage.Request,
      header: String => Option[String],
      toolInputSchemas: Map[String, Json]
  ): Either[McpError, Unit] =
    validateWith(request, header, toolInputSchemas.get)

  /** [[validate]] with the tool schemas as a lookup, for a server whose tools change while it runs.
    * `eventInputSchemas` are those of the Events extension: its requests name an event type and
    * carry `arguments` the way `tools/call` names a tool, and the same rules apply to them.
    */
  private[fastmcp] def validateWith(
      request: JsonRpcMessage.Request,
      header: String => Option[String],
      toolInputSchemas: String => Option[Json],
      eventInputSchemas: String => Option[Json] = _ => None
  ): Either[McpError, Unit] =
    for
      _ <- matchRequired(header("mcp-method"), request.method, "Mcp-Method", decode = false)
      _ <- validateName(request, header)
      _ <-
        if request.method == "tools/call" then
          validateParamHeaders(request, header, toolInputSchemas)
        else if EventRegistry.isNamedMethod(request.method) then
          validateParamHeaders(request, header, eventInputSchemas)
        else Right(())
    yield ()

  /** The check of a POST on the legacy adapter. Those revisions have no routing headers, so none is
    * required; but an intermediary may have acted on one that is present, so each must agree with
    * the body: `Mcp-Method` with the method, `Mcp-Name` with what the body names (nothing, for most
    * methods and for a client response), and an `Mcp-Param-*` the called tool declares with the
    * argument it mirrors.
    */
  private[fastmcp] def validateLegacy(
      message: JsonRpcMessage,
      header: String => Option[String],
      toolInputSchemas: String => Option[Json]
  ): Either[McpError, Unit] =
    def agrees(name: String, expected: Option[String], decode: Boolean): Either[McpError, Unit] =
      header(name.toLowerCase) match
        case None => Right(())
        case sent =>
          expected.fold(
            Left(McpError.headerMismatch(s"Header mismatch: $name does not match request body"))
          )(matchRequired(sent, _, name, decode))
    def check(method: Option[String], named: Option[String]): Either[McpError, Unit] =
      agrees("Mcp-Method", method, decode = false)
        .flatMap(_ => agrees("Mcp-Name", named, decode = true))
    message match
      case request @ JsonRpcMessage.Request(_, method, params) =>
        val field =
          if isTaskMethod(method) || method == "tasks/result" then "taskId" else nameField(method)
        val named = params
          .flatMap(JsonFields.get(_, field))
          .collect { case Json.Str(value) if field.nonEmpty => value }
        check(Some(method), named).flatMap { _ =>
          if method == "tools/call" then
            validateParamHeaders(request, header, toolInputSchemas, onlyPresent = true)
          else Right(())
        }
      case JsonRpcMessage.Notification(method, _) => check(Some(method), None)
      case _: JsonRpcMessage.Success | _: JsonRpcMessage.Failure => check(None, None)
      // Refused by the router whatever its headers say.
      case _: JsonRpcMessage.Invalid => Right(())

  /** Validate the standard method header for a JSON-RPC notification. Notifications do not carry
    * the per-request metadata object, but modern HTTP POSTs still require `Mcp-Method`.
    */
  def validateMethod(
      method: String,
      header: String => Option[String]
  ): Either[McpError, Unit] =
    matchRequired(header("mcp-method"), method, "Mcp-Method", decode = false)

  private def validateName(
      request: JsonRpcMessage.Request,
      header: String => Option[String]
  ): Either[McpError, Unit] =
    val sourceField = nameField(request.method)
    if isTaskMethod(request.method) then validateTaskName(request, header)
    else if sourceField.isEmpty then Right(())
    else
      val expected = request.params
        .flatMap(JsonFields.get(_, sourceField))
        .collect { case Json.Str(value) => value }
      expected match
        case None =>
          Left(McpError.headerMismatch(s"Header mismatch: body is missing `$sourceField`"))
        case Some(value) => matchRequired(header("mcp-name"), value, "Mcp-Name", decode = true)

  /** The parameter `Mcp-Name` repeats, or `""` for a method without one. */
  private def nameField(method: String): String =
    method match
      case "tools/call" | "prompts/get" => "name"
      case "resources/read" => "uri"
      case named if EventRegistry.isNamedMethod(named) => "name"
      case _ => ""

  private def isTaskMethod(method: String): Boolean =
    method == "tasks/get" || method == "tasks/update" || method == "tasks/cancel"

  /** Tasks extension (SEP-2663, "Streamable HTTP: Routing Headers"): on `tasks/get`, `tasks/update`
    * and `tasks/cancel` the client sets `Mcp-Name` to `params.taskId`, so an intermediary can route
    * the request to the instance that holds the task. It is checked like the other `Mcp-Name`
    * sources: required, and equal to the body value. A request whose body has no string `taskId` is
    * left to the method's own handler, which refuses it with `-32602`.
    */
  private def validateTaskName(
      request: JsonRpcMessage.Request,
      header: String => Option[String]
  ): Either[McpError, Unit] =
    request.params
      .flatMap(JsonFields.get(_, "taskId"))
      .collect { case Json.Str(value) => value } match
      case None => Right(())
      case Some(taskId) => matchRequired(header("mcp-name"), taskId, "Mcp-Name", decode = true)

  /** What is wrong with a schema's `x-mcp-header` annotations, if anything. */
  def annotationProblem(schema: Json): Option[String] =
    collectHeaderProperties(schema).left.toOption.map(_.message)

  /** `onlyPresent` judges the headers that were sent and requires none; a tool whose annotations
    * are invalid then declares no header at all.
    */
  private def validateParamHeaders(
      request: JsonRpcMessage.Request,
      header: String => Option[String],
      schemas: String => Option[Json],
      onlyPresent: Boolean = false
  ): Either[McpError, Unit] =
    val name = request.params
      .flatMap(JsonFields.get(_, "name"))
      .collect { case Json.Str(value) => value }
    val args = request.params
      .flatMap(JsonFields.get(_, "arguments"))
      .collect { case Json.Obj(fields) => Json.Obj(fields*) }
    name.flatMap(schemas) match
      case None => Right(()) // an unknown tool or event is classified by its handler
      case Some(schema) =>
        val declared = collectHeaderProperties(schema)
        val judged =
          if onlyPresent then
            Right(declared.getOrElse(Nil).filter(p => header(s"mcp-param-${p.name}").nonEmpty))
          else declared
        judged.flatMap { annotations =>
          annotations.foldLeft[Either[McpError, Unit]](Right(())) { case (acc, annotation) =>
            acc.flatMap(_ => validateToolHeader(annotation, args, header))
          }
        }

  private final case class HeaderProperty(name: String, path: List[String], kind: String)

  private def collectHeaderProperties(schema: Json): Either[McpError, List[HeaderProperty]] =
    def loop(node: Json, path: List[String]): Either[McpError, List[HeaderProperty]] =
      node match
        case Json.Obj(fields) =>
          val values = fields.toMap
          val current = values.get("x-mcp-header") match
            case None => Right(Nil)
            case Some(Json.Str(name)) if name.nonEmpty && isToken(name) =>
              values.get("type") match
                case Some(Json.Str(kind @ ("string" | "integer" | "boolean"))) =>
                  Right(List(HeaderProperty(name, path, kind)))
                case _ => Left(McpError.headerMismatch("Invalid x-mcp-header parameter type"))
            case _ => Left(McpError.headerMismatch("Invalid x-mcp-header annotation"))
          val nested = values.get("properties") match
            case Some(Json.Obj(properties)) =>
              properties.toList.foldLeft[Either[McpError, List[HeaderProperty]]](Right(Nil)) {
                case (acc, (propertyName, propertySchema)) =>
                  for
                    found <- acc
                    more <- loop(propertySchema, path :+ propertyName)
                  yield found ++ more
              }
            case _ => Right(Nil)
          for
            here <- current
            children <- nested
            all = here ++ children
            _ <-
              if all.map(_.name.toLowerCase).distinct.size == all.size then Right(())
              else Left(McpError.headerMismatch("Duplicate x-mcp-header annotation"))
          yield all
        case _ => Right(Nil)
    loop(schema, Nil)

  private def validateToolHeader(
      property: HeaderProperty,
      arguments: Option[Json],
      header: String => Option[String]
  ): Either[McpError, Unit] =
    val bodyValue = property.path
      .foldLeft(arguments) {
        case (Some(Json.Obj(fields)), segment) => fields.toMap.get(segment)
        case _ => None
      }
      .filter(_ != Json.Null)
    val headerValue = header(s"mcp-param-${property.name}")
    bodyValue match
      case None =>
        if headerValue.isEmpty then Right(())
        else
          Left(McpError.headerMismatch(s"Header mismatch: unexpected Mcp-Param-${property.name}"))
      case Some(value) =>
        for
          expected <- primitiveString(value, property.kind)
          _ <-
            if property.kind == "integer" then
              matchInteger(headerValue, expected, s"Mcp-Param-${property.name}")
            else
              matchRequired(
                headerValue,
                expected,
                s"Mcp-Param-${property.name}",
                decode = true
              )
        yield ()

  private def primitiveString(value: Json, kind: String): Either[McpError, String] =
    (kind, value) match
      case ("string", Json.Str(text)) => Right(text)
      case ("boolean", Json.Bool(value)) => Right(value.toString.toLowerCase)
      case ("integer", Json.Num(value)) =>
        val number = BigDecimal(value)
        if number.isWhole && number.abs <= MaxSafeInteger then Right(number.toBigInt.toString)
        else Left(McpError.headerMismatch("Header-backed integer is outside the safe range"))
      case _ =>
        Left(McpError.headerMismatch("Header-backed argument does not match its schema type"))

  private def matchRequired(
      actual: Option[String],
      expected: String,
      name: String,
      decode: Boolean
  ): Either[McpError, Unit] =
    actual match
      case None => Left(McpError.headerMismatch(s"Header mismatch: missing required $name header"))
      case Some(raw) =>
        val value = if decode then decodeHeaderValue(raw) else validatePlainValue(raw)
        value.flatMap { decoded =>
          if decoded == expected then Right(())
          else Left(McpError.headerMismatch(s"Header mismatch: $name does not match request body"))
        }

  /** The header holds the body's integer in one of two spellings: its canonical decimal digits
    * (what a client is to send), or those followed by `.0`, since the specification asks servers to
    * take `42.0` and `42` as equal. No other spelling of the number is accepted (`+42`, `042`,
    * `42.00`, `4.2e1`, digits of another script): an intermediary may read it differently.
    */
  private def matchInteger(
      actual: Option[String],
      expected: String,
      name: String
  ): Either[McpError, Unit] =
    actual match
      case None => Left(McpError.headerMismatch(s"Header mismatch: missing required $name header"))
      case Some(raw) =>
        decodeHeaderValue(raw).flatMap { decoded =>
          if decoded == expected || decoded == s"$expected.0" then Right(())
          else Left(McpError.headerMismatch(s"Header mismatch: $name does not match request body"))
        }

  private def decodeHeaderValue(value: String): Either[McpError, String] =
    if value.startsWith(EncodedPrefix) && value.endsWith(EncodedSuffix) then
      // `=?base64?=` (10 chars, prefix and suffix overlap on the `?`) and the empty-payload
      // `=?base64??=` (11 chars) are malformed sentinels, not plain values; the substring below
      // would throw StringIndexOutOfBounds for the first, so refuse before slicing.
      if value.length <= EncodedPrefix.length + EncodedSuffix.length then
        Left(McpError.headerMismatch("Malformed Base64 header sentinel"))
      else
        val payload = value.substring(EncodedPrefix.length, value.length - EncodedSuffix.length)
        Try(Base64.getDecoder.decode(payload)).toEither.left
          .map(_ => McpError.headerMismatch("Malformed Base64 header sentinel"))
          .flatMap { bytes =>
            val decoded = new String(bytes, StandardCharsets.UTF_8)
            // The JDK decoder accepts a payload whose `=` padding is missing and one whose unused
            // trailing bits are set. Only the canonical encoding of the bytes is a valid value
            // (SEP-2243 lists `=?base64?SGVsbG8?=` as "Invalid Base64 padding: MUST reject"), and
            // two spellings of one value must not both pass a check an intermediary also makes.
            if Base64.getEncoder.encodeToString(bytes) != payload then
              Left(McpError.headerMismatch("Malformed Base64 header sentinel"))
            else if java.util.Arrays.equals(bytes, decoded.getBytes(StandardCharsets.UTF_8)) then
              Right(decoded)
            else Left(McpError.headerMismatch("Base64 header value is not valid UTF-8"))
          }
    else validatePlainValue(value)

  private def validatePlainValue(value: String): Either[McpError, String] =
    val validChars = value.forall(ch => ch == '\t' || (ch >= ' ' && ch <= '~'))
    if !validChars || value != value.trim then
      Left(McpError.headerMismatch("Header contains an invalid plain-text value"))
    else Right(value)

  private def isToken(value: String): Boolean =
    val allowed = "!#$%&'*+-.^_`|~"
    value.forall(ch =>
      (ch >= 'a' && ch <= 'z') ||
        (ch >= 'A' && ch <= 'Z') ||
        (ch >= '0' && ch <= '9') ||
        allowed.contains(ch)
    )
