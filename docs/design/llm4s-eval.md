# llm4s-eval: an evaluation framework for prompts, agents and RAG

**Status:** Proposed, for review on [#3431](https://github.com/llm4s/llm4s/issues/3431)
**Date:** 2026-12-01
**Pull request:** to be linked
**Line references:** `file:line` citations are to main at `61c406743`, when this was written.
**Related:** [#410](https://github.com/llm4s/llm4s/issues/410), [#428](https://github.com/llm4s/llm4s/issues/428),
[#459](https://github.com/llm4s/llm4s/issues/459), [RAG evaluation guide](../guide/rag-evaluation.md),
[RFC process](../rfcs/README.md)

## Summary

A new module, `llm4s-eval` (Experimental), answers one question for a team that changes a prompt, a model or an
agent: did it get better or worse? It runs a **target** (a prompt on an `LLMClient`, a function, an `Agent`, a RAG
pipeline) over a **dataset** of cases with stable ids, scores each output with **scorers** (deterministic checks, an
LLM judge, embedding similarity, human labels, agent trajectory checks), and writes a **run record**: a pinned JSON
file with per-case scores, aggregates, confidence intervals, and the dataset, target, model and options it ran with.
A run compared with a committed **baseline** file under per-metric thresholds fails CI on a regression.

Four decisions carry the rest:

- **Placement.** `llm4s-eval` depends on core. `llm4s-agent` is an optional dependency, for the agent target only.
  `llm4s-rag` depends on `llm4s-eval`, not the reverse, so the RAG adapter lives in `llm4s-rag`.
- **Nothing is rewritten.** The RAGAS metrics stay in `llm4s-rag` with their API unchanged and become scorers through
  an adapter. `org.llm4s.eval.dataset` (merged in #775, now in `llm4s-rag`) moves into `llm4s-eval` under the same
  package and becomes the dataset type.
- **Reproducible and offline.** The run record pins everything it ran with. Target outputs are cached, so a scorer
  change re-scores without calling the model. A whole run, judge included, replays offline from the record and
  replay cassette proposed for #459.
- **Delivered in seven small PRs**, (a) to (g), each usable on its own.

## Motivation

The epic, #3431, states the gap: llm4s has evaluation pieces but no evaluation framework.

- `llm4s-rag` has RAGAS metrics (`org.llm4s.rag.evaluation`: `Faithfulness`, `AnswerRelevancy`, `ContextPrecision`,
  `ContextRecall`, `RAGASEvaluator`, `TestDataset`), phase 1 of #410. They score RAG samples only: the input is an
  `EvalSample(question, answer, contexts, groundTruth)` (`RAGASTypes.scala:26`).
- `llm4s-rag` also holds `org.llm4s.eval.dataset` (`Dataset`, `Example`, `DatasetSnapshot`, `DatasetStore`,
  `JsonlCodec`, `JsonSchemaValidator`), from #775, carried out of core with RAG in #1153. Nothing in `llm4s-rag`'s
  main code uses it: its users are its own tests, one RAG benchmark spec and `EvalDatasetExample`.
- `llm4s-agent` has LLM-as-judge guardrails (`LLMGuardrail`, `LLMFactualityGuardrail`). They gate one run; they do
  not score a dataset.
- `llm4s-testkit` scripts a fake client (`ScriptedLLMClient`) and records requests (`RecordedCall`), but nothing
  stores a run or compares two.

What a team cannot do today: keep a golden set for a prompt or an agent, run it after a change, and see per case and
per metric what moved, with a CI job that fails when it got worse. #410's discussion called this "the more complex
part": a baseline, experiments against it, and caching so that adding a question does not re-run the set.

The history sets two constraints.

1. **No parallel system.** #411 was closed because it added a third copy of metrics that already existed in
   `org.llm4s.rag.evaluation` and of judge logic that already existed in the guardrails. This design adds no RAG metric
   and no second dataset type; it adapts what is there.
2. **No Python in the loop.** #410 chose a native framework so that a Scala or Java team runs evaluation inside
   `sbt test`, without a second runtime in CI.

## Goals and non-goals

Goals:

1. One `Scorer` abstraction over deterministic checks, an LLM judge, embedding similarity, human labels and agent
   trajectory checks; the RAG metrics fit it through an adapter.
2. Targets for a prompt on an `LLMClient`, a function, an `Agent` and a RAG pipeline, each recording what it ran with.
3. A run record that is stored, diffable in git and comparable with a baseline, with per-metric thresholds.
4. Runs that can be repeated: pinned inputs, fixed seeds where llm4s draws random numbers, cached outputs, offline
   replay.
5. Bounded cost: a concurrency limit, a call limit and a cost limit, with what was spent in the record.
6. A CI path: a ScalaTest suite and JUnit XML, so a regression fails the build.

Non-goals, as in #3431:

- Hosted dashboards or a UI.
- A human annotation workflow. Human labels are a scorer that reads a labels file made elsewhere; collecting them is
  not in scope.
- Online evaluation of production traffic. The run record is shaped so a later RFC can add it.
- A provider-side sampling seed. `CompletionOptions` has no `seed` field (`CompletionOptions.scala:53`), and adding
  one is a change to a Frozen type that this design does not need (open question 4).
- New RAG metrics, or changes to the RAGAS metrics' scoring.

## Detailed design

All code below is in package `org.llm4s.eval` unless it says otherwise, and every top-level type is `@Experimental`.
Signatures are abbreviated where the detail does not change the decision.

### Module placement

```
llm4s-core  <-  llm4s-eval  <-  llm4s-rag
                   |  (optional)
                   +--> llm4s-agent         (AgentTarget, trajectory scorers)
                   +--> scalatest           (EvalSuite)
                   +--> llm4s-testkit       (Test scope: specs and the offline sample)
```

- **`llm4s-eval` depends on core at compile scope.** It needs `LLMClient`, `Completion`, `Conversation`,
  `CompletionOptions`, `EmbeddingClient`, `UsageSummary`, `Tracing`, `JsonReply` and `Result`, all in core.
- **`llm4s-testkit` is a test dependency, not a compile one.** No eval type needs a testkit type: an offline run
  passes an `LLMClient` the caller built, from `ScriptedLLMClient` or over the #459 cassette. A compile dependency
  would put a test library on the runtime classpath of anyone who runs an evaluation from a `main`. The eval module's
  own specs and its offline sample use the testkit (open question 1).
- **`llm4s-agent` is an optional dependency**, as `llm4s-capabilities` takes `llm4s-schema-derivation`
  (`build.sbt:1858`). The agent target and the trajectory scorers sit in `org.llm4s.eval.agent` and need
  `llm4s-agent` on the caller's classpath; nothing else in the module touches it. The reverse, `llm4s-agent`
  depending on `llm4s-eval`, would put an Experimental module under a Frozen one.
- **ScalaTest is an optional dependency**, for `org.llm4s.eval.scalatest.EvalSuite` only.
- **`llm4s-rag` gains `dependsOn(eval)`.** `llm4s-eval` is small and depends on core alone, so a RAG user gains one
  jar. In return the RAG adapter lives beside the metrics it adapts, `llm4s-eval` never pulls RAG's dependencies
  (`knowledgegraph`, `observability`, `media`) onto a prompt or agent user, and the dataset package can move without
  breaking anyone (below).

`llm4s-eval` follows **Adding a module** in `CLAUDE.md`: a coverage floor, a codecov flag and CI upload, the `docs`
project's `dependsOn`, `hooks/pre-commit`, the BOM, and its files in `stabilityExperimentalFiles`.

### Datasets: the existing `org.llm4s.eval.dataset`, moved

`Example[I, O]` already is the case the epic describes: a stable `id`, an `input`, an optional `referenceOutput`,
`tags` and `metadata` (`Dataset.scala:50`). `JsonlCodec` already reads and writes it, and `decode` already requires an
`id`. So the four files and their eight specs move from `modules/rag` to `modules/eval` with `git mv`, package
unchanged, as `CLAUDE.md` requires of a move. Because `llm4s-rag` depends on `llm4s-eval`, a `llm4s-rag` user still
resolves `org.llm4s.eval.dataset` with no change.

Two additions, both new files:

```scala
object DatasetFile:
  /** Every line must decode, ids must be unique; a failure names the line. */
  def readJsonl(path: Path, name: String): Result[Dataset[ujson.Value, ujson.Value]]
  def writeJsonl(dataset: Dataset[ujson.Value, ujson.Value], path: Path): Result[Unit]

/** sha-256 of the examples' canonical JSONL, sorted by id: equal content, equal version. */
final case class DatasetVersion(value: String)
object DatasetVersion:
  def of(dataset: Dataset[ujson.Value, ujson.Value]): DatasetVersion
```

`DatasetStore.importJsonl` counts a bad line and skips it (`DatasetStore.scala:100`), which suits an interactive
store but not a golden set, where a skipped case is a silent hole in the score. `DatasetFile` refuses instead. The
version is a content hash rather than a counter, so two people with the same file agree on it without a registry.

JSONL only. YAML would add a parser dependency, and core has none (open question 3). `TestDataset.generateFromDocuments`
stays the synthetic generator for RAG and gains a conversion in slice (f).

### Targets

```scala
trait Target[-I, +O]:
  def name: String
  def fingerprint: TargetFingerprint
  def run(input: I, context: CaseContext): Result[TargetOutput[O]]

final case class TargetOutput[+O] private (
  value: O,
  usage: UsageSummary,        // every model call the target made for this case, per model
  latency: FiniteDuration,
  models: Set[ModelName]      // from each Completion.model: what answered, not what was asked for
)

final case class TargetFingerprint private (
  name: String,
  version: String,            // the caller's, e.g. "v3" or a git sha
  promptHash: Option[String], // sha-256 of the template's rendering of a fixed probe input
  options: ujson.Value        // the CompletionOptions sent, as JSON
)

final case class CaseContext(exampleId: ExampleId, repeat: Int, seed: Long, tracing: Tracing)

object Target:
  def fn[I, O](name: String, version: String)(f: I => Result[O]): Target[I, O]
  def prompt[I](name: String, version: String, client: LLMClient, options: CompletionOptions)(
      render: I => Conversation
  ): Target[I, String]
```

`Target.prompt` makes one `complete` call per case and records the `Completion`'s model, usage and cost. The model is
read from what came back, so an alias that moved (`gpt-4o` to a new snapshot) shows in the record.

`org.llm4s.eval.agent.AgentTarget` runs `Agent.run` on a fresh `ThreadId` per case, so that `AgentResult.messages` is
this case's run and nothing else:

```scala
final case class AgentOutcome private (
  answer: Option[String],      // AgentResult.answer
  status: String,              // AgentStatus case name: Completed, Truncated, Blocked, ...
  toolCalls: Vector[ToolCall], // from the run's AssistantMessages, in order
  steps: Int,                  // model calls in the run
  usage: UsageSummary          // AgentResult.runUsage
)

object AgentTarget:
  def apply(name: String, version: String, agent: Agent, config: RunConfig = RunConfig()): Target[String, AgentOutcome]
```

The RAG target, `org.llm4s.rag.evaluation.RagTarget`, is in `llm4s-rag` (slice f). Its output carries the answer and
the retrieved contexts, which the RAGAS metrics need.

### Scorers

```scala
trait Scorer[-I, -R, -O]:
  def name: String
  def kind: ScorerKind
  def fingerprint: ScorerFingerprint
  def score(example: Example[I, R], output: O): Result[Score]

enum ScorerKind:
  case Deterministic, Judge, Embedding, HumanLabel, Trajectory

final case class Score private (
  value: Double,                  // in [0, 1]; refused otherwise, as MetricResult.of does (#3017)
  passed: Option[Boolean],        // for pass/fail scorers
  reason: Option[String],         // a judge's reasoning, a regex that did not match, ...
  details: ujson.Obj,
  judge: Option[JudgeRecord]
)

final case class ScorerFingerprint private (name: String, version: String, judge: Option[JudgeRecord])
final case class JudgeRecord private (model: ModelName, rubricHash: String, options: ujson.Value)
```

`I`, `R` and `O` are the case input, the reference and the target output. They differ for an agent: the reference
can be an expected answer (`String`) while the output is an `AgentOutcome`.

A `Left` from a scorer is an **error**, not a zero: the case is counted under `errors` for that metric and left out
of its mean, and the summary says so. This is the rule #3017 set for the RAGAS evaluator after failed metrics were
dropped and inflated the score.

**Deterministic** (`Scorers`): `exactMatch`, `contains`, `regex`, `jsonSchema` (on the moved `JsonSchemaValidator`),
`numericTolerance`. Free and repeatable; the first choice wherever they can express the check.

**LLM judge** (`JudgeScorer`):

```scala
final case class Rubric private (name: String, criteria: String, scale: JudgeScale)
enum JudgeScale:
  case PassFail
  case Graded(points: Int)   // 1..points, normalised to [0, 1]

object JudgeScorer:
  def graded(client: LLMClient, rubric: Rubric, options: CompletionOptions = CompletionOptions()): Scorer[String, String, String]
  def pairwise(client: LLMClient, rubric: Rubric, baseline: ExampleId => Option[String]): Scorer[String, String, String]
```

One call per case. It asks for `{"score": ..., "reasoning": ...}` with a strict `ResponseFormat.JsonSchema` and reads
the reply with core's `JsonReply`, falling back once without the format for a model that refuses it: the approach
`org.llm4s.rag.evaluation.Judge` already takes (`Judge.scala:11`). A score outside the scale is an error, never
clamped, the rule `LLMGuardrail` documents. The judge sends the options it is given and forces no `temperature`,
because some models refuse one (#2909). The record holds the model that answered, a hash of the rubric and the
options, so a baseline built with another judge is detected (below). Pairwise compares the output with a baseline
run's output for the same case and scores 1, 0.5 or 0; the two are shown in a random order drawn from the case seed,
to cancel position bias.

**Embedding** (`EmbeddingSimilarity(client: EmbeddingClient, passAt: Option[Double])`): cosine similarity of output
and reference, mapped to [0, 1].

**Human label** (`HumanLabels.fromJsonl(path)`): reads lines of `{"exampleId", "outputHash", "score", "labeller"}`
and returns the label for this case and this exact output. A case with no label, or a label for a different output,
is **missing**, reported as such and left out of the mean, so a stale label never scores a new output. It makes no
model call.

**Trajectory** (`org.llm4s.eval.agent.Trajectory`), over `AgentOutcome`:

```scala
object Trajectory:
  def calledTools(expected: Seq[String], order: ToolOrder = ToolOrder.InOrder): Scorer[Any, Any, AgentOutcome]
  def neverCalled(forbidden: Set[String]): Scorer[Any, Any, AgentOutcome]
  def maxSteps(limit: Int): Scorer[Any, Any, AgentOutcome]
  def maxTokens(limit: Long): Scorer[Any, Any, AgentOutcome]
  def status(expected: String = "Completed"): Scorer[Any, Any, AgentOutcome]
```

`ToolOrder` is `InOrder` (a subsequence), `Exact` or `AnyOrder`.

**RAG metrics** (slice f, in `llm4s-rag`):

```scala
// org.llm4s.rag.evaluation
object RagasScorer:
  def apply(metric: RAGASMetric): Scorer[String, String, RagOutput]
```

It builds an `EvalSample` from the case input (question), the output (answer and contexts) and the reference
(ground truth), calls `metric.evaluate`, and maps `MetricResult` to `Score` with its `details`. A metric whose
`requiredInputs` the case lacks is an error, as `RAGASMetric.canEvaluate` already decides. `RAGASMetric`,
`RAGASEvaluator`, `EvalSample`, `MetricResult` and `TestDataset` do not change.

### The runner

```scala
final case class EvalOptions private (
  concurrency: Int,                  // default 4
  caseTimeout: FiniteDuration,       // default 2.minutes: target and scorers for one case
  repeats: Int,                      // default 1: run each case n times (#428)
  maxCalls: Option[Long],            // model calls, target and judge together
  maxCost: Option[BigDecimal],       // USD, from Completion.estimatedCost
  seed: Long,                        // default 0
  outputCache: Option[Path],
  labels: Map[String, String]        // e.g. git sha, branch: written to the record, read from nowhere
)

object Eval:
  def run[I, R, O](
    dataset: Dataset[I, R],
    target: Target[I, O],
    scorers: Seq[Scorer[I, R, O]],
    options: EvalOptions = EvalOptions(),
    tracing: Tracing = new NoOpTracing()
  ): Result[EvalRun]
```

- **Concurrency.** At most `concurrency` cases at once, on virtual threads, each bounded by `caseTimeout` and
  interrupted after it, as `EvaluatorOptions.timeout` does in RAG (`RAGASTypes.scala:235`). Results are sorted by
  example id, so the order cases finished in never reaches the record.
- **Retries and rate limits** belong to the client: wrap it in `ReliableClient` with a `RateLimitConfig`. The runner
  does not retry, so a call is never retried twice over. A case whose target fails is recorded as failed, with its
  error, and counts in no mean.
- **Cost.** Every `Completion` the target or a judge returns adds its usage and `estimatedCost` to the run's total.
  When `maxCalls` or `maxCost` is reached, no new case starts, cases in flight finish, and the run ends `Partial` with
  the reason. A call whose cost the provider does not report adds to `unpricedCalls`, so a cost limit that could not
  see everything says so.
- **Output cache.** With `outputCache` set, each target output is stored under (target fingerprint, example id, hash
  of the input, repeat). A run reads the cache first, so changing a scorer, or adding cases to the dataset, calls the
  model only for what is new: the caching #410's discussion asked for. Judge scores are cached the same way under
  (scorer fingerprint, example id, output hash). A changed prompt changes the fingerprint and misses the cache.

### The run record

```scala
final case class EvalRun private (header: RunHeader, cases: Vector[CaseResult], metrics: Vector[MetricSummary])

final case class RunHeader private (
  format: Int,                        // 1
  llm4sVersion: String,
  dataset: (String, DatasetVersion),
  target: TargetFingerprint,
  models: Set[ModelName],             // every model that answered, target and judges
  scorers: Vector[ScorerFingerprint],
  seed: Long,
  startedAt: Instant,
  finishedAt: Instant,
  outcome: RunOutcome,                // Complete | Partial(reason)
  usage: UsageSummary,
  unpricedCalls: Long,
  labels: Map[String, String]
)

final case class CaseResult private (
  exampleId: ExampleId,
  outputs: Vector[ujson.Value],       // one per repeat
  scores: Map[String, Score],
  error: Option[String],
  usage: UsageSummary,
  latency: FiniteDuration
)

final case class MetricSummary private (
  name: String,
  n: Int, errors: Int, missing: Int,
  mean: Double,
  meanInterval: Option[Interval],     // 95%, bootstrap
  passRate: Option[Double],
  passRateInterval: Option[Interval]  // 95%, Wilson
)
```

`EvalRun.write(path)` and `EvalRun.read(path)` store it as one JSON file, `"llm4sEvalRun": 1` first, then the header,
the metrics, and the cases sorted by id, keys in a fixed order, numbers to 6 decimals. A re-run that changed one case
changes those lines in a diff and nothing else. The format is pinned by a golden-file spec, written in slice (b) with
the type, per `CLAUDE.md`'s rule that stored JSON never changes by accident. Durations are stored in milliseconds.

**Confidence intervals where they are cheap.** A pass rate gets a Wilson interval: closed form, sound at small `n`
and at 0% or 100%. A mean gets a percentile bootstrap, 1,000 resamples drawn from the run's `seed`, so the same
scores give the same interval. Both cost microseconds next to one model call. No interval is attempted for a
difference between two runs in this design (open question 2).

### Baselines and the CI regression check

A baseline is a run record committed to the repository, for example
`src/test/resources/eval/baselines/support-bot.json`. Nothing new is stored.

```scala
enum Threshold:
  case MinMean(metric: String, min: Double)
  case MaxDrop(metric: String, drop: Double)         // baseline mean - current mean
  case MinPassRate(metric: String, min: Double)
  case NoNewFailures(metric: String)                 // a case that passed in the baseline fails now

object Regression:
  def check(current: EvalRun, baseline: EvalRun, thresholds: Seq[Threshold]): Verdict

final case class Verdict private (
  passed: Boolean,
  failures: Vector[ThresholdFailure],  // which threshold, which metric, the numbers, the cases that moved
  comparable: Vector[Incomparable],    // why a metric could not be compared
  added: Set[ExampleId],
  removed: Set[ExampleId]
)
```

Comparison is per case id, over the cases both runs have; added and removed cases are listed, never silently mixed
into a mean. A metric is **incomparable** when its scorer fingerprint changed, for example a different judge model or
rubric, because a score from another judge is not the same measurement. An incomparable metric fails the check
unless the threshold list says to accept it; the message says to refresh the baseline. A different target model is
the change being measured, so it is reported, not refused.

Reporters: `ConsoleReport` (a per-metric table, then the cases that moved, worst first), the run record itself as
JSON, and `JUnitReport` (one test case per threshold, and one per case that newly fails, so a CI's test view lists
them).

```scala
// org.llm4s.eval.scalatest, with ScalaTest on the classpath
class SupportBotEval extends AnyFunSuite with EvalSuite:
  evaluate("support bot")(
    dataset    = DatasetFile.readJsonl(Paths.get("eval/support.jsonl"), "support"),
    target     = Target.prompt("support", "v4", client, options)(renderSupport),
    scorers    = Seq(Scorers.contains, JudgeScorer.graded(judge, helpfulness)),
    baseline   = Paths.get("src/test/resources/eval/baselines/support.json"),
    thresholds = Seq(Threshold.MaxDrop("helpfulness", 0.05), Threshold.NoNewFailures("contains"))
  )
```

`evaluate` registers one test that runs the evaluation, writes the record and the JUnit file under `target/eval/`,
and fails with the console report when the verdict fails. To accept a new baseline, run with ScalaTest's own config
map, `testOnly *SupportBotEval -- -Dllm4s.eval.update=true`, which overwrites the baseline file for review in the PR
diff. The library reads no environment variable or system property.

### Reproducibility

What can be fixed is fixed, and what cannot is recorded.

- **Seeds.** Everywhere llm4s draws a random number: subsetting a dataset, the pairwise judge's order, the bootstrap.
  One `seed` in `EvalOptions`, default `0`, never the clock. Each case's seed is derived from the run seed and its id,
  so it does not depend on concurrency. (`TestDataset.sample` defaults its seed to the clock,
  `TestDataset.scala:71`; the eval API does not follow it.)
- **Pinned in the record.** Dataset content hash, target fingerprint with its options and prompt hash, every model
  that answered, scorer fingerprints with judge model and rubric hash, the seed, the llm4s version and the caller's
  labels.
- **Offline.** Two ways, by what changed. A scorer or threshold change re-scores from the output cache with no target
  call. A full replay, target and judge, runs through the cassette proposed for #459: a `CassetteHttpClient` passed as
  the client's HTTP client, in `RecordIfMissing` mode, so the first run records and CI replays with no key. It matches
  on the serialised request, so a changed prompt or option fails with the path that differs instead of replaying a
  stale answer. The cassette is not merged; until it is, `ScriptedLLMClient` is the offline path for the sample and
  the specs. It covers the clients that send through `Llm4sHttpClient`, not yet the SDK-based OpenAI, Anthropic and
  Bedrock clients (the open question in #459).

Provider sampling is not deterministic even at a fixed temperature, so a live re-run differs from the last one. That
is what `repeats`, the intervals and `MaxDrop` are for.

### Tracing

`Eval.run` takes a `Tracing` and emits, per case, a `TraceEvent.CustomEvent("llm4s.eval.case", data)` with the
example id, scores and usage, and one `"llm4s.eval.run"` event with the summary. A client wrapped in
`TracingLLMClient` traces its calls as it does today, and an agent target's run carries its content in its own trace
since #2950. So the existing backends (console, Langfuse, OpenTelemetry, `TraceCollectorTracing` in
`llm4s-observability`) show an evaluation with no change to them. No `TraceEvent` case is added: `TraceEvent` is a
`@Stable` sealed trait in core (`TraceEvent.scala:60`), and a new case breaks an exhaustive match, the reason [RFC 0010](../rfcs/0010-audio-and-large-media.md)
gives for `ContentPart`. Writing scores to Langfuse's scores API, as `RAGASLangfuseObserver` does for RAG, is deferred.

### Java and Kotlin

Deferred. The API takes Scala functions and returns `Result`; a facade (`JEval` and builders, in a module of its own
as `llm4s-java-rag` is) follows once the Scala API has settled. Until then the run record and JUnit XML are plain
files that a Java or Kotlin build can read and gate on. Kotlin follows the Java facade.

### API stability

`llm4s-eval` is an **Experimental** module and every top-level type in it is `@Experimental`, listed in
`stabilityExperimentalFiles`. It can change in a minor release with a migration note. The run-record format is
versioned on its own (`"llm4sEvalRun": 1`): a reader refuses a version it does not know, and a format change bumps it,
so baselines in users' repositories fail loudly rather than misread. The moved `org.llm4s.eval.dataset` types were
Beta in `llm4s-rag` with no annotation; in `llm4s-eval` they are `@Experimental`, a tier move this design records.
The README of `docs/rfcs/` asks for an RFC for a new tier; if the maintainers want one, it can be short and link this document, as that README allows.

## Alternatives

- **Wrap an external framework** (Ragas, DeepEval, promptfoo, OpenAI Evals, or a hosted service's datasets). A
  Python or Node runtime in a JVM build is what #410 set out to avoid, and a hosted one sends cases and outputs to a
  third party. Interop is kept instead: `JsonlCodec`'s format is close to what Langfuse and LangSmith import.
- **Put it in core.** Core is the Frozen spine; an evaluation framework is neither small nor settled.
- **Put it in `llm4s-rag`, where the dataset package is.** Every prompt or agent user would pull RAG, the knowledge
  graph and Langfuse's sender.
- **`llm4s-agent` depends on `llm4s-eval`.** A Frozen module would carry an Experimental one in its graph, and
  `llm4s-agent` users who never evaluate would get it.
- **Separate `llm4s-eval-agent` and `llm4s-eval-scalatest` modules.** Cleaner classpaths, but three modules to
  register for a few hundred lines. Optional dependencies have a precedent; the split can still be made if they
  confuse users.
- **A new case type instead of `Example`.** It would be the second dataset type in the repository, the mistake #411
  was closed for.
- **A score as a `Double`.** Loses the judge's reasoning, the judge record that makes baselines comparable, and the
  difference between an error and a zero.
- **Do nothing.** Users keep writing ad-hoc scripts, and only RAG has metrics.

## Compatibility impact

- **Modules and tiers:** new `llm4s-eval`, Experimental. `llm4s-rag` (Beta) gains a dependency on it and, in slice
  (f), the additive `RagasScorer` and `RagTarget`. No Frozen module changes.
- **Binary:** nothing MiMa checks changes. The moved `org.llm4s.eval.dataset` classes keep their names and package,
  and `llm4s-rag` depends on the module that now holds them, so code compiled against `llm4s-rag` links.
- **Source:** compiles unchanged, unless a build excludes `llm4s-rag`'s transitive dependencies.
- **Behaviour:** none for existing code. The RAGAS metrics, `RAGASEvaluator` and the RAG benchmark are untouched.
- **Wire formats:** one new, versioned: the run record. `JsonlCodec`'s format is unchanged.

## Migration

None for existing code. The CHANGELOG notes the new module, and that `org.llm4s.eval.dataset` now ships in
`llm4s-eval`, which `llm4s-rag` brings in.

## Delivery

Each slice is one PR with its own tests and guide section, and is usable when it merges. The epic's slices map as
noted.

- **(a) Module and datasets.** `modules/eval` with the full **Adding a module** checklist; `git mv` of
  `org.llm4s.eval.dataset` and its specs; `rag` depends on `eval`; `DatasetFile` and `DatasetVersion`. No other new
  API. (Epic a, first half.)
- **(b) Targets, deterministic scorers, runner and run record.** `Target.fn`, `Target.prompt`, `Scorer`, `Score`,
  `Scorers`, `Eval.run` with concurrency, timeout and the call and cost limits, `EvalRun` and its golden-file spec,
  `ConsoleReport`, an offline sample on `ScriptedLLMClient`. (Epic a.)
- **(c) Judge, embedding and the output cache.** `JudgeScorer` (graded, pass/fail, pairwise), `EmbeddingSimilarity`,
  the output and judge caches.
- **(d) Baselines and CI.** `Regression`, `Threshold`, `Verdict`, intervals, `JUnitReport`, `EvalSuite`. (Epic b.)
- **(e) Agents.** `AgentTarget`, `AgentOutcome`, `Trajectory`, and a cookbook recipe for evaluating an agent. (Epic c.)
- **(f) RAG.** `RagasScorer`, `RagTarget`, `TestDataset` to `Dataset`; the RAG evaluation guide shows both paths.
  (Epic d.)
- **(g) The rest.** Tracing events, `HumanLabels`, `repeats` with a self-consistency scorer for #428, the cassette
  path in the guide once #459 merges. (Epic e.)

(a) to (d) are the core; (e) and (f) depend on (b) and (c) only and can land in either order.

## Open questions

1. **Testkit stays test scope.** Settled, not open: no eval type needs a testkit type, so `llm4s-testkit` is a `Test`
   dependency. The only departures from the epic's "depending on core" are the adapters: the optional
   agent dependency (and optional ScalaTest, for `EvalSuite`), and the RAG adapter living in `llm4s-rag`.
2. **Gate on significance, or on thresholds?** `MaxDrop` fires on any drop past the threshold, which on a small set
   can be noise. The alternative is to fail only when the drop's interval excludes zero (a paired bootstrap over the
   shared cases). Thresholds are simpler to reason about; significance fails less on noise. This design starts with
   thresholds and reports the intervals beside them.
3. **YAML datasets.** The epic lists JSONL or YAML. YAML needs a parser (`snakeyaml-engine` or similar) in
   `llm4s-eval`. Worth the dependency, or JSONL only until someone asks?
4. **A provider seed.** Some providers take a sampling seed; `CompletionOptions` has none. Out of scope here; a
   separate issue if wanted, since it touches a Frozen type.
5. **One judge engine.** `JudgeScorer`, `rag.evaluation.Judge` and `LLMGuardrail` each ask a model for a score.
   `llm4s-rag` can move its judge onto `JudgeScorer`'s reply handling once it depends on `llm4s-eval`; `llm4s-agent`
   cannot depend on it, so a fully shared engine would sit in core. Is that wanted, or are three thin callers of
   `JsonReply` acceptable?
6. **Where the run record lives by default.** `target/eval/` is lost on `clean`; the baseline is in `src/test/resources`.
   Is that split right, or should runs default next to the baseline?
