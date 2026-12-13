package org.llm4s.rag.evaluation

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.types.Result

import java.time.Instant
import scala.util.Try

/**
 * A RAGAS [[TestDataset]] as an `llm4s-eval` dataset (docs/design/llm4s-eval.md, "Delivery", slice f), so a golden
 * set kept for `RAGASEvaluator` runs through `Eval.run` with a [[RagTarget]] and [[RagasScorer]]s.
 *
 * Each sample becomes one case: its question the input, its ground truth the reference output, and its contexts and
 * answer (the run that produced the sample, kept for reference) in the case's metadata under [[ContextsKey]] (a JSON
 * array of strings) and [[AnswerKey]], read back exactly with [[contexts]] and [[answer]]. The sample's own metadata is
 * kept beside them. The dataset's own metadata (such as `generateFromDocuments`' `failedDocuments`, #3020) is the
 * dataset's description, as canonical JSON (keys sorted), read back with [[datasetMetadata]].
 *
 * A case's id is the sample's `id` metadata when it has one, otherwise `q-` and the first 16 hex digits of the sha-256
 * of its question with surrounding spaces trimmed, so the id does not move when samples are added, removed or
 * reordered, and a baseline still matches its cases.
 */
@Experimental
object RagDataset {

  /** The metadata key holding a case's contexts, a JSON array of strings. */
  val ContextsKey: String = "ragas.contexts"

  /** The metadata key holding the answer the sample was recorded with. */
  val AnswerKey: String = "ragas.answer"

  /** The sample metadata key whose value, when present, is the case's id. */
  val IdKey: String = "id"

  /**
   * The dataset's samples as cases, in the dataset's order. Refused as a `Left`, listing every bad sample by its
   * position (from 0), never an exception: a blank question; a blank or `null` ground truth; `null` contexts or a
   * `null` context; a `null` sample or metadata value; a blank `id`; metadata using [[ContextsKey]] or [[AnswerKey]];
   * and two samples with one id (a repeated question with no `id`, say).
   *
   * Refused as a whole: a blank dataset name, no sample, or a `null` in the dataset's metadata.
   *
   * The dataset's id is its name; its creation time is now, which, like its id, is not part of its `DatasetVersion`.
   */
  def fromTestDataset(dataset: TestDataset): Result[Dataset[String, String]] =
    if (dataset == null || dataset.samples == null) Left(ValidationError("dataset", "no dataset"))
    else if (blank(dataset.name)) Left(ValidationError("dataset", "the dataset's name is blank"))
    else if (dataset.samples.isEmpty) Left(ValidationError("dataset", s"${dataset.name} has no sample"))
    else if (dataset.metadata == null || dataset.metadata.exists { case (k, v) => k == null || v == null })
      Left(ValidationError("dataset", s"the metadata of ${dataset.name} holds a null"))
    else {
      val converted = dataset.samples.zipWithIndex.map { case (sample, i) =>
        exampleOf(sample).left.map(why => s"sample $i: $why")
      }
      val problems = converted.collect { case Left(why) => why }
      val examples = converted.collect { case Right(e) => e }.toList
      val repeated = examples.groupBy(_.id.value).collect { case (id, es) if es.size > 1 => id }.toSeq.sorted
      if (problems.nonEmpty)
        Left(ValidationError("dataset", s"cannot convert ${dataset.name}: ${problems.mkString("; ")}"))
      else if (repeated.nonEmpty)
        Left(
          ValidationError(
            "dataset",
            s"cannot convert ${dataset.name}: two samples share an id (give each an `id` in its metadata): " +
              repeated.mkString(", ")
          )
        )
      else
        Right(
          Dataset[String, String](
            id = DatasetId(dataset.name),
            name = dataset.name,
            description = RagEvalSupport.canonical(
              ujson.Obj.from(dataset.metadata.toSeq.map { case (k, v) => k -> ujson.Str(v) })
            ),
            examples = examples,
            createdAt = Instant.now()
          )
        )
    }

  /** The contexts the conversion stored in `example`, exactly; a `Left` for a case it did not write. */
  def contexts(example: Example[?, ?]): Result[Seq[String]] =
    example.metadata.get(ContextsKey) match {
      case None => Left(ValidationError(ContextsKey, s"case ${example.id.value} has no stored contexts"))
      case Some(text) =>
        Try(ujson.read(text).arr.map(_.str).toVector).toEither.left.map(e =>
          ValidationError(ContextsKey, s"case ${example.id.value}: stored contexts do not read: ${e.getMessage}")
        )
    }

  /** The `TestDataset`'s own metadata the conversion stored in the description, exactly; a `Left` for another. */
  def datasetMetadata(dataset: Dataset[?, ?]): Result[Map[String, String]] =
    Try(ujson.read(dataset.description).obj.map { case (k, v) => k -> v.str }.toMap).toEither.left.map(e =>
      ValidationError("description", s"dataset ${dataset.name}: the description is no stored metadata: ${e.getMessage}")
    )

  /** The answer the sample was recorded with, if the conversion stored one. */
  def answer(example: Example[?, ?]): Option[String] = example.metadata.get(AnswerKey)

  private def blank(s: String): Boolean = s == null || s.trim.isEmpty

  private def exampleOf(sample: EvalSample): Either[String, Example[String, String]] =
    if (sample == null) Left("no sample (null)")
    else if (blank(sample.question)) Left("the question is blank")
    else if (sample.groundTruth == null || sample.groundTruth.exists(blank))
      Left("the ground truth is blank; leave it out for a case with none")
    else if (sample.contexts == null || sample.contexts.contains(null)) Left("the contexts are missing (null)")
    else if (sample.metadata == null || sample.metadata.exists { case (k, v) => k == null || v == null })
      Left("the metadata holds a null")
    else if (sample.metadata.contains(ContextsKey) || sample.metadata.contains(AnswerKey))
      Left(s"the metadata uses $ContextsKey or $AnswerKey, which the conversion writes")
    else {
      val id = sample.metadata.get(IdKey) match {
        case Some(named) if blank(named) => Left(s"the `$IdKey` metadata is blank")
        case Some(named)                 => Right(named)
        case None                        => Right("q-" + RagEvalSupport.sha256Hex(sample.question.trim).take(16))
      }
      id.map { value =>
        Example[String, String](
          id = ExampleId(value),
          input = sample.question,
          referenceOutput = sample.groundTruth,
          metadata = sample.metadata +
            (ContextsKey -> ujson.write(ujson.Arr.from(sample.contexts.map(ujson.Str(_))))) +
            (AnswerKey   -> sample.answer)
        )
      }
    }
}
