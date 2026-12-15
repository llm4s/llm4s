---
layout: page
title: DeepSeek
description: "Configure the DeepSeek provider in LLM4S: API key, named section, models, reasoning content and costs, from llm4s-openai-compatible."
search_title: "DeepSeek provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 8
type: reference
module: llm4s-openai-compatible
---

# DeepSeek
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

1. TOC
{:toc}

DeepSeek ships in `llm4s-openai-compatible`, with Z.ai,
OpenRouter and the generic [OpenAI-compatible](openai-compatible) provider; adding it
registers them:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-openai-compatible" % llm4sVersion
```

See the
[installation guide](../../getting-started/installation#for-deepseek-zai-openrouter-mistral-cohere-and-any-openai-compatible-endpoint).

## Setup

1. **Get API key** from [platform.deepseek.com](https://platform.deepseek.com/api_keys)
2. **Export the key** - `llm4s-openai-compatible` binds it to `llm4s.credentials.deepseek.apiKey`:

```bash
export DEEPSEEK_API_KEY=sk-...
```

## Configuration

In `application.conf`:

```hocon
llm4s {
  defaultProvider = "deepseek-main"
  providers {
    deepseek-main {
      provider = "deepseek"
      model = "deepseek-chat"
      # apiKey defaults to DEEPSEEK_API_KEY
      # baseUrl defaults to https://api.deepseek.com
    }
  }
}
```

## Available Models

- **Chat:** `deepseek-chat` (best for general use)
- **Reasoning:** `deepseek-reasoner` (extended thinking). Its chain of thought
  (`reasoning_content`) is returned on the message as `AssistantMessage.thinking` (and so
  `Completion.thinking`), streamed as thinking deltas, and sent back as `reasoning_content` in later
  requests, which DeepSeek's thinking mode requires once tools are involved
  (see [Thinking in conversation history](thinking-history)).

## Costs

See [DeepSeek's pricing](https://api-docs.deepseek.com/quick_start/pricing).
