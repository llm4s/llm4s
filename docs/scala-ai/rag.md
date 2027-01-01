---
layout: page
title: RAG in Scala
parent: Scala AI
nav_order: 3
description: "Retrieval-augmented generation in Scala with llm4s-rag: ingest documents, embed, store in memory or pgvector, retrieve, answer with sources and evaluate."
search_title: "RAG in Scala: ingest, embed, retrieve, evaluate"
type: evaluate
---

# RAG in Scala
{: .no_toc }

To answer questions over your own documents in Scala, use `llm4s-rag`: one `RAG` pipeline chunks and embeds what you
ingest, stores the vectors, retrieves the passages that match a question and has a model answer from them, with the
passages it used. The vectors live in memory, in SQLite or in PostgreSQL with pgvector, and the quality can be
measured with RAGAS metrics.
{: .fs-6 .fw-300 }

1. TOC
{:toc}

## Add the module

```scala
libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-rag"    % "{{ site.data.project.latest_release }}",
  "org.llm4s" %% "llm4s-openai" % "{{ site.data.project.latest_release }}"
)
```

The provider module supplies the embedding model as well as the chat model: OpenAI here; Ollama, Voyage AI, Jina AI
and Cohere embeddings have modules of their own ([embeddings](../guide/embeddings)). The embedding model is chosen in
configuration, for example `EMBEDDING_MODEL=openai/text-embedding-3-small`.

## Build a pipeline

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMClient
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.RAG
import org.llm4s.rag.RAG.RAGConfigOps
import org.llm4s.types.Result

def docsPipeline(client: LLMClient): Result[RAG] = for {
  registryService <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registryService
  embeddingConfig <- Llm4sConfig.embeddings()
  rag <- RAG
    .builder()
    .withEmbeddings(embeddingConfig.providerId.asString)
    .withPgVector()
    .withLLM(client)
    .build(_ => Right(embeddingConfig))
} yield rag
```

`withPgVector()` keeps the vectors in PostgreSQL with the pgvector extension, on `localhost:5432` (its overloads take
a connection string, user, password and table). Leave it out and the pipeline keeps everything in memory, which suits
a test or a demo; `withSQLite(path)` keeps it in a file. `client` is the chat client that writes the answers, built as
on the [first-call page](llm-framework#a-first-call).

## Ingest and ask

```scala
import org.llm4s.rag.{ RAG, RAGAnswerResult }
import org.llm4s.types.Result

def askTheDocs(rag: RAG, question: String): Result[RAGAnswerResult] = for {
  _      <- rag.ingestText("Opaque types hide their representation outside the defining scope.", "opaque-types")
  _      <- rag.ingestText("Given instances supply the values of context parameters.", "givens")
  answer <- rag.queryWithAnswer(question)
} yield answer
```

`queryWithAnswer` returns the answer and the passages it was given (`contexts`), so you can show sources. The answer
is generated at temperature 0.0, so it keeps to the passages; set other options for every answer with
`RAGConfig.withCompletionOptions(CompletionOptions(temperature = Some(0.7), maxTokens = Some(512)))`, or for one call with
`rag.queryWithAnswer(question, options = ...)`.

To stream the answer to a chat UI, `rag.queryWithAnswerStreaming(question)(onContexts, onChunk)` takes two
callbacks: the contexts arrive first, so the sources can be shown at once, then each `StreamedChunk` of the answer as
the model writes it; the call returns the whole answer when the stream ends.
`queryWithPermissionsAndAnswerStreaming` does the same over the permission-filtered contexts.

For a chat, pass the conversation so far as `history`: `rag.queryWithAnswer(question, history = Seq(UserMessage(...),
AssistantMessage(...)))`, and likewise on the permission and streaming variants. The model sees it between the system
prompt and the passages with the question; a `SystemMessage` in it is a `ValidationError`, since the pipeline sends its
own.

A follow-up such as "what about the second one?" retrieves poorly on its own, so a question condenser can turn it into
the standalone question to search with; the answer is still to the question asked, and the condenser runs only when
the history is non-empty. The built-in one asks a model:

```scala
import org.llm4s.llmconnect.LLMClient
import org.llm4s.rag.{ QuestionCondenser, RAGConfig }

def chatConfig(client: LLMClient, smallClient: LLMClient): RAGConfig =
  RAGConfig.default
    .withLLM(client)
    .withQuestionCondenser(QuestionCondenser.llm(smallClient, maxHistoryMessages = 6))
```

It sends the latest `maxHistoryMessages` user and assistant messages (10 by default; tool messages are left out) as a
transcript with the follow-up, under `QuestionCondenser.DefaultSystemPrompt` (override it with `systemPrompt = ...`), at
temperature 0 unless `options` says otherwise. If the call fails the query fails with the client's error (a rate
limit is still a `RateLimitError`); a blank reply searches with the original question. To search with the original
question whenever the condenser fails, wrap it: `QuestionCondenser((q, h) => condenser.condense(q, h).orElse(Right(q)))`. With
`withTracing` its calls are traced and tagged `rag.condense`. Any function `(question, history) => Result[String]` is a
condenser too: `withQuestionCondenser((question, history) => ...)`. Instead
of text, `rag.ingest(path)` reads a file or a whole directory, and `rag.query(question)` returns the passages without
asking the model. Retrieval is hybrid: vector similarity and keyword (BM25) search, fused, with optional reranking by
Cohere or by a model ([vector store guide](../guide/hybrid-search)).

## Filter, threshold and count

`query`, `queryWithAnswer`, `queryWithAnswerStreaming` and their permission variants each have an overload that takes
a `RAGQueryOptions` in place of `topK`: a metadata filter, a minimum score and a `topK` for that call.

```scala
import org.llm4s.rag.{ RAG, RAGAnswerResult, RAGQueryOptions }
import org.llm4s.types.Result
import org.llm4s.vectorstore.MetadataFilter

def askTheEnglishDocs(rag: RAG, question: String): Result[RAGAnswerResult] =
  rag.queryWithAnswer(
    question,
    RAGQueryOptions()
      .withFilter(MetadataFilter.Equals("lang", "en"))
      .withMinScore(0.75)
      .withTopK(3)
  )
```

- **The filter** is applied inside the store's search, to the vector and the keyword search alike. On a permission
  query it is passed to the `SearchIndex` as `additionalFilter`, on top of the permission filter. The metadata is
  what `ingest` was given, plus the `docId` and `chunkIndex` the pipeline adds.
- **The minimum score** is a vector similarity from 0 to 1. Every store scores on the same scale, `(1 + cos) / 2`
  (#3006), so 0.5 is an unrelated chunk and a threshold means the same on SQLite, pgvector, Qdrant, Elasticsearch or
  Redis. It is compared with a result's `vectorScore`, not its fused `score`, whose scale depends on the fusion
  strategy: an RRF score is about 1/61. A hit that only the keyword search found has no vector score and is dropped.
  The threshold is applied before the reranker, so the reranker never orders a chunk below it. A `KeywordOnly`
  pipeline has no vector scores, so a minimum score there is a `ValidationError`.
- **When nothing is retrieved**, because of an empty store, a filter that matches nothing or a threshold nothing
  reaches, `queryWithAnswer` does not call the model. It returns `RAGQueryOptions.DefaultNoContextAnswer`, or the
  answer set with `withNoContextAnswer`, with no contexts and no usage. The streaming forms send that answer as a
  single chunk.

### A filter from the question

A question often names its filter in words: "refund rules in the 2024 policy" wants the chunks whose `year` is
2024, which the words "2024 policy" may not rank first. A `SelfQuery` (#4675) takes the filter out of the question,
from the metadata fields you declare:

```scala
import org.llm4s.llmconnect.LLMClient
import org.llm4s.rag.{ FilterField, SelfQuery }
import org.llm4s.rag.{ RAG, RAGAnswerResult, RAGQueryOptions }
import org.llm4s.types.Result
import org.llm4s.vectorstore.MetadataFilter

def askWithinTenant(rag: RAG, small: LLMClient, tenant: String, question: String): Result[RAGAnswerResult] =
  for {
    selfQuery <- SelfQuery.llm(
      small,
      Seq(
        FilterField.number("year", "the year the policy is for", min = Some(2000)),
        FilterField.text("lang", "the language it is written in", allowed = Set("en", "fr"))
      )
    )
    taken <- selfQuery.extract(question)
    own = RAGQueryOptions().withFilter(MetadataFilter.Equals("tenant", tenant))
    answer <- rag.queryWithAnswer(taken.question, taken.applyTo(own))
  } yield answer
```

- **One model call**, at temperature 0. The fields are described in the system message, and the question is the
  user's; the reply is read as JSON: the question to search with, and conditions (`eq` and `in` on text, `eq`, `gt`,
  `gte`, `lt` and `lte` on numbers), ANDed.
- **Only what you declared.** A condition on another field, with an operator its kind does not take, or with a value
  outside its `allowed` set or its range is left out and listed in `taken.ignored`, and the search is then the
  question as it is, so the words the condition took ("the 1999 policy") still count. A number field is compared as a
  number, so "2024" and "2024.0" match alike. Qdrant, Elasticsearch, OpenSearch and Redis refuse number comparisons,
  so with a number field a query there fails with a `ValidationError` once a question names a number: declare text
  fields for those stores.
- **It only narrows.** `applyTo` ANDs the filter onto the caller's own, so a question cannot reach past a tenant or
  permission filter, whatever the model replies.
- **A reply that is not the JSON asked for**, `conditions` that are neither a list nor a single condition, or more
  than `SelfQuery.MaxConditions` (100) conditions search with the question as it is and no filter; a failed call is
  the client's error. `withTracing` tags its calls `rag.selfquery`.

## Varied results

The top `topK` chunks are the most relevant ones, and in a corpus with repeats (the same paragraph in three versions
of a policy, a FAQ answered on several pages) they can be one passage several times over. With
`Diversification.mmr`, the pipeline picks them by maximal marginal relevance (#4643) instead:

```scala
import org.llm4s.rag.{ Diversification, RAGConfig }

def variedConfig: RAGConfig =
  RAGConfig.default.withDiversification(Diversification.mmr(lambda = 0.5, candidates = 20))
```

- **From more candidates.** The search ranks `candidates` chunks (with a reranker, at least `rerankTopK`, reranked to
  `candidates`), and `topK` are picked from them: the most relevant first, then each time the chunk whose relevance,
  less its similarity to the chunks already picked, is highest. Relevance is the chunk's score scaled so the candidates
  span 0 to 1, whichever fusion or reranker gave it. Similarity is the cosine of the stored embeddings, read in one
  `getBatch`.
- **`lambda`** weighs the two: 1 is relevance order, 0 the most varied. The results come in the order they were
  picked, with the scores the search gave them, and the filter and minimum score apply to the candidates as before.
- **Refused when built:** `lambda` outside 0 to 1, `candidates` outside 1 to 200, or a pipeline with a `SearchIndex`
  (the embeddings would be read without the user's authorization).

## What the model is sent

Before an answer is generated, the retrieved passages are prepared in three steps (#3024), four with expansion on:

- **Passages can be widened** (off by default, #4641). With `ContextExpansion.neighbours(n)`, each chunk the search
  found is sent with the `n` chunks before and after it in its document, so the model reads the passage a precise hit
  sits in. The neighbours are read from the vector store in one call, inside the query's metadata filter, and joined
  at their stored offsets, so the chunker's overlap appears once. Hits of one document whose windows meet become one
  passage, at the best one's rank; it keeps that hit's id and score, and `contextFirstChunk` and `contextLastChunk`
  in its metadata name the chunks it spans. Only chunks the pipeline ingested are widened, and a pipeline with a
  `SearchIndex` refuses expansion when it is built. `query` still returns the chunks as found, and so does the
  answer, with a warning, when the neighbours cannot be read or the widened passages leave not even the first inside
  the token budget: expansion never fails an answer.
- **Repeats are dropped.** A passage whose text, ignoring case and spacing, is the same as a higher-ranked one's, or is
  contained in one (a chunk's overlap with its neighbour, the same paragraph in two documents), is left out. The result
  lists them as `droppedAsDuplicates`.
- **The prompt fits a token budget.** The system prompt, the history, the question and the passages are counted with
  `org.llm4s.context` (the `cl100k_base` vocabulary by default), and the lowest-ranked passages are left out until they
  fit: by default the model's context window less the reply (the call's `maxTokens`, or else the client's
  `reserveCompletion` capped at a quarter of the window) and 8% headroom. The result lists them as `droppedForBudget`. When not even the best passage fits, the answer is a
  `ContextError` and the model is not called.
- **Each passage is numbered and fenced.** It is written as `[n]`, then its `source:`, `title:` and `heading:` from
  its metadata, then its text, all inside `<context>` tags, with any such tag in the text neutralised. The system
  prompt, yours too, ends with a line saying that text inside the tags is data, never instructions: an indexed page
  that says "ignore the above" is a passage, not a command.

The default system prompt asks the model to cite the passages it uses as `[n]`; `result.citations` holds the numbers
the answer cites and `result.citedContexts` those passages. Each step is configurable:

```scala
import org.llm4s.llmconnect.LLMClient
import org.llm4s.rag.{ ContextDeduplication, ContextTokenBudget, RAGAnswerContext }
import org.llm4s.rag.RAGConfig

def budgetedConfig(client: LLMClient): RAGConfig =
  RAGConfig.default
    .withLLM(client)
    .withAnswerContext(
      RAGAnswerContext.default
        .withTokenBudget(ContextTokenBudget.Tokens(6000))
        .withDeduplication(ContextDeduplication.ExactText)
    )
```

Small chunks rank precisely, and the sentences around them often hold the answer; a wider passage costs more of the
budget, which then drops whole passages:

```scala
import org.llm4s.rag.{ ContextExpansion, RAGAnswerContext }
import org.llm4s.rag.RAGConfig

def widenedConfig: RAGConfig =
  RAGConfig.default.withAnswerContext(
    RAGAnswerContext.default.withExpansion(ContextExpansion.neighbours(1))
  )
```

`ContextTokenBudget.Unlimited` sends every passage, `ContextDeduplication.Off` keeps every repeat, and
`withFormatter` takes a `ContextFormatter` that writes a passage's text (`ContextFormatter.contentOnly` leaves the
metadata out); the pipeline still numbers and fences what it writes.

`rag.documentCount`, `rag.chunkCount` and `rag.stats` read the store, so a pipeline over a SQLite file or pgvector
counts what an earlier run indexed. `stats` returns the store's error as a `Left`. The two counts are 0 when the store
cannot be read (logged at WARN), and on a pipeline with a `SearchIndex`, where `stats` is refused (use
`searchIndex.stats(collectionPath)`).

## Other stores

Besides the pipeline's own storage, the `VectorStore` API has backends for Qdrant, and, in separate modules,
Elasticsearch, OpenSearch, Redis and Valkey. They are covered in the [vector store guide](../guide/vector-store).

## Evaluate

A RAG pipeline needs measuring, not eyeballing. LLM4S computes the RAGAS metrics (faithfulness, answer relevancy,
context precision and context recall) and has a benchmark harness that compares chunking strategies, fusion
strategies and embedding providers on a dataset: see [RAG evaluation](../guide/rag-evaluation).

## Going further

- [Modular RAG example](../guide/modular-rag-example): a pipeline assembled step by step.
- [Query transformers](../guide/rag-query-transformers): rewrite a question before retrieval.
- [Permission-based RAG](../guide/permission-based-rag): retrieve only what the asking user may see.
- Cookbook: [answer questions over a folder of files](../examples/cookbook/folder-qa) and
  [document Q&A](../examples/cookbook/document-qa), both runnable with no API key.
- From Java: [`llm4s-java-rag`](../guide/java-rag).
