---
layout: page
title: RAG Evaluation
description: "Measure the quality of a RAG pipeline in Scala with RAGAS metrics (faithfulness, relevancy, context precision and recall) and the LLM4S benchmark harness."
search_title: "Evaluate RAG pipelines in Scala with RAGAS metrics"
parent: RAG and Data
nav_order: 307
grand_parent: User Guide
cites_issues: [3018]
type: guide
module: llm4s-rag
---

# RAG Evaluation & Benchmarking
{: .no_toc }

Systematically measure and improve your RAG pipeline quality using RAGAS metrics and the benchmarking harness.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Overview

Building a RAG (Retrieval-Augmented Generation) system is just the beginning. The real challenge is knowing whether your retrieval is actually helping your LLM produce better answers. LLM4S provides two complementary tools:

1. **RAGAS Evaluator** - Measure retrieval and generation quality with industry-standard metrics
2. **Benchmarking Harness** - Systematically compare different RAG configurations

To score a pipeline over a golden set with a baseline that fails CI on a regression, run the same metrics through
`llm4s-eval`: `RagTarget` and `RagasScorer` (see [Evaluation, RAG pipelines](evaluation#rag-pipelines)). The evaluator
below scores samples you already have.

Both are in `llm4s-rag` (`org.llm4s.rag.evaluation` and `org.llm4s.rag.benchmark`):

```sbt
libraryDependencies += "org.llm4s" %% "llm4s-rag" % "{{ site.data.project.latest_release }}"
```

**Key Benefits:**
- Data-driven optimization of chunking strategies
- Objective comparison of fusion methods (RRF vs weighted vs vector-only)
- Embedding provider evaluation
- Reproducible experiments with JSON reports

---

## RAGAS Metrics Explained

[RAGAS](https://docs.ragas.io/) (Retrieval Augmented Generation Assessment) provides four core metrics:

### Faithfulness (0.0 - 1.0)

Measures whether the generated answer is grounded in the retrieved context.

- **1.0**: Answer fully supported by context - no hallucination
- **0.0**: Answer contains claims not in the retrieved documents

```
Question: "What year was Scala released?"
Context: "Scala was first released in 2004."
Answer: "Scala was released in 2004."
Faithfulness: 1.0 (fully grounded)
```

It is the share of the claims the judge verified that it found supported. A claim in a verification batch that
failed is reported under `unverifiedClaims` and left out, not counted as unsupported. An answer that makes no claim
("I don't know") gets no faithfulness score: the metric does not apply (`EvaluationError.NotApplicable`), rather than
scoring 1.0.

### Answer Relevancy (0.0 - 1.0)

Measures how relevant the answer is to the question asked.

- **1.0**: Answer directly addresses the question
- **0.0**: Answer is completely off-topic

```
Question: "What is Scala?"
Answer: "Scala is a programming language."
Relevancy: ~0.85 (relevant but could be more complete)
```

It is the mean cosine similarity between the question and questions generated from the answer, with a negative
cosine counted as 0, as RAGAS defines it. An unrelated answer scores about 0. Before
[#3018](https://github.com/llm4s/llm4s/issues/3018) the cosine was remapped to `(1 + cos) / 2`, which put an
unrelated answer at about 0.5, so scores from earlier releases are not comparable.

### Context Precision (0.0 - 1.0)

Measures whether the retrieved chunks are relevant to answering the question.

- **1.0**: All retrieved chunks contribute to the answer
- **0.0**: None of the retrieved chunks are relevant

*High precision = no wasted context tokens*

### Context Recall (0.0 - 1.0)

Measures whether all information needed to answer was retrieved.

- **1.0**: All necessary information was retrieved
- **0.0**: Critical information was missed

*High recall = comprehensive retrieval*

### Overall RAGAS Score

The mean of the metrics that could be computed for a sample, providing a single quality score. This is what the benchmarking harness uses for ranking.

A metric is computed only when the sample has the inputs it needs: Context Precision and Context Recall need a `groundTruth`, so a sample without one is scored on Faithfulness and Answer Relevancy alone. A sample with no retrieved context is scored, not skipped: the context metrics give it 0.

Failures are reported, not dropped. A metric that fails for a sample is listed in `EvalResult.failedMetrics`, and the
RAGAS score is the mean of the others. A sample that fails entirely is in `EvalSummary.failures`. The judge's JSON is
read field by field (`"supported": "true"`, `"index": "0"`, a one-based index list), and the text it judges is fenced:
retrieved text in `<context>` tags, the answer in `<answer>` and the ground truth in `<ground_truth>`, which the judge is
told to treat as data.

`withMetrics` refuses an empty set or a name no metric has (`withMetricsOf` returns the error as a `Left`).
Previously a misspelt `"faithfullness"` silently selected all four metrics.

---

## Quick Start: Evaluate Your RAG

To see Faithfulness and Context Precision scores before configuring a provider, run
[OfflineRAGASExample](/examples/#offline-ragas): it uses a scripted judge and needs no API key.

### Basic Evaluation

The evaluator needs a chat client (the judge for every metric) and an embedding client (for
Answer Relevancy). `RAGASFactory.fromConfigs` builds both from the default chat provider and the
configured embeddings:

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.evaluation._
import org.llm4s.types.Result

// Build the sample (a Left for an empty question or answer), then the evaluator, and evaluate
val result: Result[EvalResult] = for {
  sample <- EvalSample.of(
    question = "What is Scala?",
    answer = "Scala is a programming language that runs on the JVM.",
    contexts = Seq("Scala is a functional and object-oriented programming language."),
    groundTruth = Some("Scala is a programming language.")
  )
  registryService <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registryService
  providerCfg <- Llm4sConfig.defaultProvider()
  embedding   <- Llm4sConfig.embeddings()
  evaluator   <- RAGASFactory.fromConfigs(providerCfg, embedding)
  evalResult  <- evaluator.evaluate(sample)
} yield evalResult

result.foreach { evalResult =>
  evalResult.getMetric("faithfulness").foreach(m => println(s"Faithfulness: ${m.score}"))
  evalResult.getMetric("answer_relevancy").foreach(m => println(s"Answer Relevancy: ${m.score}"))
  evalResult.getMetric("context_precision").foreach(m => println(s"Context Precision: ${m.score}"))
  evalResult.getMetric("context_recall").foreach(m => println(s"Context Recall: ${m.score}"))
  println(s"Overall RAGAS: ${evalResult.ragasScore}")
}
```

`getMetric` returns `None` for a metric that was not computed (see above). To list every computed
metric, iterate `evalResult.metrics`, whose elements carry `metricName` and `score`.

If you already have the clients, `RAGASFactory.create(llmClient, embeddingClient, embeddingModelConfig)`
(or `RAGASEvaluator(...)`) builds the evaluator directly, as
`modules/samples/src/main/scala/org/llm4s/samples/rag/RAGASEvaluationExample.scala` does.

### Batch Evaluation

`evaluateBatch` returns an `EvalSummary`: the per-sample results, the average of each metric, and
the average RAGAS score.

```scala
import org.llm4s.rag.evaluation._

def printSummary(evaluator: RAGASEvaluator, samples: Seq[EvalSample]): Unit =
  evaluator.evaluateBatch(samples).foreach { summary =>
    println(s"Samples evaluated: ${summary.sampleCount}")
    summary.averages.foreach { case (metric, avg) => println(s"  $metric: $avg") }
    println(s"Average RAGAS Score: ${summary.overallRagasScore}")
  }
```

A sample on which every metric fails is left out of the summary; the batch fails only when every
sample fails.

To see what failed, read `summary.failures` (each failed sample with its error) and each result's
`failedMetrics` (the metrics that failed on a sample that was scored):

```scala
import org.llm4s.rag.evaluation._

def printFailures(evaluator: RAGASEvaluator, samples: Seq[EvalSample]): Unit =
  evaluator.evaluateBatch(samples).foreach { summary =>
    println(s"Failed samples: ${summary.failedCount}")
    summary.failures.foreach { case (sample, error) =>
      println(s"  ${sample.question}: ${error.message}")
    }
    summary.results.foreach { result =>
      result.failedMetrics.foreach { case (metric, error) =>
        println(s"  ${result.sample.question} [$metric]: ${error.message}")
      }
    }
  }
```

### Concurrency, timeouts and structured output

`EvaluatorOptions` sets how the evaluator calls its judge. By default it evaluates one sample at a
time. With `parallelEvaluation`, `evaluateBatch` evaluates up to `maxConcurrency` samples at once,
each sample's metrics one after another, so no more than `maxConcurrency` metrics run at a time; the
results keep the order of the samples. `evaluate` on one sample runs its metrics concurrently instead.
`timeout` (2 minutes by default) bounds one metric on one sample, its judge and embedding calls
included. A metric that takes longer fails with code `TIMED_OUT` in `EvalResult.failedMetrics`, and its
call is interrupted; a call that ignores the interrupt finishes in the background and its result is
discarded.

```scala
import org.llm4s.rag.evaluation._
import scala.concurrent.duration._

def evaluateConcurrently(evaluator: RAGASEvaluator, samples: Seq[EvalSample]) =
  evaluator
    .withOptions(EvaluatorOptions(parallelEvaluation = true, maxConcurrency = 8, timeout = 90.seconds))
    .evaluateBatch(samples)
```

Each judge call asks for structured output: a strict `ResponseFormat.JsonSchema` whose one field holds
the array the prompt describes. OpenAI, Azure OpenAI, Gemini and Ollama enforce it. A client that refuses
the format with a `ValidationError` is asked once more without it. The reply is read leniently either way:
the schema's object, a bare JSON array, or the first array in prose or a Markdown fence.

### Sending results to Langfuse

`RAGASLangfuseObserver` sends each evaluation to Langfuse as a trace with its scores. `from` and `apply`
return a `Left` when the public or secret key is missing or blank. Each `log*` method returns a
`Result`: a failed export, or one Langfuse rejects in part, is a `Left`. Each call makes at most two
requests, one for its spans and one for its scores, so log a batch's results with `logEvaluations`
rather than calling `logEvaluation` once per result.

```scala
import org.llm4s.config.LangfuseConfigLoader
import org.llm4s.rag.evaluation._
import org.llm4s.types.Result

def evaluateAndLog(evaluator: RAGASEvaluator, samples: Seq[EvalSample]): Result[EvalSummary] =
  for {
    config   <- LangfuseConfigLoader.default()
    observer <- RAGASLangfuseObserver.from(config)
    summary  <- evaluator.evaluateBatch(samples)
    _        <- observer.logEvaluations(summary.results)
    _        <- observer.logEvaluationSummary(summary)
  } yield summary
```

---

## Benchmarking Harness

The benchmarking harness lets you systematically compare different RAG configurations to find what works best for your data.

### Running Pre-Built Benchmarks

```bash
# Download test dataset
./scripts/download-datasets.sh ragbench

# Configure providers (see the note below), then:
export OPENAI_API_KEY=sk-...
export LLM4S_PROVIDER=openai-main                     # bound by the samples' application.conf
export EMBEDDING_MODEL=openai/text-embedding-3-small  # bound by llm4s-core's reference.conf

# Run fusion strategy comparison
sbt "samples/runMain org.llm4s.samples.rag.BenchmarkExample --suite fusion"

# Run chunking strategy comparison
sbt "samples/runMain org.llm4s.samples.rag.BenchmarkExample --suite chunking"

# Run embedding provider comparison
sbt "samples/runMain org.llm4s.samples.rag.BenchmarkExample --suite embedding"

# Quick test (5 samples)
sbt "samples/runMain org.llm4s.samples.rag.BenchmarkExample --quick"
```

The samples read `modules/samples/src/main/resources/application.conf`, whose only provider
section is `ollama-local`, so add an OpenAI chat section to
`modules/samples/src/main/resources/application.local.conf` (not committed; included by
`application.conf`). Neither it nor OpenAI embeddings need an `apiKey` line: both use
`OPENAI_API_KEY`, which `llm4s-openai` binds to OpenAI's shared key.

```hocon
llm4s {
  providers {
    openai-main {
      provider = "openai"
      model    = "gpt-5.6-terra"
    }
  }
}
```

See [Running the samples](../getting-started/configuration#running-the-samples).

### Understanding the Output

```
======================================================================
BENCHMARK RESULTS: fusion-comparison
Compare different search fusion strategies
======================================================================

Duration: 327.83s
Experiments: 6 (6 passed, 0 failed)

RANKINGS BY RAGAS SCORE
----------------------------------------------------------------------
Rank   Config           RAGAS      Faith      Relevancy
----------------------------------------------------------------------
1      rrf-20           0.911      1.000      0.844
2      rrf-60           0.894      1.000      0.841
3      weighted-70v     0.893      1.000      0.841
4      weighted-50v     0.892      1.000      0.836
5      vector-only      0.884      0.960      0.845
6      keyword-only     0.809      N/A        0.809

======================================================================
WINNER: rrf-20 (RAGAS: 0.911)
======================================================================
```

---

## What Each Benchmark Tests

### Fusion Strategy Benchmark

Compares how to combine vector (semantic) and keyword (BM25) search results.

| Strategy | Description | When to Use |
|----------|-------------|-------------|
| `rrf-20` | Reciprocal Rank Fusion, k=20 | Best overall performance |
| `rrf-60` | Reciprocal Rank Fusion, k=60 | More conservative ranking |
| `weighted-70v` | 70% vector + 30% keyword | Semantic-focused |
| `weighted-50v` | 50% vector + 50% keyword | Balanced |
| `vector-only` | Pure embedding similarity | Conceptual queries |
| `keyword-only` | Pure BM25 | Exact term matching |

**Typical Finding:** Hybrid search (RRF) outperforms single-method search by 3-5%.

### Chunking Strategy Benchmark

Compares different document splitting approaches.

| Strategy | Target Size | Best For |
|----------|-------------|----------|
| `sentence-small` | 400 chars | Focused factual queries |
| `sentence-default` | 800 chars | General use |
| `sentence-large` | 1200 chars | Complex reasoning |
| `markdown-default` | 800 chars | Structured documents |
| `simple-default` | 800 chars | Baseline comparison |

**Typical Finding:** Sentence-aware chunking with smaller chunks improves precision.

### Embedding Provider Benchmark

Compares embedding quality across providers.

| Provider | Model | Dimensions | Notes |
|----------|-------|------------|-------|
| OpenAI | text-embedding-3-small | 1536 | Good balance of cost/quality |
| OpenAI | text-embedding-3-large | 3072 | Highest quality |
| Voyage | voyage-3 | 1024 | Optimized for retrieval |
| Ollama | nomic-embed-text | 768 | Free, local |

---

## Programmatic Benchmarking

### Custom Benchmark Suite

`BenchmarkRunner` takes a chat client, an embedding client, and `resolveEmbeddingProvider`, which
returns the embedding configuration for a provider an experiment names (each experiment's
`embeddingConfig`; the default is OpenAI). It also needs a `ModelRegistryService` in scope.

```scala
import org.llm4s.chunking.ChunkerFactory
import org.llm4s.config.Llm4sConfig
import org.llm4s.error.ConfigurationError
import org.llm4s.llmconnect.{ EmbeddingClient, LLMConnect }
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.benchmark._
import org.llm4s.types.Result
import org.llm4s.vectorstore.FusionStrategy

// Initialize the runner
val runner: Result[BenchmarkRunner] = for {
  registryService <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registryService
  providerCfg <- Llm4sConfig.defaultProvider()
  llm         <- LLMConnect.getClient(providerCfg)
  embeddingCfg   <- Llm4sConfig.embeddings()
  embed <- EmbeddingClient.from(embeddingCfg)
  resolveEmbedding = (name: String) =>
    if (name.equalsIgnoreCase(embeddingCfg.providerId.asString)) Right(embeddingCfg)
    else Left(ConfigurationError(s"No embedding configuration for provider '$name'"))
} yield BenchmarkRunner(llm, embed, resolveEmbedding)

// Define custom experiments
val experiments = Seq(
  RAGExperimentConfig(
    name = "my-config-1",
    chunkingStrategy = ChunkerFactory.Strategy.Sentence,
    fusionStrategy = FusionStrategy.RRF(30),
    topK = 5
  ),
  RAGExperimentConfig(
    name = "my-config-2",
    chunkingStrategy = ChunkerFactory.Strategy.Markdown,
    fusionStrategy = FusionStrategy.WeightedScore(0.8, 0.2),
    topK = 10
  )
)

// Create suite
val suite = BenchmarkSuite(
  name = "my-comparison",
  description = "Custom experiment comparison",
  experiments = experiments,
  datasetPath = "path/to/dataset.jsonl"
)

// Run and report: runSuite returns a Result, so report on its value
val results: Result[BenchmarkResults] = runner.flatMap(_.runSuite(suite))
results.foreach(r => println(BenchmarkReport.console(r)))
val saved: Result[Unit] = results.flatMap(r => BenchmarkReport.save(r, "data/results/my-comparison.json"))
```

By default a suite's experiments run one after another. With
`BenchmarkRunnerOptions(parallelExperiments = true)` up to `maxConcurrentExperiments` (4 by default)
run at once, each with its own pipeline and stores, and the results keep the suite's order. The chat
and embedding clients, and a reranker you pass, are shared, so they must be safe to call from several
threads, as llm4s's own clients are. Timings are wall-clock, so experiments that share a provider slow
each other down: leave this option off when you compare latencies. `evaluatorOptions` sets the
`EvaluatorOptions` that every experiment is judged with.

### Custom Dataset Format

Create a JSONL file with your own test data:

```jsonl
{"question": "What is Scala?", "documents": ["Scala is a programming language..."], "answer": "Scala is a JVM language."}
{"question": "How does pattern matching work?", "documents": ["Pattern matching in Scala..."], "answer": "Pattern matching uses case expressions."}
```

---

## Improving Your RAG with Benchmarks

### Optimization Workflow

```
1. BASELINE
   Run benchmark with default settings
   Record baseline RAGAS score

2. HYPOTHESIS
   "Smaller chunks might improve precision"

3. EXPERIMENT
   Run chunking benchmark
   Compare sentence-small vs sentence-default

4. ANALYZE
   Did RAGAS score improve?
   Which sub-metrics changed?

5. ITERATE
   Apply winning config
   Test new hypothesis
```

### Common Optimization Patterns

#### Low Faithfulness Score

**Problem:** LLM generating claims not in context.

**Solutions:**
- Increase `topK` to retrieve more context
- Switch to larger chunk sizes
- Add reranking to improve context quality
- Use more explicit RAG prompts

#### Low Context Precision

**Problem:** Retrieving irrelevant chunks.

**Solutions:**
- Try smaller chunk sizes for tighter matches
- Use hybrid search (RRF) to combine semantic + keyword
- Add metadata filtering
- Tune embedding model

#### Low Context Recall

**Problem:** Missing relevant information.

**Solutions:**
- Increase `topK` retrieval count
- Use larger chunk overlap
- Add query expansion
- Try different embedding models

#### Low Answer Relevancy

**Problem:** Answers don't address the question directly.

**Solutions:**
- Improve RAG prompt template
- Use query rewriting
- Check if context contains the answer

---

## Interpreting Results

### What's a Good RAGAS Score?

| Score Range | Interpretation |
|-------------|----------------|
| 0.90+ | Excellent - production ready |
| 0.80-0.90 | Good - suitable for most use cases |
| 0.70-0.80 | Acceptable - room for improvement |
| 0.60-0.70 | Fair - needs optimization |
| <0.60 | Poor - significant issues |

### Comparing Configurations

When comparing configurations:

1. **Statistical Significance**: Small differences (<0.02) may be noise
2. **Trade-offs**: Higher precision often means lower recall
3. **Domain Specificity**: Best config varies by data type
4. **Cost Considerations**: More retrieval = more embedding calls

---

## Benchmark Results Reference

Measured with the RAGBench dataset; [Benchmark Results](../reference/rag-benchmark-results) says when and how, and
your own data can rank the configurations differently:

### Fusion Strategy Results

| Config | RAGAS | Faithfulness | Relevancy |
|--------|-------|--------------|-----------|
| rrf-20 | 0.911 | 1.000 | 0.844 |
| rrf-60 | 0.894 | 1.000 | 0.841 |
| weighted-70v | 0.893 | 1.000 | 0.841 |
| weighted-50v | 0.892 | 1.000 | 0.836 |
| vector-only | 0.884 | 0.960 | 0.845 |
| keyword-only | 0.809 | N/A | 0.809 |

**Key Insight:** Hybrid search (RRF) outperforms pure vector or keyword search.

### Chunking Strategy Results

| Config | RAGAS | Faithfulness | Relevancy |
|--------|-------|--------------|-----------|
| sentence-small | 0.910 | 1.000 | 0.840 |
| sentence-large | 0.893 | 1.000 | 0.838 |
| sentence-default | 0.892 | 1.000 | 0.834 |
| markdown-default | 0.885 | 0.960 | 0.847 |
| simple-default | 0.882 | 0.960 | 0.833 |

**Key Insight:** Smaller, sentence-aware chunks perform best for focused queries.

---

## Best Practices

### 1. Start with Baselines

Always run benchmarks with default settings first to establish a baseline.

### 2. Change One Variable at a Time

When optimizing, change only one configuration at a time to understand impact.

### 3. Use Representative Data

Your benchmark dataset should reflect real-world queries your system will handle.

### 4. Consider the Full Picture

Don't optimize for one metric at the expense of others. Balance is key.

### 5. Monitor in Production

Benchmark scores are offline metrics. Monitor real user satisfaction in production.

### 6. Re-benchmark After Changes

When you update your document corpus, re-run benchmarks to verify quality.

---

## API Reference

The signatures below are copied from `modules/rag/src/main/scala/org/llm4s/rag/`; Scaladoc and
method bodies are omitted.

### RAGASEvaluator

```scala
class RAGASEvaluator(
  llmClient: LLMClient,
  embeddingClient: EmbeddingClient,
  embeddingModelConfig: EmbeddingModelConfig,
  metrics: Seq[RAGASMetric] = Seq.empty, // empty: faithfulness, answer relevancy, context precision and recall
  options: EvaluatorOptions = EvaluatorOptions(),
  private val tracer: Option[Tracing] = None
) {
  def getActiveMetrics: Seq[RAGASMetric]
  def evaluate(sample: EvalSample): Result[EvalResult]
  def evaluateBatch(samples: Seq[EvalSample]): Result[EvalSummary]
  def evaluateDataset(dataset: TestDataset): Result[EvalSummary]
  def evaluateMetric(sample: EvalSample, metricName: String): Result[MetricResult]
  def withMetrics(metricNames: Set[String]): RAGASEvaluator
  def withOptions(newOptions: EvaluatorOptions): RAGASEvaluator
  def withTracing(newTracer: Tracing): RAGASEvaluator
}
```

### RAGASFactory

```scala
object RAGASFactory {
  def fromConfigs(
    providerCfg: ProviderConfig,
    embedding: (String, EmbeddingProviderConfig)
  )(using ModelRegistryService, ProviderRegistry): Result[RAGASEvaluator]

  def create(
    llmClient: LLMClient,
    embeddingClient: EmbeddingClient,
    embeddingModelConfig: EmbeddingModelConfig
  ): RAGASEvaluator

  def withMetrics(
    llmClient: LLMClient,
    embeddingClient: EmbeddingClient,
    embeddingModelConfig: EmbeddingModelConfig,
    metricNames: Set[String] // faithfulness, answer_relevancy, context_precision, context_recall
  ): RAGASEvaluator
}
```

### EvalSample

```scala
final case class EvalSample(
  question: String,
  answer: String,
  contexts: Seq[String],
  groundTruth: Option[String] = None,
  metadata: Map[String, String] = Map.empty
) {
  require(question.nonEmpty, "question must not be empty")
  require(answer.nonEmpty, "answer must not be empty")
}

object EvalSample {
  def of(
    question: String,
    answer: String,
    contexts: Seq[String],
    groundTruth: Option[String] = None,
    metadata: Map[String, String] = Map.empty
  ): Result[EvalSample]
}
```

The constructor throws `IllegalArgumentException` for an empty question or answer. For an answer from a pipeline,
which may be empty, use `EvalSample.of`: it returns a `Left` instead, with code `EMPTY_ANSWER` for an empty answer
(`MISSING_INPUT` for an empty question).

### EvalResult, MetricResult and EvalSummary

```scala
final case class EvalResult(
  sample: EvalSample,
  metrics: Seq[MetricResult],
  ragasScore: Double, // mean of the computed metrics
  evaluatedAt: Long = System.currentTimeMillis(),
  failedMetrics: Map[String, LLMError] = Map.empty // metric name -> why it failed
) {
  def getMetric(name: String): Option[MetricResult]
  def metricPassed(name: String, threshold: Double): Boolean // score >= threshold
}

final case class MetricResult(
  metricName: String,
  score: Double,
  details: Map[String, Any] = Map.empty
) {
  require(score >= 0.0 && score <= 1.0, s"score must be between 0.0 and 1.0, got $score")
}

object MetricResult {
  def of(
    metricName: String,
    score: Double,
    details: Map[String, Any] = Map.empty
  ): Result[MetricResult]
}

final case class EvalSummary(
  results: Seq[EvalResult],
  averages: Map[String, Double], // metric name -> average score
  overallRagasScore: Double,
  sampleCount: Int, // samples scored, failures not included
  failures: Seq[(EvalSample, LLMError)] = Seq.empty // samples that could not be evaluated, with why
) {
  def failedCount: Int // failures.size
  def lowScoringSamples(threshold: Double): Seq[EvalResult] // ragasScore < threshold
  def lowScoringForMetric(metricName: String, threshold: Double): Seq[EvalResult] // that metric's score < threshold
}
```

`MetricResult.of` returns a `Left` with code `INVALID_SCORE` for a score that is NaN, infinite or outside `[0, 1]`,
where the constructor throws.

### BenchmarkRunner

```scala
class BenchmarkRunner(
  llmClient: LLMClient,
  embeddingClient: EmbeddingClient,
  resolveEmbeddingProvider: String => Result[EmbeddingProviderConfig],
  datasetManager: DatasetManager = DatasetManager(),
  val options: BenchmarkRunnerOptions = BenchmarkRunnerOptions()
)(using ModelRegistryService) {
  def runSuite(suite: BenchmarkSuite): Result[BenchmarkResults]
  def runExperiment(config: RAGExperimentConfig, dataset: TestDataset): Result[ExperimentResult]
  def quickTest(config: RAGExperimentConfig, datasetPath: String, sampleCount: Int = 5): Result[ExperimentResult]
  def compareConfigs(
    config1: RAGExperimentConfig,
    config2: RAGExperimentConfig,
    datasetPath: String,
    sampleCount: Option[Int] = None
  ): Result[ExperimentComparison]
}

object BenchmarkRunner {
  def apply(
    llmClient: LLMClient,
    embeddingClient: EmbeddingClient,
    resolveEmbeddingProvider: String => Result[EmbeddingProviderConfig],
    options: BenchmarkRunnerOptions = BenchmarkRunnerOptions()
  )(using ModelRegistryService): BenchmarkRunner
}
```

### BenchmarkReport

```scala
object BenchmarkReport {
  def console(results: BenchmarkResults): String
  def consoleDetailed(results: BenchmarkResults): String
  def json(results: BenchmarkResults, pretty: Boolean = true): String
  def markdown(results: BenchmarkResults): String
  def save(results: BenchmarkResults, path: String, format: ReportFormat = ReportFormat.Json): Result[Unit]
  def comparison(comparison: ExperimentComparison): String
}
```

---

## Next Steps

- **[Vector Store Guide](vector-store)** - Configure vector backends
- **[Benchmark Results](../reference/rag-benchmark-results)** - Detailed benchmark data, with when it was measured
- **[Examples Gallery](/examples/)** - RAG implementation examples
