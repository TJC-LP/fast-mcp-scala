package com.tjclp.fastmcp.server.manager

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.funsuite.AsyncFunSuite
import zio.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.{Task as _, *}
import com.tjclp.fastmcp.server.router.AppsSupport

/** Which of several resource templates that match a URI serves it (`findMatchingTemplate`). The
  * answer may not depend on the order of registration, on the other templates of the server or on
  * the platform's hash order. Compiled into the JVM, Scala.js and Scala Native test modules.
  */
class TemplatePrecedenceSpec extends AsyncFunSuite:

  override implicit val executionContext: ExecutionContext = ExecutionContext.global

  private def run[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.runToFuture(effect))

  /** Answers with `body`; the contents meta and the MIME type say which template it was too. */
  private def add(
      resources: ResourceManager[Any],
      pattern: String,
      body: String,
      mime: String = "text/plain"
  ): Task[Unit] =
    resources.addTemplateResource(
      pattern,
      _ => ZIO.succeed(body),
      ResourceDefinition(
        pattern,
        None,
        None,
        Some(mime),
        arguments =
          Some(ResourceTemplatePattern(pattern).paramNames.map(ResourceArgument(_, None))),
        contentsMeta = Some(Map("by" -> Json.Str(body)))
      )
    )

  private def managerOf(patterns: List[String]): Task[ResourceManager[Any]] =
    val resources = new ResourceManager[Any]()
    ZIO.foreachDiscard(patterns)(p => add(resources, p, p)).as(resources)

  /** The pattern that serves `uri`, after checking that everything that asks agrees on it. */
  private def serving(resources: ResourceManager[Any], uri: String): Task[String] =
    resources.readResource(uri, None).map { body =>
      val served = body.toString
      assert(resources.contentsMetaOf(uri).contains(Map("by" -> Json.Str(served))))
      assert(
        resources.describeConflict(uri).contains(s"matched by the resource template '$served'")
      )
      served
    }

  private val unrelated = List.tabulate(40)(i => s"other$i://{a}/{b}")

  // For each URI, the templates that match it, the one that serves it first.
  private val overlapping = List(
    "repos://private/x" -> List("repos://private/{name}", "repos://{owner}/{name}"),
    "files://a.b" -> List("files://{name}.{ext}", "files://{name}"),
    "docs://hr/q1-plan" -> List("docs://hr/q1-{x}", "docs://hr/{x}", "docs://{dept}/q1-{x}"),
    "x://a/b/c" -> List("x://a/{y}/{z}", "x://{x}/b/c", "x://{x}/b/{z}", "x://{x}/{y}/c")
  )

  overlapping.foreach { (uri, patterns) =>
    test(s"$uri is served by ${patterns.head}, whatever else is registered and in which order") {
      run(
        ZIO
          .foreach(patterns.permutations.toList.flatMap(p => List(p, unrelated ++ p, p ++ unrelated)))(
            managerOf(_).flatMap(serving(_, uri))
          )
          .map(served => assert(served.distinct == List(patterns.head)))
      )
    }
  }

  test("templates that are equally specific serve in registration order") {
    val patterns = List("t://a{x}", "t://{x}z")
    run(
      for
        first <- managerOf(patterns).flatMap(serving(_, "t://abz"))
        second <- managerOf(unrelated ++ patterns.reverse ++ unrelated.map(_ + "/c"))
          .flatMap(serving(_, "t://abz"))
      yield assert((first, second) == ("t://a{x}", "t://{x}z"))
    )
  }

  test("a template of the same shape replaces the earlier one") {
    val resources = new ResourceManager[Any]()
    run(
      for
        _ <- add(resources, "users://{id}/profile", "old")
        _ <- add(resources, "users://{userId}/profile", "new")
        body <- resources.readResource("users://7/profile", None)
      yield
        assert(body == "new")
        assert(resources.listTemplateResources().map(_.uri) == List("users://{userId}/profile"))
        assert(resources.getTemplateResourceHandler("users://{id}/profile").isEmpty)
    )
  }

  test("the UI reference check asks the template that serves the URI") {
    val tool = ToolDefinition("t", None, ToolInputSchema.default)
      .copy(meta = Some(Map("ui" -> Json.Obj("resourceUri" -> Json.Str("ui://views/main")))))
    def problems(specific: String, general: String): Task[List[String]] =
      val resources = new ResourceManager[Any]()
      add(resources, "ui://{kind}/{name}", "general", general) *>
        add(resources, "ui://views/{name}", "specific", specific)
          .as(AppsSupport.referenceProblems(List(tool), resources))
    run(
      for
        good <- problems(McpApps.MimeType, "text/plain")
        bad <- problems("text/plain", McpApps.MimeType)
      yield assert(good.isEmpty && bad.nonEmpty)
    )
  }
