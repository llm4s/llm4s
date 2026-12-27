package org.llm4s.rag.evaluation

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * `RagDataset.fromTestDataset` (docs/design/llm4s-eval.md, "Delivery", slice f). Invariant 5: the conversion keeps
 * question, ground truth and contexts exactly, and refuses (a `Left`, not an exception) a row that cannot be a case.
 */
class RagDatasetSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val withTruth = EvalSample(
    question = "What is the capital of France?",
    answer = "Paris.",
    contexts = Seq("Paris is the capital of France.", "France is in Europe.", ""),
    groundTruth = Some("Paris"),
    metadata = Map("topic" -> "geography")
  )
  private val withoutTruth = EvalSample("Who wrote Hamlet?", "Shakespeare.", Seq.empty)

  "RagDataset.fromTestDataset" should "keep question, ground truth, contexts, answer and metadata, in order" in {
    val dataset = RagDataset.fromTestDataset(TestDataset("golden", Seq(withTruth, withoutTruth))).value
    dataset.name shouldBe "golden"
    dataset.examples.map(_.input) shouldBe List(withTruth.question, withoutTruth.question)
    dataset.examples.map(_.referenceOutput) shouldBe List(Some("Paris"), None)
    dataset.examples.map(e => RagDataset.contexts(e).value) shouldBe List(withTruth.contexts, Seq.empty)
    dataset.examples.map(RagDataset.answer) shouldBe List(Some("Paris."), Some("Shakespeare."))
    dataset.examples.head.metadata("topic") shouldBe "geography"
  }

  it should "keep contexts holding quotes, newlines, unicode and JSON-looking text exactly" in {
    val odd    = Seq("a \"quoted\" line\nand another", "[\"not\", \"an\", \"array\"]", "café \u0000 end")
    val sample = EvalSample("q?", "a.", odd)
    val ex     = RagDataset.fromTestDataset(TestDataset("d", Seq(sample))).value.examples.head
    RagDataset.contexts(ex).value shouldBe odd
  }

  it should "give each case a stable id: the sample's `id` metadata, else one drawn from its question" in {
    val named = withoutTruth.copy(metadata = Map("id" -> "hamlet"))
    val a     = RagDataset.fromTestDataset(TestDataset("d", Seq(withTruth, named))).value
    val b     = RagDataset.fromTestDataset(TestDataset("d", Seq(named, withTruth))).value
    a.examples.map(_.id).toSet shouldBe b.examples.map(_.id).toSet
    a.examples(1).id.value shouldBe "hamlet"
    a.examples.head.id.value should startWith("q-")
  }

  it should "refuse two samples that would share an id, naming it" in {
    val twice = RagDataset.fromTestDataset(TestDataset("d", Seq(withTruth, withTruth.copy(answer = "Paris!"))))
    twice.left.value.message should include("q-")
  }

  it should "refuse a blank question, naming the sample" in {
    val bad = RagDataset.fromTestDataset(TestDataset("d", Seq(withTruth, EvalSample("   ", "a.", Seq.empty))))
    bad.left.value.message should include("sample 1")
  }

  it should "refuse a blank ground truth rather than keep a reference that is no reference" in {
    RagDataset.fromTestDataset(TestDataset("d", Seq(withTruth.copy(groundTruth = Some(" "))))).isLeft shouldBe true
  }

  it should "refuse null contexts, a null context, or a null ground truth" in {
    RagDataset.fromTestDataset(TestDataset("d", Seq(withTruth.copy(contexts = null)))).isLeft shouldBe true
    RagDataset.fromTestDataset(TestDataset("d", Seq(withTruth.copy(contexts = Seq("a", null))))).isLeft shouldBe true
    RagDataset.fromTestDataset(TestDataset("d", Seq(withTruth.copy(groundTruth = Some(null))))).isLeft shouldBe true
  }

  it should "refuse a blank `id` and metadata that uses the keys the conversion writes" in {
    RagDataset
      .fromTestDataset(TestDataset("d", Seq(withTruth.copy(metadata = Map("id" -> " ")))))
      .isLeft shouldBe true
    RagDataset
      .fromTestDataset(TestDataset("d", Seq(withTruth.copy(metadata = Map(RagDataset.ContextsKey -> "[]")))))
      .isLeft shouldBe true
  }

  it should "list every bad sample, not only the first" in {
    val bad = RagDataset.fromTestDataset(
      TestDataset("d", Seq(EvalSample(" ", "a.", Seq.empty), withTruth, withTruth.copy(contexts = null)))
    )
    val message = bad.left.value.message
    message should include("sample 0")
    message should include("sample 2")
  }

  it should "refuse a null dataset or a null sample as a Left, not an exception" in {
    RagDataset.fromTestDataset(null).isLeft shouldBe true
    RagDataset.fromTestDataset(TestDataset("d", Seq(withTruth, null))).isLeft shouldBe true
  }

  // Review W3: the dataset's own metadata (generateFromDocuments' failedDocuments, #3020) is kept, in the description
  it should "keep the dataset's own metadata in the description as canonical JSON, read back exactly" in {
    val golden =
      TestDataset("d", Seq(withTruth), Map("failedDocuments" -> "2", "generated" -> "true", "a\"b" -> "x\ny"))
    val ds = RagDataset.fromTestDataset(golden).value
    ds.description shouldBe """{"a\"b":"x\ny","failedDocuments":"2","generated":"true"}"""
    RagDataset.datasetMetadata(ds).value shouldBe golden.metadata
    RagDataset
      .datasetMetadata(RagDataset.fromTestDataset(TestDataset("d", Seq(withTruth))).value)
      .value shouldBe Map.empty
  }

  it should "refuse a blank dataset name and an empty sample list" in {
    RagDataset.fromTestDataset(TestDataset(" ", Seq(withTruth))).isLeft shouldBe true
    RagDataset.fromTestDataset(TestDataset("d", Seq.empty)).isLeft shouldBe true
  }

  it should "draw the id from the trimmed question, so two samples differing only in surrounding spaces collide" in {
    val spaced = withTruth.copy(question = withTruth.question + "  ")
    RagDataset.fromTestDataset(TestDataset("d", Seq(withTruth, spaced))).left.value.message should include(
      "share an id"
    )
  }

  "RagDataset.contexts" should "be a Left on an example the conversion did not write" in {
    val ex = org.llm4s.eval.dataset.Example[String, String](org.llm4s.eval.dataset.ExampleId("x"), "q", None)
    RagDataset.contexts(ex).isLeft shouldBe true
    RagDataset
      .datasetMetadata(
        org.llm4s.eval.dataset.Dataset[String, String](
          id = org.llm4s.eval.dataset.DatasetId("x"),
          name = "x",
          description = "not json",
          examples = List(ex),
          createdAt = java.time.Instant.EPOCH
        )
      )
      .isLeft shouldBe true
    RagDataset.contexts(ex.copy(metadata = Map(RagDataset.ContextsKey -> "{oops"))).isLeft shouldBe true
  }

  "The hash behind a drawn id" should "be the SHA-256 of the text's UTF-8 bytes, in lower-case hex" in {
    RagEvalSupport.sha256Hex("abc") shouldBe "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    RagEvalSupport.sha256Hex("caf\u00e9") shouldBe "850f7dc43910ff890f8879c0ed26fe697c93a067ad93a7d50f466a7028a9bf4e"
  }
}
