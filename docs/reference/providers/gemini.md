---
layout: page
title: Google Gemini
description: "Configure the Google Gemini API provider in LLM4S: API key, named section, models, costs, thinking levels and Google Search grounding."
search_title: "Google Gemini provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 3
type: reference
module: llm4s-gemini
---

# Google Gemini
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

1. TOC
{:toc}

Gemini (and Vertex AI) support is the `llm4s-gemini` artifact, next to `llm4s-core`; adding it
registers both providers:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-gemini" % llm4sVersion
```

See the [installation guide](../../getting-started/installation#for-gemini-and-vertex-ai).

## Setup

1. **Get an API key** from [aistudio.google.com/apikey](https://aistudio.google.com/apikey)
   - Free tier available (60 requests per minute)
2. **Add a named section** to `application.conf` and select it as the default (below).
3. **Export the key** - `llm4s-gemini` binds `GOOGLE_API_KEY` and `GEMINI_API_KEY` to
   `llm4s.credentials.gemini.apiKey`, preferring `GOOGLE_API_KEY` when both are set, as Google's
   SDKs do. A `provider = "google"` section uses the same key.

```bash
export GEMINI_API_KEY=your-api-key
```

## Configuration

In `application.conf`:

```hocon
llm4s {
  defaultProvider = "gemini-main"
  providers {
    gemini-main {
      provider = "gemini"            # "google" is accepted as an alias
      model    = "gemini-3.8-flash"
      # apiKey = ${?GEMINI_TEAM_API_KEY}   # optional; default: GOOGLE_API_KEY or GEMINI_API_KEY
      # baseUrl = "..."              # optional; default https://generativelanguage.googleapis.com/v1beta
    }
  }
}
```

## Available Models

Gemini models such as `gemini-3.8-flash`, `gemini-3.5-flash-lite` and the Gemini 4 models (`gemini-4-hydrogen`); see
[Google's model list](https://ai.google.dev/gemini-api/docs/models).

## Costs

Google offers a free tier with rate limits, and paid usage per token; see
[Gemini API pricing](https://ai.google.dev/gemini-api/docs/pricing).

## Thinking

`CompletionOptions.thinking` and `reasoning` go in `generationConfig.thinkingConfig`, for `gemini` and `vertexai`
alike, by model generation ([Cost controls](../../guide/cost-controls#thinking-and-reasoning-effort)):

| Model | `thinking` | `reasoning` |
|---|---|---|
| Gemini 2.5 Pro | `thinkingBudget`: `Off` → 128 (it cannot turn thinking off; reported), `Adaptive` → -1, `Budget(n)` fitted to 128-32,768 | dropped: no level |
| Gemini 2.5 Flash, Flash-Lite | `thinkingBudget`: `Off` → 0, `Adaptive` → -1, `Budget(n)` fitted to 1-24,576 (Flash-Lite 512-24,576) | dropped: no level |
| Gemini 3 and later | `Off` → the lowest `thinkingLevel` (reported), `Adaptive` not needed, `Budget` dropped | `thinkingLevel`, from the levels the model accepts in Google's tables (`gemini-3-pro` only `LOW` and `HIGH`, `MINIMAL` on most Flash models, `XHIGH` on Gemini 4 Hydrogen and Neon; a model not listed gets `LOW` and `HIGH`); another level is sent as the nearest (reported) |
| Gemini 2.0 and earlier, image, audio and speech models | dropped | dropped |

A request never carries both `thinkingBudget` and `thinkingLevel`, which Gemini rejects. Whatever was not sent as
asked is on `Completion.adjustments`.

`presencePenalty` and `frequencyPenalty` are not sent, by `gemini` or `vertexai`: which Gemini models accept them is
not in the model registry. Each one you set is reported `Dropped` on `Completion.adjustments`.

---

## Google Search grounding

Set `googleSearch = true` in a `gemini` or `vertexai` section and every request carries Gemini's Google
Search tool (`google_search`; `googleSearch` on Vertex AI). The model then decides per request whether to
search, and the sources behind a grounded answer arrive on `Completion.citations` (see
[Citations and grounding sources](citations)):

```hocon
llm4s.providers.gemini-search {
  provider     = "gemini"
  model        = "gemini-3.8-flash"
  googleSearch = true
}
```

It is off by default. Google bills grounded requests separately, and the citation URLs it returns are
`vertexaisearch.cloud.google.com` redirects, not the pages themselves. The tool is sent beside any function
declarations; a model that does not support search together with function calling rejects that request.

---

## Vertex AI Embeddings

`llm4s-gemini` also registers the Vertex AI text embeddings provider under `vertexai` (alias `vertex`).
It uses the same OAuth2 / Application Default Credentials flow as the Vertex AI chat provider — no
`GOOGLE_API_KEY` or `GEMINI_API_KEY` is bound or read for it.

```hocon
llm4s.embeddings {
  model = "vertexai/gemini-embedding-001"   # or "vertex/text-embedding-005"
  vertexai {
    project              = ${?VERTEXAI_PROJECT}
    location             = "us-central1"    # optional; default us-central1 ("global" supported)
    # outputDimensionality = 768            # optional positive integer
    # apiKey             = ${?GOOGLE_APPLICATION_CREDENTIALS}  # optional credential JSON file path
    # baseUrl            = "https://..."    # optional; must be https (plain http for loopback only)
  }
}
```

| Key | Required | Meaning |
|-----|----------|---------|
| `project` | yes | GCP project ID owning your Vertex AI resources |
| `location` | no | GCP region (`us-central1` by default; `global` uses `https://aiplatform.googleapis.com/v1`) |
| `outputDimensionality` | no | Positive integer sent as `parameters.outputDimensionality` |
| `apiKey` | no | Path to a service-account or `authorized_user` credential JSON file (not an API key) |
| `baseUrl` | no | Endpoint override before `/projects/...` (must be `https`, or `http` to loopback only) |

- **A size of your own.** `ModelDimensionRegistry` and `Llm4sConfig.textEmbeddingModel()` answer the model's own size
  (3072 for `gemini-embedding-001`, 768 for `text-embedding-005` and `text-multilingual-embedding-002`), whatever
  `outputDimensionality` says. When you set `outputDimensionality`, give your vector store the same number, and `RAG`
  too, with `RAGConfig.withEmbeddingDimensions`.

Requests hit `POST <baseUrl>/projects/<project>/locations/<location>/publishers/google/models/<model>:predict`.
`EmbeddingRequest.purpose` maps `Document` to `RETRIEVAL_DOCUMENT` and `Query` to `RETRIEVAL_QUERY`;
to fix any of the eight Vertex AI task types (`RETRIEVAL_DOCUMENT`, `RETRIEVAL_QUERY`, `SEMANTIC_SIMILARITY`,
`CLASSIFICATION`, `CLUSTERING`, `QUESTION_ANSWERING`, `FACT_VERIFICATION`, `CODE_RETRIEVAL_QUERY`), pass a
`VertexAITaskType` to `VertexAIEmbeddingProvider.fromConfig(config, taskType)`.

`gemini-embedding-*` models (including the default `gemini-embedding-001`, 3072 dims, and `gemini-embedding-2`,
whose batch limit Google does not specify) are sent 1 input text per request; multi-instance models such as
`text-embedding-005` (768 dims) and `text-multilingual-embedding-002` (768 dims) batch up to 250 texts per request.
Every request is also capped at Vertex AI's 20,000 input token limit: because llm4s has no Vertex tokenizer, the
provider starts a new request before the batch's UTF-8 byte length (a conservative upper bound for token count)
exceeds 20,000. Google silently truncates any individual input over 2,048 tokens and reports `statistics.truncated`;
this provider logs a warning (without the text) when it is `true`. Token usage is summed from
`predictions[].embeddings.statistics.token_count` and left `None` if any prediction omits it. See
[Google Vertex AI](vertexai#embeddings) for authentication details.
