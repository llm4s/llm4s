package org.llm4s.rag

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.{ JsonReply, LLMClient }
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, SystemMessage, UserMessage }
import org.llm4s.trace.Tracing
import org.llm4s.types.Result
import org.llm4s.util.BoundedJson
import org.llm4s.vectorstore.MetadataFilter

/**
 * A metadata field a [[SelfQuery]] may filter on (#4675): its name in the chunks' metadata, what it holds, and the
 * values it takes. Only declared fields are ever filtered on, and only with values they allow.
 *
 * @param name        the metadata key, as `ingest` was given it
 * @param description what the field holds, for the model: "the year the report covers"
 * @param kind        the values it takes: text (optionally from a fixed set) or a number (optionally in a range)
 */
@Experimental
final case class FilterField private (name: String, description: String, kind: FilterField.Kind)

@Experimental
object FilterField {

  /** The values a field takes. */
  enum Kind {

    /** Text, matched exactly; one of `allowed` when it is not empty. */
    case Text(allowed: Set[String])

    /** A number, compared as one; within `min` and `max` when they are given. */
    case Number(min: Option[Double], max: Option[Double])
  }

  /** A text field, matched exactly; one of `allowed` when it is not empty. */
  def text(name: String, description: String, allowed: Set[String] = Set.empty): FilterField =
    new FilterField(name, description, Kind.Text(allowed))

  /** A number field: a year, a price, a version; within `min` and `max` when they are given. */
  def number(name: String, description: String, min: Option[Double] = None, max: Option[Double] = None): FilterField =
    new FilterField(name, description, Kind.Number(min, max))
}

/**
 * What a [[SelfQuery]] took from a question: the question to search with, the filter it names, if any, and the
 * conditions it left out because no declared field allows them, so a caller can log or show them.
 */
@Experimental
final case class SelfQueryResult(question: String, filter: Option[MetadataFilter], ignored: Seq[String]) {

  /** `options` with this filter ANDed onto its own, which it can only narrow: never widen. */
  def applyTo(options: RAGQueryOptions): RAGQueryOptions =
    (options.filter, filter) match {
      case (Some(own), Some(found)) => options.withFilter(MetadataFilter.And(own, found))
      case (None, Some(found))      => options.withFilter(found)
      case _                        => options
    }
}

/**
 * Self-querying retrieval (#4675): the metadata filter a question names, taken out of it, so "refund rules in the
 * 2024 policy" searches for "refund rules" among the chunks whose `year` is 2024, rather than hoping the words "2024
 * policy" rank them first.
 *
 * {{{
 * for {
 *   selfQuery <- SelfQuery.llm(client, Seq(FilterField.number("year", "the year the policy is for")))
 *   taken     <- selfQuery.extract(question)
 *   answer    <- rag.queryWithAnswer(taken.question, taken.applyTo(RAGQueryOptions()))
 * } yield answer
 * }}}
 */
@Experimental
trait SelfQuery {

  /** The question to search with and the filter it names. */
  def extract(question: String): Result[SelfQueryResult]

  /** This self-query with its LLM calls traced to `tracing`. The default returns it unchanged. */
  def withTracing(tracing: Tracing): SelfQuery = this
}

@Experimental
object SelfQuery {

  /** What [[llm]] sends by default: temperature 0, for the same filter from the same question. */
  val DefaultOptions: CompletionOptions = CompletionOptions(temperature = Some(0.0))

  /** The most fields [[llm]] accepts: the prompt describes each one. */
  val MaxFields: Int = 50

  /**
   * The most conditions a reply may give. Each one is a level of `And` that a store walks recursively, so a reply with
   * more is read as one that is not the JSON asked for: the question as it is and no filter.
   */
  val MaxConditions: Int = 100

  /**
   * A self-query that asks `client` which of `fields` the question restricts, in one call. The reply is read as JSON
   * and every condition checked against the fields: one on an undeclared field, with an operator its kind does not
   * take, or with a value it does not allow is left out and listed in `ignored`, and the search is then the question as
   * it is, whose words the condition may have taken. Conditions are ANDed; a single condition in place of a list is
   * read as a list of one.
   *
   * A failed call is the client's error; a reply that is not the JSON asked for, `conditions` of another shape, or more
   * than [[MaxConditions]] conditions search with the question as it is, and no filter. A `ValidationError` for no fields, more than [[MaxFields]], or two with one name.
   */
  def llm(
    client: LLMClient,
    fields: Seq[FilterField],
    options: CompletionOptions = DefaultOptions
  ): Result[SelfQuery] =
    if (fields.isEmpty) Left(ValidationError("fields", "at least one field is needed"))
    else if (fields.size > MaxFields) Left(ValidationError("fields", s"at most $MaxFields, got ${fields.size}"))
    else if (fields.map(_.name).distinct.size != fields.size)
      Left(
        ValidationError(
          "fields",
          s"two fields share a name: ${fields.map(_.name).diff(fields.map(_.name).distinct).distinct.mkString(", ")}"
        )
      )
    else Right(new Llm(client, fields, options))

  /** A self-query from a function, for Java callers and where a lambda's type is not inferred. */
  def apply(extract: String => Result[SelfQueryResult]): SelfQuery = question => extract(question)

  final private class Llm(client: LLMClient, fields: Seq[FilterField], options: CompletionOptions) extends SelfQuery {

    override def withTracing(tracing: Tracing): SelfQuery =
      new Llm(RAGTracing.llm(client, tracing, RAGTracing.SelfQuery), fields, options)

    def extract(question: String): Result[SelfQueryResult] =
      client
        .complete(Conversation(Seq(SystemMessage(prompt(fields)), UserMessage(question))), options)
        .map(reply => read(question, reply.content, fields))
  }

  /** The system prompt: what to return, and the fields. */
  private[rag] def prompt(fields: Seq[FilterField]): String = {
    val described = fields.map { field =>
      val values = field.kind match {
        case FilterField.Kind.Text(allowed) if allowed.nonEmpty =>
          s"text, one of: ${allowed.toSeq.sorted.map(ujson.write(_)).mkString(", ")}; operators eq, in"
        case FilterField.Kind.Text(_) => "text; operators eq, in"
        case FilterField.Kind.Number(min, max) =>
          val range = (min, max) match {
            case (Some(lo), Some(hi)) => s", from $lo to $hi"
            case (Some(lo), None)     => s", at least $lo"
            case (None, Some(hi))     => s", at most $hi"
            case (None, None)         => ""
          }
          s"number$range; operators eq, gt, gte, lt, lte"
      }
      s"- ${ujson.write(field.name)}: ${field.description} ($values)"
    }
    s"""You turn a search question into a search and a filter on the fields below. Put in the filter only what the
       |question clearly restricts, and leave the rest of the question to the search, without the words that only set
       |the filter. Answer with JSON only, in this form:
       |{"question": "the search", "conditions": [{"field": "a field", "op": "eq", "value": "a value"}]}
       |"in" takes a list of values. With nothing to filter, "conditions" is empty.
       |
       |Fields:
       |${described.mkString("\n")}""".stripMargin
  }

  /** What `reply` says, checked against `fields`; `question` and no filter when it is not the JSON asked for. */
  private[rag] def read(question: String, reply: String, fields: Seq[FilterField]): SelfQueryResult =
    json(reply).fold(SelfQueryResult(question, None, Seq.empty)) { value =>
      val conditions: Either[ujson.Value, Seq[ujson.Value]] = value.obj.get("conditions") match {
        case None | Some(ujson.Null) => Right(Seq.empty)
        case Some(ujson.Arr(cs))     => Right(cs.toSeq)
        case Some(one: ujson.Obj)    => Right(Seq(one)) // a single condition, not a list of one
        case Some(other)             => Left(other)
      }
      conditions match {
        case Left(other) => SelfQueryResult(question, None, Seq(other.render()))
        case Right(cs) if cs.size > MaxConditions =>
          SelfQueryResult(question, None, Seq(s"${cs.size} conditions, more than $MaxConditions"))
        case Right(cs) =>
          val checked  = cs.map(c => condition(c, fields).toRight(c.render()))
          val kept     = checked.collect { case Right(filter) => filter }
          val ignored  = checked.collect { case Left(rejected) => rejected }
          val searched = value.obj.get("question").flatMap(_.strOpt).map(_.trim).filter(_.nonEmpty)
          SelfQueryResult(
            // a condition left out may have taken words from the question ("in the 1999 policy"): keep them
            searched.filter(_ => ignored.isEmpty).getOrElse(question),
            kept.reduceOption[MetadataFilter](MetadataFilter.And(_, _)),
            ignored
          )
      }
    }

  /**
   * The JSON object in `reply`: as `JsonReply` finds an object (a fenced block, or the first in prose, past braces
   * such as `{year}` before it), else the text from the first `{` to the last `}`, so one wrapped in an array is found
   * too. Both are read by `BoundedJson`, so a reply nested deeper than it allows is no object rather than a
   * `StackOverflowError` (#4675).
   */
  private def json(reply: String): Option[ujson.Obj] = {
    def obj(value: ujson.Value): Option[ujson.Obj] = value match {
      case o: ujson.Obj => Some(o)
      case _            => None
    }
    val start = reply.indexOf('{')
    val end   = reply.lastIndexOf('}')
    def spanned =
      if (start < 0 || end <= start) None
      else BoundedJson.read(reply.substring(start, end + 1)).toOption.flatMap(obj)
    JsonReply.problemOrObject(reply).toOption.flatMap(obj).orElse(spanned)
  }

  /** The filter one condition names, if a declared field takes it as given. */
  private def condition(c: ujson.Value, fields: Seq[FilterField]): Option[MetadataFilter] =
    for {
      o     <- c.objOpt
      name  <- o.get("field").flatMap(_.strOpt)
      op    <- o.get("op").flatMap(_.strOpt).map(_.toLowerCase(java.util.Locale.ROOT))
      field <- fields.find(_.name == name)
      value <- o.get("value")
      found <- field.kind match {
        case FilterField.Kind.Text(allowed)    => text(field.name, op, value, allowed)
        case FilterField.Kind.Number(min, max) => number(field.name, op, value, min, max)
      }
    } yield found

  private def text(key: String, op: String, value: ujson.Value, allowed: Set[String]): Option[MetadataFilter] = {
    def ok(v: String) = allowed.isEmpty || allowed.contains(v)
    (op, value) match {
      case ("eq", ujson.Str(v)) if ok(v) => Some(MetadataFilter.Equals(key, v))
      case ("in", ujson.Arr(vs)) =>
        val strings = vs.toSeq.flatMap(_.strOpt)
        if (strings.nonEmpty && strings.size == vs.size && strings.forall(ok))
          Some(MetadataFilter.In(key, strings.toSet))
        else None
      case _ => None
    }
  }

  private def number(
    key: String,
    op: String,
    value: ujson.Value,
    min: Option[Double],
    max: Option[Double]
  ): Option[MetadataFilter] = {
    val n = value match {
      case ujson.Num(d) => Some(d)
      case ujson.Str(s) => s.trim.toDoubleOption
      case _            => None
    }
    n.filter(d => !d.isNaN && !d.isInfinite && min.forall(d >= _) && max.forall(d <= _)).flatMap { d =>
      op match {
        // a number is stored as text: equal is from d to d, whatever "2024" or "2024.0" it was written as
        case "eq"  => Some(MetadataFilter.between(key, d, d))
        case "gt"  => Some(MetadataFilter.Gt(key, d))
        case "gte" => Some(MetadataFilter.Gte(key, d))
        case "lt"  => Some(MetadataFilter.Lt(key, d))
        case "lte" => Some(MetadataFilter.Lte(key, d))
        case _     => None
      }
    }
  }
}
