package org.llm4s.caliban

import caliban.{ InputValue, ResponseValue, Value }
import caliban.InputValue.{ ListValue as InputListValue, ObjectValue as InputObjectValue }
import caliban.ResponseValue.{ ListValue as RespListValue, ObjectValue as RespObjectValue, StreamValue }
import caliban.Value.{ BooleanValue, EnumValue, FloatValue, IntValue, NullValue, StringValue }
import org.llm4s.util.CodePointBoundary

/** Conversions between `ujson.Value` and Caliban's `InputValue` / `ResponseValue`, with strict input checking. */
private[caliban] object GraphQLValues {

  /**
   * Validates and converts a `ujson.Value` argument to a Caliban [[InputValue]] according to its introspected
   * [[Introspection.TypeRef]].
   */
  def toInputValue(
    value: ujson.Value,
    typeRef: Introspection.TypeRef,
    schema: Introspection.SchemaModel,
    path: String
  ): Either[String, InputValue] =
    typeRef match {
      case Introspection.TypeRef.NonNull(inner) =>
        value match {
          case ujson.Null => Left(s"'$path' is required and cannot be null")
          case other      => toInputValue(other, inner, schema, path)
        }
      case _ if value == ujson.Null => Right(NullValue)
      case Introspection.TypeRef.ListOf(inner) =>
        value match {
          case arr: ujson.Arr =>
            arr.value.zipWithIndex
              .foldLeft[Either[String, List[InputValue]]](Right(Nil)) { case (acc, (item, idx)) =>
                acc.flatMap(items => toInputValue(item, inner, schema, s"$path[$idx]").map(v => items :+ v))
              }
              .map(InputListValue.apply)
          case other =>
            Left(s"'$path' must be an array, got ${describeKind(other)}")
        }
      case Introspection.TypeRef.Named(typeName) =>
        schema.types.get(typeName) match {
          case None => Left(s"'$path' references unknown GraphQL type '$typeName'")
          case Some(info) =>
            info.kind match {
              case "SCALAR"       => scalarToInput(value, typeName, path)
              case "ENUM"         => enumToInput(value, info, path)
              case "INPUT_OBJECT" => inputObjectToInput(value, info, schema, path)
              case other          => Left(s"'$path' uses GraphQL type '$typeName' of unsupported input kind $other")
            }
        }
    }

  /**
   * Converts a `ujson.Value` to a Caliban [[InputValue]] without schema type info (used for `graphql_query`
   * variables, which Caliban's own variable coercer validates against the operation's definitions).
   */
  def toInputValueLoose(value: ujson.Value): InputValue = value match {
    case ujson.Null    => NullValue
    case ujson.Bool(b) => BooleanValue(b)
    case ujson.Str(s)  => StringValue(s)
    case ujson.Num(d) =>
      if (d.isWhole && d >= Int.MinValue && d <= Int.MaxValue) IntValue(d.toInt)
      else if (d.isWhole && d >= Long.MinValue && d <= Long.MaxValue) IntValue(d.toLong)
      else FloatValue(d)
    case ujson.Arr(items)  => InputListValue(items.toList.map(toInputValueLoose))
    case ujson.Obj(fields) => InputObjectValue(fields.toMap.view.mapValues(toInputValueLoose).toMap)
  }

  /** Converts a Caliban [[ResponseValue]] to a `ujson.Value`. */
  def toUJson(value: ResponseValue): ujson.Value = value match {
    case NullValue               => ujson.Null
    case BooleanValue(b)         => ujson.Bool(b)
    case StringValue(s)          => ujson.Str(s)
    case EnumValue(e)            => ujson.Str(e)
    case i: IntValue             => intToUJson(i)
    case f: FloatValue           => ujson.Num(f.toDouble)
    case RespListValue(items)    => ujson.Arr.from(items.map(toUJson))
    case RespObjectValue(fields) => ujson.Obj.from(fields.map { case (k, v) => k -> toUJson(v) })
    case _: StreamValue          => ujson.Str("<stream>")
  }

  /** Truncates `text` to `limit` characters without splitting a UTF-16 surrogate pair. */
  def truncate(text: String, limit: Int): String =
    if (text.length <= limit) text
    else {
      val kept = CodePointBoundary.take(text, limit)
      s"$kept... (${text.length - kept.length} more characters)"
    }

  private def intToUJson(value: IntValue): ujson.Value = {
    val big = value.toBigInt
    if (big.isValidLong) {
      val l = big.toLong
      // IEEE-754 doubles represent integers up to 2^53 exactly; preserve larger longs as strings
      if (l >= -9007199254740992L && l <= 9007199254740992L) ujson.Num(l.toDouble)
      else ujson.Str(big.toString)
    } else ujson.Str(big.toString)
  }

  private def scalarToInput(value: ujson.Value, typeName: String, path: String): Either[String, InputValue] =
    typeName match {
      case "String" | "ID" =>
        value match {
          case ujson.Str(s) => Right(StringValue(s))
          case other        => Left(s"'$path' must be a $typeName string, got ${describeKind(other)}")
        }
      case "Int" =>
        value match {
          case ujson.Num(d) if d.isWhole && d >= Int.MinValue && d <= Int.MaxValue =>
            Right(IntValue(d.toInt))
          case ujson.Num(d) =>
            Left(s"'$path' must be an Int (whole 32-bit integer), got $d")
          case other =>
            Left(s"'$path' must be an Int, got ${describeKind(other)}")
        }
      case "Float" =>
        value match {
          case ujson.Num(d) if !d.isNaN && !d.isInfinite => Right(FloatValue(d))
          case ujson.Num(d)                              => Left(s"'$path' must be a finite Float, got $d")
          case other                                     => Left(s"'$path' must be a Float, got ${describeKind(other)}")
        }
      case "Long" =>
        value match {
          case ujson.Num(d) if !d.isNaN && !d.isInfinite && d.isWhole =>
            val bd = BigDecimal(d)
            if (bd.isValidLong) Right(IntValue(bd.toLong))
            else Left(s"'$path' must be a Long (whole 64-bit integer), got $d")
          case ujson.Num(d) => Left(s"'$path' must be a Long (whole 64-bit integer), got $d")
          case other        => Left(s"'$path' must be a Long, got ${describeKind(other)}")
        }
      case "BigInt" =>
        value match {
          case ujson.Num(d) if !d.isNaN && !d.isInfinite && d.isWhole =>
            Right(IntValue(BigDecimal(d).toBigInt))
          case ujson.Num(d) => Left(s"'$path' must be a BigInt (whole integer), got $d")
          case other        => Left(s"'$path' must be a BigInt, got ${describeKind(other)}")
        }
      case "BigDecimal" =>
        value match {
          case ujson.Num(d) if !d.isNaN && !d.isInfinite => Right(FloatValue(BigDecimal(d)))
          case ujson.Num(d)                              => Left(s"'$path' must be a finite BigDecimal, got $d")
          case other => Left(s"'$path' must be a BigDecimal, got ${describeKind(other)}")
        }
      case "Boolean" =>
        value match {
          case ujson.Bool(b) => Right(BooleanValue(b))
          case other         => Left(s"'$path' must be a Boolean, got ${describeKind(other)}")
        }
      case _ =>
        // Custom scalars may serialize as JSON strings, numbers, or booleans
        value match {
          case ujson.Str(_) | ujson.Num(_) | ujson.Bool(_) => Right(toInputValueLoose(value))
          case other =>
            Left(s"'$path' must be a scalar value for '$typeName', got ${describeKind(other)}")
        }
    }

  private def enumToInput(value: ujson.Value, info: Introspection.TypeInfo, path: String): Either[String, InputValue] =
    value match {
      case ujson.Str(s) =>
        val allowed = info.enumValues.map(_.name)
        if (allowed.contains(s)) Right(StringValue(s))
        else Left(s"'$path' must be one of ${allowed.mkString(", ")} (enum ${info.name}), got '$s'")
      case other =>
        Left(s"'$path' must be a string matching enum ${info.name}, got ${describeKind(other)}")
    }

  private def inputObjectToInput(
    value: ujson.Value,
    info: Introspection.TypeInfo,
    schema: Introspection.SchemaModel,
    path: String
  ): Either[String, InputValue] =
    value match {
      case ujson.Obj(rawFields) =>
        val provided = rawFields.toMap
        val known    = info.inputFields.map(_.name).toSet
        val unknown  = provided.keySet.diff(known).toList.sorted
        val unknownErrors =
          if (unknown.isEmpty) Nil
          else List(s"'$path' has unknown field(s): ${unknown.mkString(", ")}")
        val fieldResults = info.inputFields.foldLeft[Either[List[String], Map[String, InputValue]]](
          if (unknownErrors.isEmpty) Right(Map.empty) else Left(unknownErrors)
        ) { (acc, field) =>
          val fieldPath = s"$path.${field.name}"
          val next: Either[String, Option[(String, InputValue)]] = provided.get(field.name) match {
            case Some(ujson.Null) if field.isRequired =>
              Left(s"'$fieldPath' is required and cannot be null")
            case Some(v) =>
              toInputValue(v, field.typeRef, schema, fieldPath).map(iv => Some(field.name -> iv))
            case None if field.isRequired =>
              Left(s"'$fieldPath' is required")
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
        fieldResults.map(InputObjectValue.apply).left.map(_.mkString("; "))
      case other =>
        Left(s"'$path' must be an object (${info.name}), got ${describeKind(other)}")
    }

  private def describeKind(value: ujson.Value): String = value match {
    case ujson.Null    => "null"
    case ujson.Bool(b) => s"boolean ($b)"
    case ujson.Num(n)  => s"number ($n)"
    case ujson.Str(s)  => s"string (\"$s\")"
    case _: ujson.Arr  => "array"
    case _: ujson.Obj  => "object"
  }
}
