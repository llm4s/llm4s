package org.llm4s.vectorstore

import org.llm4s.error.ValidationError
import org.llm4s.types.Result
import org.llm4s.vectorstore.MetadataFilter._

/** What the metadata values of a [[MetadataField]] hold, which decides the filters it takes. */
enum MetadataType(private[llm4s] val holds: String, private[llm4s] val operators: Seq[String]) {

  /** Any text: `Equals`, `In` and `Contains`. */
  case Text extends MetadataType("text", Seq("Equals", "In", "Contains"))

  /** A number that may have decimals, compared as a double: `Gt`, `Gte`, `Lt` and `Lte`. */
  case Number extends MetadataType("a number", Seq("Gt", "Gte", "Lt", "Lte"))

  /** A whole number that fits in a `Long`, compared exactly: `CompareInteger`. */
  case Integer extends MetadataType("an integer", Seq("CompareInteger"))

  /** A time in epoch milliseconds or UTC ISO-8601 text: `CompareTime`, which `after` and `before` build. */
  case Time extends MetadataType("a time", Seq("CompareTime"))

  /** A JSON array of strings: `ContainsAny` and `ContainsAll`. */
  case TextList extends MetadataType("a list of text", Seq("ContainsAny", "ContainsAll"))
}

/**
 * One metadata field that a [[MetadataSchema]] declares: `MetadataField.integer("priority", "1 is the lowest")`.
 *
 * @param name the metadata key, as it is stored
 * @param fieldType what its values hold
 * @param description what the field means, for people and models that write filters; empty for none
 * @param allowed the only values that a filter may ask for: `None` for any value, `Some(Set.empty)` for no value
 * @param filterable whether a filter may use the field at all
 */
final case class MetadataField private (
  name: String,
  fieldType: MetadataType,
  description: String,
  allowed: Option[Set[String]],
  filterable: Boolean
) {
  def withDescription(description: String): MetadataField = copy(description = description)

  /** This field, for filters to use or not. A field that is not filterable is declared, and refused in every filter. */
  def withFilterable(filterable: Boolean): MetadataField = copy(filterable = filterable)
}

object MetadataField {

  /** A field of text. With `allowed`, `Equals` and `In` take only those values; `Contains` takes any text. */
  def text(name: String, description: String = "", allowed: Option[Set[String]] = None): MetadataField =
    new MetadataField(name, MetadataType.Text, description, allowed, filterable = true)

  /** A field of numbers that may have decimals. */
  def number(name: String, description: String = ""): MetadataField =
    new MetadataField(name, MetadataType.Number, description, None, filterable = true)

  /** A field of whole numbers that fit in a `Long`. */
  def integer(name: String, description: String = ""): MetadataField =
    new MetadataField(name, MetadataType.Integer, description, None, filterable = true)

  /** A field of times. */
  def time(name: String, description: String = ""): MetadataField =
    new MetadataField(name, MetadataType.Time, description, None, filterable = true)

  /** A field of lists of text. With `allowed`, `ContainsAny` and `ContainsAll` take only those elements. */
  def textList(name: String, description: String = "", allowed: Option[Set[String]] = None): MetadataField =
    new MetadataField(name, MetadataType.TextList, description, allowed, filterable = true)
}

/**
 * The metadata fields that filters may use, declared so that a mistake in a filter is an error rather than an empty
 * result:
 * {{{
 * val schema = MetadataSchema(
 *   MetadataField.integer("priority"),
 *   MetadataField.textList("tags", allowed = Some(Set("scala", "python")))
 * )
 * schema.validate(filter).flatMap(valid => store.search(vector, topK = 10, filter = Some(valid)))
 * }}}
 *
 * A schema is optional, and no store reads it: call [[validate]] before a search. It checks filters only, never the
 * stored records.
 */
final case class MetadataSchema private (fields: Vector[MetadataField]) {

  /**
   * `filter`, unchanged, when every part of it uses a declared, filterable field, with an operator of the field's type
   * and with allowed values. Otherwise a [[org.llm4s.error.ValidationError]] whose `violations` hold every mistake, each
   * with the valid choices. `HasKey` applies to every type, and `All` uses no field.
   *
   * When the schema declares a name more than once, every filter is refused, `All` too: the declarations may disagree.
   * So `validate(MetadataFilter.All)` at startup finds that mistake before the first real filter does.
   */
  def validate(filter: MetadataFilter): Result[MetadataFilter] = {
    val names      = fields.map(_.name)
    val duplicates = names.diff(names.distinct).distinct
    val violations = MetadataSchema.conditions(filter).flatMap(violation).distinct
    if (duplicates.nonEmpty)
      Left(ValidationError("schema", duplicates.map(name => s"'$name' is declared more than once")))
    else if (violations.nonEmpty) Left(ValidationError("filter", violations))
    else Right(filter)
  }

  private def violation(condition: MetadataSchema.Condition): Option[String] = {
    import condition.{ key, operator, values }
    fields.find(_.name == key) match {
      case None                             => Some(s"unknown field '$key'; $choices")
      case Some(field) if !field.filterable => Some(s"'$key' is not filterable; $choices")
      case Some(field) if operator != "HasKey" && !field.fieldType.operators.contains(operator) =>
        val supported = field.fieldType.operators.mkString(", ")
        Some(s"'$key' holds ${field.fieldType.holds}, so $operator does not apply; use $supported or HasKey")
      case Some(field) =>
        for {
          allowed <- field.allowed
          refused = values.diff(allowed)
          if refused.nonEmpty
        } yield {
          val valid =
            if (allowed.isEmpty) "it has no allowed values"
            else s"its allowed values are ${firstOf(allowed)}"
          s"'$key' does not take ${firstOf(refused)}; $valid"
        }
    }
  }

  private def choices: String = {
    val names = fields.filter(_.filterable).map(_.name)
    if (names.isEmpty) "the schema has no filterable field" else s"the filterable fields are ${quoted(names)}"
  }

  /** The first `MaxListed` values in order, and how many more there are, so that a long list makes a short message. */
  private def firstOf(values: Set[String]): String = {
    val (listed, rest) = values.toSeq.sorted.splitAt(MetadataSchema.MaxListed)
    if (rest.isEmpty) quoted(listed) else s"${quoted(listed)} and ${rest.size} more"
  }

  private def quoted(values: Seq[String]): String = values.map(value => s"'$value'").mkString(", ")
}

object MetadataSchema {

  /** The most refused values, and the most allowed ones, that an error names. */
  private val MaxListed = 10

  def apply(fields: MetadataField*): MetadataSchema = new MetadataSchema(fields.toVector)

  /** What one part of a filter asks of a field. `values` are the ones to look up in the field's allowed values. */
  final private case class Condition(key: String, operator: String, values: Set[String] = Set.empty)

  // read from the filter's leaves, never by recursion, so a filter of any depth is checked (#4682)
  private def conditions(filter: MetadataFilter): Vector[Condition] =
    MetadataFilter.leaves(filter).flatMap(condition)

  private def condition(leaf: MetadataFilter): Vector[Condition] = leaf match {
    case All                       => Vector.empty
    case _: And | _: Or | _: Not   => Vector.empty // never a leaf
    case Equals(key, value)        => Vector(Condition(key, "Equals", Set(value)))
    case In(key, values)           => Vector(Condition(key, "In", values))
    case Contains(key, _)          => Vector(Condition(key, "Contains"))
    case HasKey(key)               => Vector(Condition(key, "HasKey"))
    case Gt(key, _)                => Vector(Condition(key, "Gt"))
    case Gte(key, _)               => Vector(Condition(key, "Gte"))
    case Lt(key, _)                => Vector(Condition(key, "Lt"))
    case Lte(key, _)               => Vector(Condition(key, "Lte"))
    case CompareInteger(key, _, _) => Vector(Condition(key, "CompareInteger"))
    case CompareTime(key, _, _)    => Vector(Condition(key, "CompareTime"))
    case ContainsAny(key, values)  => Vector(Condition(key, "ContainsAny", values))
    case ContainsAll(key, values)  => Vector(Condition(key, "ContainsAll", values))
  }
}
