---
layout: page
title: Perplexity
description: "Configure the Perplexity provider in LLM4S: the Agent API, web-search answers with citations, models from Perplexity and other vendors."
search_title: "Perplexity provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 14
type: reference
module: llm4s-perplexity
---

# Perplexity
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

> **Beta, never run against the live service** ([1.0 scope](../../reference/v1-scope)). The request and reply shapes
> are those of Perplexity's Agent API reference (read 2026-11-05) and are pinned by the module's unit tests, which
> need no account; the `@Cloud` suite named at the end of this page has not been run. The module's API is
> `@Experimental`.

`llm4s-perplexity` calls Perplexity's [Agent API](https://docs.perplexity.ai/docs/agent-api/quickstart)
(`POST https://api.perplexity.ai/v1/agent`), which replaced Sonar Chat Completions: Perplexity
[ended Sonar's support](https://docs.perplexity.ai/docs/agent-api/migrate-from-sonar/overview) on 27 September
2026. The Agent API speaks the OpenAI Responses format, so it has its own client rather than the generic
`openai-compatible` one. Adding the dependency registers the `perplexity` provider.

```scala
libraryDependencies += "org.llm4s" %% "llm4s-perplexity" % llm4sVersion
```

```hocon
llm4s.providers.perplexity-main {
  provider = "perplexity"
  model    = "perplexity/sonar"     # any Agent API model: perplexity/sonar, openai/gpt-5.6-sol, anthropic/claude-sonnet-5-5, ...
  # apiKey defaults to PERPLEXITY_API_KEY (llm4s.credentials.perplexity.apiKey)
  # webSearch = false               # default true
}
```

| Key | Required | Meaning |
|-----|----------|---------|
| `model` | yes | An Agent API model id, `provider/model` ([the list](https://docs.perplexity.ai/docs/agent-api/models)) |
| `apiKey` | no | Default `PERPLEXITY_API_KEY` |
| `baseUrl` | no | Default `https://api.perplexity.ai`; requests go to `<baseUrl>/v1/agent` |
| `webSearch` | no | Offer the model Perplexity's `web_search` tool on every request; default `true`. Each search is billed |
| `contextWindow` | no | The model's window in tokens; default the model registry's entry for the model's vendor, else 128000 |
| `reserveCompletion` | no | Tokens held back for the reply; default 4096 |

- **Citations.** `Completion.citations` holds the `url_citation` annotations on the answer, then each web
  search result (its URL, title and snippet as `citedText`). The answer's `[web:N]` markers point at those
  results. Both `complete` and a stream carry them.
- **Usage and cost.** Cached and reasoning tokens are read from the usage details, and the cost Perplexity
  reports for the request (`usage.cost.total_cost`, USD, searches included) is `Completion.estimatedCost`.
- **Tools.** Your tools are sent as `function` tools beside `web_search`, and a reply's `function_call` items
  become `ToolCall`s. A call's `thought_signature`, which some models attach, is kept and sent back with it.
- **Request mapping.** System messages become `instructions`. `ReasoningEffort` is sent as `reasoning.effort`
  (`None` as `minimal`). A `ResponseFormat.JsonSchema` is sent as `response_format`; plain
  `ResponseFormat.Json` is refused, since the Agent API takes only a schema. An `anthropic/` model with no
  `maxTokens` is sent `reserveCompletion` as `max_output_tokens`, which the Agent API requires for those models.
  Penalties have no counterpart: they are not sent, and are reported `Dropped` on `Completion.adjustments`. Only
  text content is sent.
- **Not supported yet:** effort levels (`effort`), profiles, model fallback chains, the other built-in tools
  (`fetch_url`, `finance_search`, ...), background runs and `previous_response_id`.
- No live call was made while writing this module. The `@Cloud` suite `PerplexitySmokeSpec` runs it against
  the service with `PERPLEXITY_API_KEY`.
