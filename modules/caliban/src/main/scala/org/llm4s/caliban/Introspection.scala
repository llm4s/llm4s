package org.llm4s.caliban

import caliban.{ CalibanError, GraphQLInterpreter, ResponseValue }
import caliban.ResponseValue.{ ListValue as RespListValue, ObjectValue as RespObjectValue }
import caliban.Value.{ EnumValue, StringValue }
import caliban.parsing.Parser
import caliban.parsing.adt.Definition.ExecutableDefinition.OperationDefinition
import caliban.parsing.adt.Selection
import org.llm4s.toolapi.{
  ArraySchema,
  BooleanSchema,
  IntegerSchema,
  NullableSchema,
  NumberSchema,
  ObjectSchema,
  PropertyDefinition,
  SchemaDefinition,
  StringSchema
}
import zio.{ Runtime, Unsafe }

/**
 * Introspects a Caliban [[GraphQLInterpreter]] using the standard GraphQL introspection query and derives llm4s tool
 * parameter schemas and default return selections from the resulting model.
 */
private[caliban] object Introspection {

  /** Lightweight model of a GraphQL schema returned by introspection. */
  final case class SchemaModel(
    queryType: Option[String],
    mutationType: Option[String],
    types: Map[String, TypeInfo]
  ) {
    def rootType(operation: CalibanOperation): Option[TypeInfo] =
      operation match {
        case CalibanOperation.Query    => queryType.flatMap(types.get)
        case CalibanOperation.Mutation => mutationType.flatMap(types.get)
      }
  }

  /** Introspected GraphQL type descriptor. */
  final case class TypeInfo(
    kind: String,
    name: String,
    description: Option[String],
    fields: List[FieldInfo],
    inputFields: List[InputValueInfo],
    enumValues: List[EnumValueInfo],
    possibleTypes: List[String]
  )

  /** Introspected GraphQL field descriptor on an object or interface type. */
  final case class FieldInfo(
    name: String,
    description: Option[String],
    args: List[InputValueInfo],
    returnType: TypeRef
  )

  /** Introspected GraphQL argument or input object field descriptor. */
  final case class InputValueInfo(
    name: String,
    description: Option[String],
    typeRef: TypeRef,
    defaultValue: Option[String]
  ) {

    /** True when the input must be supplied (non-null and without a default value). */
    def isRequired: Boolean = typeRef.isNonNull && defaultValue.isEmpty
  }

  /** Introspected GraphQL enum member. */
  final case class EnumValueInfo(name: String, description: Option[String])

  /** Introspected GraphQL type reference wrapper tree. */
  enum TypeRef {
    case Named(name: String)
    case ListOf(of: TypeRef)
    case NonNull(of: TypeRef)

    /** True when the outermost wrapper is `NON_NULL`. */
    def isNonNull: Boolean = this match {
      case NonNull(_) => true
      case _          => false
    }

    /** The underlying named GraphQL type name, unwrapping `NON_NULL` and `LIST`. */
    def namedType: String = this match {
      case Named(name)    => name
      case ListOf(inner)  => inner.namedType
      case NonNull(inner) => inner.namedType
    }

    /** Renders the type in GraphQL SDL notation (for example `[String!]`). */
    def render: String = this match {
      case Named(name)    => name
      case ListOf(inner)  => s"[${inner.render}]"
      case NonNull(inner) => s"${inner.render}!"
    }
  }

  // Standard introspection query capped at depth 7 for nested type wrappers (e.g. [[T!]!]).
  private val IntrospectionQuery: String =
    """query LLM4SIntrospection {
      |  __schema {
      |    queryType { name }
      |    mutationType { name }
      |    types {
      |      kind
      |      name
      |      description
      |      fields(includeDeprecated: true) {
      |        name
      |        description
      |        args {
      |          name
      |          description
      |          defaultValue
      |          type { ...TypeRef }
      |        }
      |        type { ...TypeRef }
      |      }
      |      inputFields {
      |        name
      |        description
      |        defaultValue
      |        type { ...TypeRef }
      |      }
      |      enumValues(includeDeprecated: true) {
      |        name
      |        description
      |      }
      |      possibleTypes {
      |        name
      |      }
      |    }
      |  }
      |}
      |fragment TypeRef on __Type {
      |  kind
      |  name
      |  ofType {
      |    kind
      |    name
      |    ofType {
      |      kind
      |      name
      |      ofType {
      |        kind
      |        name
      |        ofType {
      |          kind
      |          name
      |          ofType {
      |            kind
      |            name
      |            ofType {
      |              kind
      |              name
      |            }
      |          }
      |        }
      |      }
      |    }
      |  }
      |}""".stripMargin

  /** Runs the introspection query against `interpreter` and parses the response into a [[SchemaModel]]. */
  def fetch(interpreter: GraphQLInterpreter[Any, CalibanError]): Either[String, SchemaModel] =
    Unsafe.unsafe { implicit unsafe =>
      Runtime.default.unsafe.run(interpreter.execute(IntrospectionQuery)) match {
        case zio.Exit.Success(resp) if resp.errors.nonEmpty =>
          Left(s"introspection failed: ${resp.errors.map(_.msg).mkString("; ")}")
        case zio.Exit.Success(resp) =>
          parseSchema(resp.data)
        case zio.Exit.Failure(cause) =>
          Left(s"introspection failed: ${cause.prettyPrint}")
      }
    }

  /** Derives an llm4s `ObjectSchema` from a GraphQL field's introspected arguments. */
  def deriveArgsSchema(
    field: FieldInfo,
    description: String,
    schema: SchemaModel
  ): Either[List[String], ObjectSchema[ujson.Value]] =
    field.args
      .foldLeft[Either[List[String], Vector[PropertyDefinition[?]]]](Right(Vector.empty)) { (acc, arg) =>
        val prop = deriveProperty(arg, arg.name, schema, Set.empty)
        (acc, prop) match {
          case (Right(props), Right(p)) => Right(props :+ p)
          case (Right(_), Left(err))    => Left(List(err))
          case (Left(errs), Left(err))  => Left(errs :+ err)
          case (Left(errs), Right(_))   => Left(errs)
        }
      }
      .map(props => ObjectSchema[ujson.Value](description, props))

  /**
   * Builds a default GraphQL selection set (without outer braces) for `returnType`, or `None` when the return type is a
   * scalar or enum. Returns `Left` if an object/interface/union has no selectable fields within `maxDepth`.
   */
  def defaultSelection(
    returnType: TypeRef,
    schema: SchemaModel,
    maxDepth: Int
  ): Either[String, Option[String]] = {
    val typeName = returnType.namedType
    schema.types.get(typeName) match {
      case None => Left(s"return type '$typeName' was not found in introspection schema")
      case Some(info) =>
        info.kind match {
          case "SCALAR" | "ENUM" => Right(None)
          case "OBJECT" =>
            selectObjectFields(info, schema, remainingDepth = maxDepth, visiting = Set(typeName)) match {
              case Nil =>
                Left(
                  s"return type '$typeName' has no selectable scalar fields within maxSelectionDepth=$maxDepth; pass an explicit selection"
                )
              case fields => Right(Some(fields.mkString(" ")))
            }
          case "INTERFACE" =>
            val scalarFields = selectScalarFields(info, schema)
            val entries      = "__typename" :: scalarFields
            Right(Some(entries.mkString(" ")))
          case "UNION" =>
            val fragments = info.possibleTypes.flatMap { memberName =>
              schema.types.get(memberName).flatMap { member =>
                val fields = selectObjectFields(
                  member,
                  schema,
                  remainingDepth = maxDepth - 1,
                  visiting = Set(typeName, memberName)
                )
                Option.when(fields.nonEmpty)(s"... on $memberName { ${fields.mkString(" ")} }")
              }
            }
            Right(Some(("__typename" :: fragments).mkString(" ")))
          case other =>
            Left(s"return type '$typeName' has unsupported kind $other")
        }
    }
  }

  /**
   * Validates an explicit selection set string against `returnType` using Caliban's parser and the introspected schema.
   */
  def validateSelection(
    selection: String,
    returnType: TypeRef,
    schema: SchemaModel
  ): Either[String, String] = {
    val trimmed  = selection.trim
    val typeName = returnType.namedType
    schema.types.get(typeName) match {
      case None => Left(s"return type '$typeName' was not found in introspection schema")
      case Some(info) =>
        info.kind match {
          case "SCALAR" | "ENUM" =>
            Left(s"return type '$typeName' is a ${info.kind.toLowerCase} and does not take a selection set")
          case _ if trimmed.isEmpty =>
            Left("selection must not be empty")
          case _ =>
            Parser.parseQuery(s"query { __sel { $trimmed } }") match {
              case Left(err) =>
                Left(s"selection could not be parsed: ${err.msg}")
              case Right(doc) =>
                val selections = doc.definitions
                  .collectFirst { case op: OperationDefinition =>
                    op.selectionSet.collectFirst { case f: Selection.Field => f.selectionSet }
                  }
                  .flatten
                  .getOrElse(Nil)
                if (selections.isEmpty) Left("selection must not be empty")
                else checkSelections(selections, info, schema).map(_ => trimmed)
            }
        }
    }
  }

  private def checkSelections(
    selections: List[Selection],
    parent: TypeInfo,
    schema: SchemaModel
  ): Either[String, Unit] =
    selections.foldLeft[Either[String, Unit]](Right(())) { (acc, sel) =>
      acc.flatMap { _ =>
        sel match {
          case f: Selection.Field if f.name == "__typename" =>
            if (f.selectionSet.isEmpty) Right(())
            else Left("field '__typename' is a scalar and does not accept a selection set")
          case f: Selection.Field =>
            parent.fields.find(_.name == f.name) match {
              case None =>
                Left(s"field '${f.name}' does not exist on type '${parent.name}'")
              case Some(fieldInfo) =>
                val targetName = fieldInfo.returnType.namedType
                schema.types.get(targetName) match {
                  case None => Left(s"field '${f.name}' references unknown type '$targetName'")
                  case Some(target) if target.kind == "SCALAR" || target.kind == "ENUM" =>
                    if (f.selectionSet.isEmpty) Right(())
                    else
                      Left(
                        s"field '${f.name}' returns $targetName (${target.kind.toLowerCase}) and does not accept a selection set"
                      )
                  case Some(target) =>
                    if (f.selectionSet.isEmpty)
                      Left(
                        s"field '${f.name}' returns $targetName (${target.kind.toLowerCase}) and requires a selection set"
                      )
                    else checkSelections(f.selectionSet, target, schema)
                }
            }
          case frag: Selection.InlineFragment =>
            frag.typeCondition match {
              case None => checkSelections(frag.selectionSet, parent, schema)
              case Some(cond) =>
                schema.types.get(cond.name) match {
                  case None         => Left(s"inline fragment references unknown type '${cond.name}'")
                  case Some(target) => checkSelections(frag.selectionSet, target, schema)
                }
            }
          case spread: Selection.FragmentSpread =>
            Left(s"named fragment spread '...${spread.name}' is not supported in a field tool selection")
        }
      }
    }

  private def selectScalarFields(info: TypeInfo, schema: SchemaModel): List[String] =
    info.fields.collect {
      case f if f.args.forall(!_.isRequired) && isLeaf(f.returnType, schema) => f.name
    }

  private def selectObjectFields(
    info: TypeInfo,
    schema: SchemaModel,
    remainingDepth: Int,
    visiting: Set[String]
  ): List[String] =
    if (remainingDepth <= 0) Nil
    else
      info.fields.flatMap { field =>
        if (field.args.exists(_.isRequired)) None
        else {
          val targetName = field.returnType.namedType
          schema.types.get(targetName).flatMap { target =>
            target.kind match {
              case "SCALAR" | "ENUM" => Some(field.name)
              case "OBJECT" if remainingDepth > 1 && !visiting.contains(targetName) =>
                val nested = selectObjectFields(target, schema, remainingDepth - 1, visiting + targetName)
                Option.when(nested.nonEmpty)(s"${field.name} { ${nested.mkString(" ")} }")
              case "INTERFACE" if remainingDepth > 1 && !visiting.contains(targetName) =>
                val nested = "__typename" :: selectScalarFields(target, schema)
                Some(s"${field.name} { ${nested.mkString(" ")} }")
              case "UNION" if remainingDepth > 1 && !visiting.contains(targetName) =>
                Some(s"${field.name} { __typename }")
              case _ => None
            }
          }
        }
      }

  private def isLeaf(typeRef: TypeRef, schema: SchemaModel): Boolean =
    schema.types.get(typeRef.namedType).exists(t => t.kind == "SCALAR" || t.kind == "ENUM")

  private def deriveProperty(
    value: InputValueInfo,
    path: String,
    schema: SchemaModel,
    visiting: Set[String]
  ): Either[String, PropertyDefinition[?]] = {
    val baseDesc = value.description
      .orElse(schema.types.get(value.typeRef.namedType).flatMap(_.description))
      .getOrElse(value.name)
    val desc = value.defaultValue.fold(baseDesc)(dv => s"$baseDesc (default: $dv)")
    deriveDefinition(value.typeRef, desc, path, schema, visiting).map { definition =>
      if (value.isRequired) PropertyDefinition(value.name, definition, required = true)
      else PropertyDefinition(value.name, NullableSchema(definition), required = false)
    }
  }

  private def deriveDefinition(
    typeRef: TypeRef,
    description: String,
    path: String,
    schema: SchemaModel,
    visiting: Set[String]
  ): Either[String, SchemaDefinition[?]] = typeRef match {
    case TypeRef.NonNull(inner) =>
      deriveDefinition(inner, description, path, schema, visiting)
    case TypeRef.ListOf(inner) =>
      deriveDefinition(inner, s"an item of $description", s"$path[]", schema, visiting).map { item =>
        ArraySchema(description, item)
      }
    case TypeRef.Named(typeName) =>
      schema.types.get(typeName) match {
        case None => Left(s"argument '$path' references unknown GraphQL type '$typeName'")
        case Some(info) =>
          info.kind match {
            case "SCALAR" =>
              typeName match {
                case "String" | "ID"           => Right(StringSchema(description))
                case "Int" | "Long" | "BigInt" => Right(IntegerSchema(description))
                case "Float" | "BigDecimal"    => Right(NumberSchema(description))
                case "Boolean"                 => Right(BooleanSchema(description))
                case custom                    => Right(StringSchema(s"$description (GraphQL scalar $custom)"))
              }
            case "ENUM" =>
              val values = info.enumValues.map(_.name)
              if (values.isEmpty) Left(s"argument '$path' uses enum '$typeName' which has no values")
              else Right(StringSchema(description).withEnum(values))
            case "INPUT_OBJECT" =>
              if (visiting.contains(typeName))
                Left(s"argument '$path' uses recursive input type '$typeName', which a tool parameter cannot describe")
              else
                info.inputFields
                  .foldLeft[Either[String, Vector[PropertyDefinition[?]]]](Right(Vector.empty)) { (acc, field) =>
                    acc.flatMap { props =>
                      deriveProperty(field, s"$path.${field.name}", schema, visiting + typeName).map(props :+ _)
                    }
                  }
                  .map(props => ObjectSchema[ujson.Value](description, props))
            case other =>
              Left(s"argument '$path' uses GraphQL type '$typeName' of unsupported input kind $other")
          }
      }
  }

  private def parseSchema(data: ResponseValue): Either[String, SchemaModel] =
    for {
      schemaObj <- fieldObj(data, "__schema")
      typesVal  <- fieldVal(schemaObj, "types")
      typesList <- asList(typesVal, "__schema.types")
      parsed    <- parseTypes(typesList)
      queryName    = fieldOptObj(schemaObj, "queryType").flatMap(fieldOptString(_, "name"))
      mutationName = fieldOptObj(schemaObj, "mutationType").flatMap(fieldOptString(_, "name"))
    } yield SchemaModel(queryName, mutationName, parsed.map(t => t.name -> t).toMap)

  private def parseTypes(values: List[ResponseValue]): Either[String, List[TypeInfo]] =
    values.foldLeft[Either[String, List[TypeInfo]]](Right(Nil)) { (acc, v) =>
      acc.flatMap(list => parseType(v).map(t => list :+ t))
    }

  private def parseType(value: ResponseValue): Either[String, TypeInfo] =
    for {
      obj  <- asObj(value, "type")
      kind <- fieldString(obj, "kind")
      name <- fieldString(obj, "name")
      desc = fieldOptString(obj, "description")
      fields <- fieldOptList(obj, "fields") match {
        case None => Right(Nil)
        case Some(list) =>
          list.foldLeft[Either[String, List[FieldInfo]]](Right(Nil)) { (acc, f) =>
            acc.flatMap(items => parseField(f).map(items :+ _))
          }
      }
      inputFields <- fieldOptList(obj, "inputFields") match {
        case None => Right(Nil)
        case Some(list) =>
          list.foldLeft[Either[String, List[InputValueInfo]]](Right(Nil)) { (acc, iv) =>
            acc.flatMap(items => parseInputValue(iv).map(items :+ _))
          }
      }
      enumValues = fieldOptList(obj, "enumValues").getOrElse(Nil).flatMap { ev =>
        asObj(ev, "enumValue").toOption.flatMap { eObj =>
          fieldOptString(eObj, "name").map(n => EnumValueInfo(n, fieldOptString(eObj, "description")))
        }
      }
      possibleTypes = fieldOptList(obj, "possibleTypes").getOrElse(Nil).flatMap { pt =>
        asObj(pt, "possibleType").toOption.flatMap(fieldOptString(_, "name"))
      }
    } yield TypeInfo(kind, name, desc, fields, inputFields, enumValues, possibleTypes)

  private def parseField(value: ResponseValue): Either[String, FieldInfo] =
    for {
      obj  <- asObj(value, "field")
      name <- fieldString(obj, "name")
      desc = fieldOptString(obj, "description")
      argsVal  <- fieldVal(obj, "args")
      argsList <- asList(argsVal, s"field.$name.args")
      args <- argsList.foldLeft[Either[String, List[InputValueInfo]]](Right(Nil)) { (acc, a) =>
        acc.flatMap(items => parseInputValue(a).map(items :+ _))
      }
      typeVal <- fieldVal(obj, "type")
      typeRef <- parseTypeRef(typeVal)
    } yield FieldInfo(name, desc, args, typeRef)

  private def parseInputValue(value: ResponseValue): Either[String, InputValueInfo] =
    for {
      obj  <- asObj(value, "inputValue")
      name <- fieldString(obj, "name")
      desc    = fieldOptString(obj, "description")
      default = fieldOptString(obj, "defaultValue")
      typeVal <- fieldVal(obj, "type")
      typeRef <- parseTypeRef(typeVal)
    } yield InputValueInfo(name, desc, typeRef, default)

  private def parseTypeRef(value: ResponseValue): Either[String, TypeRef] =
    for {
      obj  <- asObj(value, "typeRef")
      kind <- fieldString(obj, "kind")
      ref <- kind match {
        case "NON_NULL" =>
          fieldVal(obj, "ofType").flatMap(parseTypeRef).map(TypeRef.NonNull.apply)
        case "LIST" =>
          fieldVal(obj, "ofType").flatMap(parseTypeRef).map(TypeRef.ListOf.apply)
        case _ =>
          fieldString(obj, "name").map(TypeRef.Named.apply)
      }
    } yield ref

  private def asObj(value: ResponseValue, label: String): Either[String, List[(String, ResponseValue)]] = value match {
    case RespObjectValue(fields) => Right(fields)
    case _                       => Left(s"introspection $label was not an object")
  }

  private def asList(value: ResponseValue, label: String): Either[String, List[ResponseValue]] = value match {
    case RespListValue(values) => Right(values)
    case _                     => Left(s"introspection $label was not a list")
  }

  private def fieldVal(fields: List[(String, ResponseValue)], name: String): Either[String, ResponseValue] =
    fields.collectFirst { case (k, v) if k == name => v }.toRight(s"introspection missing field '$name'")

  private def fieldObj(value: ResponseValue, name: String): Either[String, List[(String, ResponseValue)]] =
    asObj(value, "root").flatMap(fields => fieldVal(fields, name).flatMap(asObj(_, name)))

  private def fieldString(fields: List[(String, ResponseValue)], name: String): Either[String, String] =
    fieldVal(fields, name).flatMap {
      case StringValue(s) => Right(s)
      case EnumValue(s)   => Right(s)
      case _              => Left(s"introspection field '$name' was not a string")
    }

  private def fieldOptString(fields: List[(String, ResponseValue)], name: String): Option[String] =
    fields.collectFirst { case (k, StringValue(s)) if k == name => s }

  private def fieldOptObj(
    fields: List[(String, ResponseValue)],
    name: String
  ): Option[List[(String, ResponseValue)]] =
    fields.collectFirst { case (k, RespObjectValue(nested)) if k == name => nested }

  private def fieldOptList(fields: List[(String, ResponseValue)], name: String): Option[List[ResponseValue]] =
    fields.collectFirst { case (k, RespListValue(values)) if k == name => values }
}
