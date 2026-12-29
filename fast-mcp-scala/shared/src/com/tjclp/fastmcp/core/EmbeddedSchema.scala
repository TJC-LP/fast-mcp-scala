package com.tjclp.fastmcp
package core

import java.nio.charset.StandardCharsets.UTF_8

import zio.Chunk
import zio.json.ast.Json

/** Local `$ref`s (`#`, `#/$defs/Name`) of a schema document that becomes part of another one.
  *
  * A `McpSchema`, a `McpInputCodec` or a `@Param(schema)` fragment is a document of its own, and a
  * local reference in it is a JSON Pointer from ITS root. Inside a tool's schema the same text
  * would be a pointer from the tool's root. The schema macros therefore mark each such document
  * where they insert it ([[mark]]); once the tool's schema is complete, [[resolve]] knows where
  * every document ended up and puts that location in front of its references. Definitions stay
  * where they are, so two documents may use one definition name with different content.
  *
  * Called by code the macros expand.
  */
private[fastmcp] object EmbeddedSchema:

  /** Present only between [[mark]] and [[resolve]], never in an advertised schema. */
  private val Marker = "$fastmcp:document"

  /** `document`, marked as the root its local references start from (if it has any). */
  def mark(document: Json): Json =
    document match
      case schema: Json.Obj if localReferences(schema).nonEmpty && !schema.contains(Marker) =>
        Json.Obj(schema.fields :+ (Marker -> Json.Bool(true)))
      case other => other

  /** A complete schema with every reference of an embedded document pointing at what it meant in
    * that document, and without marks.
    */
  def resolve(root: Json): Json = resolve(root, "#", None)

  private def resolve(schema: Json, location: String, document: Option[String]): Json =
    schema match
      case Json.Obj(fields) =>
        val marked = fields.exists(_._1 == Marker)
        val base = if marked then Some(location) else document
        Json.Obj(
          fields.flatMap { (key, value) =>
            // A nested `$id` would make `#` mean the embedded document again.
            if key == Marker || (marked && key == "$id" && location != "#") then Chunk.empty
            else
              val at = s"$location/${escape(key)}"
              Chunk(key -> ((value, base) match
                case (Json.Str(reference), Some(start)) if key == "$ref" && isLocal(reference) =>
                  Json.Str(start + reference.substring(1))
                case (members: Json.Obj, _) if SchemaMaps(key) =>
                  Json.Obj(members.fields.map { (name, member) =>
                    name -> resolve(member, s"$at/${escape(name)}", base)
                  })
                case _ => if Data(key) then value else resolve(value, at, base)
              ))
          }
        )
      case Json.Arr(elements) =>
        Json.Arr(elements.zipWithIndex.map((e, i) => resolve(e, s"$location/$i", document)))
      case scalar => scalar

  /** The local references of `document` that lead nowhere in it. */
  def dangling(document: Json): List[String] =
    localReferences(document).filter(locate(document, _).isEmpty).distinct

  /** The schema a local reference points at, `None` when there is none. */
  def locate(document: Json, reference: String): Option[Json] =
    if !isLocal(reference) then None
    else if reference == "#" then Some(document)
    else
      reference
        .substring(2)
        .split("/", -1)
        .foldLeft(Option(document)) { (current, segment) =>
          current.flatMap(node => child(node, segment).orElse(child(node, decodePercent(segment))))
        }

  private def child(parent: Json, escaped: String): Option[Json] =
    val segment = escaped.replace("~1", "/").replace("~0", "~")
    parent match
      case Json.Obj(members) => members.collectFirst { case (`segment`, value) => value }
      case Json.Arr(elements) =>
        segment.toIntOption.filter(i => i >= 0 && i < elements.length).map(elements(_))
      case _ => None

  private def isLocal(reference: String): Boolean = reference == "#" || reference.startsWith("#/")

  /** Keywords whose value maps names to schemas: the names are not keywords. */
  private val SchemaMaps: Set[String] = Set(
    "properties",
    "patternProperties",
    "$defs",
    "definitions",
    "dependentSchemas",
    "dependencies"
  )

  /** Keywords whose value is data: a `$ref` in it is not a reference. */
  private val Data: Set[String] = Set("const", "enum", "default", "examples")

  private def localReferences(schema: Json): List[String] =
    schema match
      case Json.Obj(fields) =>
        fields.toList.flatMap {
          case ("$ref", Json.Str(reference)) => List(reference).filter(isLocal)
          case (key, Json.Obj(members)) if SchemaMaps(key) =>
            members.toList.flatMap((_, member) => localReferences(member))
          case (key, value) => if Data(key) then Nil else localReferences(value)
        }
      case Json.Arr(elements) => elements.toList.flatMap(localReferences)
      case _ => Nil

  /** `name` as one segment of a JSON Pointer in a URI fragment. */
  private def escape(name: String): String =
    name
      .replace("~", "~0")
      .replace("/", "~1")
      .getBytes(UTF_8)
      .iterator
      .map { byte =>
        val c = (byte & 0xff).toChar
        if (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
          "-._~!$&'()*+,;=:@".indexOf(c.toInt) >= 0
        then c.toString
        else "%" + Hex.charAt(c >> 4) + Hex.charAt(c & 15)
      }
      .mkString

  private val Hex = "0123456789ABCDEF"

  private def decodePercent(segment: String): String =
    if segment.indexOf('%') < 0 then segment
    else
      val bytes = Array.newBuilder[Byte]
      @annotation.tailrec
      def loop(rest: String): Unit =
        if rest.nonEmpty then
          val hex =
            if rest.charAt(0) == '%' && rest.length > 2 then
              List(rest.charAt(1), rest.charAt(2)).map(Character.digit(_, 16))
            else Nil
          hex match
            case List(high, low) if high >= 0 && low >= 0 =>
              bytes += (high * 16 + low).toByte
              loop(rest.substring(3))
            case _ =>
              // One code point, so that a surrogate pair is encoded as a whole.
              val end = rest.offsetByCodePoints(0, 1)
              bytes ++= rest.substring(0, end).getBytes(UTF_8)
              loop(rest.substring(end))
      loop(segment)
      new String(bytes.result(), UTF_8)
