package com.tjclp.fastmcp
package macros

import scala.quoted.*

import zio.*

import com.tjclp.fastmcp.core.*
import com.tjclp.fastmcp.server.McpServerCore
import com.tjclp.fastmcp.server.manager.ResourceHandler
import com.tjclp.fastmcp.server.manager.ResourceTemplateHandler
import com.tjclp.fastmcp.server.manager.ResourceTemplatePattern

/** Cross-platform `@Resource` annotation processor. Handles both static and templated (URI with
  * `{placeholders}`) resources. Emits registration against [[McpServerCore]].
  */
private[macros] object ResourceProcessor extends AnnotationProcessorBase:

  private[macros] val placeholderRegex = raw"\{([^{}]+)}".r

  /** Kind label used in duplicate-registration diagnostics for static resources. */
  private[macros] val StaticKind = "@Resource uri"

  /** Kind label used in duplicate-registration diagnostics for resource templates. */
  private[macros] val TemplateKind = "@Resource template"

  /** `(kind, key)` this method registers: for a static resource the verbatim URI under
    * [[StaticKind]]; for a template the placeholder-name-agnostic pattern under [[TemplateKind]].
    * `users://{id}` and `users://{userId}` produce the same key because `ResourceTemplatePattern`
    * builds the same match regex for both, so they would resolve nondeterministically at read time.
    * Static and template resources are keyed apart, so a static URI that happens to contain a
    * literal `{}` never collides with a single-placeholder template on the same stem.
    */
  def registeredUriKey(using Quotes)(methodSym: quotes.reflect.Symbol): (String, String) =
    import quotes.reflect.*
    val annot = findAnnotation[Resource](methodSym).getOrElse(
      report.errorAndAbort(s"No @Resource annotation found on method '${methodSym.name}'")
    )
    val (uri, _, _, _) = MacroUtils.parseResourceParams(annot)
    if placeholderRegex.findFirstIn(uri).isDefined then
      (TemplateKind, placeholderRegex.replaceAllIn(uri, "{}"))
    else (StaticKind, uri)

  def processResourceAnnotation[R: Type](using Quotes)(
      server: Expr[McpServerCore[R]],
      ownerSym: quotes.reflect.Symbol,
      methodSym: quotes.reflect.Symbol
  ): Expr[McpServerCore[R]] =
    import quotes.reflect.*

    val methodName = methodSym.name

    val resourceAnnot = findAnnotation[Resource](methodSym).getOrElse {
      report.errorAndAbort(s"No @Resource annotation found on method '$methodName'")
    }

    requireRegistrableShape("@Resource", methodSym)

    val (uri, nameOpt, descOpt, mimeTypeOpt) = MacroUtils.parseResourceParams(resourceAnnot)
    val finalName = nameOpt.orElse(Some(methodName))
    val finalDesc = descOpt.orElse(MacroUtils.docDescription(methodSym))

    def metaExpr(literal: Option[String]): Expr[Option[Map[String, zio.json.ast.Json]]] =
      literal match
        case Some(text) => '{ Some(MacroUtils.metaFromLiteral(${ Expr(text) })) }
        case None => '{ None }
    val (metaLiteral, contentsMetaLiteral) = MacroUtils.parseResourceMeta(resourceAnnot)
    val listMetaExpr = metaExpr(metaLiteral)
    val contentsMetaExpr = metaExpr(contentsMetaLiteral)

    contextParameter("@Resource", methodSym).foreach { name =>
      report.errorAndAbort(
        s"@Resource method '$methodName' declares an McpContext parameter ('$name'), which a " +
          "resource method cannot take: the request context is injected into @Tool and @Prompt " +
          "methods only, and every parameter of a resource template must be a {placeholder} of " +
          "its URI. Remove the parameter, or expose the operation as a @Tool.",
        methodPosition(methodSym)
      )
    }

    val placeholders = placeholderRegex.findAllMatchIn(uri).map(_.group(1)).toList
    val isTemplate = placeholders.nonEmpty

    val paramSyms = methodSym.paramSymss.headOption.getOrElse(Nil)
    val methodParamNames = paramSyms.map(_.name)

    if isTemplate then
      // The same check registration runs (`ResourceTemplatePattern.parse`), at compile time: a
      // template it refuses (adjacent placeholders such as `{a}{b}`, a repeated name, unbalanced
      // or nested braces, a `/` inside a placeholder) would otherwise compile and fail only when
      // the server starts (D1.27).
      ResourceTemplatePattern.parse(uri).left.foreach { reason =>
        report.errorAndAbort(
          s"@Resource method '$methodName' has an invalid URI template: $reason.",
          methodPosition(methodSym)
        )
      }
      val missing = placeholders.filterNot(methodParamNames.contains)
      val extra = methodParamNames.filterNot(placeholders.contains)
      if missing.nonEmpty || extra.nonEmpty then
        report.errorAndAbort(
          s"Resource template URI parameters {${placeholders.mkString(",")}} " +
            s"do not match method parameters (${methodParamNames.mkString(",")}) for method '$methodName'",
          methodPosition(methodSym)
        )
    else if methodParamNames.nonEmpty then
      report.errorAndAbort(
        s"Static resource method '$methodName' must not have parameters.",
        methodPosition(methodSym)
      )

    val argsExpr: Expr[Option[List[ResourceArgument]]] =
      if !isTemplate then '{ None }
      else
        val list = paramSyms.map { pSym =>
          val (descOpt, required) =
            MacroUtils.extractParamAnnotation(pSym) match
              case Some(annotTerm) =>
                var d: Option[String] = None
                var req: Boolean = true
                annotTerm match
                  case Apply(_, args) =>
                    args.foreach {
                      case Literal(StringConstant(s)) => d = Some(s)
                      case NamedArg("description", Literal(StringConstant(s))) => d = Some(s)
                      case NamedArg("required", Literal(BooleanConstant(b))) => req = b
                      case _ => ()
                    }
                  case _ => ()
                (d.orElse(MacroUtils.docDescription(pSym)), req)
              case None => (MacroUtils.docDescription(pSym), true)

          '{ ResourceArgument(${ Expr(pSym.name) }, ${ Expr(descOpt) }, ${ Expr(required) }) }
        }
        '{ Some(${ Expr.ofList(list) }) }

    val methodRefExpr = methodRef(ownerSym, methodSym)

    val coerceBody: Expr[Any => String | Array[Byte]] = '{ (anyResult: Any) =>
      anyResult match
        case s: String => s
        case b: Array[Byte] => b
        case other => other.toString
    }

    val effectShape = MacroUtils.detectEffectShape(methodSym)

    val rMethodType: Type[?] = MacroUtils
      .extractZioRequirement(methodSym)
      .map(_.asType)
      .getOrElse(TypeRepr.of[Any].asType)

    val rMethodRepr = rMethodType match { case '[t] => TypeRepr.of[t] }
    requireEnvironment[R]("@Resource", methodSym, rMethodRepr)

    val registration: Expr[ZIO[Any, Throwable, McpServerCore[R]]] = rMethodType match
      case '[rMethod] =>
        val templateHandler: Expr[ResourceTemplateHandler[rMethod]] = effectShape match
          case MacroUtils.EffectShape.Pure =>
            '{ (params: Map[String, String]) =>
              ZIO.attempt {
                val anyResult = MapToFunctionMacro
                  .callByMap($methodRefExpr, MacroUtils.decodeContextOf($server))
                  .asInstanceOf[Map[String, Any] => Any](params.asInstanceOf[Map[String, Any]])
                $coerceBody(anyResult)
              }
            }
          case MacroUtils.EffectShape.Zio =>
            '{ (params: Map[String, String]) =>
              ZIO
                .suspend {
                  MapToFunctionMacro
                    .callByMap($methodRefExpr, MacroUtils.decodeContextOf($server))
                    .asInstanceOf[Map[String, Any] => Any](params.asInstanceOf[Map[String, Any]])
                    .asInstanceOf[ZIO[rMethod, Any, Any]]
                    .mapError {
                      case t: Throwable => t
                      case other => new RuntimeException(s"Resource error: $other")
                    }
                }
                .map($coerceBody)
            }
          case MacroUtils.EffectShape.TryEffect =>
            '{ (params: Map[String, String]) =>
              ZIO
                .suspend {
                  val result = MapToFunctionMacro
                    .callByMap($methodRefExpr, MacroUtils.decodeContextOf($server))
                    .asInstanceOf[Map[String, Any] => Any](params.asInstanceOf[Map[String, Any]])
                    .asInstanceOf[scala.util.Try[Any]]
                  ZIO.fromTry(result)
                }
                .map($coerceBody)
            }
          case MacroUtils.EffectShape.EitherThrowable =>
            '{ (params: Map[String, String]) =>
              ZIO
                .suspend {
                  val result = MapToFunctionMacro
                    .callByMap($methodRefExpr, MacroUtils.decodeContextOf($server))
                    .asInstanceOf[Map[String, Any] => Any](params.asInstanceOf[Map[String, Any]])
                    .asInstanceOf[Either[Throwable, Any]]
                  ZIO.fromEither(result)
                }
                .map($coerceBody)
            }

        val staticHandler: Expr[ResourceHandler[rMethod]] = effectShape match
          case MacroUtils.EffectShape.Pure =>
            '{ () =>
              ZIO.attempt {
                val anyResult = MapToFunctionMacro
                  .callByMap($methodRefExpr, MacroUtils.decodeContextOf($server))
                  .asInstanceOf[Map[String, Any] => Any](Map.empty)
                $coerceBody(anyResult)
              }
            }
          case MacroUtils.EffectShape.Zio =>
            '{ () =>
              ZIO
                .suspend {
                  MapToFunctionMacro
                    .callByMap($methodRefExpr, MacroUtils.decodeContextOf($server))
                    .asInstanceOf[Map[String, Any] => Any](Map.empty)
                    .asInstanceOf[ZIO[rMethod, Any, Any]]
                    .mapError {
                      case t: Throwable => t
                      case other => new RuntimeException(s"Resource error: $other")
                    }
                }
                .map($coerceBody)
            }
          case MacroUtils.EffectShape.TryEffect =>
            '{ () =>
              ZIO
                .suspend {
                  val result = MapToFunctionMacro
                    .callByMap($methodRefExpr, MacroUtils.decodeContextOf($server))
                    .asInstanceOf[Map[String, Any] => Any](Map.empty)
                    .asInstanceOf[scala.util.Try[Any]]
                  ZIO.fromTry(result)
                }
                .map($coerceBody)
            }
          case MacroUtils.EffectShape.EitherThrowable =>
            '{ () =>
              ZIO
                .suspend {
                  val result = MapToFunctionMacro
                    .callByMap($methodRefExpr, MacroUtils.decodeContextOf($server))
                    .asInstanceOf[Map[String, Any] => Any](Map.empty)
                    .asInstanceOf[Either[Throwable, Any]]
                  ZIO.fromEither(result)
                }
                .map($coerceBody)
            }

        // See ToolProcessor for an explanation of the cast.
        if isTemplate then
          '{
            $server.resourceTemplate(
              definition = ResourceDefinition(
                uri = ${ Expr(uri) },
                name = ${ Expr(finalName) },
                description = ${ Expr(finalDesc) },
                mimeType = ${ Expr(mimeTypeOpt) },
                isTemplate = true,
                arguments = $argsExpr,
                meta = $listMetaExpr,
                contentsMeta = $contentsMetaExpr
              ),
              handler = $templateHandler
                .asInstanceOf[com.tjclp.fastmcp.server.manager.ResourceTemplateHandler[R]]
            )
          }
        else
          '{
            $server.resource(
              definition = ResourceDefinition(
                uri = ${ Expr(uri) },
                name = ${ Expr(finalName) },
                description = ${ Expr(finalDesc) },
                mimeType = ${ Expr(mimeTypeOpt) },
                isTemplate = false,
                arguments = None,
                meta = $listMetaExpr,
                contentsMeta = $contentsMetaExpr
              ),
              handler =
                $staticHandler.asInstanceOf[com.tjclp.fastmcp.server.manager.ResourceHandler[R]]
            )
          }

    runAndReturnServer[R](server)(registration)
