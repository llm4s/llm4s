---
layout: page
title: Evaluation
description: "Run a prompt, a function, an agent or a RAG pipeline over a golden set with llm4s-eval, score answers with checks, judges or RAGAS, and keep a diffable record."
search_title: "Evaluate LLM prompts in Scala with llm4s-eval"
parent: Testing and Evaluation
nav_order: 3
grand_parent: User Guide
cites_issues: [428, 3431]
type: guide
module: llm4s-eval
since: 1.1.0
---

# Evaluation
{: .no_toc }

Did a change to a prompt or a model make it better or worse? `llm4s-eval` runs a **target** over a **dataset** of
cases, scores each output with **scorers**, and returns a **run record** you can print, store and diff.
{: .fs-6 .fw-300 }

`llm4s-eval` is **experimental**: its API and the run-record format may still change in a minor release. The design is
[docs/design/llm4s-eval.md](https://github.com/llm4s/llm4s/blob/main/docs/design/llm4s-eval.md) and the decisions are
in [RFC 0013](https://github.com/llm4s/llm4s/blob/main/docs/rfcs/0013-llm4s-eval.md); the epic is
[#3431](https://github.com/llm4s/llm4s/issues/3431). This page covers the runner, the scorers (checks, LLM judges and
embedding similarity), agents and their trajectories, the output cache, offline replay, the record, and baselines
that fail CI on a regression. A RAG pipeline, scored with the RAGAS metrics, is under [RAG pipelines](#rag-pipelines).

1. TOC
{:toc}

---

## A first run

A dataset is a list of cases, each with a stable id, an input and usually a reference output. Here the target is a
prompt, and the scorer checks each answer against the reference.

```scala
import org.llm4s.eval.{ ConsoleReport, Eval, EvalOptions, EvalRun, Meter, Scorers, Target }
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, SystemMessage, UserMessage }
import org.llm4s.types.ProviderModelTypes.ModelName

import java.nio.file.Paths
import java.time.Instant

val capitals = Dataset[String, String](
  id = DatasetId("capitals"),
  name = "capitals",
  description = "Capital cities",
  examples = List(
    Example(ExampleId("fr"), "France", Some("Paris")),
    Example(ExampleId("it"), "Italy", Some("Rome"))
  ),
  createdAt = Instant.now()
)

val meter = new Meter
val target = Target.prompt[String]("capital-prompt", "1", Eval.meter(client, meter), ModelName("gpt-5.6-luna"),
  CompletionOptions()) { country =>
  Conversation(Seq(SystemMessage("Answer with the capital city only."), UserMessage(s"What is the capital of $country?")))
}

val result = for {
  run <- Eval.run(capitals, target, Seq(Scorers.exactMatch[String]), EvalOptions().withMeter(meter).withMaxCalls(200L))
  _   <- EvalRun.write(run, Paths.get("target/eval/capitals.json"))
} yield run

result.foreach(run => println(ConsoleReport.render(run)))
```

`ConsoleReport.render` gives one line per metric (cases scored, errors, missing, mean, pass rate), the cases that
failed, erred or had no output, and the calls, tokens and cost. `Eval.run` returns a `Left` only for a mistake it can
see before any call: an illegal or repeated scorer name, a repeated example id, or options it cannot run with.
Everything after that is in the record.

To run it offline, `OfflineEvalExample` does the same with `ScriptedLLMClient` from `llm4s-testkit`:

```bash
sbt "samples/runMain org.llm4s.samples.eval.OfflineEvalExample"
```

A golden set usually lives in a file. `DatasetFile.readJsonl[String, String](path, "capitals")` reads one example per
line (`id`, `input`, `referenceOutput`, `tags`, `metadata`) and refuses the whole file, naming the line, if a line is
bad.

## Targets

A target runs on one case's input and returns the output the scorers read.

- **`Target.prompt`** makes one `complete` call per case on the conversation you render from the input. Its output is
  the reply's text. The record keeps a hash of each case's rendered prompt, so a template change shows which cases it
  touched, and the model each completion says answered.
- **`Target.fn`** wraps any function `I => Result[O]`: a pipeline, a call into your own service, anything. llm4s cannot
  see its prompt, so bump `version` when it changes.

```scala
import org.llm4s.eval.Target
import org.llm4s.types.Result

def classify(ticket: String): Result[String] = Right(if (ticket.contains("refund")) "billing" else "other")

val triage = Target.fn[String, String]("ticket-triage", "3")(classify)
```

A failed target (a `Left`, an exception, a case that runs past `caseTimeout`, or an output its writer cannot write) is
that case's error. The case counts as **missing** for every metric and is left out of every mean.

## Scorers

The checks in `Scorers` need no model. Each is pass/fail, and is named as shown, so its scores and thresholds find it:

| Scorer | Passes when | Name |
|---|---|---|
| `exactMatch[I]` | the output equals the reference, character for character | `exact_match` |
| `containsReference[I]` | the output contains the reference | `contains_reference` |
| `contains[I, R]("refund")` | the output contains the text | `contains.refund` |
| `regex[I, R]("^[0-9]+$")` | the pattern is found in the output; anchor it to match all of it | `regex.` and 8 hex digits of the pattern's hash |
| `jsonSchema[I, R](schema)` | the output's JSON, found as llm4s reads a reply (past a code fence), meets the schema | `json_schema.` and 8 hex digits |
| `numericTolerance[I](0.5)` | the output's number is within 0.5 of the reference's | `numeric_tolerance.0.5` |

A check that needs a reference is an **error**, not a fail, for a case with none, and so is one whose parameter cannot
work (a pattern that does not compile, a negative tolerance).

```scala
import org.llm4s.eval.Scorers

val checks = Seq(
  Scorers.containsReference[String],
  Scorers.contains[String, String]("refund"),
  Scorers.jsonSchema[String, String](ujson.Obj("type" -> "object", "required" -> ujson.Arr("intent")))
)
```

A scorer you write implements five members. Its `name` keys its scores in the record: it must
match `[a-z0-9_.-]+` and be unique in the run. Its value is in [0, 1] (`Score.of` refuses anything else), and a failure
is a `Left`, which counts as an **error** and never as a zero.

```scala
import org.llm4s.eval.{ CaseContext, Score, Scorer, ScorerFingerprint, ScorerKind }
import org.llm4s.eval.dataset.Example
import org.llm4s.types.Result

final class MaxLength(limit: Int, val name: String) extends Scorer[String, String, String] {
  def kind: ScorerKind               = ScorerKind.Deterministic
  def fingerprint: ScorerFingerprint = ScorerFingerprint(name, s"1-limit$limit")
  def named(n: String): MaxLength    = new MaxLength(limit, n)
  def score(example: Example[String, String], output: String, context: CaseContext): Result[Score] =
    Right(if (output.length <= limit) Score.pass() else Score.fail(Some(s"${output.length} characters")))
}

val short = new MaxLength(40, "max_length.40")
```

Change the fingerprint's version when what the scorer checks changes, so a later comparison knows the metric moved.
`named` gives a scorer another name, and `on` points it at part of a richer output:
`Scorers.exactMatch[String].on[Answer](_.text)` scores an `Answer`'s text.

## LLM judges

`JudgeScorer.graded` asks a model to score each answer against a rubric. It shows the judge the case's input, its
reference if it has one, and the answer, asks for a JSON object with a strict schema, and asks once more without the
schema if the model refuses structured output. A rubric is pass/fail or graded on a scale of points:

```scala
import org.llm4s.eval.{ JudgeScale, JudgeScorer, Rubric }
import org.llm4s.types.ProviderModelTypes.ModelName

val helpfulness = Rubric("helpfulness", "Does the answer settle the customer's question?", JudgeScale.Graded(5))
val polite      = Rubric("polite", "Is the answer polite?", JudgeScale.PassFail)

val judged = Seq(
  JudgeScorer.graded(client, ModelName("gpt-6-luna"), helpfulness), // named judge.helpfulness
  JudgeScorer.graded(client, ModelName("gpt-6-luna"), polite)       // named judge.polite
)
```

- A grade of 1 to 5 becomes (grade - 1) / 4, from 0 to 1, with no pass flag. A pass/fail rubric scores 1 or 0 with one.
- A score off the scale, or a reply with no score, is an **error**: never clamped, never a zero.
- The model you name is the one the client was built for (an `LLMClient` does not say). The record pins it, with a hash
  of the rubric and the options you pass, so a changed judge shows. Each score also records the model that answered.
- No `temperature` is forced, since some models refuse one. Pass `CompletionOptions().withTemperature(0)` if yours
  takes it.
- Wrap the judge's client with `Eval.meter(client, meter)` too, so `maxCalls` and `maxCost` count its calls.

`JudgeScorer.pairwise` compares each answer with a baseline's answer to the same case: 1 when the new one is better,
0.5 for a tie, 0 when the baseline's is. The two are shown in an order drawn from the case seed, so a judge that
prefers the first answer it reads does not favour either side. `EvalRun.baselineOutput(run)` reads the baseline's
answers from a run record:

```scala
import org.llm4s.eval.{ EvalRun, JudgeScale, JudgeScorer, Rubric }
import org.llm4s.types.ProviderModelTypes.ModelName

import java.nio.file.Paths

val versus = EvalRun
  .read(Paths.get("target/eval/support-v3.json"))
  .map(baseline =>
    JudgeScorer.pairwise(client, ModelName("gpt-6-luna"), Rubric("helpfulness", "Which answer helps more?",
      JudgeScale.PassFail), EvalRun.baselineOutput(baseline))
  )
```

To judge a richer output, point the judge at its text with `on`: `JudgeScorer.graded(...).on[Answer](_.text)`. A
judge seen through `on` is not kept in the output cache (below), since the cache cannot tell which part it read.

## Embedding similarity

`EmbeddingSimilarity` embeds the answer and the reference in one call and scores their cosine similarity, mapped from
[-1, 1] to [0, 1]. With `passAt`, a score at or above it passes:

```scala
import org.llm4s.eval.EmbeddingSimilarity

val similar = EmbeddingSimilarity[String](embedder, embeddingModel, passAt = Some(0.9))
```

It is named `embedding.` and the model's name. A case with no reference, or an embedding of zeros, is an error.

## Agents

`AgentTarget`, in `org.llm4s.eval.agent`, runs an `Agent` once per case, on the case's input as the query and on a
thread of its own. It needs `llm4s-agent` on your classpath (`llm4s-eval` declares it optional, so a prompt or RAG user
never gets it). Its output is an `AgentOutcome`: the answer, how the turn ended (`OutcomeStatus`), the tool calls
(name, arguments, the agent that made each, its delegation depth, and whether the tool succeeded), the steps (model
turns) and the run's tokens. The run's own calls come first, in order; a delegated subagent's follow, at depth 1 or more,
since a subagent works in a thread of its own. The `Trajectory` checks read it:

```scala
import org.llm4s.eval.{ Eval, Scorers }
import org.llm4s.eval.agent.{ AgentTarget, OutcomeStatus, ToolOrder, Trajectory }
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }

import java.time.Instant

val questions = Dataset[String, String](
  id = DatasetId("currency"),
  name = "currency",
  description = "Currency questions",
  examples = List(Example(ExampleId("usd-eur"), "How much is 120 US dollars in euros?", Some("110.4"))),
  createdAt = Instant.now()
)

val agentRun = Eval.run(
  questions,
  AgentTarget("currency-agent", "3", agent),
  Seq(
    Trajectory.calledTools[String, String](Seq("exchange_rate", "calculator"), ToolOrder.InOrder),
    Trajectory.neverCalled[String, String](Set("send_email")),
    Trajectory.maxSteps[String, String](4),
    Trajectory.status[String, String](OutcomeStatus.Completed),
    Trajectory.onAnswer(Scorers.containsReference[String])
  )
)
```

| Check | Passes when | Named |
|---|---|---|
| `calledTools(expected, order)` | the run's own calls were as `order` says: `InOrder` (in this order, other calls allowed), `Exact` (these calls and no other), `AnyOrder`; a tool listed twice must be called twice. With `succeeded = true`, only calls whose tool succeeded count | `called_tools.in_order.exchange_rate.calculator` (`called_tools_succeeded....`) |
| `neverCalled(forbidden)` | no agent of the run, a subagent at any depth included, called one of these tools | `never_called.send_email` |
| `maxSteps(n)`, `maxTokens(n)` | at most `n` model turns, or input and output tokens | `max_steps.4`, `max_tokens.5000` |
| `status(expected)` | the turn ended `expected` (`Completed`, `StepLimitReached`, `Blocked("guardrail")`, ...) | `status.completed` |
| `onAnswer(scorer)` | `scorer` passes the answer of a completed turn | the scorer's own name |

**Always pair the trajectory checks with `status(OutcomeStatus.Completed)`.** A run that did not complete never passes
a check but `status`. One that was cut off, ran out of steps or tokens,
or waits for an approval fails, with the reason "the agent did not complete". One a guardrail blocked is an error, not
a fail: a block removes the turn's messages, so a forbidden call that already ran is gone from them. An error is
counted under the metric's `errors` and left out of its mean and its pass rate, so a blocked case lowers neither:
`status(Completed)` is the check where it fails. To test that a guardrail blocks, use
`status(OutcomeStatus.Blocked("<guardrail>"))`. Use `onAnswer` rather than
`scorer.on[AgentOutcome](_.answer.getOrElse(""))`, which would score an agent that stopped as an empty answer.
Tool calls are compared by name only. A call counts as called even when its tool failed, since the model made it; the
model's calls within one step are in the order the provider listed them, which can change from run to run, so expect an
order (`InOrder`, `Exact`) only between calls of different steps. An empty list of expected tools (except with `Exact`, where it means no
call), an empty forbidden set or a negative limit is an error on every case.

The agent run's `Left` (a provider or tool-loop failure) is the case's error, and so is a run whose event stream
dropped events, since a subagent's call could be among them. Two cases end as errors for that reason, never as passes:
a subagent that delegated to a subagent of its own and then failed (the run that settles it is read back from its log,
and a read-back run whose thread has a child of its own is an error), and a run whose events the stream followed and
then lost. A tool that fails is not: the model sees
its error and goes on, and the call still counts as called. The case meter gets the run's committed usage; wrap the
agent's client with `Eval.meter` for the run meter to count every call. A fresh thread does not isolate memory, since
long-term and semantic memory recall across threads: evaluate an agent with no memory, or a store per case. An agent's
outputs are not cached by default (below). The [agent evaluation recipe](../examples/cookbook/agent-eval) is a
complete program.

## RAG pipelines

`RagTarget`, `RagasScorer` and `RagDataset`, in `org.llm4s.rag.evaluation` (`llm4s-rag`), evaluate a RAG pipeline
with the [RAGAS metrics](rag-evaluation): the case's input is the question, its reference output the ground truth,
and the target's output a `RagOutput`, the answer and the contexts it was generated from.

```scala
import org.llm4s.eval.{ Eval, EvalOptions, Meter }
import org.llm4s.rag.RAG
import org.llm4s.rag.evaluation.{ RagDataset, RagTarget, RagasScorer, TestDataset }
import org.llm4s.rag.evaluation.metrics.{ ContextRecall, Faithfulness }
import org.llm4s.types.ProviderModelTypes.ModelName

val meter = new Meter
val judge = Eval.meter(judgeClient, meter)

val ragRun = for {
  golden <- TestDataset.fromJsonFile("eval/rag-golden.json")
  cases  <- RagDataset.fromTestDataset(golden)
  run <- Eval.run(
    cases,
    RagTarget("support-rag", "7", rag),
    Seq(
      RagasScorer(Faithfulness(judge), ModelName("gpt-4o-mini")),
      RagasScorer(ContextRecall(judge), ModelName("gpt-4o-mini"))
    ),
    EvalOptions().withMeter(meter).withMaxCalls(500L)
  )
} yield run
```

**Meter the pipeline and the judges.** Build the `RAG` over metered clients, `.withLLM(Eval.meter(client, meter))`
and an embedding client over `Eval.meter(provider, meter)`, build every RAGAS metric over `Eval.meter(judgeClient,
meter)` (and `AnswerRelevancy`'s embedding client the same way), and pass the meter with `withMeter`. Then
`maxCalls` and `maxCost` count every retrieval embedding, answer and judge call. Neither the target nor the scorer can
see those calls themselves, so without a run meter the limits miss them.

**A failure is never a score.** A pipeline that returns a `Left`, throws, runs past `caseTimeout` or gives no answer
(empty or blank) is the case's error: it is missing for every metric, never an empty answer a metric then scores. A
RAGAS metric that fails is an error for that metric, counted under `errors` and left out of the mean, never a zero or a
pass: a judge or embedding call that failed, a reply it could not read, a metric that does not apply (Faithfulness on
an answer that makes no claim), a metric that throws, and a case the metric cannot read. That last one covers a blank
answer, where Faithfulness alone would score 1.0, and, for `ContextPrecision` and `ContextRecall`, which need ground
truth, a case with no reference or a blank one, refused before any judge call. **A RAGAS result is a score only when the
metric read one verdict on every unit it covers**: each claim of the answer (Faithfulness), each fact of the reference
(ContextRecall), each retrieved context (ContextPrecision) and each generated question (AnswerRelevancy). Units are
read by place, as the metrics read them, so a judge that echoes a claim loosely (no period, a list number, other
words) is fine. A reply with too few or too many rows, a verdict that is missing or reads neither way (`"partially"`,
`"unclear"`), a row that is no object, contexts not each judged once, a covered fact attributed to a context that does
not exist, and an embedding that is empty, zero, not finite or of another length make the metric's result an error; the
metric alone would score most of them 0. An interrupt, the case's timeout included, is a cancellation. A blank context
is the target's error, Unicode spaces included. A pipeline that retrieved nothing and still answered is a result: its
contexts are empty, and Faithfulness, ContextPrecision and ContextRecall score it 0 with no call. Two things are not
caught, because they are how the metrics read a reply: a row about the wrong unit at the right place, and a
ContextPrecision row whose index is under another key, which it reads as its position.

| Piece | What it does | Named |
|---|---|---|
| `RagTarget(name, version, rag, queryOptions)` | `rag.queryWithAnswer` per case; the contexts' content in rank order | the target's name |
| `RagTarget.of(name, version)(question => Result[RagOutput])` | any pipeline, llm4s's or not | the target's name |
| `RagasScorer(metric)`, `RagasScorer(metric, judgeModel)` | one RAGAS metric; its fingerprint always names a judge (model `unspecified` in the first form), so a baseline may not hold its errors; with the judge's model, a changed judge also makes the metric incomparable | `ragas.faithfulness`, `ragas.context_recall`, ... |
| `RagDataset.fromTestDataset(dataset)` | a `TestDataset` as cases; each sample's contexts and answer kept in the case's metadata (`RagDataset.contexts(example)`), the dataset's own metadata in its description (`RagDataset.datasetMetadata`) | ids from the sample's `id` metadata, else `q-` and a hash of the trimmed question |

Pass the judge's model to `RagasScorer`, so a changed judge shows. A `TestDataset` that cannot be a dataset (a blank
name, no sample) or holds a row that cannot be a case (a blank question or ground truth, missing contexts, two samples
with one id) fails the conversion with every bad sample listed.

**Mixed ground truth needs two runs.** A case `ContextPrecision` or `ContextRecall` refuses for want of a reference is
an error of a judge scorer, and a baseline may hold none, since the record keeps an error's message, not its kind. A
dataset mixing cases with and without ground truth therefore never makes a baseline under those two metrics: run the
cases with ground truth under them, and every case under `Faithfulness` and `AnswerRelevancy`. A RAG pipeline's prompt is invisible to llm4s, so its outputs are
cached only with `cacheOpaqueTargets`: bump `version` whenever the documents, prompt, models or config change. RAGAS
scores are not kept in the output cache.

## Caching outputs and judge scores

With `EvalOptions().withOutputCache(path)`, a run keeps each answer and each judge or embedding score in that
directory, and the next run reads them instead of calling the model again:

```scala
import org.llm4s.eval.{ Eval, EvalOptions, Scorers }

import java.nio.file.Paths

val cached = EvalOptions().withOutputCache(Paths.get("target/eval/cache")).withMaxCalls(200L)
val rerun  = Eval.run(capitals, target, Seq(Scorers.exactMatch[String], Scorers.containsReference[String]), cached)
```

- A `Target.prompt` answer is kept under a hash of the case's rendered prompt, the model, the options, and the target's
  name and version. Change the template and only the cases it renders differently call the model.
- A judge score is kept under the judge's fingerprint, the case's input and reference, and the answer, so an edited
  case, a new answer or another judge model asks again. Adding a scorer, or changing a check, re-scores from the cache
  with no model call.
- `Target.fn` and other targets whose prompt llm4s cannot see are not cached, since their prompt could change without
  their `version` changing. `withCacheOpaqueTargets(true)` caches them too, if you bump the version every time.
- A failed answer or a judge's error is never cached, so the next run asks again.
- Every answer read from the cache is flagged in the record (`cached`) and counted in the header (`cacheHits`), so a
  baseline refreshed from cached answers shows in review.

## Replaying a run offline

The cache replays answers you already have. To replay a whole run, target and judge, with no network and no API key,
give both clients a `CassetteHttpClient` from `llm4s-testkit` on one cassette file (see
[Testing with the testkit](testing-with-the-testkit)). The first run records it; commit it, and later runs replay it.
A request that changed, such as a judge prompt after a rubric edit, fails with a `CassetteMismatchError` instead of
replaying a stale answer.

```scala
import org.llm4s.eval.{ Eval, EvalOptions, JudgeScale, JudgeScorer, Rubric, Scorers, Target }
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.llmconnect.config.ProviderConfig
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, UserMessage }
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.llmconnect.{ LLMConnect, LlmClientOptions }
import org.llm4s.model.ModelRegistryService
import org.llm4s.testkit.{ CassetteHttpClient, CassetteMode }
import org.llm4s.types.ProviderModelTypes.ModelName

import java.nio.file.Paths
import scala.util.Using

def replayed(targetConfig: ProviderConfig, judgeConfig: ProviderConfig)(using ModelRegistryService, ProviderRegistry) = {
  val cassette = Paths.get("src/test/resources/eval/capitals-cassette.json")
  val rubric   = Rubric("correct", "Does the answer name the reference's city?", JudgeScale.PassFail)

  def evaluate(targetHttp: CassetteHttpClient, judgeHttp: CassetteHttpClient) =
    for {
      model <- LLMConnect.getClient(targetConfig, LlmClientOptions.default.withHttpClient(targetHttp))
      judge <- LLMConnect.getClient(judgeConfig, LlmClientOptions.default.withHttpClient(judgeHttp))
      target = Target.prompt[String]("capital", "1", model, targetConfig.model, CompletionOptions())(c =>
        Conversation(Seq(UserMessage(s"Capital of $c?")))
      )
      scorers = Seq(Scorers.exactMatch[String], JudgeScorer.graded(judge, judgeConfig.model, rubric))
      run <- Eval.run(capitals, target, scorers, EvalOptions())
    } yield run

  Using.resource(Llm4sHttpClient.create()) { live =>
    for {
      targetHttp <- CassetteHttpClient(cassette, CassetteMode.RecordIfMissing, live)
      judgeHttp  <- CassetteHttpClient(cassette, CassetteMode.RecordIfMissing, live)
      run        <- Using.resources(targetHttp, judgeHttp)(evaluate)
    } yield run
  }
}
```

Open both cassette clients before either sends, as here. The cassette reaches providers that send through
`Llm4sHttpClient` (`openai-compatible` and its dialects, Gemini, Ollama and others); for the `openai`, `anthropic` and
`bedrock` clients, script the model with `ScriptedLLMClient` instead.

## Limits and metering

`EvalOptions` sets how a run goes:

| Option | Default | What it does |
|---|---|---|
| `concurrency` | 4 | Cases run at once |
| `caseTimeout` | 2 minutes | One repeat of a case, its target and scorers together; past it the case is recorded as timed out and its thread interrupted (code that ignores interrupts keeps running) |
| `repeats` | 1 | How many times each case runs, up to 100 ([below](#repeats-and-self-consistency)) |
| `maxCalls` | none | No new case or repeat starts once this many calls are recorded |
| `maxCost` | none | No new case or repeat starts once this cost in USD is reached |
| `seed` | 0 | Each repeat's seed (`CaseContext.seed`) is drawn from it, the case's id and the repeat |
| `outputCache` | none | A directory that keeps answers and judge scores for the next run |
| `cacheOpaqueTargets` | false | Also cache targets whose prompt llm4s cannot see, such as `Target.fn` |
| `meter` | none | The run meter the limits read |
| `labels` | empty | Written to the record, for example a git sha |

When a limit is reached, cases already running finish and the run ends `Partial`, with the cases it did not start
listed as not run. So a run can go past a limit by up to `concurrency` cases' calls.

The limits count what a **run meter** sees. Create one `Meter`, wrap every client the evaluation uses with
`Eval.meter(client, meter)`, and pass it as `EvalOptions().withMeter(meter)`, as the first example does. Without one
the limits read only what the targets record per case. A failed call counts as a call. A call with no price
(`Completion.estimatedCost` empty) cannot be checked against `maxCost`, so the first one ends a `maxCost` run
`Partial("cost unknown")`: use `maxCalls` for a model llm4s has no price for.

## Repeats and self-consistency

A model can answer the same question differently from one run to the next. `EvalOptions().withRepeats(n)` runs each
case `n` times, one repeat after another, so a run shows how stable each answer is, and the means and intervals rest
on more than one sample per case:

```scala
import org.llm4s.eval.{ Eval, EvalOptions, Scorers, SelfConsistency }

val stable = Eval.run(
  capitals,
  target,
  Seq(Scorers.exactMatch[String], SelfConsistency.jaccard[String, String](passAt = Some(0.6))),
  EvalOptions().withRepeats(5)
)
```

- **Each repeat is its own run of the target**, with its own `CaseContext.repeat` (from 0) and seed. `caseTimeout`
  bounds one repeat, not the whole case, and `maxCalls` and `maxCost` are checked before every repeat: a case a limit
  stops part way is listed as `not run`, with no outputs, never as a case with fewer repeats. Repeats count from 0, as
  `CaseContext.repeat` does.
- **The record lists outputs and scores per repeat.** A metric's mean is over every repeat, and a case passes a
  pass/fail metric only if every repeat passed, so the pass rate is over cases. A repeat a scorer erred on makes the
  case an error for that metric: out of its pass rate and its `n`.
- **A case keeps its outputs only when every repeat gave one.** If a repeat fails or times out, the case is recorded
  with that repeat's error (`repeat 2: ...`), no later repeat runs, and the case counts as missing for every metric.
  The record names only that first failed repeat: the later ones never ran, so whether they would have failed too is
  not known.
- **The output cache keeps each repeat apart**: for a target it caches, going from 3 repeats to 5 runs only repeats 3
  and 4. Judge scores are cached by output, so with a cache, repeats that gave the same answer share one graded judge
  call (a pairwise judge draws its order from each repeat's seed, so it shares only when the order matches too).
- `EvalRun.baselineOutput`, the baseline a pairwise judge reads, picks repeat 0.

**Self-consistency** ([#428](https://github.com/llm4s/llm4s/issues/428)) scores how alike a case's repeats are, a
first warning of an answer the model is making up. Each case gets one score, the mean over every pair of its outputs,
written into each repeat's slot; with `passAt`, a case at or above it passes as consistent:

- `SelfConsistency.jaccard(passAt)`, named `consistency.jaccard`: the words both outputs use over the words either
  uses, lowercased, each word counted once. Free and deterministic. An answer that adds a claim to another scores
  lower, which a plain overlap of the shorter answer would miss. Words come from the JDK's word `BreakIterator`, so a
  word keeps its accents, vowel signs and an inner apostrophe, hyphen, point or comma (`it's`, `x-ray`, `3,000`), and
  punctuation is no word, nor is a number character that is not a decimal digit (`〇`, `½`, `Ⅻ`). Thai is split into
  words by the JDK's dictionary; Chinese and Japanese, which the iterator leaves one clause to a token, are compared
  character by character. Other scripts written without spaces (Lao, Khmer, Burmese) are compared by whole clauses, so
  use the embedding variant for them.
- `SelfConsistency.embedding(provider, model, passAt)`, named `consistency.embedding.` and the model's name: the cosine
  of the outputs' embeddings, mapped to [0, 1] as `EmbeddingSimilarity` does. One embedding call per case; pass
  `Eval.meter(provider, meter)` for the limits to count it. A failed call, a vector of zeros or a component that is
  not finite is an error; any other vector is scored by its direction, however large or small its components.

With `repeats = 1` either is an error on every case ("needs repeats >= 2"), never a score of 1. A case where any
repeat failed is left out of the self-consistency mean, as of every mean: it has no outputs, and shows under
`missing`. So a model that sometimes fails outright does not lower the consistency score; read `missing` beside it. A scorer of your own
that reads all of a case's outputs implements `CaseScorer` and its `scoreCase(example, outputs, context)`. Give a case
scorer to `Eval.run` as it is or through `on`: a wrapper that is not a `CaseScorer`, such as `Trajectory.onAnswer`,
hands it one output at a time, so it errs on every repeat. For an agent's answers, use
`SelfConsistency.jaccard[String, String]().on[AgentOutcome](_.answer.getOrElse(""))`, beside
`Trajectory.status(OutcomeStatus.Completed)`. That view reads a turn that did not complete as an empty answer, so two
unfinished repeats score 1.0 as consistent: the status metric is what fails them, so keep it in the run and read the
two together. (Turning an unfinished turn into an error needs an `onAnswer` that stays a `CaseScorer`, which llm4s-eval
does not have yet.)

Baselines keep their rule with repeats: a judge that erred on one repeat of one case keeps the run from being a
baseline, and counts that case as bad in the check. With more repeats a flaky judge does this more often; run again
with an `outputCache`, which asks only for what erred, or allow it with `Threshold.MaxErrors`.

## Tracing

Pass a `Tracing` to `Eval.run` and the run shows in the console, Langfuse or OpenTelemetry like any other llm4s work:
a `CustomEvent` named `llm4s.eval.case` for each case once it is recorded (its repeats, outputs, cache hits, error,
and per metric the mean, errors and pass), and one named `llm4s.eval.run` at the end (dataset, outcome, totals and
each metric's summary). The events carry no output text; a case's error is sent as given, and a target's error can
quote what the model said. A tracing that returns a `Left` or throws an exception is logged and never fails the run.
Case events are sent as each case finishes, on threads of their own, so a slow tracing backend does not hold back the
next case; the run returns once they are all sent. A run that ends in a `Left` (an output writer's fatal error, an
interrupt) sends no `llm4s.eval.run` event, and drops case events the backend had not taken by then. The
calls a target or judge makes are traced by their client, as `TracingLLMClient` does today.

## The run record

`EvalRun.write` stores the record as one JSON file, format 1: `"llm4sEvalRun": 1`, then the header (llm4s version,
dataset name and content hash, target and scorer fingerprints, the models that answered, seed, outcome, labels), one
line per metric, one line per case sorted by id (outputs, scores, prompt hash, error), and the cost (calls, tokens,
cost, times, latencies) last. Keys are sorted, scores and means are written at full precision and latencies in whole milliseconds, so two records of the same
dataset diff line by line and only the cases that moved show. `EvalRun.read` reads one back and refuses a newer format.

Keep run records under `target/eval/`. A record holds the model's outputs, so treat a committed one with the care you
give the dataset it came from.

Each metric also carries a 95% interval: a Wilson interval for its pass rate, and for its mean a percentile bootstrap of
1,000 resamples of the cases, drawn from the run's seed, so the same run gives the same interval. `ConsoleReport` prints
them under the table. A wide interval says the set is too small to tell a small change from noise.

## Baselines in CI

A **baseline** is a run record you commit, for example under `src/test/resources/eval/baselines/`. `Regression.check`
compares a new run with it under **thresholds**, each naming a metric by its scorer's name:

| Threshold | Fails when |
|---|---|
| `MinMean(metric, min)` | the run's mean is below `min` |
| `MaxDrop(metric, drop)` | the mean over the cases both runs have fell by more than `drop` |
| `MinPassRate(metric, min)` | the run's pass rate is below `min` (pass/fail metrics only) |
| `NoNewFailures(metric)` | a case that passed in the baseline fails now (pass/fail metrics only) |
| `MaxErrors(metric, extra)` | more than `extra` baseline cases are bad now (gone, no output, or an erring or missing score) |

```scala
import org.llm4s.eval.{ ConsoleReport, EvalRun, JUnitReport, Regression, Threshold }

import java.nio.file.Paths

val thresholds = Seq(Threshold.MaxDrop("exact_match", 0.05), Threshold.NoNewFailures("exact_match"))

val result = for {
  current  <- EvalRun.read(Paths.get("target/eval/capitals.json"))
  baseline <- EvalRun.read(Paths.get("src/test/resources/eval/baselines/capitals.json"))
  verdict = Regression.check(current, baseline, thresholds)
  _ <- JUnitReport.write("capitals", thresholds, verdict, Paths.get("target/eval/capitals.junit.xml"))
} yield ConsoleReport.render(current, baseline, verdict)

result.foreach(println)
```

One rule holds whatever the thresholds say, so a run cannot pass by doing less:

- **A baseline is a run the update would write**: it has cases and scorers, an output for every case, no error from a
  judge, and a scored case for every metric. The one bad case it may hold is an error from a scorer that is not a
  judge on a case with an output, such as `exactMatch` on a case with no reference. The check fails against any other
  baseline, committed by hand or not, and says what is wrong with it. `Regression.baselineProblems(run)` lists the
  problems.
- **Against such a baseline, every case that is bad now counts**: gone from the run (a wrong dataset path, renamed
  ids), with no output, or with an erring or missing score, unless it is that one excused error in both runs. A judge that
  errs on exactly the bad answers, or a run cut to its good cases, would otherwise raise the mean.
  `MaxErrors(metric, extra)` allows `extra` such cases: it is an absolute count of baseline cases bad now, not "errors
  plus missing over the shared cases may exceed the baseline's". So one flaky judge call or target failure blocks a
  baseline update, and a committed baseline with one missing output fails every check until you refresh it. A case
  only the current run has is in no comparison, so a judge error on it, or no output for it, fails too, whatever
  `MaxErrors` allows. A threshold the check could not compare (a `MaxDrop` on a metric whose scorer changed) is marked
  skipped in the JUnit report, not passed.
- A **partial** run fails (`Verdict.partial` says why).
- A metric only the baseline has (a scorer you dropped or renamed) fails until you refresh the baseline.
- A metric whose **scorer changed** (another judge model or rubric, a new scorer version) is **incomparable** and fails
  until you refresh the baseline. A renamed scorer is a new metric instead.

Cases are compared by id. Added and removed cases are listed in the verdict and never mixed into a mean (a removed one
counts as missing, above). Shared cases whose prompt changed are compared as usual and listed too. A different target
model does not fail the check: it is the change you are measuring, and `Verdict.modelsChanged` shows it. Thresholds
compare with a tolerance of 1e-9, so a drop from 0.8 to 0.75 passes `MaxDrop(metric, 0.05)`.

`ConsoleReport.render(current, baseline, verdict)` prints the verdict and the cases that moved, worst first.
`JUnitReport` writes one test case per check and threshold, and one per case that newly fails, for a CI system's test
view.

### With ScalaTest

`EvalSuite` turns an evaluation into a test. Add ScalaTest to your test dependencies (`llm4s-eval` declares it
optional), then:

```scala
import org.llm4s.eval.{ DatasetFile, EvalSuite, Scorers, Target, Threshold }
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.Paths

class CapitalsEval extends AnyFunSuite with EvalSuite {
  private val capitalOf = Map("France" -> "Paris", "Italy" -> "Rome")

  evaluate("capitals")(
    dataset = DatasetFile.readJsonl[String, String](Paths.get("eval/capitals.jsonl"), "capitals"),
    target = Target.fn[String, String]("capital-lookup", "1")(country => Right(capitalOf.getOrElse(country, ""))),
    scorers = Seq(Scorers.exactMatch[String]),
    baseline = Paths.get("src/test/resources/eval/baselines/capitals.json"),
    thresholds = Seq(Threshold.NoNewFailures("exact_match"))
  )
}
```

The test runs the evaluation, writes the record and a JUnit file under `target/eval/`, and fails with the console
report when the check fails. `target/eval/` and a baseline path such as `Paths.get("src/test/resources/...")` are
relative to the test's working directory, which in an unforked multi-module sbt build is the build root, not the
module: set `Test / fork := true` for the module, or build the path from its `baseDirectory`. A dataset that does not load fails it before any call. The first time, and whenever a
change is meant, write the baseline with ScalaTest's config map and review it in the pull request's diff:

```bash
sbt "testOnly *CapitalsEval -- -Dllm4s.eval.update=true"
```

The update writes only a run that meets the baseline rule above, and is never partial: no missing output, no judge
error, every metric scored on some case. The cost: a case a judge always errs on (too long for its context, say), or a
flaky judge or target that fails a call now and then, blocks the update until you fix it or try again. Set
`EvalOptions.outputCache` when you update (and `cacheOpaqueTargets` for a target llm4s cannot see into, such as
`Target.fn`): outputs and judge scores that succeeded are kept, so a retry calls the model only for the cases that
failed. Nothing else turns the update on: llm4s reads no environment variable
or system property for it.
