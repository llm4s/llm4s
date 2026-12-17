package org.llm4s.eval

import org.llm4s.error.ProcessingError
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._

/**
 * `SelfConsistency` and `CaseScorer` (#428; docs/design/llm4s-eval.md, "Choices made in slice (g)"): a case scored
 * across its repeats' outputs, by the mean pairwise Jaccard similarity of their word sets, or by the mean pairwise
 * cosine of their embeddings mapped to [0, 1]; the one case score is written into every repeat's slot. Fewer than two
 * outputs is an error, never a score. Expected values are worked by hand from the texts and vectors.
 */
class SelfConsistencySpec extends AnyFlatSpec with Matchers with EitherValues {

  private val example = Example[String, String](ExampleId("a"), "q", None)
  private val context = CaseContext(ExampleId("a"))

  private def jaccard(passAt: Option[Double] = None) = SelfConsistency.jaccard[String, String](passAt)

  private def dataset(ids: String*): Dataset[String, String] =
    Dataset[String, String](
      id = DatasetId("d"),
      name = "set",
      description = "",
      examples = ids.toList.map(id => Example[String, String](ExampleId(id), id, None)),
      createdAt = Instant.EPOCH
    )

  /** A target whose output is `outputs(repeat)` for every case. */
  private def cycling(outputs: String*): Target[String, String] = new Target[String, String] {
    val fingerprint: TargetFingerprint            = TargetFingerprint("cycling", "1")
    def cacheKey(input: String): String           = input
    def promptHash(input: String): Option[String] = None
    def run(input: String, context: CaseContext): Result[TargetOutput[String]] =
      Right(TargetOutput(outputs(context.repeat % outputs.size), Duration.Zero))
  }

  // ---- embedding fixtures ----

  private val model = EmbeddingModelConfig(ModelName("Text Embedding/3"), 2)

  /** A provider that embeds each text by looking it up, and fails for one it does not know. */
  final private class Table(vectors: Map[String, Seq[Double]]) extends EmbeddingProvider {
    val calls = new AtomicInteger
    def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = {
      calls.incrementAndGet()
      request.input.toList.map(t => vectors.get(t).toRight(t)) match {
        case found if found.forall(_.isRight) => Right(EmbeddingResponse(found.collect { case Right(v) => v }))
        case found => Left(ProcessingError("embed", s"unknown text ${found.collectFirst { case Left(t) => t }.get}"))
      }
    }
  }

  private def table = new Table(
    Map(
      "x"     -> Seq(1.0, 0.0),
      "y"     -> Seq(0.0, 1.0),
      "-x"    -> Seq(-1.0, 0.0),
      "34"    -> Seq(3.0, 4.0),
      "zero"  -> Seq(0.0, 0.0),
      "three" -> Seq(1.0, 0.0, 0.0),
      "nan"   -> Seq(Double.NaN, 1.0),
      "inf"   -> Seq(Double.PositiveInfinity, 1.0),
      "big"   -> Seq(1e200, 1e200),
      "huge"  -> Seq(1e155, 1e155),
      "-huge" -> Seq(-1e155, -1e155),
      "one"   -> Seq(1.0, 1.0),
      "tiny"  -> Seq(1e-170, 1e-170)
    )
  )

  private def embedding(provider: EmbeddingProvider, passAt: Option[Double] = None) =
    SelfConsistency.embedding[String, String](provider, model, passAt)

  // ---- Jaccard ----

  "SelfConsistency.jaccard" should "score outputs with the same words 1.0, whatever their case and punctuation" in {
    val s = jaccard().scoreCase(example, Vector("Paris is big.", "paris  is BIG", "Big, Paris is!"), context).value
    s.value shouldBe 1.0
    s.passed shouldBe None
    s.details shouldBe ujson.Obj("min" -> 1.0, "pairs" -> 3)
  }

  it should "score outputs that share no word 0.0, and fail them under a pass threshold" in {
    val s = jaccard(Some(0.5)).scoreCase(example, Vector("alpha", "beta", "gamma"), context).value
    s.value shouldBe 0.0
    s.passed shouldBe Some(false)
  }

  it should "take the mean of the pairwise Jaccard similarities of the word sets" in {
    // {a, b} and {a, b}: 1; {a, b} and {a, c}: 1/3, twice
    val s = jaccard(Some(0.5)).scoreCase(example, Vector("a b", "a b", "a c"), context).value
    s.value shouldBe (5.0 / 9.0 +- 1e-12)
    s.passed shouldBe Some(true)
    s.details("min").num shouldBe (1.0 / 3.0 +- 1e-12)
    s.details("pairs").num shouldBe 3
    // a set, not a bag: a repeated word counts once
    jaccard().scoreCase(example, Vector("a a b", "a b"), context).value.value shouldBe 1.0
  }

  it should "keep a word with combining marks whole, and read its composed and decomposed forms as one word" in {
    // "café" composed (U+00E9) and decomposed (e + U+0301); Hindi "नमस्ते" carries vowel signs and a virama
    jaccard().scoreCase(example, Vector("caf\u00e9 ok", "cafe\u0301 ok"), context).value.value shouldBe 1.0
    jaccard().scoreCase(example, Vector("नमस्ते", "नमस्ते दुनिया"), context).value.value shouldBe 0.5
  }

  it should "split Chinese and Japanese, written without spaces, into characters" in {
    // the JDK's word BreakIterator keeps a run of Han or of kana whole (one token per clause), so each such run is
    // split into its characters: {我, 喜, 欢, 猫, 和} shared of 7
    jaccard().scoreCase(example, Vector("我喜欢猫和狗", "我喜欢猫和鱼"), context).value.value shouldBe (5.0 / 7.0 +- 1e-12)
    // {ね, こ, が, す, き, で} and {ね, こ, が, き, ら, い, で, す}: 6 shared of 8
    jaccard().scoreCase(example, Vector("ねこがすきです", "ねこがきらいです"), context).value.value shouldBe (0.75 +- 1e-12)
    // kanji, katakana (with the long-vowel mark ー) and hiragana mixed: {東, 京, タ, ワ, ー, 行, く} shared, へ and に
    // not: 7 of 9
    jaccard().scoreCase(example, Vector("東京タワーへ行く", "東京タワーに行く"), context).value.value shouldBe (7.0 / 9.0 +- 1e-12)
  }

  it should "split Thai, written without spaces, into words" in {
    // the JDK's Thai word dictionary: ฉัน ชอบ แมว และ shared, หมา and ปลา not: 4 of 6
    jaccard()
      .scoreCase(example, Vector("ฉันชอบแมวและหมา", "ฉันชอบแมวและปลา"), context)
      .value
      .value shouldBe (4.0 / 6.0 +- 1e-12)
  }

  it should "keep a word's inner apostrophe, hyphen and point, and leave punctuation out" in {
    // "it's" is one word, not "it" and "s"; "3.5" one number; "." no word
    jaccard().scoreCase(example, Vector("it's 3.5.", "it's 3.5"), context).value.value shouldBe 1.0
    jaccard().scoreCase(example, Vector("it's", "it s"), context).value.value shouldBe 0.0
    // an inner hyphen keeps a word whole too
    jaccard().scoreCase(example, Vector("x-ray", "x ray"), context).value.value shouldBe 0.0
    // and so does an inner comma: "3,000" is one number, "3 000" two
    jaccard().scoreCase(example, Vector("3,000", "3 000"), context).value.value shouldBe 0.0
    // number characters that are not decimal digits are no words, so neither output has one
    jaccard().scoreCase(example, Vector("〇 ½ Ⅻ", ""), context).value.value shouldBe 1.0
  }

  it should "score two empty outputs as the same, and an empty and a non-empty one as different" in {
    jaccard().scoreCase(example, Vector("", " ."), context).value.value shouldBe 1.0
    jaccard().scoreCase(example, Vector("", "word"), context).value.value shouldBe 0.0
  }

  it should "be an error with fewer than two outputs, never a score" in {
    for (outputs <- Seq(Vector("only"), Vector.empty[String]))
      jaccard().scoreCase(example, outputs, context).left.value.message should include("needs repeats >= 2")
    // one output scored alone is one repeat
    jaccard().score(example, "only", context).left.value.message should include("needs repeats >= 2")
  }

  it should "make a pass threshold outside [0, 1] an error on every case" in {
    for (bad <- Seq(-0.1, 1.5, Double.NaN))
      jaccard(Some(bad)).scoreCase(example, Vector("a", "a"), context).left.value.message should include("passAt")
  }

  it should "be named consistency.jaccard, deterministic, with a version that pins its threshold" in {
    jaccard().name shouldBe "consistency.jaccard"
    jaccard().kind shouldBe ScorerKind.Deterministic
    jaccard().fingerprint.name shouldBe "consistency.jaccard"
    jaccard().fingerprint.judge shouldBe None
    jaccard().fingerprint.version should startWith("1-")
    jaccard(Some(0.5)).fingerprint.version should not be jaccard(Some(0.6)).fingerprint.version
    jaccard(Some(0.5)).fingerprint.version should not be jaccard().fingerprint.version
    jaccard().named("same_answer").fingerprint.name shouldBe "same_answer"
    jaccard().named("same_answer").fingerprint.version shouldBe jaccard().fingerprint.version
  }

  it should "stay a case scorer through `named` and `on`" in {
    final case class Wrapped(text: String)
    val viewed: Scorer[String, String, Wrapped] = jaccard().on[Wrapped](_.text)
    viewed shouldBe a[CaseScorer[?, ?, ?]]
    viewed
      .asInstanceOf[CaseScorer[String, String, Wrapped]]
      .scoreCase(example, Vector(Wrapped("x y"), Wrapped("x y")), context)
      .value
      .value shouldBe 1.0
    viewed.name shouldBe "consistency.jaccard"
    jaccard().named("n") shouldBe a[CaseScorer[?, ?, ?]]
    viewed.named("v") shouldBe a[CaseScorer[?, ?, ?]]
  }

  "SelfConsistency.embedding" should "score identical embeddings 1.0 and opposite ones 0.0" in {
    embedding(table, Some(0.9)).scoreCase(example, Vector("x", "x", "x"), context).value.passed shouldBe Some(true)
    embedding(table).scoreCase(example, Vector("x", "x", "x"), context).value.value shouldBe 1.0
    embedding(table).scoreCase(example, Vector("x", "-x"), context).value.value shouldBe 0.0
  }

  it should "score identical outputs exactly 1.0 whatever their embedding, so they pass a passAt of 1.0" in {
    // sqrt(2) * sqrt(2) is 2.0000000000000004: (1, 1) against itself gave a cosine of 0.9999999999999998 and failed
    embedding(table).scoreCase(example, Vector("one", "one", "one"), context).value.value shouldBe 1.0
    embedding(table, Some(1.0)).scoreCase(example, Vector("one", "one"), context).value.passed shouldBe Some(true)
  }

  it should "map the mean pairwise cosine from [-1, 1] to [0, 1], in one metered call" in {
    // cos(x, y) = 0, cos(x, 34) = 0.6, cos(y, 34) = 0.8
    val provider = table
    val meter    = new Meter
    val s = embedding(provider)
      .scoreCase(example, Vector("x", "y", "34"), context.withMeter(meter))
      .value
    s.value shouldBe ((1.4 / 3.0 + 1.0) / 2.0 +- 1e-12)
    s.details("cosine").num shouldBe (1.4 / 3.0 +- 1e-12)
    s.details("min").num shouldBe 0.0
    s.details("pairs").num shouldBe 3
    provider.calls.get shouldBe 1
    meter.embeddingCalls shouldBe 1
  }

  it should "make a failed or throwing call, a wrong count, unequal lengths, a zero or non-finite vector an error" in {
    val throwing = new EmbeddingProvider {
      def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = throw new IllegalStateException("socket")
    }
    val short = new EmbeddingProvider {
      def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = Right(EmbeddingResponse(Seq(Seq(1.0, 0.0))))
    }
    val meter = new Meter
    embedding(throwing).scoreCase(example, Vector("x", "x"), context.withMeter(meter)).left.value.message should
      include("socket")
    meter.calls shouldBe 0
    meter.embeddingCalls shouldBe 1 // a failed call is still a call
    embedding(table).scoreCase(example, Vector("x", "unknown"), context).left.value.message should include("unknown")
    embedding(short).scoreCase(example, Vector("x", "y"), context).left.value.message should include("expected 2")
    embedding(table).scoreCase(example, Vector("x", "three"), context).left.value.message should include("length")
    embedding(table).scoreCase(example, Vector("x", "zero"), context).left.value.message should include("zeros")
    embedding(table).scoreCase(example, Vector("x", "nan"), context).left.value.message should include("finite")
    embedding(table).scoreCase(example, Vector("x", "inf"), context).left.value.message should include("finite")
  }

  it should "score finite vectors whose squares overflow or underflow by their direction" in {
    // the dot product of [1e155, 1e155] and [1, 1] is finite while the product of their norms overflows; scaled by the
    // largest component first, every finite vector has a cosine, so none of these is an error or a wrong score
    embedding(table).scoreCase(example, Vector("huge", "one"), context).value.value shouldBe (1.0 +- 1e-12)
    embedding(table).scoreCase(example, Vector("big", "big"), context).value.value shouldBe (1.0 +- 1e-12)
    embedding(table).scoreCase(example, Vector("tiny", "tiny"), context).value.value shouldBe (1.0 +- 1e-12)
    embedding(table).scoreCase(example, Vector("huge", "-huge"), context).value.value shouldBe (0.0 +- 1e-12)
    embedding(table).scoreCase(example, Vector("one", "-huge"), context).value.value shouldBe (0.0 +- 1e-12)
    // a vector of zeros still has no direction
    embedding(table).scoreCase(example, Vector("tiny", "zero"), context).left.value.message should include("zeros")
  }

  it should "be an error with fewer than two outputs, with no call" in {
    val provider = table
    embedding(provider).scoreCase(example, Vector("x"), context).left.value.message should include("needs repeats >= 2")
    embedding(provider).score(example, "x", context).left.value.message should include("needs repeats >= 2")
    provider.calls.get shouldBe 0
  }

  it should "be named after the model, an embedding scorer, with a version that pins model, dimensions and threshold" in {
    val s = embedding(table)
    s.name shouldBe "consistency.embedding.text_embedding_3"
    s.kind shouldBe ScorerKind.Embedding
    s.fingerprint.judge shouldBe None
    s.fingerprint.version should not be embedding(table, Some(0.8)).fingerprint.version
    s.fingerprint.version should not be
      SelfConsistency
        .embedding[String, String](table, EmbeddingModelConfig(ModelName("Text Embedding/3"), 3))
        .fingerprint
        .version
  }

  // ---- through Eval.run ----

  "A self-consistency scorer in Eval.run" should "be an error on every case with repeats = 1, never a score" in {
    val run = Eval.run(dataset("a", "b"), cycling("same"), Seq(jaccard())).value
    val m   = run.metric("consistency.jaccard").get
    m.errors shouldBe 2
    m.n shouldBe 0
    m.mean shouldBe None
    run.cases.foreach(_.scores("consistency.jaccard").map(_.left.value) should matchPattern {
      case Vector(e: String) if e.contains("needs repeats >= 2") =>
    })
  }

  it should "write its one case score into every repeat's slot" in {
    val run = Eval
      .run(dataset("a", "b"), cycling("a b", "a b", "a c"), Seq(jaccard(Some(0.5))), EvalOptions().withRepeats(3))
      .value
    run.cases.foreach { c =>
      val slots = c.scores("consistency.jaccard").map(_.value)
      slots.size shouldBe 3
      slots.distinct.size shouldBe 1
      slots.head.value shouldBe (5.0 / 9.0 +- 1e-12)
      slots.head.passed shouldBe Some(true)
    }
    val m = run.metric("consistency.jaccard").get
    m.n shouldBe 2
    m.mean.get shouldBe (5.0 / 9.0 +- 1e-12) // the mean over repeats is the mean over cases
    m.passRate shouldBe Some(1.0)
  }

  it should "score identical outputs 1.0 and outputs that share no word 0.0" in {
    def mean(outputs: String*) =
      Eval
        .run(dataset("a"), cycling(outputs*), Seq(jaccard()), EvalOptions().withRepeats(outputs.size))
        .value
        .metric("consistency.jaccard")
        .get
        .mean
    mean("same", "same", "same") shouldBe Some(1.0)
    mean("one", "two", "three") shouldBe Some(0.0)
  }

  it should "count an embedding call per case in the run meter" in {
    val meter = new Meter
    val run = Eval
      .run(
        dataset("a", "b"),
        cycling("x", "34"),
        Seq(embedding(Eval.meter(table, meter))),
        EvalOptions().withRepeats(2).withMeter(meter)
      )
      .value
    run.cost.embeddingCalls shouldBe 2
    run.metric("consistency.embedding.text_embedding_3").get.mean.get shouldBe (0.8 +- 1e-12)
  }

  "A CaseScorer in Eval.run" should "be called once per case with every repeat's output, in repeat order" in {
    val calls = new AtomicInteger
    val seen  = new java.util.concurrent.ConcurrentHashMap[String, Vector[String]]()
    val recording = new CaseScorer[String, String, String] {
      def name: String                                         = "recording"
      def kind: ScorerKind                                     = ScorerKind.Deterministic
      def fingerprint: ScorerFingerprint                       = ScorerFingerprint(name, "1")
      def named(n: String): CaseScorer[String, String, String] = this
      def scoreCase(
        example: Example[String, String],
        outputs: Vector[String],
        context: CaseContext
      ): Result[Score] = {
        calls.incrementAndGet()
        seen.put(example.id.value, outputs)
        Right(Score.pass())
      }
    }
    Eval.run(dataset("a", "b"), cycling("r0", "r1", "r2"), Seq(recording), EvalOptions().withRepeats(3)).value
    calls.get shouldBe 2
    seen.get("a") shouldBe Vector("r0", "r1", "r2")
  }

  // the case scorers of one case share one caseTimeout, as the scorers of one repeat do
  it should "mark every slot timed out when it outlasts caseTimeout, and every slot an error when it throws" in {
    def caseScorer(n: String)(f: () => Result[Score]): CaseScorer[String, String, String] =
      new CaseScorer[String, String, String] {
        def name: String                                         = n
        def kind: ScorerKind                                     = ScorerKind.Deterministic
        def fingerprint: ScorerFingerprint                       = ScorerFingerprint(name, "1")
        def named(m: String): CaseScorer[String, String, String] = caseScorer(m)(f)
        def scoreCase(e: Example[String, String], outputs: Vector[String], c: CaseContext): Result[Score] = f()
      }
    val slow = caseScorer("slow") { () =>
      Thread.sleep(30000); Right(Score.pass())
    }
    val broken = caseScorer("broken")(() => throw new IllegalStateException("bad"))
    val run = Eval
      .run(dataset("a"), cycling("x"), Seq(broken, slow), EvalOptions().withRepeats(2).withCaseTimeout(300.millis))
      .value
    val c = run.cases.head
    c.outputs.size shouldBe 2
    c.scores("slow").map(_.left.value) shouldBe Vector.fill(2)("timed out after 300 milliseconds")
    c.scores("broken").map(_.left.value).foreach(_ should include("bad"))
    run.metric("slow").get.errors shouldBe 1
  }
}
