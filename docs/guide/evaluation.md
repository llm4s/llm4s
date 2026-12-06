---
layout: page
title: Evaluation
description: "Run a prompt or a function over a golden set with llm4s-eval, score every answer, bound the calls and cost, and keep a diffable JSON run record."
search_title: "Evaluate LLM prompts in Scala with llm4s-eval"
parent: Core
nav_order: 113.5
grand_parent: User Guide
cites_issues: [3431]
---

# Evaluation
{: .no_toc }

Did a change to a prompt or a model make it better or worse? `llm4s-eval` runs a **target** over a **dataset** of
cases, scores each output with **scorers**, and returns a **run record** you can print, store and diff.
{: .fs-6 .fw-300 }

`llm4s-eval` is **experimental**: its API and the run-record format may still change in a minor release. The design is
[docs/design/llm4s-eval.md](https://github.com/llm4s/llm4s/blob/main/docs/design/llm4s-eval.md) and the decisions are
in [RFC 0013](https://github.com/llm4s/llm4s/blob/main/docs/rfcs/0013-llm4s-eval.md); the epic is
[#3431](https://github.com/llm4s/llm4s/issues/3431). This page covers the runner and the record. Judges, embedding
similarity, baselines with thresholds, agents and RAG come in later releases.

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
val target = Target.prompt[String]("capital-prompt", "1", Eval.meter(client, meter), ModelName("gpt-4o-mini"),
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

`Scorers.exactMatch` passes an output equal to the reference, character for character, and is an error for a case
with no reference. A scorer you write implements five members. Its `name` keys its scores in the record: it must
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

## Limits and metering

`EvalOptions` sets how a run goes:

| Option | Default | What it does |
|---|---|---|
| `concurrency` | 4 | Cases run at once |
| `caseTimeout` | 2 minutes | One case's target and scorers together; past it the case is recorded as timed out and its thread interrupted (code that ignores interrupts keeps running) |
| `maxCalls` | none | No new case starts once this many calls are recorded |
| `maxCost` | none | No new case starts once this cost in USD is reached |
| `seed` | 0 | Each case's seed (`CaseContext.seed`) is drawn from it and the case's id |
| `meter` | none | The run meter the limits read |
| `labels` | empty | Written to the record, for example a git sha |

When a limit is reached, cases already running finish and the run ends `Partial`, with the cases it did not start
listed as not run. So a run can go past a limit by up to `concurrency` cases' calls.

The limits count what a **run meter** sees. Create one `Meter`, wrap every client the evaluation uses with
`Eval.meter(client, meter)`, and pass it as `EvalOptions().withMeter(meter)`, as the first example does. Without one
the limits read only what the targets record per case. A failed call counts as a call. A call with no price
(`Completion.estimatedCost` empty) cannot be checked against `maxCost`, so the first one ends a `maxCost` run
`Partial("cost unknown")`: use `maxCalls` for a model llm4s has no price for.

## The run record

`EvalRun.write` stores the record as one JSON file, format 1: `"llm4sEvalRun": 1`, then the header (llm4s version,
dataset name and content hash, target and scorer fingerprints, the models that answered, seed, outcome, labels), one
line per metric, one line per case sorted by id (outputs, scores, prompt hash, error), and the cost (calls, tokens,
cost, times, latencies) last. Keys are sorted, scores and means are written at full precision and latencies in whole milliseconds, so two records of the same
dataset diff line by line and only the cases that moved show. `EvalRun.read` reads one back and refuses a newer format.

Keep run records under `target/eval/`. A record holds the model's outputs, so treat a committed one with the care you
give the dataset it came from.
