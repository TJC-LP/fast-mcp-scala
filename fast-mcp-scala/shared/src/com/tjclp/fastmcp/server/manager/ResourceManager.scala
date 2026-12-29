package com.tjclp.fastmcp.server.manager

import java.util.concurrent.ConcurrentHashMap

import scala.jdk.CollectionConverters.*

import zio.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.ResourceDefinition
import com.tjclp.fastmcp.jsonrpc.{McpError, McpErrorCarrier}
import com.tjclp.fastmcp.server.{HandlerFailure, McpContext}

/** Function type for resource handlers.
  *
  * Parameterized on the ZIO environment `R` so a handler declaring `ZIO[Client, Throwable, String |
  * Array[Byte]]` can be mounted on a server whose `R = Client` (or a subtype).
  */
type ResourceHandler[R] = () => ZIO[R, Throwable, String | Array[Byte]]

/** Function type for resource template handlers; analogous environment parameterization. */
type ResourceTemplateHandler[R] = Map[String, String] => ZIO[R, Throwable, String | Array[Byte]]

/** Manager for MCP resources.
  *
  * Templates such as `users://{id}/profile` are compiled ONCE at registration into a
  * [[ResourceTemplatePattern]] — a regex-free, linear-time matcher where literal text is matched
  * verbatim and each placeholder matches one non-empty path segment (no `/`); a URI matches only as
  * a whole. Client URIs are bounded upstream (`limits.maxUriChars`, enforced in the built-in
  * handlers) before they reach [[findMatchingTemplate]].
  *
  * @tparam R
  *   the ZIO environment all stored handlers may require; supplied by the server at `runHttp[R]()`
  *   / `runStdio[R]()` entry.
  */
class ResourceManager[R] extends Manager[ResourceDefinition]:

  private val staticResources =
    new ConcurrentHashMap[String, (ResourceDefinition, ResourceHandler[R])]()

  // Most specific first (`ResourceTemplatePattern.bySpecificity`), then in registration order: the
  // first match serves a URI. At most one entry per placeholder shape.
  private val templateResources =
    new java.util.concurrent.atomic.AtomicReference[
      Vector[(ResourceTemplatePattern, ResourceDefinition, ResourceTemplateHandler[R])]
    ](Vector.empty)

  // Mounted read-only trees (the Skills registry). Resolved after the static map and before the
  // templates; see [[ResourceSource]].
  private val sources =
    new java.util.concurrent.atomic.AtomicReference[Vector[ResourceSource[R]]](Vector.empty)

  /** Mount a [[ResourceSource]]. Its URIs become ordinary resources for listing and reading, and
    * later static/template registrations that would collide with them are refused.
    */
  def addSource(source: ResourceSource[R]): Unit =
    val _ = sources.updateAndGet(_ :+ source)

  /** Why `uri` is already taken by this manager (a static resource, or a template that matches it),
    * if it is — consulted by the Skills registry before it publishes a skill.
    */
  def describeConflict(uri: String): Option[String] =
    if staticResources.containsKey(uri) then Some("already registered as a static resource")
    else
      findMatchingTemplate(uri).map { case (pattern, _, _, _) =>
        s"matched by the resource template '${pattern.pattern}'"
      }

  private def sourceOwning(uri: String): Option[ResourceSource[R]] =
    sources.get().find(_.owns(uri))

  def addStaticResource(
      uri: String,
      handler: ResourceHandler[R],
      definition: ResourceDefinition
  ): ZIO[Any, Throwable, Unit] =
    ZIO
      .attempt {
        val staticDefinition = definition.copy(isTemplate = false, arguments = None)
        if sourceOwning(uri).isDefined then
          throw new IllegalArgumentException(
            s"URI '$uri' is served by a mounted resource source (a published skill); it cannot be re-registered as a static resource"
          )
        if staticResources.containsKey(uri) then
          java.lang.System.err.println(
            s"[ResourceManager] Warning: Static resource with URI '$uri' already exists. Overwriting."
          )
        staticResources.put(uri, (staticDefinition, handler))
        ()
      }
      .mapError(e => new ResourceRegistrationError(s"Failed to register resource '$uri'", Some(e)))

  /** Backward-compatible alias for the previous ResourceManager API. */
  def addResource(
      uri: String,
      handler: ResourceHandler[R],
      definition: ResourceDefinition
  ): ZIO[Any, Throwable, Unit] =
    addStaticResource(uri, handler, definition)

  def addTemplateResource(
      uriPattern: String,
      handler: ResourceTemplateHandler[R],
      definition: ResourceDefinition
  ): ZIO[Any, Throwable, Unit] =
    ZIO
      .attempt {
        val pattern = ResourceTemplatePattern(uriPattern)
        val placeholderNames = pattern.paramNames
        val argumentNames = definition.arguments.map(_.map(_.name)).getOrElse(List.empty).toSet

        val missingArgs = placeholderNames.filterNot(argumentNames.contains)
        if missingArgs.nonEmpty then
          throw new IllegalArgumentException(
            s"Template URI pattern '$uriPattern' contains placeholders [${missingArgs.mkString(", ")}] " +
              s"that don't have corresponding arguments in the definition"
          )

        // A template that matches a URI a mounted source serves would look like a second owner of
        // that URI. Sources win at read time regardless; refusing here keeps the registration
        // honest instead of silently dead for those URIs.
        sources.get().iterator.flatMap(_.ownedUris).find(pattern.matches(_).isDefined).foreach {
          owned =>
            throw new IllegalArgumentException(
              s"Template URI pattern '$uriPattern' matches '$owned', which is served by a mounted resource source (a published skill)"
            )
        }

        val templateDefinition = definition.copy(isTemplate = true)
        // Same shape under different placeholder names (`users://{id}` vs `users://{userId}`)
        // matches the same URIs, so it is the same template.
        val shape = ResourceManager.placeholderShape(pattern)
        val entry = (pattern, templateDefinition, handler)
        val before = templateResources.getAndUpdate { current =>
          current.indexWhere(t => ResourceManager.placeholderShape(t._1) == shape) match
            case -1 => (current :+ entry).sortBy(_._1)(using ResourceTemplatePattern.bySpecificity)
            case at => current.updated(at, entry)
        }
        before.map(_._1).find(ResourceManager.placeholderShape(_) == shape).foreach { existing =>
          java.lang.System.err.println(
            s"[ResourceManager] Warning: Resource template '$uriPattern' matches the same URIs as " +
              s"already-registered '${existing.pattern}'. Overwriting."
          )
        }
      }
      // The reason is part of the message, not only the cause: a server that fails to start
      // because of an invalid template (`x://{a}{b}`) should say why in the one line most
      // launchers show.
      .mapError(e =>
        new ResourceRegistrationError(
          s"Failed to register resource template '$uriPattern': ${e.getMessage}",
          Some(e)
        )
      )

  /** Backward-compatible alias for the previous ResourceManager API. */
  def addResourceTemplate(
      uriPattern: String,
      handler: ResourceTemplateHandler[R],
      definition: ResourceDefinition
  ): ZIO[Any, Throwable, Unit] =
    addTemplateResource(uriPattern, handler, definition)

  override def listDefinitions(): List[ResourceDefinition] =
    (staticResources.values().asScala.map(_._1) ++
      sources.get().flatMap(_.listDefinitions()) ++
      templateResources.get().map(_._2)).toList

  def listStaticResources(): List[ResourceDefinition] =
    staticResources.values().asScala.map(_._1).toList

  def listTemplateResources(): List[ResourceDefinition] =
    templateResources.get().map(_._2).toList

  def getStaticResourceHandler(uri: String): Option[ResourceHandler[R]] =
    Option(staticResources.get(uri)).map(_._2)

  /** Alias for [[getStaticResourceHandler]] (kept for tests / direct manager access). */
  def getResourceHandler(uri: String): Option[ResourceHandler[R]] = getStaticResourceHandler(uri)

  def getTemplateResourceHandler(uriPattern: String): Option[ResourceTemplateHandler[R]] =
    templateResources.get().find(_._1.pattern == uriPattern).map(_._3)

  def getResourceDefinition(uri: String): Option[ResourceDefinition] =
    Option(staticResources.get(uri))
      .map(_._1)
      .orElse(sources.get().iterator.flatMap(_.definition(uri)).nextOption())

  def listTemplateDefinitions(): List[ResourceDefinition] = listTemplateResources()

  /** Extract parameters from a URI matching a template pattern (convenience / test API — compiles
    * the template on every call; registered templates are compiled once and stored).
    */
  def extractTemplateParams(
      template: String,
      uri: String
  ): Option[Map[String, String]] =
    ResourceTemplatePattern.parse(template).toOption.flatMap(_.matches(uri))

  /** Find the registered template that serves `uri`, using the patterns compiled at registration.
    * Of several that match, the most specific one: compared path segment by path segment from the
    * left, a segment without a placeholder comes before one with a placeholder, and more literal
    * characters come before fewer. Templates that are equal in that serve in registration order.
    */
  def findMatchingTemplate(uri: String): Option[
    (ResourceTemplatePattern, ResourceDefinition, ResourceTemplateHandler[R], Map[String, String])
  ] =
    templateResources
      .get()
      .iterator
      .map { case (pattern, definition, handler) =>
        pattern.matches(uri).map(params => (pattern, definition, handler, params))
      }
      .collectFirst { case Some(result) => result }

  def readResource(
      uri: String,
      context: Option[McpContext]
  ): ZIO[R, Throwable, String | Array[Byte]] =
    readResourceWithMime(uri, context).map(_._2)

  /** [[readResource]] plus the served body's mime type — the registered definition's for static and
    * templated resources, the source's own for mounted trees (whose files may have no definition
    * until they are read). Resolution order: static → sources → templates.
    */
  def readResourceWithMime(
      uri: String,
      context: Option[McpContext]
  ): ZIO[R, Throwable, (Option[String], String | Array[Byte])] =
    Option(staticResources.get(uri)) match
      case Some((definition, handler)) =>
        HandlerFailure
          .guarded(handler())
          .tapError(HandlerFailure.logHidden(s"Resource '${definition.uri}'", _))
          .mapBoth(
            e => new ResourceAccessError(s"Error accessing static resource '$uri'", Some(e)),
            body => (definition.mimeType, body)
          )
      case None =>
        val fromSources: ZIO[R, Throwable, Option[(Option[String], String | Array[Byte])]] =
          ZIO
            .foldLeft(sources.get())(Option.empty[(Option[String], String | Array[Byte])]) {
              case (found @ Some(_), _) => ZIO.succeed(found)
              case (None, source) if source.owns(uri) =>
                HandlerFailure
                  .guarded(source.read(uri, context))
                  // A source that failed with an `McpError` has logged what there was to log.
                  .tapError(HandlerFailure.log("A resource source", _))
                  .mapError(e =>
                    new ResourceAccessError(s"Error accessing resource '$uri'", Some(e))
                  )
              case (None, _) => ZIO.none
            }
        fromSources.flatMap {
          case Some(found) => ZIO.succeed(found)
          case None =>
            findMatchingTemplate(uri) match
              case Some((_, definition, handler, params)) =>
                HandlerFailure
                  .guarded(handler(params))
                  .tapError(HandlerFailure.logHidden(s"Resource template '${definition.uri}'", _))
                  .mapBoth(
                    e =>
                      new ResourceAccessError(
                        s"Error accessing templated resource '$uri' with params $params",
                        Some(e)
                      ),
                    // The template's declared mime type, like a static resource's (D1.23) —
                    // except `text/plain` on a binary body. That is the default of the typed
                    // and programmatic template APIs, which cannot be told apart from an
                    // explicit value here, and bytes are not text: such a body keeps the
                    // `application/octet-stream` it has always been served with.
                    body =>
                      val declared = body match
                        case _: Array[Byte] => definition.mimeType.filterNot(_ == "text/plain")
                        case _ => definition.mimeType
                      (declared, body)
                  )
              case None =>
                ZIO.fail(new ResourceNotFoundError(uri))
        }

  /** [[readResourceWithMime]] plus the `_meta` of the contents item ([[contentsMetaOf]]). The body
    * is read through [[readResourceWithMime]], so a subclass that overrides that method is honoured
    * here and on `resources/read`.
    */
  def readResourceWithMeta(
      uri: String,
      context: Option[McpContext]
  ): ZIO[R, Throwable, (Option[String], String | Array[Byte], Option[Map[String, Json]])] =
    readResourceWithMime(uri, context).map((mime, body) => (mime, body, contentsMetaOf(uri)))

  /** The `contentsMeta` of what serves `uri`, in the resolution order of [[readResourceWithMime]]:
    * the static resource's, `None` for a mounted tree, else the matching template's.
    */
  private[fastmcp] def contentsMetaOf(uri: String): Option[Map[String, Json]] =
    Option(staticResources.get(uri)) match
      case Some((definition, _)) => definition.contentsMeta
      case None =>
        if sources.get().exists(_.owns(uri)) then None
        else findMatchingTemplate(uri).flatMap(_._2.contentsMeta)

end ResourceManager

object ResourceManager:

  /** `users://{userId}/x` → `users://{}/x`: the URI shape independent of placeholder names. */
  private[fastmcp] def placeholderShape(pattern: String): String =
    ResourceTemplatePattern.parse(pattern).fold(_ => pattern, placeholderShape(_))

  private def placeholderShape(compiled: ResourceTemplatePattern): String =
    compiled.segments
      .map(_.map {
        case ResourceTemplatePattern.Part.Literal(t) => t
        case ResourceTemplatePattern.Part.Variable(_) => "{}"
      }.mkString)
      .mkString("/")

@SuppressWarnings(Array("org.wartremover.warts.Null"))
class ResourceError(message: String, cause: Option[Throwable] = None)
    extends RuntimeException(message, cause.orNull)

/** Unknown resource URI. Carries the URI so the wire error can include `data.uri` per spec. */
class ResourceNotFoundError(val uri: String)
    extends ResourceError(s"Resource '$uri' not found")
    with McpErrorCarrier:
  def toMcpError: McpError = McpError.resourceNotFound(uri)

class ResourceRegistrationError(message: String, cause: Option[Throwable] = None)
    extends ResourceError(message, cause)

class ResourceAccessError(message: String, cause: Option[Throwable] = None)
    extends ResourceError(message, cause)
    with McpErrorCarrier:
  def toMcpError: McpError = McpError.internalError(message)
