package com.tjclp.fastmcp.server.router

import scala.annotation.tailrec

import zio.json.ast.Json

import com.tjclp.fastmcp.core.McpEvents
import com.tjclp.fastmcp.jsonrpc.{JsonRpcMessage, McpError}
import com.tjclp.fastmcp.server.{LimitSettings, McpServerSettings}

/** The budget for what a durable legacy session keeps from its client's `initialize`.
  *
  * A stored session holds the decoded `clientInfo` and `capabilities` for as long as it lives
  * ([[Session.setClientInfo]]), and both have open members (`icons`, `experimental`, `extensions`,
  * the per-capability objects). Their size is therefore bounded here, by
  * `LimitSettings.maxRetainedValues` and `maxRetainedChars`, which do not depend on
  * `maxRequestBodyBytes` or the frame limits: an `initialize` over the budget is refused with
  * `-32602` before anything is retained.
  *
  * The two `params` members are weighed as they arrive, before decoding. What is decoded from them
  * is a subset of what they hold (unknown members are dropped), so the weight is an upper bound on
  * what the session keeps:
  *   - '''values''': every JSON value in the two members — each object, array, string, number,
  *     boolean and null, the two members themselves included;
  *   - '''characters''': member names, string values and number digits, in UTF-16 code units.
  *
  * A typical `initialize` weighs a few dozen values and a few hundred characters.
  *
  * The same budget holds for what an open stream keeps: a `subscriptions/listen` or `events/stream`
  * request stays reachable, params and `_meta` included, until the client leaves
  * ([[listenOverBudget]], [[streamOverBudget]], [[streamFrameTooLong]]).
  */
private[fastmcp] object ClientRetention:

  private val Retained: Set[String] = Set("clientInfo", "capabilities")

  /** `None` when the `initialize` params are within the budget, else what to tell the client. A
    * member that appears twice is weighed twice: whichever one the decoder keeps is covered.
    */
  def overBudget(params: Json, limits: LimitSettings): Option[String] =
    params match
      case Json.Obj(fields) =>
        val members = fields.iterator.collect { case (name, value) if Retained(name) => value }
        val maxValues = limits.maxRetainedValues
        val maxChars = limits.maxRetainedChars
        val (values, chars) = weigh(members :: Nil, 0, 0L, maxValues, maxChars)
        if values > maxValues then
          Some(s"clientInfo and capabilities together hold more than $maxValues JSON values")
        else if chars > maxChars then
          Some(
            s"clientInfo and capabilities together hold more than $maxChars characters of names, strings and numbers"
          )
        else None
      case _ => None

  /** `None` when the params of an `events/stream` request are within the budget. */
  def streamOverBudget(params: Json, limits: LimitSettings): Option[String] =
    refusal("params", List(params), limits.maxRetainedValues, limits.maxRetainedChars)

  /** `None` when the params of a `subscriptions/listen` request are within the budget. The filter
    * is weighed apart, against what the server can acknowledge of it plus the budget: entries
    * beyond the acknowledged ones are still left out of the acknowledgement, not refused, until the
    * filter is that much larger.
    */
  def listenOverBudget(
      params: Json,
      limits: LimitSettings,
      maxSubscribedChars: Int
  ): Option[String] =
    params match
      case Json.Obj(fields) =>
        val (filter, rest) = fields.partition(_._1 == "notifications")
        refusal(
          "params without `notifications`",
          List(Json.Obj(rest)),
          limits.maxRetainedValues,
          limits.maxRetainedChars
        )
          .orElse(
            refusal(
              "`notifications`",
              filter.map(_._2),
              // URIs and task ids: two lists.
              saturated(2L * limits.maxSubscriptionsPerSession + limits.maxRetainedValues),
              saturated(maxSubscribedChars.toLong + limits.maxRetainedChars)
            )
          )
      case _ => None

  /** The refusal of a stream request whose raw body is much longer than params within the budget
    * can be: an HTTP backend may hold the body it received for as long as it writes the reply
    * (zio-http does), padding included.
    */
  def streamFrameTooLong(
      request: JsonRpcMessage.Request,
      frameChars: Int,
      settings: McpServerSettings
  ): Option[McpError] =
    val max = 2 * (settings.changeNotifications.maxSubscribedChars.toLong +
      2L * settings.limits.maxRetainedChars)
    request.method match
      case Methods.SubscriptionsListen | McpEvents.MethodStream if frameChars > max =>
        Some(
          McpError.invalidParams(s"${request.method}: the request is longer than $max characters")
        )
      case _ => None

  private def refusal(
      what: String,
      parts: Iterable[Json],
      maxValues: Int,
      maxChars: Int
  ): Option[String] =
    val (values, chars) = weigh(parts.iterator :: Nil, 0, 0L, maxValues, maxChars)
    if values > maxValues then Some(s"$what: more than $maxValues JSON values")
    else if chars > maxChars then
      Some(s"$what: more than $maxChars characters of names, strings and numbers")
    else None

  private def saturated(bound: Long): Int = math.min(bound, Int.MaxValue.toLong).toInt

  /** Weigh the pending values, stopping at the first step past either bound — a frame-sized member
    * costs a few hundred steps, not a walk of the whole frame. Depth is bounded by the frame's
    * `limits.maxDepth`; the explicit stack keeps the walk independent of it anyway.
    */
  @tailrec
  private def weigh(
      pending: List[Iterator[Json]],
      values: Int,
      chars: Long,
      maxValues: Int,
      maxChars: Int
  ): (Int, Long) =
    if values > maxValues || chars > maxChars then (values, chars)
    else
      pending match
        case Nil => (values, chars)
        case current :: rest =>
          if !current.hasNext then weigh(rest, values, chars, maxValues, maxChars)
          else
            current.next() match
              case Json.Obj(fields) =>
                val names = fields.foldLeft(0L)((sum, field) => sum + field._1.length)
                weigh(
                  fields.iterator.map(_._2) :: pending,
                  values + 1,
                  chars + names,
                  maxValues,
                  maxChars
                )
              case Json.Arr(elements) =>
                weigh(elements.iterator :: pending, values + 1, chars, maxValues, maxChars)
              case Json.Str(text) =>
                weigh(pending, values + 1, chars + text.length, maxValues, maxChars)
              case Json.Num(number) =>
                weigh(pending, values + 1, chars + digits(number), maxValues, maxChars)
              case _ => weigh(pending, values + 1, chars, maxValues, maxChars)

  /** The decimal digits a number keeps, from the bit length of its unscaled value (about 3.3 bits a
    * digit, rounded up to one digit per 3 bits). Constant time: no digit string is rendered and no
    * power of ten is computed, however long the number is.
    */
  private def digits(number: java.math.BigDecimal): Long =
    1L + number.unscaledValue.bitLength / 3
