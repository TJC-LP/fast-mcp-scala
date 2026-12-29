package com.tjclp.fastmcp.jsonrpc

import zio.json.ast.Json

import com.tjclp.fastmcp.core.ErrorCodes

/** A protocol-level error that crosses the wire as a JSON-RPC error response.
  *
  * Replaces the Java SDK's `McpError` and subsumes the deleted `ErrorMapper`: it is both a
  * `Throwable` (so handlers can `ZIO.fail` it) and directly renderable to a [[JsonRpcErrorObject]].
  * Tool-level failures do NOT use this — those are reported in-band via `CallToolResult.isError` so
  * the model can self-correct. `McpError` is for "couldn't find the tool / unknown method /
  * malformed params" conditions.
  */
final case class McpError(
    code: Int,
    message: String,
    data: Option[Json] = None
) extends RuntimeException(message):

  def toErrorObject: JsonRpcErrorObject = JsonRpcErrorObject(code, message, data)

/** Domain errors that know their own JSON-RPC representation. [[McpError.fromThrowable]] maps any
  * carrier via `toMcpError`, so error types can live next to their producers (managers) without
  * this layer depending on their packages. Wire codes stay centralized in [[ErrorCodes]].
  */
trait McpErrorCarrier:
  def toMcpError: McpError

/** A failure the library raises about the arguments of a call. Its message is for the caller. */
private[fastmcp] trait ArgumentError extends Throwable

private[fastmcp] object ArgumentError:
  final class Undecodable(message: String) extends RuntimeException(message) with ArgumentError
  final class Rejected(message: String) extends IllegalArgumentException(message) with ArgumentError

object McpError:

  // Never crosses the wire. It tunnels an MRTR interim result through user handler error channels
  // until the request dispatcher can turn it back into a successful `input_required` result.
  private val InputRequiredSentinel: Int = Int.MinValue

  // Never crosses the wire either. It ends the attempt of a tool whose handler called
  // `McpContext.continueAsTask` on the creating request, so that the task middleware can create the
  // task and run the handler again inside it (server/router/TaskRouting.scala).
  private val TaskHandoffSentinel: Int = Int.MinValue + 1

  def parseError(message: String): McpError = McpError(ErrorCodes.ParseError, message)
  def invalidRequest(message: String): McpError = McpError(ErrorCodes.InvalidRequest, message)

  def methodNotFound(method: String): McpError =
    McpError(ErrorCodes.MethodNotFound, s"Method not found: $method")
  def invalidParams(message: String): McpError = McpError(ErrorCodes.InvalidParams, message)
  def internalError(message: String): McpError = McpError(ErrorCodes.InternalError, message)

  def resourceNotFound(uri: String): McpError =
    McpError(
      ErrorCodes.InvalidParams,
      s"Resource not found: $uri",
      Some(Json.Obj("uri" -> Json.Str(uri)))
    )

  /** Pre-2026 revisions reserved -32002 for resource misses; the legacy adapter re-codes
    * [[resourceNotFound]] to this at the router seam (`Builtins.resourcesRead`).
    */
  def legacyResourceNotFound(uri: String): McpError =
    McpError(
      ErrorCodes.LegacyResourceNotFound,
      s"Resource not found: $uri",
      Some(Json.Obj("uri" -> Json.Str(uri)))
    )

  /** `-32023`: something the request refers to does not exist. `kind` names what ("event"). */
  def notFound(message: String, kind: Option[String] = None): McpError =
    McpError(ErrorCodes.NotFound, message, kind.map(k => Json.Obj("kind" -> Json.Str(k))))

  /** `-32024`: the caller may not do this, or its access was revoked. An event source fails with it
    * to refuse a subscription, or to end one on a later poll.
    */
  def forbidden(message: String): McpError = McpError(ErrorCodes.Forbidden, message)

  /** `-32027`: a callback endpoint could not be reached or did not confirm that it wants to be
    * called; `reason` is one of the fixed categories of the Events extension.
    */
  private[fastmcp] def callbackEndpoint(message: String, reason: String): McpError =
    McpError(
      ErrorCodes.CallbackEndpointError,
      message,
      Some(Json.Obj("reason" -> Json.Str(reason)))
    )

  /** `-32025`: a limit or quota of the server was reached; `limit` names it. */
  def resourceExhausted(message: String, limit: String, max: Option[Long] = None): McpError =
    McpError(
      ErrorCodes.ResourceExhausted,
      message,
      Some(
        Json.Obj(
          zio.Chunk[(String, Json)]("limit" -> Json.Str(limit)) ++
            max.map(m => "max" -> Json.Num(java.math.BigDecimal.valueOf(m)))
        )
      )
    )

  /** `-32026`: the request is well formed and asks for something that is not supported here;
    * `feature` names it.
    */
  def unsupported(message: String, feature: String, value: Option[Json] = None): McpError =
    McpError(
      ErrorCodes.Unsupported,
      message,
      Some(
        Json.Obj(
          zio.Chunk[(String, Json)]("feature" -> Json.Str(feature)) ++ value.map("value" -> _)
        )
      )
    )

  def headerMismatch(message: String): McpError =
    McpError(ErrorCodes.HeaderMismatch, message)

  def unsupportedProtocolVersion(requested: String, supported: List[String]): McpError =
    McpError(
      ErrorCodes.UnsupportedProtocolVersion,
      s"Unsupported protocol version: $requested",
      Some(
        Json.Obj(
          "supported" -> Json.Arr(supported.map(Json.Str(_))*),
          "requested" -> Json.Str(requested)
        )
      )
    )

  def missingRequiredClientCapability(requiredCapabilities: Json): McpError =
    McpError(
      ErrorCodes.MissingRequiredClientCapability,
      "The request requires a client capability that was not declared",
      Some(Json.Obj("requiredCapabilities" -> requiredCapabilities))
    )

  private[fastmcp] def inputRequired(
      key: String,
      request: Json,
      requestState: Option[String] = None
  ): McpError =
    inputRequired(List(key -> request), requestState)

  /** Multi-entry variant: one `input_required` result carrying several pending requests at once
    * (SEP-2322 allows a server to batch its questions in a single round trip).
    */
  private[fastmcp] def inputRequired(
      requests: List[(String, Json)],
      requestState: Option[String]
  ): McpError =
    val fields = List(
      "resultType" -> Json.Str("input_required"),
      "inputRequests" -> Json.Obj(requests*)
    ) ++ requestState.map(value => "requestState" -> Json.Str(value)).toList
    McpError(
      InputRequiredSentinel,
      "Additional client input is required",
      Some(Json.Obj(fields*))
    )

  private[fastmcp] def inputRequiredResult(error: Throwable): Option[Json] =
    error match
      case e: McpError if e.code == InputRequiredSentinel => e.data
      case _ => None

  private[fastmcp] def taskHandoff: McpError =
    McpError(TaskHandoffSentinel, "The tool continues as a task")

  private[fastmcp] def isTaskHandoff(error: Throwable): Boolean =
    error match
      case e: McpError => e.code == TaskHandoffSentinel
      case _ => false

  /** Map a handler's failure to the error the client is sent. An `McpError`, a [[McpErrorCarrier]]
    * and the library's own argument errors say what they say. Of any other exception only the code
    * is derived; the text is fixed, because an exception's message was not written for the client
    * (paths, host names, statements). `server.HandlerFailure` logs what is left out here.
    */
  def fromThrowable(err: Throwable): McpError =
    val message = Option.when(isForClient(err))(err.getMessage)
    err match
      case e: McpError => e
      case c: McpErrorCarrier => c.toMcpError
      case _: java.util.concurrent.TimeoutException =>
        McpError.internalError("Operation timed out")
      case _: IllegalArgumentException =>
        McpError.invalidParams(message.fold("Invalid argument")(m => s"Invalid argument: $m"))
      // Missing request data (e.g. a required argument key absent on the annotation path) is a
      // request problem (-32602), not a server fault.
      case _: NoSuchElementException =>
        McpError.invalidParams(message.getOrElse("Invalid params"))
      case _ =>
        McpError.internalError(message.getOrElse("Internal error"))

  /** Whether `err` was raised for the client to read: by an author who chose an error with a wire
    * form, or by the library about the arguments of the call.
    */
  private[fastmcp] def isForClient(err: Throwable): Boolean =
    err match
      case _: McpError | _: McpErrorCarrier => true
      case _ => isArgumentError(err)

  private[fastmcp] def isArgumentError(err: Throwable): Boolean =
    err match
      case _: ArgumentError => true
      // Thrown by the code the annotation macros expand, in jars of any 1.x release too.
      case e: NoSuchElementException =>
        Option(e.getMessage).exists(_.startsWith("Missing required argument '"))
      case _ => false
