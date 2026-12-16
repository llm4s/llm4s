# llm4s-eval: an evaluation framework for prompts, agents and RAG

**Status:** Proposed, for review on [#3431](https://github.com/llm4s/llm4s/issues/3431)
**Date:** 2026-12-01
**Pull request:** [#3445](https://github.com/llm4s/llm4s/pull/3445)
**Line references:** `file:line` citations are to main at `61c406743`, when this was written.
**Related:** [#410](https://github.com/llm4s/llm4s/issues/410), [#428](https://github.com/llm4s/llm4s/issues/428),
[#459](https://github.com/llm4s/llm4s/issues/459), [RAG evaluation guide](../guide/rag-evaluation.md),
[RFC process](../rfcs/README.md)

## Summary

A new module, `llm4s-eval` (Experimental), answers one question for a team that changes a prompt, a model or an
agent: did it get better or worse? It runs a **target** (a prompt on an `LLMClient`, a function, an `Agent`, a RAG
pipeline) over a **dataset** of cases with stable ids, scores each output with **scorers** (deterministic checks, an
LLM judge, embedding similarity, agent trajectory checks), and writes a **run record**: a versioned JSON file with
per-case scores, aggregates, confidence intervals, and what the run used. A run compared with a committed
**baseline** under per-metric thresholds fails CI on a regression.

- **Placement.** `llm4s-eval` depends on core. `llm4s-agent` is an optional dependency, for the agent target only.
  `llm4s-rag` depends on `llm4s-eval`, not the reverse, so the RAG adapter lives in `llm4s-rag`.
- **Nothing is rewritten.** The RAGAS metrics keep their API and become scorers through an adapter.
  `org.llm4s.eval.dataset` (#775, now in `llm4s-rag`) moves into `llm4s-eval` under the same package, keeps its Beta
  tier, and is the dataset type.
- **Reproducible and offline.** The record pins what the run used. Prompt-target outputs are cached (other targets on
  opt-in), so a scorer change re-scores without calling the model; a full run, judge included, replays through the #459
  cassette.
- **Seven small PRs**, (a) to (g).

The type sketches below and the two usage examples were compiled, with no warning under the build's `-Werror`, as a
scratch file with `???` bodies against `llm4s-rag`'s test classpath, which has `org.llm4s.eval.dataset`. `AgentTarget`
was left out (that classpath has no `Agent`). A few signatures changed after that compile; the pull request lists
them.

## Motivation

#3431 states the gap: llm4s has evaluation pieces but no evaluation framework.

- `llm4s-rag` has RAGAS metrics (`org.llm4s.rag.evaluation`), phase 1 of #410. They score RAG samples only: the
  input is an `EvalSample(question, answer, contexts, groundTruth)` (`RAGASTypes.scala:26`).
- `llm4s-rag` also holds `org.llm4s.eval.dataset` (`Dataset`, `Example`, `DatasetStore`, `JsonlCodec`,
  `JsonSchemaValidator`), from #775, carried out of core with RAG in #1153. No main code in `llm4s-rag` uses it.
- `llm4s-agent` has LLM-as-judge guardrails. They gate one run; they do not score a dataset.
- `llm4s-testkit` scripts a fake client, but nothing stores a run or compares two.

A team cannot keep a golden set for a prompt or an agent, run it after a change, see per case and per metric what
moved, and fail CI when it got worse. #410's discussion called this "the more complex part": a baseline,
experiments against it, and caching so that adding a question does not re-run the set.

Two constraints from the history. **No parallel system:** #411 was closed for adding a third copy of metrics and
judge logic that already existed, so this design adds no RAG metric and no second dataset type. **No Python in the
loop:** #410 chose a native framework so evaluation runs inside `sbt test`.

## Goals and non-goals

Goals: one `Scorer` over deterministic, judge, embedding and trajectory checks, with the RAG metrics adapted; targets
for a prompt, a function, an `Agent` and a RAG pipeline; a stored, diffable run record with baselines and
thresholds; repeatable runs (pinned inputs, seeds, cached outputs, offline replay); bounded cost; a CI path
(ScalaTest, JUnit XML).

Non-goals, as in #3431: dashboards or a UI; human annotation, including scoring from human labels in the first pass
(it sits close to the epic's out-of-scope annotation workflows, so it waits for a request); online evaluation of
production traffic; a provider sampling seed (`CompletionOptions` has none, `CompletionOptions.scala:52`, and adding
one changes a Frozen type); new RAG metrics.

## Detailed design

Package `org.llm4s.eval` unless stated. Every new top-level type is `@Experimental`.

### Module placement

```
llm4s-core  <-  llm4s-eval  <-  llm4s-rag
                   +--> llm4s-agent    (optional: AgentTarget, Trajectory)
                   +--> scalatest      (optional: EvalSuite)
                   +--> llm4s-testkit  (Test scope: specs and the offline sample)
```

- **Core at compile scope**: `LLMClient`, `Completion`, `Conversation`, `EmbeddingClient`, `UsageSummary`,
  `Tracing`, `JsonReply`, `Result`.
- **Testkit at test scope.** No eval type needs a testkit type: an offline run passes an `LLMClient` built from
  `ScriptedLLMClient` or over the #459 cassette.
- **`llm4s-agent` optional**, as `llm4s-capabilities` takes `llm4s-schema-derivation` (`build.sbt:1858`).
  `org.llm4s.eval.agent` needs it on the caller's classpath; nothing else does. `llm4s-agent` depending on
  `llm4s-eval` would put an Experimental module under a Frozen one.
- **`llm4s-rag` gains `dependsOn(eval)`.** One small jar for RAG users. In return the RAG adapter sits beside the
  metrics, `llm4s-eval` never pulls RAG's dependencies (`knowledgegraph`, `observability`, `media`) onto other users,
  and the dataset package moves without breaking anyone.

These are the only departures from the epic's "depending on core": the optional agent and ScalaTest adapters, and
the RAG adapter living in `llm4s-rag`.

Slice (a) follows **Adding a module** in `CLAUDE.md`: (1) a coverage floor, a codecov flag and a CI upload in one
commit; (2) a migration note in the CHANGELOG and docs; (3) the `docs` project's `dependsOn` and source list;
(4) `hooks/pre-commit`; (5) no `modules/it` suite, since nothing needs a service. The BOM is generated from the
published projects, so `bomCheck` covers it; the module also gets its rows in `docs/reference/v1-scope.md`, which
`scripts/check-tier-drift.sh` reads.

### Datasets

`Example[I, R]` already is the case the epic describes: a stable `id`, an `input`, an optional `referenceOutput`,
`tags` and `metadata` (`Dataset.scala:50`); `JsonlCodec.decode` already requires an `id`. The four files and their
eight specs move from `modules/rag` to `modules/eval` with `git mv`, package unchanged.

**Tier.** `docs/reference/v1-scope.md:110` lists `eval` as Beta in `llm4s-rag`. It stays Beta: the v1-scope row moves
to `llm4s-eval` with the same tier, beside a new Experimental row for the rest of the module, as `llm4s-agent`
carries tiers per package. No downgrade, so no CHANGELOG *Changed* entry is needed for the package.

New, in slice (a):

```scala
object DatasetFile:
  /** Every line must decode as I and R; ids must be unique. A failure names the line. */
  def readJsonl[I: Reader, R: Reader](path: Path, name: String): Result[Dataset[I, R]]
  def writeJsonl[I: Writer, R: Writer](dataset: Dataset[I, R], path: Path): Result[Unit]

/** sha-256 of the examples' canonical JSONL (below), one line per example, sorted by id. */
final case class DatasetVersion(value: String)
object DatasetVersion:
  def of[I: Writer, R: Writer](dataset: Dataset[I, R]): DatasetVersion
```

**Canonical form.** `DatasetVersion` and every hash in this design read JSON in one canonical encoding, the one the
record writer also uses: object keys sorted, a `Set` (such as `tags`) written as a sorted array, a `Map` (such as
`metadata`) as an object with sorted keys, no whitespace, strings as UTF-8 with JSON's minimal escaping, and numbers
with integral values written without a fraction and others in the shortest decimal form that reads back to the same
`Double` (deterministic, and lossless, so nothing is rounded). upickle's default output orders neither sets nor maps, so
the hash never reads it directly.

`Reader` and `Writer` are upickle's, as `AgentResult.decodeOutput[O: ReadWriter]` already exposes. `readJsonl` decodes
`input` and `referenceOutput` to typed values, so a file of strings is a `Dataset[String, String]`.
`DatasetStore.importJsonl` skips a bad line and counts it (`DatasetStore.scala:100`), which suits an interactive
store; in a golden set a skipped case is a silent hole, so `DatasetFile` refuses instead. JSONL only; YAML, which the
epic lists, is deferred until asked for, because it needs a parser dependency.

### Metering

Two kinds of meter: a run-wide one, which the limits read, and one per case, for attribution.

```scala
final class Meter:   // thread-safe: agent, judge and pipeline calls record from other threads
  def record(completion: Completion): Unit
  def record(usage: UsageSummary): Unit       // for a target that reports a summary, not completions
  def recordEmbedding(response: EmbeddingResponse): Unit
  def calls: Long
  def embeddingCalls: Long
  def usage: UsageSummary
  def unpricedCalls: Long

final case class CaseContext(exampleId: ExampleId, repeat: Int, seed: Long, meter: Meter, tracing: Tracing)

object Eval:
  /** A client that records every call it makes into `into`, failed calls included. */
  def meter(client: LLMClient, into: Meter): LLMClient
  def meter(provider: EmbeddingProvider, into: Meter): EmbeddingProvider
```

**The run meter.** The caller creates one `Meter`, wraps every client the evaluation uses with `Eval.meter`, and passes
the meter in `EvalOptions.meter`: the agent's builder gets the metered client, and so do a RAG pipeline, the RAGAS
metrics (they take an `LLMClient`) and `JudgeScorer`. `EmbeddingClient` is a final class, so embeddings are metered one
level down: an `EmbeddingClient` is itself an `EmbeddingProvider`, so `EmbeddingClient(Eval.meter(client, meter))`
(which needs a given `ModelRegistryService`) wraps any one, built `from` config or not, and covers `AnswerRelevancy` and
`EmbeddingSimilarity`. With a run meter set, `maxCalls` and `maxCost` read it, so they count RAGAS
judge and embedding calls, RAG pipeline calls, and the calls of an agent run that ended in a `Left`. Without one, the
limits read the sum of the case meters and miss those calls. No call is counted twice, because the two kinds never add
up: with a run meter set, the limits and `RunCost` read only it, and the case meters, where `Target.prompt` and
`JudgeScorer` also record a call made through a metered client, are attribution only. `Eval.meter` records a failed call
(a `Left`, with no `Completion`) through a package-private path as one call in `calls`, not as an unpriced one: a
failed call has no cost to be unknown, so one transient error never ends a `maxCost` run.

**Case meters** are best effort. `Target.prompt` and `JudgeScorer` record each `Completion`; `AgentTarget` records
`AgentResult.runUsage`, so a failed agent run has nothing in its case meter (its calls are in the run meter). A call
through a metered client made while several cases run is not attributed to a case.

**Unpriced calls.** A `Completion` with no `estimatedCost` is unpriced. For a summary the rule applies per model, over
`UsageSummary.byModel` (`UsageSummary.scala:181`): a model whose `ModelUsage` has requests and a cost of 0 counts its
requests as unpriced, because 0 cannot tell free from unknown. An `EmbeddingResponse` carries at most token counts (and
perhaps a model name in its untyped `metadata`) and no cost, so embedding calls count in `embeddingCalls` and
`maxCalls`, never in cost, and not as unpriced. **Still not metered:** calls through a client the caller did not wrap,
and the cost of embeddings.

### Targets

```scala
trait Target[-I, +O]:
  def fingerprint: TargetFingerprint
  def cacheKey(input: I): String
  def promptHash(input: I): Option[String]   // the rendered prompt's hash; None for fn, agent and RAG targets
  def run(input: I, context: CaseContext): Result[TargetOutput[O]]

final case class TargetFingerprint private (name: String, version: String, model: Option[ModelName],
                                            options: ujson.Value)
final case class TargetOutput[+O] private (value: O, latency: FiniteDuration, models: Set[ModelName])

object Target:
  def fn[I: Writer, O](name: String, version: String)(f: I => Result[O]): Target[I, O]
  def prompt[I](name: String, version: String, client: LLMClient, model: ModelName, options: CompletionOptions)(
    render: I => Conversation
  ): Target[I, String]
```

`Target.prompt` makes one `complete` call per case. `model` is the model the client was built for (an `LLMClient`
does not expose it); `TargetOutput.models` holds what each `Completion.model` said answered, so a moved alias shows.

**Cache key and prompt hash.** For `prompt`, `promptHash(input)` is a sha-256 of the case's rendered `Conversation` in a
minimal form, not `Message`'s wire JSON, so an additive change to that format in an llm4s upgrade does not change it:
for each message in order, its role and its content parts (a text part's text; a media part's media type and the sha-256
of its bytes or its URL), an assistant message's tool calls as name and canonical arguments, and a tool message's call
id and content. The cache key adds the options (tools included), `model`, name and version: a changed template changes
both for exactly the cases it renders differently. The prompt hash is stored per case in `CaseResult`, the prompt hash
epic item 2 asks for, and `Regression` lists the shared cases whose prompt changed (`Verdict.promptChanged`), so adding
a case changes nothing for the others.

**Targets whose prompt llm4s cannot see** (`fn`, `AgentTarget`, `RagTarget`) are **not cached by default**: their key
can only be name, version and the input's JSON, and a changed system prompt, tool or model without a new `version` would
replay old outputs. `Agent` exposes its id, delegation plan and tool loop, but not the root agent's model or system
prompt, so its own prompt cannot be fingerprinted. (Its `DelegationPlan` lists each subagent's tools and client class,
which an opt-in key could fold in later; it would still miss the root's changes.) A caller who keeps `version` honest
opts in with `EvalOptions.cacheOpaqueTargets`. Every output read from the cache is flagged in `CaseResult.cached`, and
the header counts the hits, so a baseline refreshed from cached outputs shows in review.

`org.llm4s.eval.agent.AgentTarget` runs `Agent.run` on a fresh `ThreadId` per case, so `AgentResult.messages` is this
case's run. A fresh thread does not isolate memory: a long-term store or semantic memory middleware recalls across
threads by tenant, so concurrent cases on one agent can leak into each other, and a re-run recalls the previous run.
Evaluate an agent with no memory, or with a fresh store or tenant per case; the guide shows how. The outcome:

```scala
final case class AgentOutcome private (
  answer: Option[String],      // AgentResult.answer
  status: OutcomeStatus,
  toolCalls: Vector[CalledTool], // the run's own calls, in order, then its subagents' (slice e: name, arguments,
                                 // agent, depth, succeeded; no provider call id)
  steps: Int,                    // committed model turns in this thread (AssistantMessages the run added)
  tokens: AgentTokens            // input, output and thinking tokens of AgentResult.runUsage, subagents included
)
enum OutcomeStatus:            // AgentStatus without its payloads; Blocked keeps the guardrail's name
  case Completed, Truncated, StepLimitReached, TokenLimitReached, Suspended
  case Blocked(guardrail: String)
object OutcomeStatus:          // the case's name as a string; Blocked as {"blocked": "<guardrail>"}
  given ReadWriter[OutcomeStatus] = readwriter[ujson.Value].bimap(...)
object AgentOutcome:            // written by hand, not with macroRW (slice e)
  given ReadWriter[AgentOutcome] = readwriter[ujson.Value].bimap(...)

object AgentTarget:   // not compiled in the sketch: needs llm4s-agent
  def apply(name: String, version: String, agent: Agent, config: RunConfig = RunConfig()): Target[String, AgentOutcome]
```

`OutcomeStatus` mirrors `AgentStatus` rather than storing it: `AgentStatus` has no codec, `Suspended` carries a
`Suspension`, and a `Blocked` reason is never stored (#2853). `steps` counts committed model turns in this thread, of
any agent a handoff moved it to, not graph steps (which are not on `AgentResult`). It is 0 for `Blocked`, since an
output block removes the turn's messages. `OutcomeStatus` is written as its case's name (`"Completed"`), and `Blocked`
as `{"blocked": "<guardrail>"}`; it is part of record format 1, which slice (e) pins with a golden file of its own (`run-format-1-agent.json`).
`tokens` are `runUsage`'s, which leaves out the calls of an attempt that committed nothing (`AgentResult.scala:155`);
the run meter has those. `maxSteps` reads `steps`, `maxTokens` reads `tokens`. (The sketch had `toolCalls:
Vector[ToolCall]`, `usage: UsageSummary` and `macroRW`; see "Choices made in slice (e)".)

`RagTarget`, in `llm4s-rag`, returns `RagOutput(answer: String, contexts: Seq[String])`, with a `ReadWriter` too.

### Scorers

```scala
trait Scorer[I, R, -O]:
  self =>
  def name: String
  def kind: ScorerKind                       // Deterministic | Judge | Embedding | Trajectory
  def fingerprint: ScorerFingerprint
  def score(example: Example[I, R], output: O, context: CaseContext): Result[Score]
  /** The same scorer, name and fingerprint, on the part of another output that `f` picks. */
  def on[O2](f: O2 => O): Scorer[I, R, O2] = new Scorer[I, R, O2]:
    def name = self.name; def kind = self.kind; def fingerprint = self.fingerprint
    def score(example: Example[I, R], output: O2, context: CaseContext) = self.score(example, f(output), context)
    def named(n: String) = self.named(n).on(f)
  /** The same scorer under another name. */
  def named(n: String): Scorer[I, R, O]

final case class Score private (value: Double, passed: Option[Boolean], reason: Option[String],
                                details: ujson.Obj, judge: Option[JudgeRecord])
final case class ScorerFingerprint private (name: String, version: String, judge: Option[JudgeRecord])
final case class JudgeRecord private (model: ModelName, rubricHash: String, options: ujson.Value)
```

**Names.** A scorer's `name` keys its scores in the record and the thresholds that refer to it, so it matches
`[a-z0-9_.-]+`, and `Eval.run` refuses a scorer list with two equal names, or an illegal one, as a `Left` before any
call. A default name is the kind, a dot, and the parameter that matters, lowercased with every other character replaced
by `_` (`Scorers.contains("Refund")` is `contains.refund`, `JudgeScorer.graded` on the rubric `helpfulness` is
`judge.helpfulness`); a parameter that would not read well, such as a regex, is replaced by the first 8 hex digits of
its sha-256 (`regex.3f2a9c01`). `named` renames a scorer and its fingerprint's `name`, so a renamed scorer is a new
metric, not an incomparable one. `on` keeps the name, so two `on` views of one judge in a run need `named`.

`I` and `R` are invariant because `Example` is. A scorer that ignores them is polymorphic instead
(`Trajectory.calledTools[I, R]`). `value` is in [0, 1] and refused otherwise, as `MetricResult.of` does (#3017). A
`Left` is an **error**, not a zero: counted under `errors`, left out of the mean, and said so in the summary, the rule
#3017 set after failed RAGAS metrics were dropped and inflated scores.

**Deterministic** (`Scorers`): `exactMatch[I]` and `containsReference[I]` compare with the reference;
`contains[I, R](needle)`, `regex[I, R](pattern)` and `jsonSchema[I, R](schema)` check the output alone;
`numericTolerance[I](tolerance)`.

**LLM judge**:

```scala
enum JudgeScale:
  case PassFail
  case Graded(points: Int)   // 1..points, normalised to [0, 1]
final case class Rubric private (name: String, criteria: String, scale: JudgeScale)

object JudgeScorer:
  def graded(client: LLMClient, model: ModelName, rubric: Rubric,
             options: CompletionOptions = CompletionOptions()): Scorer[String, String, String]
  def pairwise(client: LLMClient, model: ModelName, rubric: Rubric, baseline: ExampleId => Option[String],
               options: CompletionOptions = CompletionOptions()): Scorer[String, String, String]
```

One call per case, asking for `{"score", "reasoning"}` with a strict `ResponseFormat.JsonSchema`, read with core's
`JsonReply`, and asked once more without the format if the model refuses it: what `rag.evaluation.Judge` does
(`Judge.scala:11`). A score off the scale is an error, never clamped (the rule `LLMGuardrail` documents). No
`temperature` is forced, because some models refuse one (#2909). Pairwise shows output and baseline output in an order
drawn from the case seed and scores 1, 0.5 or 0. The baseline function returns the output to compare with; for a
baseline run with repeats, `EvalRun.baselineOutput(run)` picks repeat 0. To judge an agent's answer, wrap the string
judge: `Trajectory.onAnswer(JudgeScorer.graded(judge, model, rubric))`, which fails a turn that did not complete
rather than judge an empty answer (slice e; this read `.on[AgentOutcome](_.answer.getOrElse(""))`).

**Embedding**: `EmbeddingSimilarity(client: EmbeddingClient, passAt: Option[Double])`, cosine similarity of output
and reference mapped to [0, 1]. **Trajectory** (`org.llm4s.eval.agent.Trajectory`): `calledTools(expected, order)`
with `ToolOrder.InOrder | Exact | AnyOrder`, `neverCalled(forbidden)`, `maxSteps`, `maxTokens`, `status`, each
`[I, R] => Scorer[I, R, AgentOutcome]`. The tool-call checks (`calledTools`, `neverCalled`) and `maxSteps` score a
`Blocked` outcome as an error, not a pass: an output block removes the turn's tool calls, so a forbidden call that
already ran would otherwise pass.

**RAG metrics** (slice f, in `llm4s-rag`): `RagasScorer(metric: RAGASMetric): Scorer[String, String, RagOutput]`.
It builds the sample with `EvalSample.of` (`RAGASTypes.scala:40`), which returns a `Left` for an empty question or
answer where the constructor throws, so either is a scoring error, not an exception. Then `metric.evaluate`, and
`MetricResult` becomes `Score`. No RAGAS type changes.

### The runner

```scala
final case class EvalOptions private (
  concurrency: Int,             // 4
  caseTimeout: FiniteDuration,  // 2.minutes: target and scorers for one case
  repeats: Int,                 // 1
  maxCalls: Option[Long],       // target, judge and embedding calls together
  maxCost: Option[BigDecimal],  // USD
  seed: Long,                   // 0
  outputCache: Option[Path],
  cacheOpaqueTargets: Boolean,  // false: fn, agent and RAG targets are not cached
  meter: Option[Meter],         // the run meter the limits read; None: the sum of the case meters
  labels: Map[String, String]   // e.g. a git sha: written to the record, read from nowhere
)

object Eval:
  def run[I: Writer, R: Writer, O: ReadWriter](dataset: Dataset[I, R], target: Target[I, O],
      scorers: Seq[Scorer[I, R, O]], options: EvalOptions = EvalOptions(),
      tracing: Tracing = new NoOpTracing()): Result[EvalRun]
```

`Writer[I]` and `Writer[R]` compute the `DatasetVersion` the record pins (`DatasetVersion.of` needs both; the target's
own `cacheKey` hashes inputs). `ReadWriter[O]` stores outputs in the record and the cache and reads them back.

- **Concurrency**: at most `concurrency` cases at once, each bounded by `caseTimeout` and interrupted after it, as
  `EvaluatorOptions.timeout` does in RAG (`RAGASTypes.scala:235`). Results are sorted by example id.
- **Retries**: none in the runner. Transport retries and rate limits belong to the client (`ReliableClient` with a
  `RateLimitConfig`), so a call is never retried twice over. This **departs from the epic's "per-case retries"**: a case
  that fails is recorded with its error and counts in no mean. A bounded retry for non-transport failures can be added
  if runs show flaky judges.
- **Limits**, read from the run meter: when `maxCalls` or `maxCost` is reached, no new case starts, cases in flight
  finish, and the run ends `Partial(reason)`. So a run can overshoot a limit by up to `concurrency` cases' calls. An
  unpriced call adds no cost (`UsageSummary.totalCost` would stay 0), so with `maxCost` set, the first unpriced call
  ends the run `Partial("cost unknown")`; for a model with no price, use `maxCalls`. A failed call is not unpriced
  (above): it counts toward `maxCalls` only.
- **Output cache**: with `outputCache` set, outputs are stored under (cache key, repeat), and judge scores under (scorer
  fingerprint, example id, hash of the example's input and reference, output hash), plus, for `pairwise`, the baseline
  output's hash and the display order drawn from the case seed. An edited case or reference misses the cache. A scorer
  change, or new cases, calls the model only for what is new.

### The run record

```scala
final case class EvalRun private (header: RunHeader, metrics: Vector[MetricSummary], cases: Vector[CaseResult],
                                  cost: RunCost)
final case class RunHeader private (llm4sVersion: String, dataset: DatasetRef, target: TargetFingerprint,
    models: Vector[ModelName], scorers: Vector[ScorerFingerprint], seed: Long,
    repeats: Int, outcome: RunOutcome, cacheHits: Int, labels: Map[String, String])
final case class DatasetRef(name: String, version: DatasetVersion, cases: Int)
final case class CaseResult private (exampleId: ExampleId, promptHash: Option[String], outputs: Vector[ujson.Value],
    cached: Vector[Boolean], scores: Map[String, Vector[Either[String, Score]]],  // one entry per repeat; Left: error
    error: Option[String])
final case class MetricSummary private (name: String, n: Int, errors: Int, missing: Int, mean: Option[Double],
    meanInterval: Option[Interval], passRate: Option[Double], passRateInterval: Option[Interval])
final case class RunCost private (startedAt: Instant, finishedAt: Instant, usage: UsageSummary, calls: Long,
    embeddingCalls: Long, unpricedCalls: Long, cases: Vector[CaseCost]) // per case: usage, unpriced calls, latency

object EvalRun:
  def read(path: Path): Result[EvalRun]
  def write(run: EvalRun, path: Path): Result[Unit]
  def baselineOutput(run: EvalRun): ExampleId => Option[String]
```

`RunCost`'s totals come from the run meter when one is set, otherwise from the sum of the case meters.
`MetricSummary.n` counts the cases scored; `errors` the cases whose scorer returned a `Left`; `missing` the cases
with no output to score, because the target failed or a limit stopped the run first.

`EvalRun.write` stores one JSON file: `"llm4sEvalRun": 1`, the only version field, then header, metrics, cases and cost.
Cases are sorted by id; map keys, model lists and sets are written sorted; numbers in the canonical form above, at full
precision (reports may round for display; the file never does). The volatile parts (times, usage, latency) are all in
`cost`, at the end. In a diff, metrics and cases change only when a result did; the header also changes when the llm4s
version or the caller's `labels` do, which is meant to show. With `repeats > 1`, a case's scores are listed per repeat,
a metric's mean is over all repeats, and a case **passes** a pass/fail metric only if every repeat passed, so the pass
rate is over cases. A repeat whose scorer erred counts under `errors` and makes the case neither pass nor fail: it is
left out of the pass rate, not counted as a pass. A golden-file spec pins the format in slice (b). Format 1 may still
change until `llm4s-eval` is first released; from then it is frozen, a change bumps the version, and a reader reads
every older version and refuses a newer one.

**Intervals where they are cheap.** A pass rate gets a 95% Wilson interval (closed form, sound at small `n` and at
0% or 100%); a mean gets a 95% percentile bootstrap, 1,000 resamples drawn from the run's seed. Both cost
microseconds next to one model call.

### Baselines and CI

A baseline is a run record committed to the repository. Nothing new is stored. It holds the model's outputs, and with
them any personal data in the dataset or its answers, so it needs the same care as the dataset.

```scala
enum Threshold:
  case MinMean(metric: String, min: Double)
  case MaxDrop(metric: String, drop: Double)        // baseline mean - current mean
  case MinPassRate(metric: String, min: Double)
  case NoNewFailures(metric: String)                // a case that passed in the baseline fails now
  case MaxErrors(metric: String, extra: Int)        // at most `extra` baseline cases are bad now (gone, no output, erring or missing score)

object Regression:
  def check(current: EvalRun, baseline: EvalRun, thresholds: Seq[Threshold]): Verdict

final case class Verdict private (passed: Boolean, partial: Option[String], failures: Vector[ThresholdFailure],
    incomparable: Vector[Incomparable], added: Set[ExampleId], removed: Set[ExampleId],
    promptChanged: Set[ExampleId],   // shared cases whose CaseResult.promptHash differs
    modelsChanged: Option[ModelChange])
final case class ModelChange(baseline: Vector[ModelName], current: Vector[ModelName])
```

**What cannot be gamed.** A scorer error or a missing case is left out of a mean, so a judge that errors on exactly the
bad answers, a run stopped early, or a run cut to its good cases could raise it. One rule closes that, in two halves.
*A baseline is a run update would write*: it has a case and a scorer, an output for every case, no error from a judge,
and a scored case per metric; the one bad case it may hold is a non-judge scorer's error on a case with an output
(`exactMatch` on a case with no reference). `EvalSuite`'s update refuses any other run, and the check fails against
any other baseline, so one committed by hand keeps the rule too. *Against such a baseline, every baseline case that is
bad now counts*: gone from the current run, with no output, or with an erring or missing score, unless it is that one
excused error in both runs. A case whose output is gone always counts. A case only the current run has is left out of
every comparison, so a judge error on one fails the check too, naming the judge and the cases. The check fails past `MaxErrors(metric,
extra)`'s `extra` such cases (0 without one), and when the current run is `Partial` (`Verdict.partial` says why),
whatever the thresholds say. (Until slice (d) this read "`errors + missing` exceeds the baseline's"; see "Choices
made in slice (d)".)

`NoNewFailures` and `MinPassRate` need a pass/fail metric; on a graded one (`passed = None`) `Regression.check` reports
the threshold as a failure that says so, as it does for a threshold naming a metric the run lacks. Comparison is per
case id over the cases both runs have; added and removed cases are listed, never mixed into a mean. A metric whose
scorer fingerprint changed (another judge model or rubric) is **incomparable** and fails the check until the baseline is
refreshed. A different target model is the change being measured: it does not fail the check, and
`Verdict.modelsChanged` shows it.

Reporters: `ConsoleReport` (per-metric table, then the cases that moved, worst first), the record as JSON, and
`JUnitReport` (one test case per threshold and per newly failing case). With ScalaTest:

```scala
trait EvalSuite:
  this: AnyFunSuite =>
  def evaluate[I: Writer, R: Writer, O: ReadWriter](name: String)(dataset: => Result[Dataset[I, R]],
      target: Target[I, O], scorers: Seq[Scorer[I, R, O]], baseline: Path, thresholds: Seq[Threshold],
      options: EvalOptions = EvalOptions()): Unit

class SupportBotEval extends AnyFunSuite with EvalSuite:
  evaluate("support bot")(
    dataset = DatasetFile.readJsonl[String, String](Paths.get("eval/support.jsonl"), "support"),
    target = Target.prompt("support", "v4", client, ModelName("gpt-5.6-luna"), options)(renderSupport),
    scorers = Seq(Scorers.contains("refund"), JudgeScorer.graded(judge, ModelName("gpt-5.6-terra"), helpfulness)),
    baseline = Paths.get("src/test/resources/eval/baselines/support.json"),
    thresholds = Seq(Threshold.MaxDrop("judge.helpfulness", 0.05), Threshold.NoNewFailures("contains.refund"))
  )
```

`evaluate` takes the dataset as a `Result`, so a file that fails to load fails the test. It writes the record and
JUnit file under `target/eval/` and fails with the console report on a failed verdict. `testOnly *SupportBotEval --
-Dllm4s.eval.update=true`, ScalaTest's own config map, overwrites the baseline for review in the PR diff; the library
reads no environment variable or system property.

### Reproducibility

- **Seeds** wherever llm4s draws a random number: subsetting, the pairwise order, the bootstrap. One `seed`, default 0,
  never the clock (unlike `TestDataset.sample`, `TestDataset.scala:71`). Each case's seed derives from the run seed and
  its id, so concurrency does not change it.
- **Pinned in the record**: dataset hash, target fingerprint, prompt hash, every model that answered, scorer
  fingerprints, seed, llm4s version, labels.
- **Offline**: a scorer or threshold change re-scores from the output cache. A full replay, target and judge, runs
  through `llm4s-testkit`'s `CassetteHttpClient` (#459) in `CassetteMode.RecordIfMissing`: with the cassette checked
  in it replays, and fails on a changed request instead of replaying a stale answer. It covers only clients that send
  through `Llm4sHttpClient`; for the others the sample and specs use `ScriptedLLMClient`.

A live re-run still differs, since provider sampling is not deterministic; `repeats`, the intervals and `MaxDrop`
are for that.

### Online evaluation later

Not built now, but the record leaves room. A later format version makes `dataset` optional beside a `source`
(a dataset, or a traffic window: a time range and a trace filter), and keys cases by trace or run id instead of
example id. Scorers that need no reference (judges, trajectory checks, deterministic output checks) apply unchanged;
reference-based ones report `missing`. Baselines and thresholds then compare two windows the way they compare two
dataset runs.

### Tracing, Java and Kotlin

`Eval.run` emits `TraceEvent.CustomEvent("llm4s.eval.case", ...)` per case and `"llm4s.eval.run"` at the end, so
console, Langfuse, OpenTelemetry and `TraceCollectorTracing` show an evaluation unchanged. A client in
`TracingLLMClient` traces its calls as today, and an agent run carries its content since #2950. No `TraceEvent` case
is added: it is a `@Stable` sealed trait (`TraceEvent.scala:60`), and a new case breaks an exhaustive match, the
reason [RFC 0010](../rfcs/0010-audio-and-large-media.md) gives for `ContentPart`. Writing scores to Langfuse's API is
deferred.

A Java facade (`JEval`, in its own module as `llm4s-java-rag` is) and Kotlin after it are deferred until the Scala
API settles. The record and JUnit XML are plain files a Java or Kotlin build can gate on meanwhile.

### API stability and the RFC process

`llm4s-eval` is Experimental, and every new top-level type is `@Experimental`; it can change in a minor release with
a migration note. `org.llm4s.eval.dataset` keeps its Beta tier. The run record is versioned on its own (above).

**This conflicts with the RFC process.** `docs/rfcs/README.md:27-31` requires an RFC for a module's tier (making a
module Experimental), a new SPI (something users or other modules implement: `Scorer` and `Target`, which `llm4s-rag`
implements in slice (f)) and a persisted schema (the run record). This design has all three. The epic asks for the
design in `docs/design/`. Each trigger alone requires the RFC. Proposed: keep the design here, and add with slice (a) a
one-page RFC that states the three decisions (the tier, the `Scorer` and `Target` SPI, run-record format 1) and links
this document. The README allows a short RFC linking a design for a change to a Frozen API; this applies that allowance
by analogy.

## Alternatives

- **Wrap an external framework** (Ragas, DeepEval, promptfoo, OpenAI Evals, a hosted service). A Python or Node
  runtime in a JVM build is what #410 avoided, and a hosted one sends cases to a third party. `JsonlCodec`'s format
  stays close to what Langfuse and LangSmith import.
- **Core.** The Frozen spine; this is neither small nor settled.
- **`llm4s-rag`.** Every prompt or agent user would pull RAG, the knowledge graph and Langfuse's sender.
- **`llm4s-agent` depends on eval.** A Frozen module would carry an Experimental one.
- **Separate `llm4s-eval-agent` and `-scalatest` modules.** Cleaner classpaths, three modules to register for a few
  hundred lines; optional dependencies have a precedent, and the split can come later.
- **A new case type.** A second dataset type, what #411 was closed for.
- **A score as a `Double`.** Loses the reasoning, the judge record, and error versus zero.
- **Do nothing.** Ad-hoc scripts, and metrics for RAG only.

## Compatibility impact

- **Modules and tiers:** new `llm4s-eval` (Experimental, with the Beta `dataset` package). `llm4s-rag` (Beta) gains
  a dependency on it and, in slice (f), additive types. No Frozen module changes.
- **Binary and source:** the moved classes keep names and package, and `llm4s-rag` depends on their new module, so
  code compiled against `llm4s-rag` links and compiles, unless a build excludes its transitive dependencies.
- **Behaviour:** none. The RAGAS metrics, `RAGASEvaluator` and the RAG benchmark are untouched.
- **Wire formats:** one new: the run record. `JsonlCodec`'s format is unchanged.

Migration: none. The CHANGELOG notes the module, and that `org.llm4s.eval.dataset` now ships in `llm4s-eval`, which
`llm4s-rag` brings in.

## Delivery

One PR per slice, each with tests and its guide section, so the epic's docs item (e) lands across them.

- **(a) Module and datasets.** The module checklist, the `git mv`, `rag` depends on `eval`, `DatasetFile`,
  `DatasetVersion`, the v1-scope rows, the short RFC.
- **(b) Runner and record.** `Target.fn`, `Target.prompt`, `Scorer`, `Score`, `Scorers.exactMatch` only, `Meter` and
  `Eval.meter`, `Eval.run` with limits, `EvalRun` and its golden spec, `ConsoleReport`, an offline sample on
  `ScriptedLLMClient`.
- **(c) Scorers and cache.** The other `Scorers`, `JudgeScorer`, `EmbeddingSimilarity`, the output and judge caches,
  and the cassette replay of a full run, target and judge (#459).
- **(d) Baselines and CI.** `Regression`, `Threshold`, intervals, `JUnitReport`, `EvalSuite`.
- **(e) Agents.** `AgentTarget`, `Trajectory`, a cookbook recipe.
- **(f) RAG.** `RagasScorer`, `RagTarget`, `TestDataset` to `Dataset`.
- **(g) The rest.** Tracing events, `repeats` with a self-consistency scorer for #428.

Order: (b) needs (a); (c), (d), (e) and (f) each need (b); (e) needs (c) only to judge answers. (d) adds the
intervals and (g) the per-repeat layout to format 1, which freezes at the first release that ships `llm4s-eval`, so
those slices land before that release or bump the version.

Epic slices: (a) datasets, scorers and a prompt runner are (a) to (c) here; (b) baselines, reporters and ScalaTest
are (d); (c) agents are (e); (d) RAG is (f); (e) docs and samples ship with each.

## Decisions from review

Settled on #3445 by the maintainer; these were the open questions.

1. **Thresholds gate the check.** A paired-bootstrap significance option on `MaxDrop` (fail only when the interval of
   the drop excludes zero) can come later, with no change to the record format.
2. **No shared judge engine in core** for now. `JudgeScorer`, `rag.evaluation.Judge` and `LLMGuardrail` stay three thin
   callers of `JsonReply`; a shared engine would have to sit in core, which is frozen. Moving `rag.evaluation.Judge`
   onto `JudgeScorer` after slice (f) is a follow-up.
3. **Run records go under `target/eval/`, baselines in `src/test/resources`.**

## Choices made in slice (b)

Where the sections above are silent, or this slice changed them, slice (b) chose as follows (the sketches above
show the result); format 1 is what `EvalRunGoldenSpec` pins.

- **Record layout.** `"llm4sEvalRun": 1`, then `header`, `metrics` and `cases` one per line, then `cost`, each line in
  the canonical encoding, and a final newline: one JSON document that still diffs line by line. An empty `Option` is
  `null`, never left out. The seed is a decimal string (a JSON number loses a `Long` past 2^53), a cost a decimal string
  (`BigDecimal`), times ISO-8601, latencies whole milliseconds (`latencyMillis`). `RunOutcome` is `"Complete"` or
  `{"partial": "<reason>"}`, as `OutcomeStatus` writes `Blocked`. `UsageSummary` is written field by field, not with its
  `macroRW`, so the record does not change when that codec does.
- **A scorer's error is kept per repeat**: `CaseResult.scores` is `Map[String, Vector[Either[String, Score]]]`, written
  `{"error": "<message>"}` in place of a score, so an error is in the record and not only counted.
- **`MetricSummary.mean` is an `Option`**: no score, no mean, rather than `NaN`. `meanInterval` and
  `passRateInterval` come with slice (d).
- **The per-repeat shape is in format 1 now** (`outputs`, `cached`, `scores` and `CaseCost.latencies` are vectors,
  `repeats` is 1), so slice (g) adds the `repeats` option without changing the format. `EvalOptions` has no
  `repeats`, `outputCache` or `cacheOpaqueTargets` yet; `cacheHits` is always 0.
- **Every dataset case is in `cases`**: one a limit stopped the run before is listed with the error
  `not run: <reason>`. Cases start in id order, so which cases a limit leaves out does not depend on the dataset's order.
- **Errors are stored as `LLMError.message`**, without the class name and context `formatted` adds.
- **Limits** are checked before each case starts: `maxCalls` against chat plus embedding calls, `maxCost` against the
  total cost (`maxCost N reached`) after the unpriced check (`cost unknown`). A limit of 0 runs no case.
- **Case meters** also record a failed call of `Target.prompt`, so the limits see it without a run meter.
- **A case's seed** is the first 8 bytes of the sha-256 of `"<run seed>\u0000<example id>"`.
- **Timeouts** interrupt the case's worker thread; a target or scorer that ignores interrupts keeps running after its
  case is recorded, so `concurrency` bounds the cases being recorded, not such stragglers. Such a worker scores nothing
  more for its case: a flag set at the timeout is checked before the first scorer and between scorers, so no scorer
  (a paid judge, from slice (c)) runs outside the run's totals and limits.
- **The dataset's version is computed before any call**, beside the id check: a `Writer[I]` or `Writer[R]` that throws
  is a `Left` before the first target call, not a run lost after every call.
- **A `Set` is written as an array sorted by its elements' canonical text** (`String.compareTo`), wherever it sits in
  an output, an input or a reference output, and so is a `Map` upickle writes as an array of `[key, value]` pairs:
  the canonical encoding above says a `Set` is a sorted array, and JSON alone cannot tell a `Set`'s array from a
  `List`'s, so the writer walks the value beside its JSON, through case-class fields, `Option`, `Either`, tuples, maps
  and other collections. `DatasetVersion` (slice (a)) does the same, so the version of a dataset whose inputs or
  references hold a `Set`, or a `Map` with tuple or case-class keys (written as pairs), changed with this slice; one of
  strings or JSON did not. Limit: a case-class field is matched by name, so one renamed with `@upickle.implicits.key`
  is not walked and a `Set` inside it keeps its iteration order. (Slice (c) closed a second gap: an `Option` directly
  inside an `Option`, which upickle writes as a one-element array, was not unwrapped, so `Some(Some(set))` kept its
  order. It is now unwrapped at every depth.)
- **The reader checks consistency** as well as types: one case and one cost entry per example id, as many cache flags
  and scores per scorer as outputs, scores only under the header's scorer names, and no negative count (`n`,
  `errors`, `missing`, `repeats`, `cacheHits`, the dataset's `cases`, calls, tokens and latencies).
- **`OutcomeStatus`'s encoding is pinned by slice (e)**, which adds `AgentTarget` and so the type; slice (b) has no
  agent output to pin.
- **An output its writer cannot write** is that case's error, a `StackOverflowError` from the writer included. Any other
  fatal error from the writer ends the run with a `Left`. A fatal error from a target is that case's error; one from a
  scorer is that scorer's error and the error of every scorer after it, and the case keeps its output.
- **The prompt hash's minimal form**: per message `role` and, by role, `content` (system), `parts` (user, tool), `text`
  and `toolCalls` (assistant; empty text is `null`), `toolCallId` (tool); a part is `{"text"}`, or a media type with
  the bytes' `sha256`, its `url` or its `providerFile`. `Target.prompt`'s fingerprint options list only the options set.
- **`llm4sVersion`** is the `Implementation-Version` of core's jar, or `unknown` when classes come from a directory.

## Choices made in slice (c)

Where the sections above are silent, or this slice changed them, slice (c) chose as follows.

- **A judge takes its model.** `JudgeScorer.graded(client, model, rubric, options)` and `pairwise(client, model,
  rubric, baseline, options)` take the `ModelName` the client was built for, as `Target.prompt` does: an `LLMClient`
  does not expose it, and the fingerprint (`JudgeRecord.model`) must be known before any call, since the header pins
  it. Each score's `judge` records the model the completion says answered, so a moved alias shows per score.
- **The judge's reply.** Graded and pass/fail ask for `{"reasoning", "score"}` (reasoning first, so a model that
  writes in order reasons before it scores), the score's schema an `enum` of the allowed integers (1..points, or 0 and
  1). Pairwise asks for `{"reasoning", "winner"}`, `winner` one of `"A"`, `"B"` and `"tie"`. A score that is not a JSON
  number (`"3"`), not whole, or off the scale is an error. `reasoning` is optional on read. A graded score is
  `(grade - 1) / (points - 1)`, with `details` `{"score", "points"}`; a pass/fail score has the pass flag; a pairwise
  score has `details` `{"order": "output_first" | "baseline_first", "winner": "output" | "baseline" | "tie"}` and no
  pass flag. A graded scale of fewer than 2 points is an error on every case, with no call. The question, reference
  and answers are fenced in tags (`<question>`, `<reference_answer>`, `<answer>`, `<answer_a>`, `<answer_b>`) that the
  instructions call data; a case with no reference shows none. Any of those tags inside the text, in any case and with
  whitespace around its `/`, is neutralised by a zero-width space after the `<`, so an output cannot close its block
  and address the judge (#3960); text without one is sent as it is. The run record does not pin the
  prompt text: the fingerprint's version (`graded-1`, `pairwise-1`) changes when it does, and `JudgeScorerSpec` holds
  the text of each version, so an edit without a bump fails there (#3697 review).
- **Judge names and hashes.** Graded is `judge.<rubric>`, pairwise `pairwise.<rubric>`, so both fit in one run.
  `rubricHash` is the sha-256 of the canonical `{"criteria", "name", "scale"}`, a scale written `"pass_fail"` or
  `{"graded": n}`; pairwise, which ignores the scale, hashes `{"criteria", "name"}` only, so a scale change is not a
  new pairwise fingerprint. `JudgeRecord.options` lists only the caller's options that are set, as `Target.prompt`'s
  do, without a response format: the judge sets its own on every call, replacing one the caller passed.
- **Pairwise order**: the output is answer A when the case seed is even. A run's case seeds are the first 8 bytes of a
  sha-256, so either order is equally likely and the same on every JVM; `java.util.Random(seed).nextBoolean()` was
  tried and gives the same order for every small seed, as a caller's own `CaseContext` seeds may be.
- **Deterministic scorers.** `containsReference[I]` (`contains_reference`) and `numericTolerance[I](tolerance)` are
  `Scorer[I, String, String]`, so they apply to `Target.prompt`'s output and a dataset of strings directly; numbers are
  read as decimals (`BigDecimal`, trimmed) and compared exactly, ends included. `regex` passes when the pattern is
  found anywhere (anchor it to match the whole output). `jsonSchema` reads the output's JSON as core's `JsonReply`
  does, past a fence or prose, and checks it with the module's `JsonSchemaValidator`. A parameter the scorer cannot use
  (a pattern that does not compile, a negative tolerance) is an error on every case rather than a `Left` from the
  factory, so the signatures stay those of the sketch. Each parameterised scorer's fingerprint version is `1-` and the
  first 8 hex digits of the sha-256 of its parameter (the needle, the pattern, the canonical schema, the tolerance's
  canonical number), so a renamed scorer whose parameter changes is still a new fingerprint.
- **`EmbeddingSimilarity[I](client, model, passAt)`** takes the `EmbeddingModelConfig` each request names, which an
  `EmbeddingRequest` needs and an `EmbeddingClient` does not hold. It embeds output and reference in one call, recorded
  in the case meter (`embeddingCalls`). A vector of zeros or two of different lengths is an error; a cosine rounding
  puts past +-1 is read as +-1. It is named `embedding.<model>`, with `details` `{"cosine"}`; its version pins model,
  dimensions and `passAt`.
- **The caches.** `EvalOptions.outputCache` is a directory, created before any call (a `Left` if it cannot be). One
  file per entry, `<dir>/outputs|scores/<2 hex>/<sha-256 of the key>.json`, holding
  `{"key", "llm4sEvalCache": 1, "value"}` in the canonical encoding and written atomically. An output entry holds the
  output's JSON and the models that answered, read back with `Reader[O]`; one that no longer reads, a damaged file or
  another key's entry is a miss (logged), and the run writes it again. Only an output the record keeps is stored: a
  failed or unwritable one is asked again next run, as is a scorer's error. A cached output's latency is the time the
  read took. The output key holds no seed, so with `cacheOpaqueTargets` a target that reads `CaseContext.seed` replays
  its first run's output under another seed. "Opaque" means the target's `promptHash` is `None`, so a target of your own that exposes its prompt hash
  is cached by default. Scores are cached only for llm4s's judge and embedding scorers: a scorer of your own may depend
  on what its fingerprint does not say, so it is never cached (deterministic ones are cheap to rerun anyway). The
  score key is the scorer's fingerprint, the example id, the sha-256 of the canonical `{"input", "reference"}`, the
  sha-256 of the output's canonical JSON and, for pairwise, the baseline output's sha-256 and the display order. An
  `on` view is not cached: its key would hold the whole output's hash but not the function, so a view moved to another
  part of the same output would hit the old part's score. So a judge of an agent's answer
  (`.on[AgentOutcome](_.answer...)`) is asked again each run until a later slice gives views a key. The key has no
  repeat, as the design's has none: with `repeats` (slice (g)), repeats with the same output share one judge score.
  The judge reads its reply's first `{...}` block (`JsonReply.extractOf`), so a bracketed list in prose before the
  object does not hide it. `cacheHits` counts outputs read from the cache; a
  cached score is not flagged, since it is the same score.
- **The cassette replay** is `CassetteReplaySpec`: the SDK-free `OpenAICompatibleClient` (a test dependency of the
  module) records a run's target and judge exchanges to one cassette in `RecordIfMissing`, and the same run replays
  them with no live client and the same header, metrics and cases; an edited rubric fails each judge call with the
  cassette's mismatch instead of replaying a stale answer. No cassette is checked in: the spec records its own, so the
  judge's prompt can change without a refreshed fixture.
- **Follow-ups from the slice (b) merge review** (#3678): a case that ends with a fatal error (an output writer's)
  stops dispatch, so no case starts after it; `Target.prompt` records a client that throws as a failed call and
  returns a `Left`; a write or read failure with no message names the exception's class; and `EvalRun.read`
  refuses a record whose `cost.cases` ids are not exactly its cases' ids. `Eval.meter`'s client does **not** forward
  `completeStructured`: no provider in the repository overrides it, so a forward would land in core's default on the
  inner client and lose the call's cost and tokens, while the default run on the metered client calls its `complete`
  (the provider's own) and is metered. If a provider gains a native `completeStructured`, an explicit opt-in can
  forward to it then. Judge and embedding clients that throw are recorded as failed calls and returned as a `Left`,
  as `Target.prompt`'s are, so `maxCalls` counts them.

## Choices made in slice (d)

Where the sections above are silent, or this slice changed them, slice (d) chose as follows.

- **Intervals are in format 1.** `MetricSummary` gains `meanInterval` and `passRateInterval`, each an `Interval(lower,
  upper)` written `{"lower", "upper"}` or `null`, after `mean` and `passRate` in key order. Format 1 is not yet
  released, so, as "Delivery" says, this changes format 1 rather than bumping it; a format-1 file written before this
  slice lacks the two fields and is refused. The reader also refuses an interval whose lower end is above its upper,
  and an interval with no mean or pass rate beside it.
- **Wilson** is the closed form with z = 1.959963984540054, over the cases the pass rate counts. At 0% or 100% its end is
  exactly 0 or 1, not the 0.9999999999999999 floating point gives.
- **The bootstrap resamples cases**, not scores, so with repeats (slice g) a case's repeats stay together: 1,000
  resamples, each the mean of every score of the cases drawn, and the 26th and 975th of the sorted means. Draws are
  SplitMix64 from the metric's seed (the first 8 bytes of the sha-256 of `"<run seed>\u0000<metric name>"`, as a case's
  seed is drawn from its id), each index the unsigned remainder by the number of cases, so the interval is the same on
  every JVM and an independent script reproduces it.
- **Which cases a threshold reads.** `MinMean` and `MinPassRate` read the current run's summary, over all its cases: they
  are absolute. `MaxDrop`, `NoNewFailures` and the errors rule read only the shared cases. Every comparison has a
  tolerance of 1e-9, so a drop from 0.8 to 0.75 passes `MaxDrop(m, 0.05)`. A threshold whose value is NaN or infinite
  fails rather than passing every comparison, and so does a negative one (`MaxErrors(m, -1)`, `MaxDrop(m, -0.1)`, a
  negative minimum), which reads as a typo. A threshold listed twice is checked once. `Threshold.describe` writes a
  value at full precision, so two thresholds that differ never share a JUnit test case name.
- **One baseline rule, not one patch per probe.** Review rounds of this slice found, one at a time, an error moved to
  another case, a run sharing no case with its baseline, a dropped scorer, an empty baseline, a baseline written
  during a target or judge outage, and a run cut to the cases its baseline scored. The design said two things that
  disagreed (the errors rule compared totals, while "What cannot be gamed" said it closes the judge-errs-on-the-bad-
  answers route, which totals leave open), and each fix left the neighbouring hole. So the slice keeps one rule,
  stated in "What cannot be gamed" above and in `Regression.baselineProblems`, which both `EvalSuite`'s update and
  `Regression.check` call. Its problems, each named with its cases or metric: a partial run; no case; no scorer; a case with no output
  (the target failed); an error from a judge (`ScorerFingerprint.judge` is set: an outage or a rate limit must not
  become the reference); a metric scored on no case. The check then counts, per metric both runs have, every baseline
  case bad now, excusing only a non-judge scorer's error on a case with an output in both runs, and `MaxErrors(metric,
  extra)` allows up to `extra` (the design's deliberate exception). The invariant this keeps: a check built from
  `EvalSuite` and any threshold list does not pass when the current run compares fewer cases or metrics than the
  baseline holds, or when either side scored nothing, except as a `MaxErrors(metric, extra)` explicitly allows up to
  `extra` cases. **Cost**: a case a judge always errs on (too long for its context, say) blocks an update until the
  case or the judge is fixed; with `repeats > 1`, one erring repeat is enough (slice (g) kept this; see "Choices made in slice (g)"). An embedding
  scorer's errors are excused like a deterministic one's, since its fingerprint names no judge; an embedding outage at
  update time is therefore not caught (open). A case only the current run has is in no comparison and left out of
  every mean, so a judge error on one, or no output for one (the target failed or timed out), fails the check
  whatever `MaxErrors` allows, naming the cases (#3729 review). One gap is left for the maintainers: on a judge
  metric the baseline lacks (a new scorer), a judge error fails only on added cases, since shared cases have no
  baseline score to compare with.
- **`MaxErrors` changed meaning.** `MaxErrors(metric, extra)` is now an absolute count of baseline cases bad now (gone,
  no output, an erring or missing score), not "errors plus missing over the shared cases exceeds the baseline's". It is
  stricter in every case constructed in review. Its cost: one flaky judge call or target failure blocks a baseline
  update, and a committed baseline with one missing output fails every check until refreshed. The reviewer left the
  rule in place and asked for the meaning to be stated; the guide and the Scaladoc of `MaxErrors` say it.
- **A threshold not checked is skipped in JUnit**, not shown passing: a relative threshold (`MaxDrop`,
  `NoNewFailures`, `MaxErrors`) on an incomparable metric is a `<skipped message="not compared: the scorer changed
  (...)"/>` test case. A failed JUnit write on a failed verdict is reported beside the regression, not instead of it.
  `ModelChange`'s constructor is `private[eval]`, like `Verdict`'s.
- **Removed metrics.** A metric only the baseline has (a scorer dropped, or renamed, which makes it a new metric) is
  listed in `Verdict.removedMetrics` and fails the check until the baseline is refreshed, shown in the console report
  and in JUnit's "scorers are unchanged" check: dropping a failing scorer cannot turn the check green.
- **Missing metrics.** A threshold naming a metric the current run lacks fails; so does `MaxDrop`, `NoNewFailures` or
  `MaxErrors` naming one the baseline lacks, which a baseline refresh fixes. An incomparable metric is reported once:
  its relative thresholds are not checked, its absolute ones are.
- **Pass and fail per case.** `NoNewFailures` lists a case that passed every repeat in the baseline and was scored in
  every repeat now with some repeat failing; a case that now errs is left to the errors rule. A metric is graded when it
  has scores and none, in either run, has a pass flag.
- **`promptChanged`** lists a shared case only when both runs have a prompt hash for it, so a case the current run did
  not reach is not listed. `modelsChanged` compares the headers' `models`, the models that answered.
- **A partial baseline** fails the check: its cases not run have no output, a baseline problem.
- **Types.** `ThresholdFailure(metric, threshold, reason, cases)`, with `threshold = None` for the errors rule;
  `Incomparable(metric, baseline, current)` with both fingerprints, and `change` naming the fields that differ (version,
  judge model, rubric hash, judge options); `Threshold.describe` for reports. `Interval.of(lower, upper)` is the public
  constructor and refuses what the reader refuses (an end that is not finite, a lower end above the upper). Both case classes
  and `Verdict` are built only by `Regression.check`.
- **`JUnitReport.render(name, thresholds, verdict)`** takes the thresholds, since a verdict lists only failures. One
  `testsuite` with four checks every verdict makes (the run is complete; the baseline is one update would write; no
  baseline case is bad now and no added case lacks an output or has a judge error; scorers are unchanged), one test
  case per threshold (skipped, with the reason, when the check did not compare it), and one failing test case per
  newly failing case. Characters XML 1.0 cannot hold are written as `?`.
- **`ConsoleReport.render(current, baseline, verdict)`** adds to the run's report the verdict, its reasons, the cases
  added, removed or with a changed prompt, a model change, and the shared cases whose score moved: a case that lost its
  score first, then the largest drops. The run's report lists each metric's intervals under the table, which keeps the
  table's columns as they were.
- **`EvalSuite`** is a `TestSuiteMixin` with the self-type `AnyFunSuite`: it reads ScalaTest's config map in
  `withFixture`, the only place a `test` body's config map is visible. Files go under `evalOutputDir`, by default
  `target/eval/` relative to the working directory, named `<suite id>+<hash>+<test name>` (names lowercased, other
  characters `_`; `<hash>` the first 8 hex digits of the sha-256 of the raw suite id, so `pkg.Foo$Bar` and
  `pkg.Foo_Bar`, or ids differing in case, keep apart; `+` is a character no part can hold, so suite `a` with test
  `b.c` and suite `a.b` with test `c` keep apart), so two suites with a test of one name keep apart; a second test in one suite whose name makes the same file
  name fails and says to rename one. `<file>.json` is written when the run ran, `<file>.junit.xml` when it compares.
  Both are removed when the test starts, so a test that fails before writing them (no baseline, an unreadable one, a
  dataset that does not load) leaves no report of an earlier run behind. With no baseline the test fails and says how to write one.
  The update writes the baseline and passes without checking thresholds, since the baseline is reviewed in the diff;
  it refuses a partial run. ScalaTest is an optional dependency of `llm4s-eval`, as the module placement says, not a
  separate module.

## Choices made in slice (e)

Where the sections above are silent, or this slice changed them, slice (e) chose as follows.

- **`llm4s-agent` is an optional dependency** of `llm4s-eval` (`agent % "optional"`), as "Module placement" says, not a
  separate `llm4s-eval-agent` module: only `org.llm4s.eval.agent` needs it, a prompt or RAG user never gets it, and
  `llm4s-agent` (Frozen) never depends on the Experimental module.
- **`AgentOutcome.toolCalls` is a `Vector[CalledTool]`**, not core's `ToolCall`: a `ToolCall` carries the provider's
  call id, which differs on every live run, so every agent case's line in the record would change on every run, against
  "metrics and cases change only when a result did". No check reads the id. A `CalledTool` is the tool's name and
  arguments, the `agent` that called it, its `depth` (0 for the run's own thread) and `succeeded` (`true`, `false` for
  an error result, a failed argument check, an unknown tool, a denial or a rejection, `null` with no result: waiting
  for an approval or an answer, or never run).
- **Subagents' calls are in the outcome** (#3431 slice (e) gate): a delegated child works in a thread of its own, and
  its messages never reach the parent's, so reading `AgentResult.messages` alone listed only the `task` call, and a
  forbidden tool a subagent called passed `neverCalled`. `AgentTarget` runs the turn with `Agent.stream(..., nested =
  true)` and reads each `AgentEvents.ToolExecuted`: the root's give each own call its `agent` and `succeeded`, and a
  child's (inside `StreamEvent.Nested`) add the child's calls, with its agent id and depth, and the arguments of its
  live `ToolCallStarted` (`null` if none came). The run's own calls come first, in message order, then the children's,
  ordered by the parent's call that delegated to each child (a reused id matched in turn), then within each child,
  then its own subagents' the same way, so the record's line does not depend on which child finished first.
  `Agent`'s runtime, where a child's history is, is not public.
- **Every call exactly once, with its result** (second gate review). The invariant: every tool call the run caused, at
  every depth, is recorded once with a correct `succeeded`, whatever ids providers send and whether or not its task
  committed, and any lost event makes the case an error. Providers reuse ids across turns (`OpenAICompatibleClient`
  gives each turn's first call `call_0` when the server sends none, #3130; `WatsonXClient` too), so nothing is keyed by
  call id alone: the run's own results are matched to its messages' calls in order, by id and tool, each used once;
  a child's call is entered on its live `ToolCallStarted` with no result, and its `ToolExecuted` (stored only when the
  task commits) fills the result, matched by idempotency key, else the earliest open entry with its id and tool. So a
  child call whose task failed before committing (a `Fatal` tool, a middleware that threw after the tool ran) is
  recorded with `succeeded = null`. A tool a child does not have is announced only by its result, as `<unknown>`.
- **Lost events: no reconstruction of a partly lost run** (decided by the reviewer of slice (e), fourth gate). (a) A
  child's `LiveGap(0)` for a run the stream has seen no event of is a run never followed (the run that settles a
  failed child is one): it is read back from the child's durable log with `Agent.subscribeChild`, up to its terminal
  event (5 s at most; the subscription's own `Disconnected` ends the wait at once; an interrupt cancels the
  subscription, keeps the interrupt flag and still forgets the thread). (b) A `LiveGap` for a child run the stream has
  seen events of (a forwarder that fell behind, `ChildRunner`), a `LiveGap` with a count, any `Disconnected`, and
  events of a run after it was reported not followed make the case an error, with no read-back: after such a gap
  neither the child's nor its grandchildren's events arrive and no gap is reported for the grandchildren, so a
  grandchild's later forbidden call would be missed. (c) A read-back run is an error unless its model calls'
  `ModelCallCompleted.toolCalls` sum to exactly the results it stored and its thread has no child at all
  (`Agent.children`, listed after the read-back reached the run's end, so a child started meanwhile is listed);
  nothing recurses. Delegation is never read from a tool's name: a typed subagent is offered as `task_<id>`. This errs
  to an error, never to a pass: the invariant is that a forbidden call at any depth is either recorded or the case is
  an error. A reader for a child thread's messages in `llm4s-agent` (proposed as a follow-up) would remove these error
  cases. The count assumes every model step that issues calls stores a `ModelCallCompleted` (`ModelContext` emits one
  per model call); the tool loop's model node has no `CachePolicy`, which would answer a step without running it and
  so without the event. Such a step would make the count too low, which loses the case rather than passing a missing
  call, unless its calls also left no result.
- **A child takes its place when announced.** A child is registered on its parent's live `SubagentEvents.TaskStarted`,
  not on its first tool event, so a child that makes no call still takes the slot of its delegating call, and later
  children pair with their own calls when ids are reused. A child with no delegating call to pair with (its parent's
  turn was blocked) is placed by agent id, then thread id, not by arrival, so the record line is stable.
- **Which checks see which calls.** `calledTools` reads the run's own calls (depth 0), the trajectory of the agent
  being evaluated, as the design's "from the run's AssistantMessages" says; `neverCalled` reads every call at every
  depth, since a forbidden call is forbidden whoever makes it. A call counts as called whether its tool succeeded or
  not; `calledTools(..., succeeded = true)` counts only calls that succeeded, under the name `called_tools_succeeded.`
  and a version with `"succeeded": true` in its parameter (the default's version is unchanged). `maxSteps` reads the
  run's own steps; `maxTokens` the run's tokens, subagents included.
- **The outcome's encoding** is written by hand, not with `macroRW`: `{"answer", "status", "steps", "tokens":
  {"input", "output", "thinking"}, "toolCalls": [{"agent", "arguments", "depth", "name", "succeeded"}]}`, `answer` and
  `succeeded` `null` when there is none, and `status` as `OutcomeStatus` writes it (`"Completed"`, ...,
  `{"blocked": "<guardrail>"}`). The reader refuses a missing field, an unknown status, a negative or fractional count
  and a call missing a field, so a damaged cache entry is a miss.
  `AgentRunGoldenSpec` pins it with `run-format-1-agent.json`, and `AgentOutcomeSpec` pins each status's text.
- **Only token counts are in the output** (`AgentTokens`: input, output, thinking), not the sketch's `UsageSummary`:
  the cost and the per-model split are in the record's `cost` section, which the case meter feeds from `runUsage`.
  The counts stay because `maxTokens` reads them and a cached outcome must be re-scorable without the case meter, so
  an agent case's line still changes when its token counts do: the one volatile part outside `cost`, kept on purpose.
- **A run per case**: a fresh `ThreadId` and a fresh `RunId` (`RunConfig()` is a value, so one passed to `AgentTarget`
  would give every case the same run id). The thread is forgotten once its outcome is read, whatever the outcome, a
  suspended one included, and its children with it, so a long dataset does not fill the runtime. The forget runs with
  the interrupt flag cleared and set again after, as `Agent.forgetUnnamed` does, so a case cancelled at its timeout
  still removes its thread.
- **`steps`** counts the run's assistant messages, and `toolCalls` lists their calls in order, each call the model made
  whether it ran, failed, or waits for an approval. A tool that fails is not the case's error: the model sees the error
  and goes on.
- **The fingerprint** has no model (`Agent` does not expose its root model) and options `{"agent": <id>,
  "maxSupersteps": n}`, plus `"maxTokens"` when the run's budget sets one. The cache key is the kind, name, version,
  those options and the input. `TargetOutput.models` is the models in `runUsage.byModel`.
- **An agent that did not complete never passes a trajectory check but `status`.** The design scores `Blocked` as an
  error in the tool-call checks and `maxSteps`; this slice applies that to `maxTokens` too, and makes every other
  outcome that is not `Completed` (`Truncated`, `StepLimitReached`, `TokenLimitReached`, `Suspended`) a fail with the
  reason "the agent did not complete: <status>", value 0, in every check. A fail rather than an error, because a
  stopped agent is a bad result that belongs in the mean, and its trajectory is still known. `status(expected)` passes
  exactly when the status is `expected`, so a test that a guardrail blocks or a budget stops the agent can pass.
- **`Trajectory.onAnswer(scorer)`**, not in the sketch: the design's `scorer.on[AgentOutcome](_.answer.getOrElse(""))`
  scores a stopped agent's missing answer as `""`, which `exactMatch` against an empty reference, `contains("")` or a
  lenient judge passes. `onAnswer` scores the answer of a completed turn and fails any other (a block included, since
  for an answer a block is a bad result), and keeps the scorer's name, kind and fingerprint as `on` does; like `on` it
  is never cached. A fail carries a pass flag, so on a graded scorer the metric gains flags on those cases.
- **Names and versions**: `called_tools.<in_order|exact|any_order>.<tools>` (`none` for `Exact` with no tool),
  `never_called.<tools sorted>`, `max_steps.<n>`, `max_tokens.<n>`, `status.<status in snake case>` (`status.blocked.<guardrail>`),
  each tool or guardrail name lowercased with other characters `_`. Each version is `1-` and the first 8 hex digits of
  the sha-256 of the canonical parameter (`{"expected", "order"}`, the sorted forbidden list, the limit, the status's
  JSON), so two scorers whose names collide after lowercasing still differ in fingerprint.
- **Order within a step.** Calls are in the order of the assistant messages, and within one message in the order the
  provider listed them, which a model making parallel calls may change from run to run; `ToolOrder`'s Scaladoc and the
  guide say to expect an order only between steps.
- **Pair with `status(Completed)`.** A blocked case is an error in the trajectory checks, and an error leaves the
  metric's mean and pass-rate denominator, so the guide and the recipe recommend `status(OutcomeStatus.Completed)` beside
  them, where a block fails.
- **`ToolOrder`**: `InOrder` passes when the expected names are a subsequence of the calls; `Exact` when they are the
  calls; `AnyOrder` when each is called at least as often as listed. A tool listed twice must be called twice in every
  order, so no check passes with fewer calls than expected. `calledTools` has no default order. Arguments are not
  compared: a model's arguments differ in number formatting, key order and optional fields, so a useful comparison is a
  predicate, which a scorer of one's own on `AgentOutcome` already gives.
- **A parameter that checks nothing is an error on every case**, as slice (c) treats a pattern that does not compile:
  an empty `expected` under `InOrder` or `AnyOrder`, an empty `forbidden`, a negative limit. Under `Exact`, an empty
  `expected` means "no tool call".
- **`maxTokens`** counts input and output tokens, as `RunBudgets.maxTokens` does, not thinking tokens.

## Choices made in slice (f)

Where the sections above are silent, or this slice changed them, slice (f) chose as follows.

- **Package.** `RagTarget`, `RagOutput`, `RagasScorer` and `RagDataset` are in `org.llm4s.rag.evaluation`, beside the
  RAGAS metrics ("Module placement"), each `@Experimental` in the Beta `llm4s-rag`. No RAGAS type, `RAGASEvaluator`,
  `TestDataset` or the benchmark changed. Living outside `org.llm4s.eval`, they cannot reach its `private[eval]`
  members, so a RAGAS score is never kept in the output cache (`Scorer.cacheable`) and a failed call is not recorded
  in a case meter (`Meter.recordFailedCall`).
- **Two targets.** `RagTarget(name, version, rag, queryOptions)` runs `RAG.queryWithAnswer(question, queryOptions)`;
  `RagTarget.of(name, version)(String => Result[RagOutput])` takes any pipeline. The fingerprint has no model (`RAG`
  does not expose its answer model) and, for `apply`, options `{"filter", "minScore", "noContextAnswer", "topK"}`, the
  filter as its text. The cache key is the kind `rag`, name, version, those options and the question; `promptHash` is
  `None`, so outputs are cached only with `cacheOpaqueTargets`. `TargetOutput.models` is empty.
- **No answer is an error.** A pipeline's `Left`, an exception, a `null` output, an empty, blank or `null` answer,
  `null` contexts or a `null` context is the case's error, so the case is missing for every metric; an empty question
  is refused before the pipeline is called. Empty contexts are a result (the pipeline retrieved nothing), which the
  context metrics score low, as #3017 decided for `canEvaluate`.
- **No case meter for RAG.** `RAGAnswerResult` carries neither the answer's model nor the rewrite, condenser and
  LLM-rerank calls (`RAGQueryMetrics`: "not in these totals"), so the target records nothing rather than a partial
  count; a RAGAS metric exposes no completion either. Metering is the run meter's: the RAG built over
  `Eval.meter(client, meter)` and an `EmbeddingClient` over `Eval.meter(provider, meter)`, the metrics over metered
  clients. `RagEvalRunSpec` pins that `maxCalls` then counts the answer, the query embedding and every judge call.
  Without a run meter the limits do not see RAG calls, as "Metering" already says of calls a target does not record.
- **Every RAGAS failure is an error, checked before the metric where the metric would score it.** `EvalSample.of`
  refuses an empty question or answer; the scorer also refuses a blank one (Faithfulness scores a blank answer 1.0,
  "no claims to verify", and AnswerRelevancy 0.0), `null` contexts, and, for a metric whose `requiredInputs` holds
  `GroundTruth`, a case with no reference or a blank one (ContextPrecision scores a blank ground truth 0.0), all before
  any judge call. After the call: a `Left` (a failed judge or embedding call, `NOT_APPLICABLE`, `TIMED_OUT`), an
  exception (a `MetricResult` out of [0, 1] or `NaN` throws), and a score `Score.of` refuses. An `InterruptedException`,
  or a `Left` returned while the thread is interrupted, is a `CancelledError` with the flag set again
  (`CancelledError.attempt` around `Try`, since `Try` lets the interrupt through); the target does the same.
- **The score.** The metric's value, no pass flag (RAGAS metrics are graded), `reason` from a `"reason"` detail, and
  `details` the metric's details as JSON (numbers, strings, booleans, collections and case classes walked, anything
  else as its text) plus `"metric"`, the name the `MetricResult` gave.
- **Names, kind, fingerprint.** `ragas.<metric name>`, lowercased with other characters `_`; kind `Judge`. The
  version is `1-` and the first 8 hex digits of the sha-256 of the canonical `{"class", "metric", "requires"}`.
  Both forms carry a `JudgeRecord`, as `rubricHash` the full sha-256 of that descriptor: `RagasScorer(metric,
  judgeModel)`, beside the design's `RagasScorer(metric)`, names the model, and the design's form names
  `unspecified`. A RAGAS metric does not expose its client's model, and `Regression` reads "judge" from the
  fingerprint alone: without a record it treated the metric's errors as a deterministic scorer's, so a baseline
  written during a judge outage passed (review of this slice, reproduced with a judge failing on one case). Without
  the model, only a change of judge goes unseen. The hash covers the class, name and required inputs only, not a
  metric's prompt or parameters, so the `1-` prefix is bumped when a built-in metric's prompt or parameters change
  (`Faithfulness`'s batch size, `AnswerRelevancy`'s question count): an old baseline is then incomparable rather than
  silently compared.
- **A RAGAS result is a score only when the metric read one verdict on every unit it covers** (three review rounds of
  this slice). Round 1 counted units per metric and round 2 matched rows to units by text; both missed or over-reached,
  and round 2's text identity was stricter than the metrics, which read row `i` as unit `i` and keep a row's echoed
  text for display only (a claim echoed without its period, with its list number or reworded became an error the
  metric alone scores 1.0). The rule now is the metric's own reading: the scorer accepts exactly what the metric read as
  a verdict on each unit. `RagasCoverage` holds the table:

  | Metric | Unit | Scored when |
  |---|---|---|
  | Faithfulness | a claim, by place (detail `claims`) | not `partial` (no batch reply short or failed); one verdict read per claim (so no batch reply long); every row's `supported` a readable verdict (`readableVerdicts`) |
  | ContextRecall | a fact, by place (detail `facts`) | one `factAttributions` row per fact; every `covered` a readable verdict; a covered fact's whole-number `source` in 1..contexts |
  | ContextPrecision | a context, by the index the metric reads | the indices read (`judgedIndices`) cover every context once, none out of range; every row an object with a readable `relevant` |
  | AnswerRelevancy | a generated question, by place | `requestedQuestions` of them; one finite similarity each; every embedding (`embeddingDimensions`, the question's first) of one non-zero length |

  A readable verdict is a JSON boolean, a string the parser reads as true (`"true"`, `"yes"`, `"y"`, `"1"`) or its
  counterpart (`"false"`, `"no"`, `"n"`, `"0"`), or the number 1 or 0 (`JudgeValues.verdict`). The metrics read
  anything else, a missing verdict or `"partially"` included, as false and score it 0 (a row that is no object is
  read the same way by ContextPrecision, and fails the whole reply's parse in Faithfulness and ContextRecall); their
  own scoring is unchanged, so `RAGASEvaluator` users see the same scores, and only the scorer refuses. Each parser
  reports, as additive detail keys, what the scorer needs (`claims`, `facts`, `judgedIndices`,
  `readableVerdicts`, `requestedQuestions`, `embeddingDimensions`), after the keys the metric had, which iterate as
  before (`JudgeValues.withCoverage`): a plain `Map` of five or more keys iterates in hash order, which changed the
  three details `RAGASLangfuseObserver` puts in a score's comment (review of #3899), and `RAGASLangfuseObserverSpec`
  pins each metric's comment to the one its pre-slice details gave. No RAGAS type or signature
  changed, and the metrics' own specs pass unchanged. A unit that repeats (an answer that states a claim twice) is two
  units. A covered fact's source, when it reads as a whole number, must name a context: the prompt numbers them from 1
  and asks for "context number or null", so 0 is refused. A source that does not read as a whole number
  (`"Context 5"`, `1.5`) is treated as no source, as `JudgeValues.int` reads it; an uncovered fact's source is not
  read, as the score does not read it. A metric of your own
  gets only the generic checks (`partial`, a unit count of 0). The check runs inside the interrupt guard, so an
  interrupt after one batch succeeded is a `CancelledError`. `RagasCoverageSpec`'s properties generate replies with
  loose, renumbered, reworded and reordered echoes, missing and unreadable verdicts, rows that are no object, short and
  long replies, out-of-range and misplaced indices, and zero, non-finite and short embeddings, and hold that the scorer
  scores exactly when an oracle written from this rule says every unit has one readable verdict. Kept: a context metric
  (Faithfulness, ContextPrecision, ContextRecall) on no retrieved context stays the 0 it gives with no call (#3017).
  Not caught, because it is the metric's own reading: a row about the wrong unit at the right place, and a
  ContextPrecision row whose index sits under another key (`"context_index"`), which it reads as its position.
- **Blank text** is Unicode-aware everywhere (question, answer, reference, contexts, dataset rows): whitespace and the
  no-break spaces U+00A0, U+2007 and U+202F, which `trim` and `isBlank` keep. A blank context entry is a target error
  in `RagTarget` and an error in the scorer; an empty context list is the result above.
- **Mixed ground truth (a limit).** With a judge record, a case refused before the call for want of a reference is a
  judge error to `Regression`, which excuses only scorers with no judge and records an error's message, not its kind.
  So a dataset mixing cases with and without ground truth never makes a baseline under `ContextPrecision` or
  `ContextRecall`. `llm4s-eval` has no marker for "does not apply" that `Regression` excuses, and adding one changes
  slice (d)'s rule, so it is not added here; the guide says to split the dataset, and `RagRegressionSpec` pins the
  limit.
- **`RagDataset.fromTestDataset`.** A sample is a case: question the input, ground truth the reference, and its
  contexts (a JSON array of strings, `ragas.contexts`) and answer (`ragas.answer`) in the case's metadata with the
  sample's own, read back by `RagDataset.contexts` and `answer`. The id is the sample's `id` metadata, else `q-` and
  the first 16 hex digits of the sha-256 of the trimmed question, so it does not move when samples are added or
  reordered, and two questions differing only in surrounding spaces collide. It refuses a blank dataset name, a
  dataset with no sample, and, listing every bad sample by position: a `null` sample, a blank question, a blank or
  `null` ground truth, `null` contexts or a `null` context, a `null` metadata key or value, a blank `id`, metadata
  using the two keys it writes, and two samples with one id (a repeated question with no `id`). The dataset's id is
  its name; its own metadata (`generateFromDocuments`' `failedDocuments`, #3020, among it) is its description, as
  canonical JSON with sorted keys, read back exactly by `RagDataset.datasetMetadata`.

## Choices made in slice (g)

Where the sections above are silent, or this slice changed them, slice (g) chose as follows. Record format 1 is frozen
(llm4s-eval shipped in 1.1.0, #3900), so nothing here changes what `EvalRun.write` writes or `EvalRun.read` accepts: a
run with repeats fills the per-repeat shape slice (b) put in format 1, and `EvalRunRepeatsGoldenSpec` pins one
(`run-format-1-repeats.json`) that the 1.1.0 reader reads.

- **`EvalOptions.repeats`**, default 1, from 1 to `EvalOptions.MaxRepeats` (100), anything else a `Left` before any
  call. The bound refuses a typo: each repeat is a full run of the target over the dataset, and self-consistency
  compares every pair. The field is last in the constructor, and the 1.1.0 `apply` stays as an overload, so code
  compiled against 1.1.0 links.
- **Repeats run one after another, in their case's slot**: concurrency stays the number of cases at once. A case's
  record is unchanged in shape: `outputs`, `cached`, each scorer's `scores` and `CaseCost.latencies` hold one entry per
  repeat, in repeat order; `header.repeats` is the option; `cacheHits` counts outputs read from the cache (with one
  repeat, the cases that hit, as before).
- **Seeds.** Repeat 0's seed is slice (b)'s case seed (the first 8 bytes of the sha-256 of `"<run seed>\u0000<example
  id>"`), so a run with one repeat is unchanged; repeat `r > 0`'s is the first 8 bytes of the sha-256 of `"<run
  seed>\u0000<example id>\u0000<r>"`. A pairwise judge draws its display order from each repeat's seed.
- **A case keeps its outputs only when every repeat produced one.** Format 1 has no place for a repeat without an
  output (`outputs` is a plain array, and `null` can be an output), so a case whose repeat fails or times out before its
  output is recorded with no output, that repeat's error (`repeat <r>: <error>`; with one repeat the error is as
  before), and no later repeat runs, since its result could not be kept. It is `missing` for every metric, which
  `Regression` already treats as bad. The repeats that did run are in the output cache, so a rerun with one asks only
  for the rest.
- **`caseTimeout` bounds one repeat** (its target and its scorers), not the whole case, so raising `repeats` does not
  need a longer timeout. The design's "target and scorers for one case" reads as one repeat of a case. A case's case
  scorers (below) run after the repeats, together bounded by one more `caseTimeout`.
- **Limits are checked before each repeat** as well as before each case. A limit reached between two repeats of a case
  stops that case, lists it `not run: <reason> (stopped before repeat <r>, counting from 0)` with no output, starts no
  other case, and ends the run `Partial(<reason>)`: never a case with fewer repeats. A run can overshoot by up to
  `concurrency` repeats' calls, plus the case scorers of the cases in flight (one embedding call each for
  `SelfConsistency.embedding`), which run without a further limit check. An interrupt of the run is checked between
  repeats too. Repeats count from 0 in errors and reports, as `CaseContext.repeat` does.
- **Judge cache.** Slice (c)'s score key has no repeat, so with an `outputCache`, repeats that gave the same output
  share one graded judge score (one call, not one per repeat). A pairwise score also keys on its display order, so
  repeats share it only when their seeds drew the same order. Without a cache each repeat is judged.
- **`CaseScorer`**, an additive `@Experimental` trait extending `Scorer`, for a check that reads a case's outputs
  together. `Scorer` scores one output and cannot see the others, so self-consistency could not be a plain scorer;
  extending `Scorer` keeps `Eval.run`'s signature (`Seq[Scorer[I, R, O]]`) and the scorer rules (name, fingerprint,
  kind). `Eval.run` calls `scoreCase(example, outputs, context)` once per case with every repeat's output in order and
  the context of repeat 0, and writes the one result into every repeat's slot (the decision of 2026-12-14): the mean
  over repeats is the mean over cases, the every-repeat pass rule is the case's pass, the bootstrap is unchanged, and an
  error is one error per case. `score` on one output is `scoreCase` on one output. `on` and `named` return a
  `CaseScorer`, so a view is still scored once per case. A wrapper that is not a `CaseScorer` hands it one output at a
  time, so it errs on every repeat: `Trajectory.onAnswer(SelfConsistency.jaccard())` does, and the error says so; for
  an agent, use `on`, which reads an unfinished turn as an empty answer, so two unfinished repeats score 1.0. Chosen:
  say so in the guide and pair the view with `Trajectory.status(Completed)`, which fails those turns, rather than add
  an `onAnswer` that stays a `CaseScorer` and makes an unfinished turn an error (a possible follow-up; it touches
  `org.llm4s.eval.agent`). Case scores are never cached: their key would need every repeat's output.
- **`SelfConsistency.jaccard`** (#428's string metric) is the mean pairwise Jaccard similarity of the outputs' word
  sets (each word once; two outputs with no word are alike). Words are the tokens of the JDK's word `BreakIterator` that
  hold a letter or a decimal digit, after NFC and lowercasing, so a word keeps its accents, vowel signs and an inner
  apostrophe, hyphen, point or comma (`x-ray`, `3,000`), and a number character that is not a decimal digit (`〇`, `½`,
  `Ⅻ`) is no word. Checked on the JDK rather than assumed (gate review): the root locale's iterator leaves Chinese,
  Japanese kana runs and Thai one clause to a token. The Thai instance splits Thai by the JDK's dictionary, so it is the
  one used (it can split other scripts differently, as `東京タワー`, with no effect on a score, since those are split into
  characters next); a run of Han, hiragana or katakana is then split into its characters, as is usual for Chinese and
  Japanese. Lao, Khmer and Burmese are left as clauses (the guide says to use the embedding variant). Jaccard rather
  than token overlap: an answer that repeats another and adds a claim overlaps it fully, so overlap would call the pair
  consistent, while Jaccard counts the added words against it, and an added claim is what the check is for. `details`
  are `{"min", "pairs"}`. Named `consistency.jaccard`, `Deterministic`, version `1-` and the first 8 hex digits of the
  sha-256 of the canonical `{"metric": "jaccard", "passAt"}`.
- **`SelfConsistency.embedding(provider, model, passAt)`** is the mean pairwise cosine of the outputs' embeddings,
  mapped to [0, 1] as `EmbeddingSimilarity` maps one, from one call per case recorded in the case meter (the run meter
  sees it through `Eval.meter(provider, meter)`). It takes an `EmbeddingProvider`, which an `EmbeddingClient` is, so
  the run meter's wrapper needs no `ModelRegistryService`. A failed call, a provider that throws, another number of
  vectors, unequal lengths, a vector of zeros and a non-finite component are errors (#3017); after the scaling below a
  cosine is always finite, and its check stays only as a defence.
  `details` `{"cosine", "min", "pairs"}`; named `consistency.embedding.<model>`, `Embedding`, its version pinning model,
  dimensions and `passAt`. Each vector is divided by its largest absolute component before the cosine, which keeps its
  direction, so a finite vector never overflows or underflows: [1e155, 1e155] and [1, 1] score 1, where the plain
  formula's norm product is past a `Double` and gave cosine 0 (gate review). A vector of zeros stays an error.
- **Fewer than two outputs is an error**, `needs repeats >= 2`, on every case, never a score: one answer is consistent
  with nothing. A `passAt` outside [0, 1] is an error on every case, as slice (c) treats a parameter a scorer cannot
  use. A case with a missing repeat is not scored at all (it keeps no output, above), so it is never compared over fewer
  outputs.
- **The errors rule with repeats (slice (d)'s note, revisited): kept.** A case is bad on a metric when any repeat erred,
  so one erring judge repeat keeps a run from being a baseline and counts its case in the check. Excusing a repeat
  error would leave that repeat out of the mean, which is the gaming route the rule closes (a judge that errs on
  exactly the bad answers). The cost grows with repeats: the chance a flaky judge blocks an update is about `repeats`
  times one repeat's. The remedies are a rerun with an `outputCache` (it re-asks only the scores that erred, since
  errors are not cached) or `MaxErrors(metric, extra)`. `RepeatsRegressionSpec` pins it through `Regression.check`,
  `baselineProblems` and `EvalSuite`. A self-consistency scorer names no judge, so its errors are excused like a
  deterministic one's; with `repeats = 1` it errs on every case, and a metric scored on no case is a baseline problem.
- **`NoNewFailures` and pass rates with repeats** need no change: a case passed in the baseline when every repeat passed,
  and fails now when every repeat was scored and one failed; a case that errs now is left to the errors rule.
- **A case with a failed repeat is out of every mean**, self-consistency's included: it has no outputs and counts under
  `missing`, so a model that sometimes fails outright does not lower its consistency score, and the record names only
  the first failed repeat, since later ones do not run. The guide says to read `missing` beside the score.
- **Tracing.** One `CustomEvent("llm4s.eval.case", ...)` per case of the record, not per repeat: the case is the unit of
  the record, of the limits' stop and of the case scorers, and a per-repeat event would multiply a long run's events by
  `repeats`. It is sent once the case is recorded (a case a limit left out, at the end), with `exampleId`, `repeats`,
  the number of `outputs` and `cached`, `error`, and per metric `{"errors", "mean", "passed"}`. Then one
  `"llm4s.eval.run"` with the dataset's name and version, `cases`, `repeats`, `outcome`, `cacheHits`, `calls`,
  `embeddingCalls`, `totalCost` and per metric `{"n", "errors", "missing", "mean", "passRate"}`. No event carries an
  output or an input: a record may hold personal data (the baseline note above), and a tracing backend sends its
  events to a third party. The case's error message is sent as given, as an agent run's `RunFailed` is, so a target
  error that quotes content carries it. A tracing that returns a `Left` or throws an exception is logged at WARN and
  never fails the run, as `AgentTracing` treats an agent run's tracing (both use `Try`); a fatal error, such as a
  `NoClassDefFoundError` from a backend missing a dependency, and an interrupt are not caught. Case events go out as
  each case finishes, on up to `concurrency` threads of their own, so a slow backend holds no case's slot (#3971
  review); the run waits for them before its own event. A run that ends in a `Left` sends no run event, and may drop
  finished cases' events that a slow backend had not taken yet. No `TraceEvent` case is added.
- **What a timeout records is read before the interrupt.** At a repeat's timeout the runner copies the output, the
  scores and the prompt hash, and only then interrupts the work; the case scorers' timeout copies their scores first
  too. Before, a target or scorer that returned as soon as it was interrupted could land its result between the
  interrupt and the read, so the same timeout was recorded differently from run to run. `TimeoutOrderSpec` pins the
  three paths with a gate that holds the runner inside the interrupt until the worker is done. A score that arrives
  after the repeat was cancelled is not written to the score cache: the key has no repeat, so with repeats and one
  output a later repeat would read it, and whether it did would depend on timing (`TimeoutOrderSpec` pins this). One
  paid score is lost, the honest cost. The worker records the score and reads the flag under the repeat's lock, which
  the runner holds while it sets the flag and copies the scores; the cache write itself is outside the lock. So a
  score a repeat caches is in that repeat's recorded scores, and a timed-out repeat never caches a score it did not
  record. (It need not be in the run's record: with repeats, a later repeat of the case can fail, and the case then
  keeps no scores.)
- **`ConsoleReport`** says `<n> repeats` in its first line when there is more than one, names the repeat of a problem
  that differs between repeats (`<id> <metric> repeat <r>: ...`), and lists once, with `(every repeat)`, one that every
  repeat shares, such as a case scorer's.
