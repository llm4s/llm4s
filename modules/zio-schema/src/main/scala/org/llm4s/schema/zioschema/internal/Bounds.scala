package org.llm4s.schema.zioschema.internal

import org.llm4s.toolapi.{ IntegerSchema, NullableSchema, NumberSchema, SchemaDefinition, StringSchema }
import zio.schema.validation.{ Bool, Predicate, Regex }

/** One end of a range. */
final private[zioschema] case class Limit(value: BigDecimal, inclusive: Boolean)

/** A field's validation as JSON Schema can express it: a range, a length and a pattern, all of which must hold. */
final private[zioschema] case class Bounds(
  minimum: Option[Limit] = None,
  maximum: Option[Limit] = None,
  minLength: Option[Int] = None,
  maxLength: Option[Int] = None,
  pattern: Option[String] = None
) {

  /** Both, keeping the tighter of two bounds of one kind. */
  def and(that: Bounds): Either[String, Bounds] =
    if (pattern.isDefined && that.pattern.isDefined) Left("a JSON Schema string has one pattern, not two")
    else
      Right(
        Bounds(
          // of two equal limits the exclusive one is tighter
          (minimum ++ that.minimum).maxByOption(limit => (limit.value, !limit.inclusive)),
          (maximum ++ that.maximum).minByOption(limit => (limit.value, limit.inclusive)),
          (minLength ++ that.minLength).maxOption,
          (maxLength ++ that.maxLength).minOption,
          pattern.orElse(that.pattern)
        )
      )

  /** The bounds in words, for the message of a value that breaks them. */
  def describe: String = List(
    minimum.map(limit => s"${if (limit.inclusive) "at least" else "greater than"} ${limit.value}"),
    maximum.map(limit => s"${if (limit.inclusive) "at most" else "less than"} ${limit.value}"),
    minLength.map(n => s"at least $n character${if (n == 1) "" else "s"} long"),
    maxLength.map(n => s"at most $n character${if (n == 1) "" else "s"} long"),
    pattern.map(regex => s"a match of $regex")
  ).flatten.mkString(" and ")

  /** `schema` with the bounds set, or why they cannot be. */
  def writtenInto(schema: SchemaDefinition[?]): Either[String, SchemaDefinition[?]] = schema match {
    case NullableSchema(inner) => writtenInto(inner).map(NullableSchema(_))
    case s: IntegerSchema if !hasLength =>
      for {
        min <- wholeBound(minimum, up = true)(_.isValidInt)
        max <- wholeBound(maximum, up = false)(_.isValidInt)
      } yield s.withMinimum(min.map(_.toInt).orElse(s.minimum)).withMaximum(max.map(_.toInt).orElse(s.maximum))
    case s: NumberSchema if s.isInteger && !hasLength =>
      for {
        min <- wholeBound(minimum, up = true)(Bounds.isExactDouble)
        max <- wholeBound(maximum, up = false)(Bounds.isExactDouble)
      } yield s.withMinimum(min.map(_.toDouble)).withMaximum(max.map(_.toDouble))
    case s: NumberSchema if !hasLength =>
      val (atLeast, above) = (minimum.filter(_.inclusive), minimum.filterNot(_.inclusive))
      val (atMost, below)  = (maximum.filter(_.inclusive), maximum.filterNot(_.inclusive))
      Right(
        s.withMinimum(atLeast.map(_.value.toDouble))
          .withExclusiveMinimum(above.map(_.value.toDouble))
          .withMaximum(atMost.map(_.value.toDouble))
          .withExclusiveMaximum(below.map(_.value.toDouble))
      )
    case s: StringSchema if minimum.isEmpty && maximum.isEmpty =>
      val sized = s.withMinLength(minLength).withMaxLength(maxLength)
      Right(pattern.fold(sized)(sized.withPattern))
    case _ => Left(s"a value that must be $describe is not written as JSON that can be given that bound")
  }

  private def hasLength: Boolean = minLength.isDefined || maxLength.isDefined || pattern.isDefined

  // An integer's exclusive bound as the inclusive one it equals, which every provider accepts
  private def wholeBound(limit: Option[Limit], up: Boolean)(
    fits: BigDecimal => Boolean
  ): Either[String, Option[BigDecimal]] = {
    val bound = limit.map(l => if (l.inclusive) l.value else if (up) l.value + 1 else l.value - 1)
    bound.filterNot(fits).map(b => s"the bound $b cannot be written exactly").toLeft(bound)
  }
}

private[zioschema] object Bounds {

  /** No bound at all. */
  val Unbounded: Bounds = Bounds()

  /** The bounds that hold exactly when `validation` does, or why there are none. */
  def of(validation: Bool[?]): Either[String, Bounds] = validation match {
    case Bool.And(left, right) =>
      for {
        a    <- of(left)
        b    <- of(right)
        both <- a.and(b)
      } yield both
    // how zio-schema writes `>=` and `<=`, as in `Validation.between`
    case Bool.Or(Above(a), Same(b)) if a == b => number(a).map(atLeast)
    case Bool.Or(Same(a), Above(b)) if a == b => number(a).map(atLeast)
    case Bool.Or(Below(a), Same(b)) if a == b => number(a).map(atMost)
    case Bool.Or(Same(a), Below(b)) if a == b => number(a).map(atMost)
    case Bool.Not(Below(a))                   => number(a).map(atLeast)
    case Bool.Not(Above(a))                   => number(a).map(atMost)
    case Bool.Leaf(predicate)                 => leaf(predicate)
    case _ => Left("JSON Schema has no keyword for a validation that negates or chooses between others")
  }

  private def leaf(predicate: Any): Either[String, Bounds] = predicate match {
    case Predicate.True()             => Right(Unbounded)
    case Predicate.Str.MinLength(n)   => Right(Bounds(minLength = Some(n)))
    case Predicate.Str.MaxLength(n)   => Right(Bounds(maxLength = Some(n)))
    case Predicate.Str.Matches(regex) => Right(Bounds(pattern = Some(anchored(regex))))
    case Predicate.Num.GreaterThan(_, value) =>
      number(value).map(n => Bounds(minimum = Some(Limit(n, inclusive = false))))
    case Predicate.Num.LessThan(_, value) => number(value).map(n => Bounds(maximum = Some(Limit(n, inclusive = false))))
    case Predicate.Num.EqualTo(_, value) =>
      number(value).map(n => Bounds(Some(Limit(n, inclusive = true)), Some(Limit(n, inclusive = true))))
    case Predicate.Optional(inner, true) => of(inner)
    case _                               => Left("JSON Schema has no keyword for this validation")
  }

  private def atLeast(n: BigDecimal): Bounds = Bounds(minimum = Some(Limit(n, inclusive = true)))
  private def atMost(n: BigDecimal): Bounds  = Bounds(maximum = Some(Limit(n, inclusive = true)))

  private object Above {
    def unapply(validation: Bool[?]): Option[Any] = validation match {
      case Bool.Leaf(Predicate.Num.GreaterThan(_, value)) => Some(value)
      case _                                              => None
    }
  }

  private object Below {
    def unapply(validation: Bool[?]): Option[Any] = validation match {
      case Bool.Leaf(Predicate.Num.LessThan(_, value)) => Some(value)
      case _                                           => None
    }
  }

  private object Same {
    def unapply(validation: Bool[?]): Option[Any] = validation match {
      case Bool.Leaf(Predicate.Num.EqualTo(_, value)) => Some(value)
      case _                                          => None
    }
  }

  // zio-schema matches the whole string, and JSON Schema finds the expression anywhere in it
  private def anchored(regex: Regex): String = s"^(?:${Regex.toRegexString(regex)})$$"

  private def number(value: Any): Either[String, BigDecimal] = value match {
    case n: Int                                 => Right(BigDecimal(n))
    case n: Long                                => Right(BigDecimal(n))
    case n: Short                               => Right(BigDecimal(n.toInt))
    case n: Float if !n.isNaN && !n.isInfinite  => Right(BigDecimal.decimal(n))
    case n: Double if !n.isNaN && !n.isInfinite => Right(BigDecimal.decimal(n))
    case n: BigDecimal                          => Right(n)
    case n: BigInt                              => Right(BigDecimal(n))
    case other                                  => Left(s"$other is not a bound JSON can hold")
  }

  private val MaxExactDouble = BigDecimal(1L << 53)

  private def isExactDouble(n: BigDecimal): Boolean = n.abs <= MaxExactDouble
}
