package org.llm4s.caliban

import caliban.{ CalibanError, GraphQL, GraphQLInterpreter, InputValue }
import caliban.CalibanError.ValidationError as CalibanValidationError
import caliban.execution.ExecutionRequest
import caliban.parsing.Parser
import caliban.parsing.adt.Definition.ExecutableDefinition.{ FragmentDefinition, OperationDefinition }
import caliban.parsing.adt.{ Document, OperationType, Selection }
import caliban.wrappers.{ CostEstimation, Wrappers }
import caliban.wrappers.Wrapper.ValidationWrapper
import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.toolapi.{
  NullableSchema,
  ObjectSchema,
  PropertyDefinition,
  RawJsonSchema,
  StringSchema,
  ToolFunction,
  ToolHandlerError,
  ToolRegistry
}
import org.llm4s.types.Result
import org.slf4j.LoggerFactory
import zio.{ Duration as ZDuration, Exit, Runtime, Unsafe, ZIO }

import scala.util.Try

/**
 * Turns a Caliban `GraphQL[Any]` API into tools a model can call, in either of two modes:
 *
 *  1. **Field tools** ([[fieldTools]], [[registry]]): one tool per selected query or mutation field, with its
 *     parameter schema derived from Caliban's introspection schema and its arguments validated strictly before calling.
 *  2. **Query tool** ([[queryTool]]): a single `graphql_query` tool taking a GraphQL query string, validated against
 *     the schema with depth, cost, and operation guards before any resolver runs.
 *
 * Mutations are opt-in in both modes via `CalibanOptions.default.withAllowMutations(true)`. Every validation, parsing,
 * timeout, depth, cost, or resolver failure is returned as a tool error the model can act on; nothing throws.
 */
@Experimental
object CalibanTools {

  /** Default name of the tool returned by [[queryTool]]. */
  val DefaultQueryToolName: String = "graphql_query"

  private val logger   = LoggerFactory.getLogger(getClass)
  private val ToolName = "[a-zA-Z0-9_-]{1,64}".r

  /** Selects a root `Query` field as a tool with the same name as the field. */
  def query(fieldName: String): CalibanTool =
    query(fieldName, fieldName)

  /** Selects a root `Query` field as a tool named `toolName`. */
  def query(toolName: String, fieldName: String): CalibanTool =
    CalibanTool(toolName, fieldName, CalibanOperation.Query, requiresApproval = false)

  /**
   * Selects a root `Mutation` field as a tool with the same name as the field. Requires
   * `CalibanOptions.default.withAllowMutations(true)` when building the tools, and defaults to
   * `requiresApproval = true`.
   */
  def mutation(fieldName: String): CalibanTool =
    mutation(fieldName, fieldName)

  /**
   * Selects a root `Mutation` field as a tool named `toolName`. Requires
   * `CalibanOptions.default.withAllowMutations(true)` when building the tools, and defaults to
   * `requiresApproval = true`.
   */
  def mutation(toolName: String, fieldName: String): CalibanTool =
    CalibanTool(toolName, fieldName, CalibanOperation.Mutation, requiresApproval = true)

  /**
   * The names of the tools that require approval, for an agent's approval middleware:
   * `new ApprovalMiddleware(call => Option.when(gated(call.spec.name))("mutates data"))`.
   */
  def requiringApproval(tools: CalibanTool*): Set[String] =
    tools.filter(_.requiresApproval).map(_.name).toSet

  /**
   * Builds a [[org.llm4s.toolapi.ToolRegistry ToolRegistry]] containing one tool per selected field using [[CalibanOptions.default]].
   *
   * Fails with a `ValidationError` if no tools are selected, any tool name is invalid or repeated, a mutation is
   * selected without opt-in, a field does not exist, a selection is invalid, or an argument type is recursive.
   */
  def registry(api: GraphQL[Any], tools: CalibanTool*): Result[ToolRegistry] =
    registry(api, CalibanOptions.default, tools*)

  /**
   * Builds a [[org.llm4s.toolapi.ToolRegistry ToolRegistry]] containing one tool per selected field using `options`.
   *
   * Fails with a `ValidationError` if no tools are selected, any tool name is invalid or repeated, a mutation is
   * selected without opt-in, a field does not exist, a selection is invalid, or an argument type is recursive.
   */
  def registry(api: GraphQL[Any], options: CalibanOptions, tools: CalibanTool*): Result[ToolRegistry] =
    fieldTools(api, tools, options).flatMap(ToolRegistry.of)

  /**
   * Builds one [[org.llm4s.toolapi.ToolFunction ToolFunction]] per selected query or mutation field using `options`, deriving each tool's parameter
   * schema from Caliban's introspection schema.
   *
   * @param api     the Caliban GraphQL API to expose
   * @param tools   the selected fields (must be non-empty)
   * @param options safety limits and mutation opt-in
   * @return `Right` with the built tools in the order given, or `Left(ValidationError)` listing every problem
   */
  def fieldTools(
    api: GraphQL[Any],
    tools: Seq[CalibanTool],
    options: CalibanOptions = CalibanOptions.default
  ): Result[Seq[ToolFunction[ujson.Value]]] = {
    val optionErrors = options.validate
    val emptyError   = if (tools.isEmpty) List("at least one field tool must be selected") else Nil
    val names        = tools.map(_.name)
    val repeated     = names.diff(names.distinct).distinct.map(n => s"$n: the name is used by more than one tool")
    val preErrors    = optionErrors ++ emptyError ++ repeated
    if (preErrors.nonEmpty) Left(ValidationError("caliban.tools", preErrors))
    else
      for {
        rawInterpreter <- buildInterpreter(api)
        schema <- Introspection
          .fetch(rawInterpreter)
          .left
          .map(msg => ValidationError("caliban.introspection", List(msg)))
        interpreter <- buildInterpreter(guardedApi(api, options))
        built       <- buildAllFieldTools(tools, schema, interpreter, options)
      } yield built
  }

  /**
   * Builds a single tool (named `graphql_query` by default) that accepts a GraphQL query string, optional `variables`
   * object, and optional `operationName`, validates the query against `api`'s schema with depth, cost, and operation
   * guards, and executes it.
   *
   * @param api         the Caliban GraphQL API to query
   * @param options     safety limits (`maxDepth`, `maxCost`, `allowMutations`, `timeout`, `maxOutputChars`)
   * @param name        tool name matching `[a-zA-Z0-9_-]{1,64}`
   * @param description optional custom description shown to the model
   * @return `Right` with the built tool, or `Left(ValidationError)` if `options`, `name`, or the schema is invalid
   */
  def queryTool(
    api: GraphQL[Any],
    options: CalibanOptions = CalibanOptions.default,
    name: String = DefaultQueryToolName,
    description: Option[String] = None
  ): Result[ToolFunction[ujson.Value]] = {
    val nameErrors =
      if (ToolName.matches(name)) Nil else List(s"$name: the name must match [a-zA-Z0-9_-]{1,64}")
    val errors = nameErrors ++ options.validate
    if (errors.nonEmpty) Left(ValidationError("caliban.queryTool", errors))
    else
      buildInterpreter(guardedApi(api, options)).map { interpreter =>
        val mode = if (options.allowMutations) "queries and mutations" else "read-only queries"
        val desc = description.getOrElse(
          s"Executes a GraphQL document against the API ($mode; max depth ${options.maxDepth}, max cost ${options.maxCost})."
        )
        val schema = ObjectSchema[ujson.Value](
          desc,
          Vector(
            PropertyDefinition("query", StringSchema("The GraphQL query document to execute."), required = true),
            PropertyDefinition(
              "variables",
              NullableSchema(
                RawJsonSchema(
                  ujson.Obj(
                    "type"                 -> "object",
                    "description"          -> "Optional JSON object mapping GraphQL variable names to values.",
                    "additionalProperties" -> true
                  )
                )
              ),
              required = false
            ),
            PropertyDefinition(
              "operationName",
              NullableSchema(
                StringSchema("Optional name of the operation to execute when the document defines more than one.")
              ),
              required = false
            )
          )
        )
        ToolFunction[ujson.Value](
          name,
          desc,
          schema,
          args => executeQueryTool(interpreter, args.params, options).left.map(ToolHandlerError.failed)
        )
      }
  }

  private def buildInterpreter(api: GraphQL[Any]): Result[GraphQLInterpreter[Any, CalibanError]] =
    api.interpreterEither.left.map(err => ValidationError("caliban.schema", List(err.msg)))

  private def guardedApi(api: GraphQL[Any], options: CalibanOptions): GraphQL[Any] =
    api
      .withWrapper(operationGuard(options.allowMutations))
      .withWrapper(Wrappers.maxDepth(options.maxDepth))
      .withWrapper(CostEstimation.maxCost(options.maxCost)(CostEstimation.costDirective))
      .withWrapper(Wrappers.timeout(ZDuration.fromNanos(options.timeout.toNanos)))

  private def operationGuard(allowMutations: Boolean): ValidationWrapper[Any] =
    new ValidationWrapper[Any] {
      def wrap[R1 <: Any](
        process: Document => ZIO[R1, CalibanValidationError, ExecutionRequest]
      ): Document => ZIO[R1, CalibanValidationError, ExecutionRequest] =
        doc =>
          process(doc).tap { req =>
            req.operationType match {
              case OperationType.Query =>
                Exit.unit
              case OperationType.Mutation if allowMutations =>
                Exit.unit
              case OperationType.Mutation =>
                ZIO.fail(
                  CalibanValidationError(
                    "Mutations are disabled; only read-only queries are allowed. Enable CalibanOptions.withAllowMutations(true) to run mutations.",
                    ""
                  )
                )
              case OperationType.Subscription =>
                ZIO.fail(
                  CalibanValidationError("Subscriptions are not supported by this tool.", "")
                )
            }
          }
    }

  private def buildAllFieldTools(
    tools: Seq[CalibanTool],
    schema: Introspection.SchemaModel,
    interpreter: GraphQLInterpreter[Any, CalibanError],
    options: CalibanOptions
  ): Result[Seq[ToolFunction[ujson.Value]]] = {
    val built  = tools.map(tool => buildFieldTool(tool, schema, interpreter, options))
    val errors = built.collect { case Left(errs) => errs }.flatten.toList
    if (errors.isEmpty) Right(built.collect { case Right(fn) => fn })
    else Left(ValidationError("caliban.tools", errors))
  }

  private def buildFieldTool(
    tool: CalibanTool,
    schema: Introspection.SchemaModel,
    interpreter: GraphQLInterpreter[Any, CalibanError],
    options: CalibanOptions
  ): Either[List[String], ToolFunction[ujson.Value]] = {
    val nameErrors =
      if (ToolName.matches(tool.name)) Nil else List(s"${tool.name}: the name must match [a-zA-Z0-9_-]{1,64}")
    val mutationErrors =
      if (tool.operation == CalibanOperation.Mutation && !options.allowMutations)
        List(
          s"${tool.name}: mutations are disabled; pass CalibanOptions.default.withAllowMutations(true) to enable them"
        )
      else Nil
    val preErrors = nameErrors ++ mutationErrors
    if (preErrors.nonEmpty) Left(preErrors)
    else {
      val opLabel = tool.operation match {
        case CalibanOperation.Query    => "Query"
        case CalibanOperation.Mutation => "Mutation"
      }
      schema.rootType(tool.operation) match {
        case None =>
          Left(List(s"${tool.name}: the GraphQL API defines no $opLabel type"))
        case Some(root) =>
          root.fields.find(_.name == tool.fieldName) match {
            case None =>
              val available = root.fields.map(_.name).sorted.mkString(", ")
              Left(List(s"${tool.name}: field '${tool.fieldName}' does not exist on $opLabel (available: $available)"))
            case Some(field) =>
              val selectionResult = tool.selection match {
                case Some(sel) => Introspection.validateSelection(sel, field.returnType, schema).map(Some(_))
                case None      => Introspection.defaultSelection(field.returnType, schema, options.maxSelectionDepth)
              }
              val desc = tool.description
                .orElse(field.description)
                .getOrElse(s"${opLabel.toLowerCase} ${field.name}")
              val schemaResult = Introspection.deriveArgsSchema(field, desc, schema)
              (selectionResult, schemaResult) match {
                case (Right(sel), Right(argsSchema)) =>
                  val limitCheck =
                    if (tool.selection.isEmpty) {
                      val docText = buildFieldDocument(tool.operation, field, Nil, sel)
                      Parser
                        .parseQuery(docText)
                        .left
                        .map(e => s"default selection could not be parsed: ${e.msg}")
                        .flatMap(doc => checkDocumentLimits(doc, None, options))
                    } else Right(())
                  limitCheck match {
                    case Left(err) =>
                      Left(List(s"${tool.name}: default selection violates configured limits: $err"))
                    case Right(()) =>
                      Right(
                        ToolFunction[ujson.Value](
                          tool.name,
                          desc,
                          argsSchema,
                          args =>
                            executeFieldTool(interpreter, tool.operation, field, sel, schema, args.params, options).left
                              .map(ToolHandlerError.failed)
                        )
                      )
                  }
                case (selRes, schemaRes) =>
                  val selErrs    = selRes.left.toOption.toList
                  val schemaErrs = schemaRes.left.getOrElse(Nil)
                  Left((selErrs ++ schemaErrs).map(e => s"${tool.name}: $e"))
              }
          }
      }
    }
  }

  private def buildFieldDocument(
    operation: CalibanOperation,
    field: Introspection.FieldInfo,
    presentArgs: List[Introspection.InputValueInfo],
    selection: Option[String]
  ): String = {
    val opKeyword = operation match {
      case CalibanOperation.Query    => "query"
      case CalibanOperation.Mutation => "mutation"
    }
    val varDefs =
      if (presentArgs.isEmpty) ""
      else presentArgs.map(a => s"$$${a.name}: ${a.typeRef.render}").mkString("(", ", ", ")")
    val argBindings =
      if (presentArgs.isEmpty) ""
      else presentArgs.map(a => s"${a.name}: $$${a.name}").mkString("(", ", ", ")")
    val selBlock = selection.fold("")(s => s" { $s }")
    s"$opKeyword$varDefs { ${field.name}$argBindings$selBlock }"
  }

  private def executeFieldTool(
    interpreter: GraphQLInterpreter[Any, CalibanError],
    operation: CalibanOperation,
    field: Introspection.FieldInfo,
    selection: Option[String],
    schema: Introspection.SchemaModel,
    rawArgs: ujson.Value,
    options: CalibanOptions
  ): Either[String, ujson.Value] =
    Try {
      for {
        provided <- parseArgsObject(rawArgs)
        vars     <- validateFieldArgs(provided, field, schema)
        present  = field.args.filter(a => vars.contains(a.name))
        document = buildFieldDocument(operation, field, present, selection)
        data <- runGraphQL(interpreter, document, None, vars, options)
      } yield limitOutput(
        data match {
          case ujson.Obj(map) => map.getOrElse(field.name, ujson.Null)
          case other          => other
        },
        options.maxOutputChars
      )
    }.toEither.left
      .map(e =>
        s"the call failed: ${GraphQLValues.truncate(Option(e.getMessage).getOrElse(e.getClass.getSimpleName), options.maxOutputChars)}"
      )
      .flatten

  private def validateFieldArgs(
    provided: Map[String, ujson.Value],
    field: Introspection.FieldInfo,
    schema: Introspection.SchemaModel
  ): Either[String, Map[String, InputValue]] = {
    val known   = field.args.map(_.name).toSet
    val unknown = provided.keySet.diff(known).toList.sorted
    val initial: Either[List[String], Map[String, InputValue]] =
      if (unknown.isEmpty) Right(Map.empty)
      else Left(List(s"unknown argument(s): ${unknown.mkString(", ")}"))
    field.args
      .foldLeft(initial) { (acc, arg) =>
        val next: Either[String, Option[(String, InputValue)]] = provided.get(arg.name) match {
          case Some(ujson.Null) if arg.isRequired =>
            Left(s"'${arg.name}' is required and cannot be null")
          case Some(ujson.Null) =>
            Right(None)
          case Some(v) =>
            GraphQLValues.toInputValue(v, arg.typeRef, schema, arg.name).map(iv => Some(arg.name -> iv))
          case None if arg.isRequired =>
            Left(s"'${arg.name}' is required")
          case None =>
            Right(None)
        }
        (acc, next) match {
          case (Right(map), Right(Some(entry))) => Right(map + entry)
          case (Right(map), Right(None))        => Right(map)
          case (Right(_), Left(err))            => Left(List(err))
          case (Left(errs), Left(err))          => Left(errs :+ err)
          case (Left(errs), Right(_))           => Left(errs)
        }
      }
      .left
      .map(errs => s"the arguments are invalid: ${errs.mkString("; ")}")
  }

  private def executeQueryTool(
    interpreter: GraphQLInterpreter[Any, CalibanError],
    rawArgs: ujson.Value,
    options: CalibanOptions
  ): Either[String, ujson.Value] =
    Try {
      for {
        provided      <- parseArgsObject(rawArgs)
        query         <- extractRequiredQuery(provided)
        variables     <- extractVariables(provided)
        operationName <- extractOperationName(provided)
        data          <- runGraphQL(interpreter, query, operationName, variables, options)
      } yield limitOutput(data, options.maxOutputChars)
    }.toEither.left
      .map(e =>
        s"the call failed: ${GraphQLValues.truncate(Option(e.getMessage).getOrElse(e.getClass.getSimpleName), options.maxOutputChars)}"
      )
      .flatten

  private def limitOutput(value: ujson.Value, maxOutputChars: Int): ujson.Value = {
    val rendered = ujson.write(value)
    if (rendered.length <= maxOutputChars) value
    else
      ujson.Obj(
        "truncated"     -> ujson.Bool(true),
        "originalChars" -> ujson.Num(rendered.length.toDouble),
        "content"       -> ujson.Str(GraphQLValues.truncate(rendered, maxOutputChars))
      )
  }

  private def parseArgsObject(rawArgs: ujson.Value): Either[String, Map[String, ujson.Value]] = rawArgs match {
    case ujson.Obj(fields) => Right(fields.toMap)
    case ujson.Null        => Right(Map.empty)
    case _                 => Left("the arguments must be a JSON object")
  }

  private def extractRequiredQuery(provided: Map[String, ujson.Value]): Either[String, String] =
    provided.get("query") match {
      case Some(ujson.Str(q)) if q.trim.nonEmpty => Right(q)
      case Some(ujson.Str(_))                    => Left("'query' must not be empty")
      case Some(_)                               => Left("'query' must be a string")
      case None                                  => Left("'query' is required")
    }

  private def extractVariables(provided: Map[String, ujson.Value]): Either[String, Map[String, InputValue]] =
    provided.get("variables") match {
      case None | Some(ujson.Null) => Right(Map.empty)
      case Some(ujson.Obj(map))    => Right(map.toMap.view.mapValues(GraphQLValues.toInputValueLoose).toMap)
      case Some(_)                 => Left("'variables' must be a JSON object")
    }

  private def extractOperationName(provided: Map[String, ujson.Value]): Either[String, Option[String]] =
    provided.get("operationName") match {
      case None | Some(ujson.Null) => Right(None)
      case Some(ujson.Str(s))      => Right(Option(s.trim).filter(_.nonEmpty))
      case Some(_)                 => Left("'operationName' must be a string")
    }

  private def runGraphQL(
    interpreter: GraphQLInterpreter[Any, CalibanError],
    query: String,
    operationName: Option[String],
    variables: Map[String, InputValue],
    options: CalibanOptions
  ): Either[String, ujson.Value] =
    Parser.parseQuery(query) match {
      case Left(err) =>
        Left(GraphQLValues.truncate(s"GraphQL error: ${err.msg}", options.maxOutputChars))
      case Right(doc) =>
        checkDocumentLimits(doc, operationName, options) match {
          case Left(limitError) =>
            Left(GraphQLValues.truncate(s"GraphQL error: $limitError", options.maxOutputChars))
          case Right(()) =>
            Unsafe.unsafe { implicit unsafe =>
              Runtime.default.unsafe.run(interpreter.execute(query, operationName, variables)) match {
                case Exit.Success(resp) if resp.errors.nonEmpty =>
                  val rendered = resp.errors.map(formatCalibanError).mkString("; ")
                  Left(GraphQLValues.truncate(s"GraphQL error: $rendered", options.maxOutputChars))
                case Exit.Success(resp) =>
                  Right(GraphQLValues.toUJson(resp.data))
                case Exit.Failure(cause) =>
                  logger.warn("Caliban execution failed: {}", cause.prettyPrint)
                  Left("GraphQL execution failed due to an internal error.")
              }
            }
        }
    }

  private def formatCalibanError(error: CalibanError): String = error match {
    case exec: CalibanError.ExecutionError =>
      exec.innerThrowable match {
        case Some(t) =>
          logger.warn("Caliban execution error: {}", exec.msg, t)
          "An internal error occurred while executing the GraphQL query."
        case None =>
          exec.msg
      }
    case other => other.msg
  }

  /**
   * Computes selection depth and expanded field count directly on the parsed AST before Caliban's wrappers run,
   * memoising each named fragment so nested fragments that reference the next fragment multiple times are evaluated
   * once instead of exponentially. Stops as soon as `maxDepth` or `maxCost` is exceeded or a cycle is detected.
   */
  private[caliban] def checkDocumentLimits(
    doc: Document,
    operationName: Option[String],
    options: CalibanOptions
  ): Either[String, Unit] = {
    val fragments  = doc.definitions.collect { case f: FragmentDefinition => f.name -> f }.toMap
    val operations = doc.definitions.collect { case op: OperationDefinition => op }
    val targets = operationName match {
      case Some(name) => operations.filter(_.name.contains(name))
      case None       => operations
    }

    final case class Metrics(depth: Int, fields: Double)

    def evalFragment(
      name: String,
      visiting: Set[String],
      memo: Map[String, Metrics]
    ): Either[String, (Metrics, Map[String, Metrics])] =
      memo.get(name) match {
        case Some(cached) => Right((cached, memo))
        case None if visiting.contains(name) =>
          Left(s"Cyclic fragment reference involving '$name'.")
        case None =>
          fragments.get(name) match {
            case None => Right((Metrics(0, 0.0), memo))
            case Some(frag) =>
              evalSelections(frag.selectionSet, 0, visiting + name, memo).map { case (metrics, updated) =>
                (metrics, updated + (name -> metrics))
              }
          }
      }

    def evalSelections(
      selections: List[Selection],
      baseDepth: Int,
      visiting: Set[String],
      memo: Map[String, Metrics]
    ): Either[String, (Metrics, Map[String, Metrics])] =
      selections.foldLeft[Either[String, (Metrics, Map[String, Metrics])]](Right((Metrics(0, 0.0), memo))) {
        case (acc, sel) =>
          acc.flatMap { case (total, currentMemo) =>
            val next = sel match {
              case f: Selection.Field =>
                val fieldDepth = baseDepth + 1
                if (fieldDepth > options.maxDepth)
                  Left(s"Query is too deep: exceeds max depth ${options.maxDepth}.")
                else if (f.selectionSet.isEmpty)
                  Right((Metrics(1, 1.0), currentMemo))
                else
                  evalSelections(f.selectionSet, fieldDepth, visiting, currentMemo).map { case (sub, m) =>
                    (Metrics(1 + sub.depth, 1.0 + sub.fields), m)
                  }
              case frag: Selection.InlineFragment =>
                evalSelections(frag.selectionSet, baseDepth, visiting, currentMemo)
              case spread: Selection.FragmentSpread =>
                evalFragment(spread.name, visiting, currentMemo)
            }
            next.flatMap { case (child, nextMemo) =>
              val combinedDepth  = total.depth.max(child.depth)
              val combinedFields = total.fields + child.fields
              if (baseDepth + combinedDepth > options.maxDepth)
                Left(s"Query is too deep: exceeds max depth ${options.maxDepth}.")
              else if (combinedFields > options.maxCost)
                Left(s"Query costs too much: exceeds max cost ${options.maxCost}.")
              else
                Right((Metrics(combinedDepth, combinedFields), nextMemo))
            }
          }
      }

    targets
      .foldLeft[Either[String, Map[String, Metrics]]](Right(Map.empty)) { (acc, op) =>
        acc.flatMap(memo => evalSelections(op.selectionSet, 0, Set.empty, memo).map(_._2))
      }
      .map(_ => ())
  }
}
