---
layout: page
title: Citations and grounding sources
description: "How LLM4S returns the sources behind a web-searching model's answer as Completion.citations, and what each provider reports."
search_title: "Citations and grounding sources in LLM4S"
parent: Providers
grand_parent: Reference
nav_order: 21
type: reference
module: llm4s-core
---

# Citations and grounding sources
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

A model that searches the web by itself reports the sources behind its answer. llm4s returns them on
`Completion.citations`, a `Seq[Citation]` that is empty for every completion that has none:

```scala
import org.llm4s.llmconnect.model.Completion

def sources(completion: Completion): Seq[String] =
  completion.citations.map(c => s"${c.title.getOrElse(c.url)} <${c.url}>")
```

A `Citation` has a `url`, always, and these fields, each `None` when the provider did not send it:

| Field | Meaning |
|---|---|
| `title` | the source's title |
| `citedText` | a passage of the source that came with the citation (OpenRouter's `content`); it describes the source, not the answer |
| `startIndex`, `endIndex` | where the inline citation sits, as the provider reports it: positions in `Completion.content`. OpenAI documents them as the first and last character "of the URL citation in the message"; no provider documents them as the span of prose the source supports |

Take the two indices as the location of the citation, not of the supported claim, and check the
provider's convention before cutting `content` with them (whether `end_index` is inclusive is the
provider's call). `hasSpan` says whether both are present.

| Provider | Citations |
|---|---|
| OpenAI (search models for Chat Completions), Azure, Requesty | Read from the message's `url_citation` annotations (`url`, `title`, `start_index`, `end_index`). Search models (`gpt-5-search-api`; the `*-search-preview` models were retired on 2026-07-23) return them with no request option; Azure and Requesty return them only if the deployment does. |
| OpenRouter (`:online` models, or the web plugin) | The same annotations, plus `content` as `citedText`. |
| DeepSeek, Z.ai, Mistral, Cohere, a generic `openai-compatible` endpoint | Read if the reply carries standard `url_citation` annotations; none of them is documented to. |
| Gemini, Vertex AI | With `googleSearch = true` in the section (see [Google Search grounding](gemini#google-search-grounding)): one citation per source in the candidate's `groundingMetadata.groundingChunks` - `url` and `title`, and for a Vertex AI Search / RAG source (`retrievedContext`) its text as `citedText`. No indices: Gemini's `groundingSupports` are UTF-8 byte offsets of the supported text, not where a citation sits. Without the setting, empty. Read from `complete` and from a stream. |
| Anthropic | With `webSearch = true` in the section (see [Web search](anthropic#web-search)): one citation per source a text block cites - for a `web_search_result_location` its `url`, `title` and `cited_text`, for a `search_result_location` its `source` as `url`. Document citations (`char_location`, `page_location`, `content_block_location`) name a document, not a URL, and are skipped. No indices: Anthropic attaches a citation to a text block, not to a position in it. Read from `complete` and from a stream (`citations_delta`). |
| Perplexity | The `url_citation` annotations on the answer, then each `web_search` result (`url`, `title`, the `snippet` as `citedText`) not already cited; see [Perplexity](perplexity). Read from `complete` and from a stream. |
| Ollama, Bedrock, watsonx | Empty. |

Things to know:

- **Streaming.** For OpenAI and OpenRouter, a completion assembled from streamed chunks has no citations:
  neither documents where a stream carries them, so streamed chunks are not read. Gemini and Vertex AI send
  `groundingMetadata` in a streamed chunk (usually the last), and the streamed completion carries it. Anthropic
  streams each citation as a `citations_delta`, and the streamed completion carries them. (A model that does not
  stream natively is answered with one ordinary call, and that completion keeps its citations.)
- **A citation never fails a reply.** One without a `url` is dropped, a field of the wrong type is read as
  absent, and the answer is returned either way. The OpenAI client treats an `annotations` list the SDK
  cannot parse at all as no citations; the OpenAI-compatible client keeps the entries it can read.
- The shapes come from the OpenAI Java SDK's `url_citation` types and OpenRouter's documentation. No live
  provider was called while writing this.
