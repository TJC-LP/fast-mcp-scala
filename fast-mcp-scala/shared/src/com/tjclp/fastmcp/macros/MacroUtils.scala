package com.tjclp.fastmcp
package macros

import scala.quoted.*

import zio.json.*
import zio.json.ast.Json

import com.tjclp.fastmcp.core.{EmbeddedSchema, McpDecodeContext}
import com.tjclp.fastmcp.runtime.RefResolver
import com.tjclp.fastmcp.server.McpServerCore

/** Metadata extracted from @Param annotations */
case class ParamMetadata(
    description: Option[String] = None,
    examples: List[String] = Nil,
    required: Boolean = true,
    schema: Option[String] = None
)

/** Recursive metadata tree used to inject `@Param` metadata into typed request schemas. */
case class SchemaMetadataNode(
    metadata: Option[ParamMetadata] = None,
    properties: Map[String, SchemaMetadataNode] = Map.empty,
    items: Option[SchemaMetadataNode] = None
)

/** Utility methods shared between the processor objects (Compressed)
  */
private[macros] object MacroUtils:

  /** Generic utility to extract an annotation of type `A` from a symbol. Returns the annotation
    * term if present, otherwise None.
    */
  def extractAnnotation[A: Type](using quotes: Quotes)(
      sym: quotes.reflect.Symbol
  ): Option[quotes.reflect.Term] =
    import quotes.reflect.*
    val annotTpe = TypeRepr.of[A]
    sym.annotations.find(_.tpe <:< annotTpe)

  /** Generic utility to extract all annotations of type `A` from a symbol. Returns a list of
    * annotation terms.
    */
  def extractAnnotations[A: Type](using quotes: Quotes)(
      sym: quotes.reflect.Symbol
  ): List[quotes.reflect.Term] =
    import quotes.reflect.*
    val annotTpe = TypeRepr.of[A]
    sym.annotations.filter(_.tpe <:< annotTpe)

  /** Wording shared by the two "not an object" diagnostics so tests can assert one substring. */
  private[macros] val NotAnObjectHint: String =
    "requires the singleton type of an object (e.g. scanAnnotations[MyServer.type])"

  /** Emit `owner.<method>` eta-expanded to a `FunctionN`, denoting EXACTLY `methodSym`.
    *
    * `Select(qualifier, symbol)` builds a symbol-designated `TermRef` whose denotation is the
    * symbol's own (not a by-name member lookup), so overloads declared on the same object can never
    * be confused: schema derivation, argument decoding and invocation all see the annotated
    * declaration. The eta-expansion yields `Block(DefDef($anonfun(<original param names>)),
    * Closure(Ident($anonfun)))`, the shape read by `MapToFunctionMacro.tryGetRealParamNames` and
    * `FunctionAnalyzer.maybeRealParamNames`.
    */
  def getMethodRefExpr(using
      quotes: Quotes
  )(ownerSym: quotes.reflect.Symbol, methodSym: quotes.reflect.Symbol): Expr[Any] =
    import quotes.reflect.*
    // Defensive backstop only: RegistrationMacro reports this first with the full T-aware message.
    if !ownerSym.flags.is(Flags.Module) then
      report.errorAndAbort(
        s"Cannot bind annotated method '${methodSym.name}' on ${ownerSym.fullName}: annotation " +
          s"scanning $NotAnObjectHint."
      )
    val moduleSym = ownerSym.companionModule // module class -> its module value (the Ref target)
    Select(Ref(moduleSym), methodSym).etaExpand(Symbol.spliceOwner).asExprOf[Any]

  def stripTerm(using quotes: Quotes)(term: quotes.reflect.Term): quotes.reflect.Term =
    import quotes.reflect.*
    term match {
      case Inlined(_, _, inner) => stripTerm(inner)
      case Typed(inner, _) => stripTerm(inner)
      case Block(_, inner) => stripTerm(inner)
      case _ => term
    }

  /** Parses a List[String] from an annotation argument term.
    *
    * Handles list literals, `::` chains, SeqLiteral, and Nil.
    */
  private def parseListString(using quotes: Quotes)(argTerm: quotes.reflect.Term): List[String] =
    import quotes.reflect.*

    def loop(term: Term): List[String] = term match {
      case Inlined(_, _, inner) => loop(inner)
      case Typed(inner, _) => loop(inner)
      case Repeated(elems, _) =>
        elems.flatMap(loop)
      case Block(stats, expr) =>
        val statStrings = stats.collect { case ValDef(_, _, Some(rhs)) => loop(rhs) }.flatten
        statStrings ++ loop(expr)
      case Apply(_, elems) =>
        elems.flatMap(loop)
      case Literal(StringConstant(item)) =>
        List(item)
      case Select(_, "Nil") | Ident("Nil") =>
        Nil
      case _ => Nil
    }

    loop(argTerm)

  // Helper to parse @Prompt annotation arguments
  def parsePromptParams(using quotes: Quotes)(
      term: quotes.reflect.Term
  ): (Option[String], Option[String]) =
    import quotes.reflect.*

    var promptName: Option[String] = None
    var promptDesc: Option[String] = None

    term match {
      case Apply(Select(New(_), _), argTerms) =>
        argTerms.foreach {
          case NamedArg("name", valueTerm) =>
            promptName = parseOptionStringLiteral(valueTerm, "@Prompt(name)")
          case NamedArg("description", valueTerm) =>
            promptDesc = parseOptionStringLiteral(valueTerm, "@Prompt(description)")
          case _ => ()
        }
      case _ => ()
    }
    (promptName, promptDesc)

  /** Parse the `@Param` annotation of a `@Prompt` method parameter into `(description, required)`.
    *
    * `required` defaults to `!optionalUnlessStated`. The caller passes `true` for an `Option[T]`
    * parameter and for a parameter whose Scala default the generated handler applies
    * ([[appliedDefaultGetters]]): such a parameter is optional whether or not it carries a
    * `@Param`, and only an explicit `required = true` re-requires it (TJC-2334, TJC-5117).
    */
  def parsePromptParamArgs(using quotes: Quotes)(
      paramAnnotOpt: Option[quotes.reflect.Term],
      optionalUnlessStated: Boolean
  ): (Option[String], Boolean) =
    import quotes.reflect.*

    paramAnnotOpt match {
      case Some(annotTerm) =>
        var paramDesc: Option[String] = None
        var paramRequired: Boolean = !optionalUnlessStated
        var descriptionSetPositionally = false
        var requiredSetByName = false

        annotTerm match {
          case Apply(_, args) =>
            args.foreach {
              // Named description
              case NamedArg("description", valueTerm) =>
                stripTerm(valueTerm) match {
                  case Literal(StringConstant(s)) => paramDesc = Some(s)
                  case _ => ()
                }
              // Named required
              case NamedArg("required", valueTerm) =>
                stripTerm(valueTerm) match {
                  case Literal(BooleanConstant(b)) =>
                    paramRequired = b
                    requiredSetByName = true
                  case _ => ()
                }
              // Positional description/required handling
              case term =>
                stripTerm(term) match {
                  case Literal(StringConstant(s)) if paramDesc.isEmpty =>
                    paramDesc = Some(s)
                    descriptionSetPositionally = true
                  case Literal(BooleanConstant(b))
                      if descriptionSetPositionally && !requiredSetByName =>
                    paramRequired = b
                  case _ => ()
                }
            }
          case _ => () // Ignore if annotation term is not an Apply
        }
        (paramDesc, paramRequired)
      case None => (None, !optionalUnlessStated) // Defaults if no @Param
    }

  /** Extract the `@Param` annotation from a method parameter symbol, if present. */
  def extractParamAnnotation(using quotes: Quotes)(
      sym: quotes.reflect.Symbol
  ): Option[quotes.reflect.Term] =
    extractAnnotation[com.tjclp.fastmcp.core.Param](sym)

  /** Parse the `@Param` annotation of a `@Tool` method parameter or a typed-request case-class
    * field into `(description, examples, required, schema)`.
    *
    * `required` defaults to `!optionalUnlessStated`. The caller passes `true` for an `Option[T]`
    * and for a parameter or input field whose Scala default is applied when the argument is omitted
    * ([[appliedDefaultGetters]] for a method parameter, [[decodedDefaultFields]] for a case-class
    * field). A description-only `@Param` therefore never re-requires such a parameter; only an
    * explicit `required = true` does (TJC-2334, TJC-5117).
    */
  def parseToolParam(using quotes: Quotes)(
      paramAnnotOpt: Option[quotes.reflect.Term],
      optionalUnlessStated: Boolean
  ): (Option[String], List[String], Boolean, Option[String]) =
    import quotes.reflect.*

    paramAnnotOpt match {
      case Some(annotTerm) =>
        var paramDesc: Option[String] = None
        var paramExamples: List[String] = Nil
        var paramRequired: Boolean = !optionalUnlessStated
        var paramSchema: Option[String] = None
        var examplesSetByName = false
        var requiredSetByName = false
        var schemaSetByName = false

        annotTerm match {
          case Apply(_, args) =>
            var positionalIndex = 0
            args.foreach {
              // Named description
              case NamedArg("description", valueTerm) =>
                stripTerm(valueTerm) match {
                  case Literal(StringConstant(s)) => paramDesc = Some(s)
                  case _ => ()
                }
              // Named examples (List[String])
              case NamedArg("examples", valueTerm) =>
                paramExamples = parseListString(valueTerm)
                examplesSetByName = true
              // Named required
              case NamedArg("required", valueTerm) =>
                stripTerm(valueTerm) match {
                  case Literal(BooleanConstant(b)) =>
                    paramRequired = b
                    requiredSetByName = true
                  case _ => ()
                }
              // Named schema
              case NamedArg("schema", valueTerm) =>
                paramSchema = parseSchemaLiteral(valueTerm)
                schemaSetByName = true
              // Positional args: description, examples, required, schema
              case term =>
                positionalIndex match {
                  case 0 =>
                    stripTerm(term) match {
                      case Literal(StringConstant(s)) if paramDesc.isEmpty =>
                        paramDesc = Some(s)
                      case _ => ()
                    }
                  case 1 if !examplesSetByName =>
                    val parsed = parseListString(term)
                    if parsed.nonEmpty then paramExamples = parsed
                  case 2 if !requiredSetByName =>
                    stripTerm(term) match {
                      case Literal(BooleanConstant(b)) => paramRequired = b
                      case _ => ()
                    }
                  case 3 if !schemaSetByName =>
                    paramSchema = parseSchemaLiteral(term)
                  case _ => ()
                }
                positionalIndex += 1
            }
          case _ => () // Ignore if annotation term is not an Apply
        }
        (paramDesc, paramExamples, paramRequired, paramSchema)
      case None => (None, Nil, !optionalUnlessStated, None) // Defaults if no @Param
    }

  /** The literal of `@Param(schema = ...)`, checked at expansion time: it replaces the parameter's
    * derived JSON Schema, so it has to be JSON and a schema (an object, or `true` / `false`).
    * Anything else aborts compilation at the argument. Before, a literal that did not parse was
    * dropped without a word and the derived property was advertised instead (C2.21).
    */
  private def parseSchemaLiteral(using quotes: Quotes)(
      argTerm: quotes.reflect.Term
  ): Option[String] =
    import quotes.reflect.*
    parseOptionStringLiteral(argTerm, "@Param(schema)").map { literal =>
      schemaLiteralProblem(literal).foreach(problem => report.errorAndAbort(problem, argTerm.pos))
      literal
    }

  /** Why `literal` cannot be used as a `@Param(schema)` fragment, if it cannot. */
  private[macros] def schemaLiteralProblem(literal: String): Option[String] =
    val example = """{"type": "string", "enum": ["a", "b"]}"""
    literal.fromJson[Json] match
      case Left(error) =>
        Some(
          s"@Param(schema) is not valid JSON: $error. The literal replaces the parameter's " +
            s"derived JSON Schema, so it must be a JSON object such as $example."
        )
      case Right(schema: Json.Obj) =>
        EmbeddedSchema.dangling(schema).headOption.map { reference =>
          s"@Param(schema) has a $$ref to '$reference', which is not in the fragment. A local " +
            "reference points into the fragment it is written in, not into the tool's schema: " +
            "write the definition into the fragment."
        }
      case Right(_: Json.Bool) => None
      case Right(other) =>
        val kind = other match
          case _: Json.Str => "a JSON string"
          case _: Json.Num => "a JSON number"
          case _: Json.Arr => "a JSON array"
          case _ => "null"
        Some(
          s"@Param(schema) must be a JSON Schema, that is a JSON object such as $example " +
            s"(or true / false), but the literal is $kind."
        )

  /** The literal of a `meta` / `contentsMeta` annotation argument, checked at expansion time: it is
    * a `_meta` value, so it has to be a JSON object. Anything else aborts compilation at the
    * argument. `what` names the argument in the diagnostic, e.g. `@Tool(meta)`.
    */
  private def parseMetaLiteral(using quotes: Quotes)(
      argTerm: quotes.reflect.Term,
      what: String
  ): Option[String] =
    import quotes.reflect.*
    parseOptionStringLiteral(argTerm, what).map { literal =>
      metaLiteralProblem(what, literal).foreach(problem =>
        report.errorAndAbort(problem, argTerm.pos)
      )
      literal
    }

  /** Why `literal` cannot be used as the `_meta` object `what` names, if it cannot. */
  private[macros] def metaLiteralProblem(what: String, literal: String): Option[String] =
    val example = """{"com.example/owner": "search"}"""
    literal.fromJson[Json] match
      case Left(error) =>
        Some(
          s"$what is not valid JSON: $error. The literal is sent as a `_meta` value, so it must " +
            s"be a JSON object such as $example."
        )
      case Right(_: Json.Obj) => None
      case Right(other) =>
        val kind = other match
          case _: Json.Str => "a JSON string"
          case _: Json.Num => "a JSON number"
          case _: Json.Arr => "a JSON array"
          case _: Json.Bool => "a JSON boolean"
          case _ => "null"
        Some(
          s"$what must be a JSON object such as $example, because it is sent as a `_meta` " +
            s"value, but the literal is $kind."
        )

  /** The `meta` literal of a `@Tool` annotation (validated; see [[parseMetaLiteral]]). */
  def parseToolMeta(using quotes: Quotes)(term: quotes.reflect.Term): Option[String] =
    import quotes.reflect.*
    var meta: Option[String] = None
    term match
      case Apply(Select(New(_), _), argTerms) =>
        argTerms.zipWithIndex.foreach {
          case (NamedArg("meta", valueTerm), _) => meta = parseMetaLiteral(valueTerm, "@Tool(meta)")
          case (NamedArg(_, _), _) => ()
          // Constructor position of `meta`, the sixteenth parameter.
          case (valueTerm, 15) => meta = parseMetaLiteral(valueTerm, "@Tool(meta)")
          case _ => ()
        }
      case _ => ()
    meta

  /** The `(meta, contentsMeta)` literals of a `@Resource` annotation (validated; see
    * [[parseMetaLiteral]]).
    */
  def parseResourceMeta(using quotes: Quotes)(
      term: quotes.reflect.Term
  ): (Option[String], Option[String]) =
    import quotes.reflect.*
    var meta: Option[String] = None
    var contentsMeta: Option[String] = None
    term match
      case Apply(Select(New(_), _), argTerms) =>
        argTerms.zipWithIndex.foreach {
          case (NamedArg("meta", valueTerm), _) =>
            meta = parseMetaLiteral(valueTerm, "@Resource(meta)")
          case (NamedArg("contentsMeta", valueTerm), _) =>
            contentsMeta = parseMetaLiteral(valueTerm, "@Resource(contentsMeta)")
          case (NamedArg(_, _), _) => ()
          // Constructor positions of `meta` and `contentsMeta`, after `mimeType`.
          case (valueTerm, 4) => meta = parseMetaLiteral(valueTerm, "@Resource(meta)")
          case (valueTerm, 5) =>
            contentsMeta = parseMetaLiteral(valueTerm, "@Resource(contentsMeta)")
          case _ => ()
        }
      case _ => ()
    (meta, contentsMeta)

  /** The `_meta` object of a `meta` / `contentsMeta` literal, read when the expanded registration
    * runs. The literal was checked when the annotation was expanded ([[metaLiteralProblem]]), so a
    * failure here means the two disagree. Called by code the `@Tool` / `@Resource` macros expand:
    * its signature is a link target of every program compiled against this release.
    */
  def metaFromLiteral(literal: String): Map[String, Json] =
    literal.fromJson[Json] match
      case Right(Json.Obj(fields)) => fields.toMap
      case other =>
        throw new IllegalStateException(s"A meta literal is not a JSON object: $literal ($other)")

  // Called by expanded code: the schema and server internals below are package-private, which code
  // outside this package reaches through here.

  /** See [[EmbeddedSchema.mark]]. */
  def embeddedSchema(document: Json): Json = EmbeddedSchema.mark(document)

  /** See [[EmbeddedSchema.resolve]]. */
  def completeSchema(schema: Json): Json = EmbeddedSchema.resolve(schema)

  /** What an annotated handler decodes its arguments with: the server's own limits. */
  def decodeContextOf(server: McpServerCore[?]): McpDecodeContext = server.annotatedDecodeContext

  /** The description a Scaladoc comment contributes when `description` is not written on the
    * annotation: its first paragraph as one line of text. `raw` is the comment as the compiler
    * hands it over, delimiters included. The opening and closing comment markers and the leading
    * asterisk of each line are removed; the text ends at the first blank line, the first `@tag`
    * line or the first code block (three opening braces), whichever comes first; the lines of the
    * paragraph are joined with a space. Inline markup (wiki links, backticks) is left as written.
    * `None` when nothing is left. Before, the whole raw comment went on the wire (C2.20).
    */
  private[macros] def cookDocstring(raw: String): Option[String] =
    val body = raw.trim.stripPrefix("/**").stripSuffix("*/")
    val lines = body.linesIterator.map { line =>
      val trimmed = line.trim
      if trimmed.startsWith("*") then trimmed.drop(1).trim else trimmed
    }.toList
    val paragraph = lines
      .dropWhile(_.isEmpty)
      .takeWhile(line => line.nonEmpty && !line.startsWith("@") && !line.startsWith("{{{"))
    Some(paragraph.mkString(" ").trim).filter(_.nonEmpty)

  /** [[cookDocstring]] of the Scaladoc comment of `sym`, when the compiler has one. */
  def docDescription(using quotes: Quotes)(sym: quotes.reflect.Symbol): Option[String] =
    sym.docstring.flatMap(cookDocstring)

  /** The parameters of `methodSym`'s first parameter list whose Scala default the generated handler
    * applies when the argument is omitted, by name, with the compiler-generated
    * `<method>$default$N` getter (`N` is the 1-based parameter position; the getter is declared
    * next to the method, in the same class).
    *
    * This is the ONE definition of "has an applied default" for annotated methods:
    * `MapToFunctionMacro` reads the getters from it to build the handler, and the `@Tool` /
    * `@Prompt` processors read its keys to decide what the advertised schema may call optional, so
    * the two cannot disagree. A parameter qualifies only when
    *   - the method is a member of an object — the sole shape `scanAnnotations` registers, and the
    *     one that gives the getter a stable qualifier (`Ref(module)`, `Outer.this.module` for a
    *     class-nested object);
    *   - the parameter is flagged `HasDefault` on the method's OWN symbol (pickled, so it survives
    *     separate compilation), never a same-named sibling overload's getter;
    *   - the getter is nullary — a default in a FIRST parameter list cannot depend on other
    *     parameters, so a getter with parameters means the method is polymorphic and is left to the
    *     runtime "missing argument" failure.
    */
  def appliedDefaultGetters(using quotes: Quotes)(
      methodSym: quotes.reflect.Symbol
  ): Map[String, quotes.reflect.Symbol] =
    import quotes.reflect.*
    val owner = methodSym.owner
    if !(owner.isClassDef && owner.flags.is(Flags.Module)) then Map.empty
    else
      methodSym.paramSymss.headOption
        .getOrElse(Nil)
        .zipWithIndex
        .flatMap {
          case (pSym, idx) if pSym.flags.is(Flags.HasDefault) =>
            owner.declaredMethod(s"${methodSym.name}$$default$$${idx + 1}") match
              case getter :: Nil if getter.paramSymss.isEmpty => Some(pSym.name -> getter)
              case _ => None
          case _ => None
        }
        .toMap

  /** The fields of the case class `classSym` that a derived zio-json decoder fills with the Scala
    * default when the key is absent.
    *
    * Mirrors the lookup zio-json's derivation performs (magnolia `Macro.defaultValue`): the
    * primary-constructor value parameters, numbered from 1 across all parameter lists, each with a
    * `<init>$default$N` getter declared on the companion class. `HasDefault` on the constructor
    * parameter itself is required as well (pickled), so a hand-written companion `apply` overload
    * with defaults cannot stand in for a field that has none.
    */
  def decodedDefaultFields(using quotes: Quotes)(classSym: quotes.reflect.Symbol): Set[String] =
    import quotes.reflect.*
    val companion = classSym.companionClass
    classSym.primaryConstructor.paramSymss.flatten
      .filter(_.isValDef)
      .zipWithIndex
      .collect {
        case (param, idx)
            if param.flags.is(Flags.HasDefault) && !companion.isNoSymbol &&
              companion.declaredMethod(s"$$lessinit$$greater$$default$$${idx + 1}").nonEmpty =>
          param.name
      }
      .toSet

  /** The `@Param` of the case field `fieldSym` of `ownerTpe`, parsed, or `None` without one.
    *
    * The annotation is read from the field or, failing that, from the primary-constructor parameter
    * of the same name. `input` selects the rule for a field with a Scala default: for a type a
    * client SENDS (`input = true`) the decoder fills an absent defaulted field, so it is optional
    * unless `@Param(required = true)` is written. For a type the server WRITES (`input = false`, an
    * `outputSchema`) the encoder always emits the field, so a default changes nothing. `required =
    * false` on a field that is neither an `Option` nor defaulted aborts.
    */
  def fieldParamMetadata(using Quotes)(
      ownerTpe: quotes.reflect.TypeRepr,
      fieldSym: quotes.reflect.Symbol,
      input: Boolean
  ): Option[ParamMetadata] =
    import quotes.reflect.*

    val ownerSym = ownerTpe.typeSymbol
    val ctorParams = ownerSym.primaryConstructor.paramSymss.flatten
    val annotation = extractAnnotation[com.tjclp.fastmcp.core.Param](fieldSym).orElse {
      ctorParams
        .find(_.name == fieldSym.name)
        .flatMap(param => extractAnnotation[com.tjclp.fastmcp.core.Param](param))
    }
    annotation.map { annot =>
      val fieldTpe = ownerTpe.memberType(fieldSym)
      val isOption = fieldTpe <:< TypeRepr.of[Option[?]]
      val defaulted = input && decodedDefaultFields(ownerSym).contains(fieldSym.name)
      val (desc, examples, required, schema) = parseToolParam(Some(annot), isOption || defaulted)
      if !required then
        // `HasDefault` lives on the primary-constructor parameter itself (pickled), so a
        // hand-written companion `apply` overload with defaults can no longer satisfy the gate on
        // behalf of a field that has none.
        val hasDefault =
          ctorParams.find(_.name == fieldSym.name).exists(_.flags.is(Flags.HasDefault))
        if !isOption && !hasDefault then
          report.errorAndAbort(
            s"Field '${fieldSym.name}' in typed request ${ownerSym.name} is marked as required=false " +
              s"but is not an Option type and has no default value. " +
              s"Use Option[${fieldTpe.show(using Printer.TypeReprShortCode)}] or provide a " +
              "default value."
          )
      ParamMetadata(desc, examples, required, schema)
    }

  /** The `uri` of a `@Resource`: a string literal or a `final val` constant. Anything else aborts
    * with that cause; it used to fall through to "must have a 'uri' parameter", which the
    * annotation plainly had.
    */
  private def parseUriLiteral(using quotes: Quotes)(argTerm: quotes.reflect.Term): String =
    import quotes.reflect.*
    constantOf(argTerm) { case StringConstant(s) => s }.getOrElse {
      report.errorAndAbort(
        s"@Resource(uri) must be a string literal (or a `final val` constant), but was " +
          s"`${stripTerm(argTerm).show}`. Annotation arguments are read at compile time, and the " +
          "URI decides whether the resource is static or a template.",
        argTerm.pos
      )
    }

  // Helper to parse @Resource annotation arguments
  def parseResourceParams(using quotes: Quotes)(
      term: quotes.reflect.Term
  ): (String, Option[String], Option[String], Option[String]) =
    import quotes.reflect.*

    var uri: String = ""
    var resourceName: Option[String] = None
    var resourceDesc: Option[String] = None
    var mimeType: Option[String] = None

    // Typed annotation trees are argument-complete and in constructor order (`uri`, `name`,
    // `description`, `mimeType`); named arguments stay `NamedArg`, omitted ones are default getters.
    term match {
      case Apply(Select(New(_), _), argTerms) =>
        argTerms.zipWithIndex.foreach {
          case (NamedArg("uri", valueTerm), _) => uri = parseUriLiteral(valueTerm)
          case (NamedArg("name", valueTerm), _) =>
            resourceName = parseOptionStringLiteral(valueTerm, "@Resource(name)")
          case (NamedArg("description", valueTerm), _) =>
            resourceDesc = parseOptionStringLiteral(valueTerm, "@Resource(description)")
          case (NamedArg("mimeType", valueTerm), _) =>
            mimeType = parseOptionStringLiteral(valueTerm, "@Resource(mimeType)")
          case (NamedArg(_, _), _) => ()
          case (valueTerm, 0) => uri = parseUriLiteral(valueTerm)
          case (valueTerm, 1) =>
            resourceName = parseOptionStringLiteral(valueTerm, "@Resource(name)")
          case (valueTerm, 2) =>
            resourceDesc = parseOptionStringLiteral(valueTerm, "@Resource(description)")
          case (valueTerm, 3) =>
            mimeType = parseOptionStringLiteral(valueTerm, "@Resource(mimeType)")
          case _ => ()
        }
      case _ => ()
    }
    if uri.isEmpty then report.errorAndAbort("@Resource annotation must have a 'uri' parameter.")
    (uri, resourceName, resourceDesc, mimeType)

  /** Name of the annotation constructor's default getters (`<init>$default$N`), which appear
    * positionally in a typed annotation tree wherever an argument was omitted.
    */
  private val AnnotationDefaultGetterPrefix = "$lessinit$greater$default$"

  /** Classify an `Option[?]`-typed annotation argument. `Some(None)` is the `None` literal or an
    * omitted argument (every `Option` parameter of `@Tool` / `@Prompt` / `@Resource` / `@Param`
    * defaults to `None`); `Some(Some(inner))` is `Some(inner)` / `Option(inner)` / `new
    * Some(inner)` in any qualified or type-applied spelling; `None` is an unrecognised shape.
    */
  private def optionArgShape(using quotes: Quotes)(
      argTerm: quotes.reflect.Term
  ): Option[Option[quotes.reflect.Term]] =
    import quotes.reflect.*
    val optionModule = Symbol.requiredModule("scala.Option")
    val someClass = Symbol.requiredClass("scala.Some")

    def isOptionFactory(fn: Term): Boolean =
      val callee = fn match
        case TypeApply(f, _) => f
        case f => f
      callee match
        case Select(qual, "apply") =>
          val q = qual.tpe.termSymbol
          q == defn.SomeModule || q == optionModule
        case Select(New(tpt), "<init>") => tpt.tpe.typeSymbol == someClass
        case _ => false

    stripTerm(argTerm) match
      case Apply(fn, List(inner)) if isOptionFactory(fn) => Some(Some(inner))
      case t if t.symbol == defn.NoneModule || t.tpe.termSymbol == defn.NoneModule => Some(None)
      case t if t.symbol.exists && t.symbol.name.startsWith(AnnotationDefaultGetterPrefix) =>
        Some(None)
      case _ => None

  /** A compile-time constant carried by `term`: a literal, or a `final val` whose type is the
    * constant itself (`ConstantType`). Anything else is not statically known.
    */
  def constantOf[C](using quotes: Quotes)(term: quotes.reflect.Term)(
      pf: PartialFunction[quotes.reflect.Constant, C]
  ): Option[C] =
    import quotes.reflect.*
    stripTerm(term) match
      case Literal(c) => pf.lift(c)
      case t =>
        t.tpe.widenTermRefByName.dealias match
          case ConstantType(c) => pf.lift(c)
          case _ => None

  /** Parse a literal `Option[C]` annotation argument or ABORT compilation. Annotation arguments are
    * read at expansion time, so a non-literal payload (`Some(someVal)`) cannot be honoured; failing
    * loudly keeps the registered name / hint provenance explicit instead of silently falling back
    * to a default (F4 / TJC-2298). `what` names the argument in the diagnostic, e.g. `@Tool(name)`.
    */
  private def parseOptionLiteral[C](using quotes: Quotes)(
      argTerm: quotes.reflect.Term,
      what: String,
      payloadType: String
  )(pf: PartialFunction[quotes.reflect.Constant, C]): Option[C] =
    import quotes.reflect.*
    def fail(t: Term): Nothing =
      report.errorAndAbort(
        s"$what must be a literal Option[$payloadType] — Some(<literal>), Option(<literal>) or None " +
          s"— but was `${t.show}`. Annotation arguments are read at compile time, so only literals " +
          "(or `final val` constants) can be used here.",
        argTerm.pos
      )
    optionArgShape(argTerm) match
      case Some(None) => None
      case Some(Some(inner)) => Some(constantOf(inner)(pf).getOrElse(fail(inner)))
      case None => fail(argTerm)

  /** Literal `Option[String]` annotation argument (see [[parseOptionLiteral]]). */
  private[macros] def parseOptionStringLiteral(using quotes: Quotes)(
      argTerm: quotes.reflect.Term,
      what: String
  ): Option[String] =
    import quotes.reflect.*
    parseOptionLiteral(argTerm, what, "String") { case StringConstant(s) => s }

  /** Literal `Option[Boolean]` annotation argument (see [[parseOptionLiteral]]). */
  private def parseOptionBooleanLiteral(using quotes: Quotes)(
      argTerm: quotes.reflect.Term,
      what: String
  ): Option[Boolean] =
    import quotes.reflect.*
    parseOptionLiteral(argTerm, what, "Boolean") { case BooleanConstant(b) => b }

  /** Extract MCP ToolAnnotation hints from a @Tool annotation term.
    *
    * The trailing `taskSupport` slot carries the raw string value (`"forbidden"` | `"optional"` |
    * `"required"`) for the experimental Tasks feature; the caller validates it.
    */
  def parseToolAnnotationHints(using quotes: Quotes)(
      term: quotes.reflect.Term
  ): (
      Option[String],
      Option[Boolean],
      Option[Boolean],
      Option[Boolean],
      Option[Boolean],
      Option[Boolean],
      Option[String]
  ) =
    import quotes.reflect.*

    var title: Option[String] = None
    var readOnlyHint: Option[Boolean] = None
    var destructiveHint: Option[Boolean] = None
    var idempotentHint: Option[Boolean] = None
    var openWorldHint: Option[Boolean] = None
    var returnDirect: Option[Boolean] = None
    var taskSupport: Option[String] = None

    term match {
      case Apply(Select(New(_), _), argTerms) =>
        argTerms.foreach {
          case NamedArg("title", valueTerm) =>
            title = parseOptionStringLiteral(valueTerm, "@Tool(title)")
          case NamedArg("readOnlyHint", valueTerm) =>
            readOnlyHint = parseOptionBooleanLiteral(valueTerm, "@Tool(readOnlyHint)")
          case NamedArg("destructiveHint", valueTerm) =>
            destructiveHint = parseOptionBooleanLiteral(valueTerm, "@Tool(destructiveHint)")
          case NamedArg("idempotentHint", valueTerm) =>
            idempotentHint = parseOptionBooleanLiteral(valueTerm, "@Tool(idempotentHint)")
          case NamedArg("openWorldHint", valueTerm) =>
            openWorldHint = parseOptionBooleanLiteral(valueTerm, "@Tool(openWorldHint)")
          case NamedArg("returnDirect", valueTerm) =>
            returnDirect = parseOptionBooleanLiteral(valueTerm, "@Tool(returnDirect)")
          case NamedArg("taskSupport", valueTerm) =>
            taskSupport = parseOptionStringLiteral(valueTerm, "@Tool(taskSupport)")
          case _ => ()
        }
      case _ => ()
    }
    (
      title,
      readOnlyHint,
      destructiveHint,
      idempotentHint,
      openWorldHint,
      returnDirect,
      taskSupport
    )

  // Helper method to invoke a function (runtime)
  // Delegates to RefResolver, which matches on FunctionN arity (no reflection — see its scaladoc)
  def invokeFunctionWithArgs(function: Any, args: List[Any]): Any =
    RefResolver.invokeFunctionWithArgs(function, args)

  /** Effect shape detected on an annotated method's dealiased return type.
    *
    * Drives whether the macro-generated handler treats the method result as a pure value (wrap in
    * `ZIO.attempt`) or as an effect that must be flattened (`ZIO`, `Try`, `Either[Throwable, _]`).
    * Mirrors the typed-contract `ToHandlerEffect` typeclass.
    */
  private[macros] enum EffectShape:
    case Pure, Zio, TryEffect, EitherThrowable

  /** Classify the return type of a `@Tool` / `@Resource` / `@Prompt` method.
    *
    * `ZIO` returns are accepted for any environment `R`. The annotation processors emit handlers
    * typed at `ContextualToolHandler[R]` so the surrounding server's `R` (set at construction time
    * via `McpServer.typed[R](...)`) is checked by Scala's normal type system against each method's
    * requirement. Providing the layer happens at `server.runHttp[R]().provide(...)`.
    */
  private[macros] def detectEffectShape(using quotes: Quotes)(
      methodSym: quotes.reflect.Symbol
  ): EffectShape =
    import quotes.reflect.*

    val resType = (methodSym.termRef.widenTermRefByName match
      case mt: MethodType => mt.resType
      case other => other
    ).dealias

    val zioSym = TypeRepr.of[zio.ZIO].typeSymbol
    if resType.baseClasses.contains(zioSym) then EffectShape.Zio
    else if resType <:< TypeRepr.of[scala.util.Try[Any]] then EffectShape.TryEffect
    else if resType <:< TypeRepr.of[Either[Throwable, Any]] then EffectShape.EitherThrowable
    else EffectShape.Pure

  /** Extract the `R` type argument from a method that returns `ZIO[R, E, A]`. Returns `None` for
    * non-ZIO returns (the processor uses `Any` in that case — the handler doesn't require an
    * environment).
    */
  private[macros] def extractZioRequirement(using quotes: Quotes)(
      methodSym: quotes.reflect.Symbol
  ): Option[quotes.reflect.TypeRepr] =
    import quotes.reflect.*

    val resType = (methodSym.termRef.widenTermRefByName match
      case mt: MethodType => mt.resType
      case other => other
    ).dealias

    val zioSym = TypeRepr.of[zio.ZIO].typeSymbol
    if resType.baseClasses.contains(zioSym) then
      resType.baseType(zioSym) match
        case AppliedType(_, args) if args.length == 3 => Some(args.head)
        case _ => None
    else None

  /** Takes a JSON schema potentially containing `$defs` and `$ref` and returns a new JSON schema
    * where all references are resolved and inlined. Retained for callers migrating hand-written
    * schemas; native derivation itself emits schemas without references.
    */
  def resolveJsonRefs(inputJson: Json): Json =
    val definitions = inputJson.asObject
      .flatMap(_.get("$defs"))
      .flatMap(_.asObject)
      .fold(Map.empty[String, Json])(_.toMap)

    def resolve(currentJson: Json): Json =
      currentJson match
        case obj: Json.Obj =>
          obj.get("$ref").flatMap(_.asString) match
            case Some(refPath) =>
              definitions.get(refPath.split('/').last).fold(currentJson)(resolve)
            case None =>
              Json.Obj(
                obj.fields
                  .filterNot(_._1 == "$defs")
                  .map { case (name, value) => name -> resolve(value) }
              )
        case array: Json.Arr => Json.Arr(array.elements.map(resolve))
        case scalar => scalar

    val rootWithoutDefinitions = inputJson.asObject
      .map(_.remove("$defs").remove("$schema"))
      .getOrElse(inputJson)
    resolve(rootWithoutDefinitions)

  /** Injects param descriptions (from @Param annotations) into the top-level "properties" fields of
    * the JSON schema. Returns a new Json with descriptions added.
    */
  def injectParamDescriptions(schemaJson: Json, descriptionMap: Map[String, String]): Json =
    val updatedProperties = for
      schemaObject <- schemaJson.asObject
      properties <- schemaObject.get("properties").flatMap(_.asObject)
    yield Json.Obj(
      properties.fields.map { case (fieldName, fieldJson) =>
        val updatedField = descriptionMap.get(fieldName) match
          case Some(description) =>
            fieldJson.asObject
              .map(replaceField(_, "description", Json.Str(description)))
              .getOrElse(fieldJson)
          case None => fieldJson
        fieldName -> updatedField
      }
    )

    (schemaJson.asObject, updatedProperties) match
      case (Some(schemaObject), Some(properties)) =>
        replaceField(schemaObject, "properties", properties)
      case _ => schemaJson

  /** Injects all @Param metadata into JSON schema properties.
    *   - description: Added to each property object
    *   - examples: Added as array to each property object (JSON Schema format)
    *   - required: Updates top-level "required" array
    *   - schema: Replaces the derived property with the custom schema, keeping the description and
    *     examples above unless the custom schema states its own
    *
    * The result is a complete schema: the local references of embedded fragments are resolved.
    */
  def injectParamMetadata(schemaJson: Json, metadataMap: Map[String, ParamMetadata]): Json =
    if metadataMap.isEmpty then schemaJson
    else
      val currentRequired = stringArrayField(schemaJson, "required").toSet
      val updatedRequired = metadataMap.foldLeft(currentRequired) { case (required, (name, meta)) =>
        if meta.required then required + name else required - name
      }

      schemaJson.asObject match
        case Some(schemaObject) =>
          val updatedProperties =
            schemaObject.get("properties").flatMap(_.asObject).map { properties =>
              Json.Obj(properties.fields.map { case (fieldName, fieldJson) =>
                val updatedField = metadataMap.get(fieldName) match
                  case Some(meta) => applyMetadata(fieldJson, meta)
                  case None => fieldJson
                fieldName -> updatedField
              })
            }
          EmbeddedSchema.resolve(
            withPropertiesAndRequired(schemaObject, updatedProperties, updatedRequired)
          )
        case None => schemaJson

  /** Recursively injects `@Param` metadata collected from typed request fields into an already
    * generated JSON schema. Called by code that 1.0.0 to 1.3.0 expanded.
    */
  def injectSchemaMetadata(schemaJson: Json, metadataNode: SchemaMetadataNode): Json =
    EmbeddedSchema.resolve(injectMetadataNode(schemaJson, metadataNode))

  private def injectMetadataNode(schemaJson: Json, metadataNode: SchemaMetadataNode): Json =
    val withOwnMetadata = metadataNode.metadata.fold(schemaJson)(applyMetadata(schemaJson, _))

    if metadataNode.metadata.exists(_.schema.isDefined) then withOwnMetadata
    else
      // Option fields render as {"anyOf":[inner, {"type":"null"}]}: the annotatable structure
      // (properties/items) lives inside the branches, so descend with the structural part of the
      // node (own metadata is already applied at the wrapper level above).
      val hasStructure = withOwnMetadata.asObject.exists(o =>
        o.get("properties").isDefined || o.get("items").isDefined
      )
      val anyOfBranches =
        if hasStructure then None
        else withOwnMetadata.asObject.flatMap(_.get("anyOf")).flatMap(_.asArray)
      anyOfBranches match
        case Some(branches) if metadataNode.properties.nonEmpty || metadataNode.items.isDefined =>
          val structuralNode = metadataNode.copy(metadata = None)
          val updated = branches.map(branch => injectMetadataNode(branch, structuralNode))
          replaceField(
            withOwnMetadata.asObject.getOrElse(Json.Obj()),
            "anyOf",
            Json.Arr(updated*)
          )
        case _ => injectStructuralMetadata(withOwnMetadata, metadataNode)

  private def injectStructuralMetadata(
      withOwnMetadata: Json,
      metadataNode: SchemaMetadataNode
  ): Json =
    val withItems = (metadataNode.items, withOwnMetadata.asObject) match
      case (Some(itemNode), Some(schemaObject)) =>
        schemaObject.get("items") match
          case Some(items) =>
            replaceField(schemaObject, "items", injectMetadataNode(items, itemNode))
          case None => withOwnMetadata
      case _ => withOwnMetadata

    withItems.asObject match
      case Some(schemaObject) if metadataNode.properties.nonEmpty =>
        schemaObject.get("properties").flatMap(_.asObject) match
          case Some(properties) =>
            val currentRequired = stringArrayField(withItems, "required").toSet
            val updatedRequired = metadataNode.properties.foldLeft(currentRequired) {
              case (required, (fieldName, childNode)) =>
                childNode.metadata match
                  case Some(meta) if meta.required => required + fieldName
                  case Some(_) => required - fieldName
                  case None => required
            }
            val updatedProperties = Json.Obj(properties.fields.map { case (fieldName, fieldJson) =>
              val updatedField = metadataNode.properties.get(fieldName) match
                case Some(childNode) => injectMetadataNode(fieldJson, childNode)
                case None => fieldJson
              fieldName -> updatedField
            })
            withPropertiesAndRequired(
              schemaObject,
              Some(updatedProperties),
              updatedRequired
            )
          case None => withItems
      case _ => withItems

  /** The property schema with one `@Param` applied.
    *
    * Without a `schema` fragment the description and the examples are written onto the derived
    * property. With one, the fragment replaces the derived property, and the description and the
    * examples of the same `@Param` are added to it where the fragment does not state its own
    * `description` / `examples` (C2.19): what the fragment says wins, and a fragment that is not an
    * object (`true` / `false`) is left as it is. An empty description adds nothing.
    *
    * A fragment on a number that does not say which JSON types it admits keeps the derived `type`
    * ([[keepNumericTypes]]). Its local references are left for `EmbeddedSchema.resolve`, which the
    * caller applies to the complete schema.
    *
    * A fragment that is not JSON cannot come out of a 1.1.0 expansion (`parseSchemaLiteral` aborts
    * on it). A jar expanded by 1.0.x may still carry one; it keeps the 1.0.x outcome, the derived
    * property, so that such a jar starts as it did.
    */
  def applyMetadata(schemaJson: Json, metadata: ParamMetadata): Json =
    def examplesJson: Json = Json.Arr(metadata.examples.map(Json.Str(_))*)
    metadata.schema.flatMap(_.fromJson[Json].toOption) match
      case Some(literal: Json.Obj) =>
        val fragment = EmbeddedSchema.mark(keepNumericTypes(literal, schemaJson, literal)) match
          case marked: Json.Obj => marked
          case _ => literal
        val withDescription = metadata.description.filter(_.trim.nonEmpty) match
          case Some(description) if !fragment.contains("description") =>
            Json.Obj(fragment.fields :+ ("description" -> Json.Str(description)))
          case _ => fragment
        if metadata.examples.nonEmpty && !withDescription.contains("examples") then
          Json.Obj(withDescription.fields :+ ("examples" -> examplesJson))
        else withDescription
      case Some(other) => other
      case None =>
        val baseObject = schemaJson.asObject.getOrElse(Json.Obj())
        val withDescription = metadata.description.fold(baseObject) { description =>
          replaceField(baseObject, "description", Json.Str(description))
        }
        if metadata.examples.nonEmpty then replaceField(withDescription, "examples", examplesJson)
        else withDescription

  /** `fragment` with the derived JSON type wherever it describes a number and names no type.
    *
    * A fragment replaces the derived property, and `{"minimum": 1}` alone admits every string. The
    * decoders of numbers read a number from a string, so the bound could be passed by. Other types
    * need nothing: their decoders do not convert.
    *
    * `derived` is what the fragment replaces. It is followed into `items`, `additionalProperties`
    * and `properties`, where a fragment on a collection, a map or a case class bounds the numbers
    * inside. `document` is the whole fragment, for its references.
    */
  private def keepNumericTypes(fragment: Json, derived: Json, document: Json): Json =
    (fragment, derived) match
      case (own: Json.Obj, replaced: Json.Obj) =>
        val typed = numericType(replaced).fold(own)(addType(own, _, document))
        val inside = present(replaced)
        Json.Obj(typed.fields.map { (key, value) =>
          val kept = (key, value) match
            case ("items" | "additionalProperties", member) =>
              inside.get(key).fold(member)(keepNumericTypes(member, _, document))
            case ("prefixItems", Json.Arr(members)) =>
              inside
                .get("items")
                .fold(value)(d => Json.Arr(members.map(keepNumericTypes(_, d, document))))
            case ("properties", Json.Obj(members)) =>
              val properties = inside.get("properties").flatMap(_.asObject).getOrElse(Json.Obj())
              Json.Obj(members.map { (name, member) =>
                name -> properties.get(name).fold(member)(keepNumericTypes(member, _, document))
              })
            case _ => value
          key -> kept
        })
      case _ => fragment

  /** The schema of the value in `anyOf [X, {"type": "null"}]`, the derived form of an `Option`. */
  private def present(derived: Json.Obj): Json.Obj =
    optionalOf(derived).getOrElse(derived)

  private def optionalOf(derived: Json.Obj): Option[Json.Obj] =
    derived.get("anyOf").flatMap(_.asArray).map(_.toList).collect {
      case List(value: Json.Obj, Json.Obj(nullType))
          if nullType.toList == List("type" -> Json.Str("null")) =>
        value
    }

  /** The `type` of a derived number: `"integer"`, `"number"`, or either with `"null"`. */
  private def numericType(derived: Json.Obj): Option[Json] =
    optionalOf(derived) match
      case Some(value) =>
        numericType(value).map {
          case Json.Arr(types) => Json.Arr((types :+ Json.Str("null")).distinct)
          case one => Json.Arr(one, Json.Str("null"))
        }
      case None => derived.get("type").filter(isNumeric)

  private def isNumeric(kind: Json): Boolean =
    kind match
      case Json.Str(name) => name == "integer" || name == "number"
      case Json.Arr(kinds) =>
        kinds.exists(isNumeric) && kinds.forall(k => isNumeric(k) || k == Json.Str("null"))
      case _ => false

  /** `schema` restricted to `kind`, unless it says itself which types it admits: through `type`,
    * the values of `enum` / `const`, or a subschema that does. In an `anyOf` where one alternative
    * does (a string on purpose, say), the others get the type.
    */
  private def addType(schema: Json.Obj, kind: Json, document: Json): Json.Obj =
    if !statesType(schema, document, Set.empty) then Json.Obj(("type" -> kind) +: schema.fields)
    else
      schema.get("anyOf").flatMap(_.asArray) match
        case Some(alternatives) if !schema.contains("type") =>
          replaceField(
            schema,
            "anyOf",
            Json.Arr(alternatives.map {
              case alternative: Json.Obj => addType(alternative, kind, document)
              case other => other
            })
          )
        case _ => schema

  private def statesType(schema: Json, document: Json, followed: Set[String]): Boolean =
    schema match
      case obj: Json.Obj =>
        obj.fields.exists {
          case ("type" | "enum" | "const", _) => true
          case ("allOf" | "anyOf" | "oneOf", Json.Arr(schemas)) =>
            schemas.exists(statesType(_, document, followed))
          case ("$ref", Json.Str(reference)) if !followed(reference) =>
            EmbeddedSchema
              .locate(document, reference)
              .exists(statesType(_, document, followed + reference))
          case _ => false
        }
      case _ => false

  private def stringArrayField(json: Json, name: String): List[String] =
    json.asObject
      .flatMap(_.get(name))
      .flatMap(_.asArray)
      .fold(List.empty[String])(_.flatMap(_.asString).toList)

  /** Writes `properties` and `required` back. `required` follows the order of `properties`
    * (declaration order); a name that has no property — only possible with a hand-written
    * `required` — goes last, sorted, so the output is deterministic.
    */
  private def withPropertiesAndRequired(
      schemaObject: Json.Obj,
      properties: Option[Json.Obj],
      required: Set[String]
  ): Json.Obj =
    val withProperties = properties.fold(schemaObject)(replaceField(schemaObject, "properties", _))
    if required.nonEmpty then
      val propertyOrder = withProperties
        .get("properties")
        .flatMap(_.asObject)
        .fold(List.empty[String])(_.fields.map(_._1).toList)
      val declared = propertyOrder.filter(required.contains).distinct
      val undeclared = (required -- declared).toList.sorted
      replaceField(
        withProperties,
        "required",
        Json.Arr((declared ++ undeclared).map(Json.Str(_))*)
      )
    else withProperties.remove("required")

  private def replaceField(obj: Json.Obj, name: String, value: Json): Json.Obj =
    if obj.contains(name) then
      Json.Obj(obj.fields.map {
        case (`name`, _) => name -> value
        case field => field
      })
    else Json.Obj(obj.fields :+ (name -> value))
end MacroUtils
