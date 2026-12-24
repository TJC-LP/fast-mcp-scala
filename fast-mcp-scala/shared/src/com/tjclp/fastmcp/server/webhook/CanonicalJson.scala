package com.tjclp.fastmcp.server.webhook

import zio.Chunk
import zio.json.*
import zio.json.ast.Json

/** One text for each JSON value: members sorted by name, numbers by value, no whitespace. Two
  * subscriptions with equal arguments are one subscription, however the client wrote them.
  */
private[fastmcp] object CanonicalJson:

  def text(json: Json): String = normalised(json).toJson

  private def normalised(json: Json): Json =
    json match
      case Json.Obj(fields) =>
        // Of a repeated member the last one counts, as in the decoders.
        Json.Obj(
          Chunk.fromIterable(
            fields.toMap.toList.sortBy(_._1).map((name, value) => name -> normalised(value))
          )
        )
      case Json.Arr(elements) => Json.Arr(elements.map(normalised))
      case Json.Num(value) =>
        // `stripTrailingZeros` leaves the scale of a zero alone on some platforms.
        if value.signum == 0 then Json.Num(0) else Json.Str(s"#${value.stripTrailingZeros}")
      case Json.Str(value) => Json.Str(if value.startsWith("#") then s"#$value" else value)
      case other => other
