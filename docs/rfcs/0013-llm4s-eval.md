---
layout: page
title: "RFC 0013: llm4s-eval"
description: "llm4s-eval: a new Experimental module, the Scorer and Target SPI that llm4s-rag implements, and run-record format 1; the dataset package moves in at Beta."
parent: RFCs
grand_parent: Reference
nav_exclude: true
cites_issues: all
type: project
module: llm4s-eval
since: 1.1.0
---

# RFC 0013: llm4s-eval

- **Status:** Accepted (2026-12-02); partly implemented in 1.1.0, the remaining slices tracked on [#3431](https://github.com/llm4s/llm4s/issues/3431)
- **Author(s):** @Somay-kousis, at the maintainers' request on #3445
- **Tracking issue:** [#3431](https://github.com/llm4s/llm4s/issues/3431)
- **Pull request:** [#3467](https://github.com/llm4s/llm4s/pull/3467); the design is [#3445](https://github.com/llm4s/llm4s/pull/3445)
  (`docs/design/llm4s-eval.md`)

## Summary

`llm4s-eval` runs a target (a prompt, a function, an `Agent`, a RAG pipeline) over a dataset, scores each output,
writes a run record, and compares it with a committed baseline so that CI fails on a regression. The design on
[#3445](https://github.com/llm4s/llm4s/pull/3445) has the detail and splits the work into slices (a) to (g). This RFC
decides only the three things the RFC process asks for, as the review of #3445 listed them:

1. **A module's tier**: `llm4s-eval` is Experimental.
2. **A new SPI**: `Scorer` and `Target`, which users implement and `llm4s-rag` implements in slice (f).
3. **A persisted format**: the run record, format 1.

It also says what happens to `org.llm4s.eval.dataset`, which moves from `llm4s-rag` into the new module.

## Motivation

llm4s has evaluation pieces (the RAGAS metrics and `org.llm4s.eval.dataset` in `llm4s-rag`, LLM-as-judge guardrails
in `llm4s-agent`) but no way to keep a golden set for a prompt or an agent, run it after a change, and fail CI when it
got worse ([#3431](https://github.com/llm4s/llm4s/issues/3431)). Each of the three items above alone requires an RFC
(`docs/rfcs/README.md`, "When an RFC is required").

## Detailed design

### 1. Tier: `llm4s-eval` is Experimental

- **Placement**: `llm4s-core` at compile scope; `llm4s-agent` and ScalaTest optional, for `org.llm4s.eval.agent` and
  `EvalSuite` only; `llm4s-testkit` at test scope. `llm4s-rag` gains `dependsOn(eval)`, never the reverse.
- **Tier**: Experimental, and every new top-level type is `@Experimental`. It may change in a minor release with a
  CHANGELOG line and a migration note. No Frozen module depends on it, and none changes.
- **Promotion** to Beta is a later RFC, once the API has carried a real evaluation suite through a release.

### 2. The SPI: `Scorer` and `Target`

```scala
trait Target[-I, +O]:
  def fingerprint: TargetFingerprint
  def cacheKey(input: I): String
  def promptHash(input: I): Option[String]
  def run(input: I, context: CaseContext): Result[TargetOutput[O]]

trait Scorer[I, R, -O]:
  def name: String                           // [a-z0-9_.-]+, unique in a run; keys the record and thresholds
  def kind: ScorerKind
  def fingerprint: ScorerFingerprint
  def score(example: Example[I, R], output: O, context: CaseContext): Result[Score]
  def named(n: String): Scorer[I, R, O]
  def on[O2](f: O2 => O): Scorer[I, R, O2]   // concrete
```

- **Passed as values**, not discovered through `META-INF/services`: an evaluation names its target and scorers in code.
- **`@Experimental`** with the module. Proposed here, beyond what the tier requires: until it is promoted, a member
  added to either trait gets a default, so an
  implementation outside llm4s keeps compiling; removing or changing a member is a breaking change with a migration
  note.
- **The contract an implementation keeps**: a `Score.value` in [0, 1], refused otherwise; a failure is a `Left` (an
  error, counted and left out of the mean), never a zero; a fingerprint that changes when what is scored changes,
  because a changed scorer fingerprint makes a metric incomparable with its baseline.
- **`llm4s-rag`'s implementations** (`RagasScorer`, `RagTarget`, slice (f)) are proposed `@Experimental` in a Beta
  module,
  since they cannot promise more than the SPI they implement (as `RAGQueryOptions.scala:37` already is in `llm4s-rag`).

### 3. Run-record format 1

`EvalRun.write` stores one JSON file whose first field, `"llm4sEvalRun": 1`, is the only version field, followed by
`header`, `metrics`, `cases` and `cost` (design, "The run record").

- **Canonical encoding**, shared with every hash the design defines: object keys sorted, a `Set` (such as `tags`)
  written as a sorted array, a `Map` (such as `metadata`) as an object with sorted keys, no whitespace, strings as
  UTF-8 with JSON's minimal escaping, and numbers with integral values written without a fraction and others in the
  shortest decimal form that reads back to the same `Double` (deterministic, and lossless, so nothing is rounded).
  Cases are sorted by id, and the volatile parts (times, usage, latency) are all in `cost`, so a diff shows
  only what moved.
- **Required fields**: the verdict and review read these from a committed baseline, so format 1 always carries them:
  `RunHeader.outcome` (a `Partial` run fails the verdict), `RunHeader.cacheHits`, `MetricSummary.errors` and
  `MetricSummary.missing` (the check fails when `errors + missing` grows over the baseline's), and `CaseResult.cached`,
  one flag per repeat. An agent case's `OutcomeStatus` is written with its `ReadWriter[OutcomeStatus]`: each
  case as its name, a string (`"Completed"`), and `Blocked` as `{"blocked": "<guardrail>"}`.
- **When it freezes**: format 1 may still change until the first release that ships `llm4s-eval`, so slices (d) and
  (g) can add the intervals and the per-repeat layout. From that release it is frozen: a change bumps the version, a
  reader reads every older version and refuses a newer one with a `Left`.
- **How it is guarded**: MiMa does not see a file format, so a golden-file spec (slice (b)) pins it, written before the
  writer.
- **Committed baselines** are run records too. They hold the model's outputs, so they need the same care as the
  dataset they came from.

### The dataset package: no tier change

`org.llm4s.eval.dataset` (`Dataset`, `Example`, `DatasetStore`, `JsonlCodec`, `JsonSchemaValidator`) moves from
`llm4s-rag` to `llm4s-eval` with `git mv`, with its tests, package and names unchanged, and **stays Beta**. This is not a tier change:
1.0 Scope lists the package as Beta today (`docs/reference/v1-scope.md:110`, the `rag, ..., eval` row of
`llm4s-rag`), and it is Beta after. Only the module that ships it changes. Slice (a) splits that row: `eval.dataset`
in `llm4s-eval` at Beta, beside a new Experimental row for the rest of `org.llm4s.eval`. A module with rows of two
tiers is allowed (`llm4s-agent` has three; `scripts/check-tier-drift.sh` accepts it).

## Alternatives

- **Write the design itself as the RFC.** It is a 570-line design with seven slices; the README asks for a short RFC
  that links a design. Rejected.
- **Make `llm4s-eval` Beta at once.** Nothing has used the API yet, and format 1 is still open until the first release.
  Rejected.
- **Discover scorers through `META-INF/services`**, as providers and tracing backends are. A scorer is chosen per
  evaluation, not per classpath. Rejected.
- **Downgrade the dataset package to Experimental with the module.** It would loosen a promise users have had since
  1.0.0 for no gain. Rejected.
- **Leave the dataset package in `llm4s-rag`.** `llm4s-eval` would need `llm4s-rag` for its own case type, and every
  prompt or agent user would pull RAG's dependencies. Rejected.
- **No version field until the format settles.** A file written before the field exists cannot be told apart later.
  Rejected.

## Compatibility impact

- **Modules and tiers:** `llm4s-eval`, new, Experimental, with the Beta `org.llm4s.eval.dataset`. `llm4s-rag` (Beta)
  gains a dependency on it and, in slice (f), `@Experimental` types. No Frozen module changes.
- **Binary:** not checked by MiMa; no Frozen module is touched. The moved classes keep their names and package, and
  `llm4s-rag` brings `llm4s-eval` in, so code compiled against `llm4s-rag` links. A build that excludes `llm4s-rag`'s
  transitive dependencies loses them; one that mixes an older `llm4s-rag` with `llm4s-eval` has the classes twice
  (the BOM pins both to one version).
- **Source:** unchanged for users of `org.llm4s.eval.dataset`.
- **Behaviour:** none. The RAGAS metrics, `RAGASEvaluator` and the RAG benchmark are untouched.
- **Wire formats:** one new, the run record. `JsonlCodec`'s format is unchanged. No config key: the baseline update
  switch is a ScalaTest runner argument, read from its config map, not `application.conf` or a JVM system property:
  `sbt "<project>/testOnly <Spec> -- -Dllm4s.eval.update=true"`.

## Migration

None. Slice (a)'s CHANGELOG fragment says that `org.llm4s.eval.dataset` now ships in `llm4s-eval`, which `llm4s-rag`
brings in, and the migration guide repeats it for builds that exclude transitive dependencies.

## Open questions

- **The output cache** (`EvalOptions.outputCache`) is stored on disk but is not format 1 and makes no promise. Slice
  (c) decides how a cache written by another llm4s version is told apart; the proposal is to treat it as empty.
- **Online evaluation** needs a later format (a `source` beside an optional `dataset`, cases keyed by trace or run id).
  It is format 2 and its own RFC.
- **A paired-bootstrap option on `MaxDrop`** can come later without changing format 1 (settled on #3445).
