package com.tjclp.fastmcp
package core

import java.math.{BigDecimal as JBigDecimal, BigInteger}

import zio.json.ast.Json

/** What happens to a JSON number when a decoder turns it into a `Double` or a `Float`.
  *
  * Schemas are checked on the exact decimal a client wrote. A decoder that reads it as a binary
  * floating-point number rounds: `0.99999999999999999999` becomes `1.0`, `1e-400` becomes `0.0`,
  * `1e400` becomes `Infinity`. Which type a decoder picks is not visible in the JSON, so the
  * question is answered on the decoded value: a number that would not survive the conversion
  * ([[Loss.asDouble]] / [[Loss.asFloat]]) is looked for in what the decoder built. It was converted
  * when the value it would become is there and the number itself is not.
  *
  * Numbers and strings are counted, never put into a table, so the work is one walk over the
  * arguments and one over the decoded value, and it happens only when a request holds such a
  * number. Counting is what keeps one member from vouching for another: when `n` is sent twice and
  * one of them became a `BigDecimal`, the other one is still missing. The walk opens what decoders
  * build from JSON (case classes, tuples, `Option`, collections, `Json`); a class of its own that a
  * custom decoder builds around a `Double` is not opened.
  */
private[fastmcp] object FloatNarrowing:

  /** One way in which the conversion can change a number too much. */
  trait Loss:
    def asDouble(n: JBigDecimal): Boolean
    def asFloat(n: JBigDecimal): Boolean

    /** Whether `value` is what a number of [[asDouble]] turns into. */
    def isResult(value: Double): Boolean
    def isResult(value: Float): Boolean

  /** A number outside the range of the type: it becomes infinite, or zero without being zero. */
  object OutOfRange extends Loss:

    // `magnitude` first: it needs no expansion of a large exponent.
    def asDouble(n: JBigDecimal): Boolean =
      n.signum != 0 && (magnitude(n) > 310 || magnitude(n) < -330 || isResult(n.doubleValue))

    def asFloat(n: JBigDecimal): Boolean =
      n.signum != 0 && (magnitude(n) > 40 || magnitude(n) < -50 || isResult(n.floatValue))

    def isResult(value: Double): Boolean = value == 0.0 || value.isInfinite || value.isNaN
    def isResult(value: Float): Boolean = value == 0.0f || value.isInfinite || value.isNaN

  /** Whether `n` is far enough from both ends of the `Float` range that [[OutOfRange]] holds for
    * neither type. The answer for ordinary numbers, from the scale and the precision alone.
    */
  def isOrdinary(n: JBigDecimal): Boolean =
    val m = magnitude(n)
    (m <= 38 && m >= -43) || n.signum == 0

  /** `10^(magnitude - 1) <= |n| < 10^magnitude`. */
  private def magnitude(n: JBigDecimal): Long = n.precision.toLong - n.scale.toLong

  /** The numbers a schema states. A number of a request that rounds onto one of them, without being
    * equal to it, passes or fails a comparison that its rounded value does not.
    */
  final class Constants(numbers: List[JBigDecimal]) extends Loss:
    // `+ 0.0`: a negative zero is a zero.
    private val doubles: Map[Double, List[JBigDecimal]] = numbers.groupBy(_.doubleValue + 0.0)
    private val floats: Map[Float, List[JBigDecimal]] = numbers.groupBy(_.floatValue + 0.0f)

    def doubleTarget(n: JBigDecimal): Option[JBigDecimal] =
      target(n, doubles.getOrElse(n.doubleValue + 0.0, Nil))

    def floatTarget(n: JBigDecimal): Option[JBigDecimal] =
      target(n, floats.getOrElse(n.floatValue + 0.0f, Nil))

    // A number this far out is refused by the number limits or by `OutOfRange`; it is not expanded.
    private def target(n: JBigDecimal, candidates: => List[JBigDecimal]): Option[JBigDecimal] =
      if math.abs(magnitude(n)) > 2000 then None
      else candidates.headOption.filterNot(_ => candidates.exists(_.compareTo(n) == 0))

    def asDouble(n: JBigDecimal): Boolean = doubleTarget(n).isDefined
    def asFloat(n: JBigDecimal): Boolean = floatTarget(n).isDefined
    def isResult(value: Double): Boolean = doubles.contains(value + 0.0)
    def isResult(value: Float): Boolean = floats.contains(value + 0.0f)

  /** The verdict of the validator on a call whose numbers round onto [[Constants]]: the constraint
    * that is broken if they are read as `Double`, and the one if they are read as `Float`.
    */
  final class Verdict(
      val constants: Constants,
      val ifDouble: Option[String],
      val ifFloat: Option[String]
  )

  /** A number of such a call, on its way to the decoder: the same number, carrying the verdict. */
  final class Judged(n: JBigDecimal, val verdict: Verdict)
      extends JBigDecimal(n.unscaledValue, n.scale)

  /** Whether `json` holds a number that rounds onto one of `constants`. */
  def touches(json: Json, constants: Constants): Boolean =
    json match
      case Json.Num(n) => constants.asDouble(n) || constants.asFloat(n)
      case Json.Arr(elements) => elements.exists(touches(_, constants))
      case Json.Obj(fields) => fields.exists((_, value) => touches(value, constants))
      case _ => false

  /** `json` with the numbers `change` answers for replaced; `json` itself when there are none. */
  def rewrite(json: Json)(change: JBigDecimal => Option[JBigDecimal]): Json =
    json match
      case Json.Num(n) => change(n).fold(json)(Json.Num(_))
      case Json.Arr(elements) =>
        val changed = elements.map(rewrite(_)(change))
        if changed.corresponds(elements)(_ eq _) then json else Json.Arr(changed)
      case Json.Obj(fields) =>
        val changed = fields.map((key, value) => key -> rewrite(value)(change))
        if changed.corresponds(fields)(_._2 eq _._2) then json else Json.Obj(changed)
      case other => other

  /** The constraint `value`, decoded from `arguments`, breaks; `None` when it breaks none. */
  def broken(arguments: Json, value: Any, verdict: Verdict): Option[String] =
    val seen = compare(arguments, value, verdict.constants)
    verdict.ifDouble.filter(_ => seen.doubles).orElse(verdict.ifFloat.filter(_ => seen.floats))

  /** Whether a number (or a string read as one) of `arguments` left the range of its type in
    * `value`.
    */
  def outOfRange(arguments: Json, value: Any): Boolean =
    val seen = compare(arguments, value, OutOfRange)
    seen.doubles || seen.floats

  private final case class Conversions(doubles: Boolean, floats: Boolean)

  @SuppressWarnings(
    Array(
      "org.wartremover.warts.Var",
      "org.wartremover.warts.IsInstanceOf",
      "org.wartremover.warts.AsInstanceOf"
    )
  )
  private def compare(arguments: Json, value: Any, loss: Loss): Conversions =
    // How many numbers the request holds that the conversion would change, minus how many of them
    // are in the decoded value as they were sent.
    var changedAsDouble = 0
    var changedAsFloat = 0
    var doubleResult = false
    var floatResult = false

    def count(n: JBigDecimal, by: Int): Unit =
      if loss.asDouble(n) then changedAsDouble += by
      if loss.asFloat(n) then changedAsFloat += by

    // A string counts as the number it spells only where the range is at stake: no schema
    // compares a string with a number.
    def countText(s: String, by: Int): Unit =
      if loss eq OutOfRange then
        if isNotFinite(s) then
          changedAsDouble += by
          changedAsFloat += by
        else numberText(s).foreach(count(_, by))

    def countJson(json: Json, by: Int): Unit =
      var stack: List[Json] = json :: Nil
      while stack.nonEmpty do
        val node = stack.head
        stack = stack.tail
        node match
          case Json.Num(n) => count(n, by)
          case Json.Str(s) => countText(s, by)
          case Json.Arr(elements) => elements.foreach(e => stack = e :: stack)
          case Json.Obj(fields) => fields.foreach((_, v) => stack = v :: stack)
          case _ => ()

    countJson(arguments, 1)
    var stack: List[Any] = value :: Nil
    while stack.nonEmpty do
      val node = stack.head
      stack = stack.tail
      // Not a `match` on the type: on Scala.js every number is a `Double`, and one that a `Float`
      // can hold is a `Float` as well. An exact `Double` there still vouches for itself below.
      if node.isInstanceOf[Double] then
        val double = node.asInstanceOf[Double]
        if loss.isResult(double) then doubleResult = true
        else if !double.isInfinite && !double.isNaN && loss.asFloat(new JBigDecimal(double)) then
          changedAsFloat -= 1
      if node.isInstanceOf[Float] && loss.isResult(node.asInstanceOf[Float]) then floatResult = true
      node match
        case n: JBigDecimal => count(n, -1)
        case n: scala.math.BigDecimal => count(n.bigDecimal, -1)
        case s: String => countText(s, -1)
        case json: Json => countJson(json, -1)
        case _: Array[Byte] | _: LazyList[?] | _: scala.collection.View[?] => ()
        // Values only: a key is a member name, which is not counted on the other side either.
        case m: scala.collection.Map[?, ?] => m.valuesIterator.foreach(v => stack = v :: stack)
        case it: scala.collection.Iterable[?] => it.foreach(e => stack = e :: stack)
        case a: Array[?] => a.foreach(e => stack = e :: stack)
        case p: Product => p.productIterator.foreach(e => stack = e :: stack)
        case _ => ()
    Conversions(doubleResult && changedAsDouble > 0, floatResult && changedAsFloat > 0)

  /** Whether [[outOfRange]] has to be asked about a call that holds the string `s`. */
  def isExtremeText(s: String): Boolean = isNotFinite(s) || numberText(s).exists(!isOrdinary(_))

  /** The spellings zio-json's floating-point decoders accept for a value that is not finite. */
  private def isNotFinite(s: String): Boolean =
    s == "NaN" || s == "Infinity" || s == "-Infinity" || s == "+Infinity" || s == "-+Infinity"

  /** The number `s` spells, to 40 significant digits, if it is long enough or has an exponent large
    * enough to matter. Linear in the length of `s`, which may exceed every number limit.
    */
  @SuppressWarnings(Array("org.wartremover.warts.Var", "org.wartremover.warts.Return"))
  private def numberText(s: String): Option[JBigDecimal] =
    val n = s.length
    val start = if s.startsWith("-") then 1 else 0
    if start >= n || !(s.charAt(start).isDigitAscii || s.charAt(start) == '.') then return None
    val digits = new StringBuilder
    var dropped = 0L // integer digits beyond the 40th
    var fraction = 0L // digits kept after the point, and zeros skipped there
    var point = false
    var i = start
    while i < n && (s.charAt(i).isDigitAscii || (s.charAt(i) == '.' && !point)) do
      val c = s.charAt(i)
      if c == '.' then point = true
      else if digits.length >= 40 then { if !point then dropped += 1 }
      else
        if digits.nonEmpty || c != '0' then digits.append(c)
        if point then fraction += 1
      i += 1
    val exponent =
      if i == n then Some(0L)
      else if (s.charAt(i) == 'e' || s.charAt(i) == 'E') && i > start then exponentText(s, i + 1)
      else None
    if digits.isEmpty || (i == n && n < 39) then None
    else
      exponent.map { e =>
        val scale = math.max(-100000L, math.min(100000L, fraction - dropped - e))
        new JBigDecimal(new BigInteger(digits.toString), scale.toInt)
      }

  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  private def exponentText(s: String, from: Int): Option[Long] =
    val negative = s.startsWith("-", from)
    var i = if negative || s.startsWith("+", from) then from + 1 else from
    if i >= s.length then None
    else
      var e = 0L
      while i < s.length && s.charAt(i).isDigitAscii do
        if e < Int.MaxValue then e = e * 10 + (s.charAt(i) - '0')
        i += 1
      Option.when(i == s.length)(if negative then -e else e)

  extension (c: Char) private def isDigitAscii: Boolean = c >= '0' && c <= '9'
