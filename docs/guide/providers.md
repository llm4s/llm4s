---
layout: page
title: Providers
description: "Which LLM providers LLM4S supports, including OpenAI, Anthropic, Azure, Gemini and Ollama, how to select one and configure its API key and models."
search_title: "LLM providers for Scala: OpenAI, Anthropic, Gemini, Ollama"
parent: Core
nav_order: 102
grand_parent: User Guide
cites_closed_issues: [1133]
---

# Providers Guide
{: .no_toc }

LLM4S supports multiple LLM providers out of the box. Choose your provider, configure it, and start building.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

## Supported Providers

LLM4S supports these LLM providers, plus any endpoint that speaks the OpenAI chat-completions API. What each one
supports with LLM4S - chat, streaming, tool calling, embeddings, API key or workload identity, live smoke suites - is in
the [compatibility matrix](../reference/compatibility-matrix), generated from the provider modules' code and checked in
CI, so this table does not repeat it. Each provider's setup, configuration, models, reasoning, streaming, costs and
limits are on its own reference page:

| Provider | `provider` id | Type | Models | Setup |
|----------|---------------|------|--------|-------|
| [**OpenAI**](../reference/providers/openai) | `openai` | Cloud | GPT and o-series models | Medium |
| [**Anthropic**](../reference/providers/anthropic) | `anthropic` | Cloud | Claude models | Medium |
| [**Google Gemini**](../reference/providers/gemini) | `gemini` | Cloud | Gemini models, with a free tier | Medium |
| [**Google Vertex AI**](../reference/providers/vertexai) | `vertexai` | Cloud Enterprise | Gemini models in your own GCP project | Medium |
| [**Azure OpenAI**](../reference/providers/azure) | `azure` | Cloud Enterprise | OpenAI models in your Azure deployment | Hard |
| [**DeepSeek**](../reference/providers/deepseek) | `deepseek` | Cloud | DeepSeek models | Easy |
| [**OpenRouter**](../reference/providers/openrouter) | `openrouter` | Cloud gateway | Many vendors' models behind one key | Easy |
| [**Z.ai**](../reference/providers/zai) | `zai` | Cloud | GLM models | Easy |
| [**OpenAI-compatible**](../reference/providers/openai-compatible) | `openai-compatible` | Cloud or local | Groq, Together, Fireworks, NVIDIA NIM, OrcaRouter, UberLLM; vLLM, LM Studio, llama.cpp - config only | Easy |
| [**Mistral**](../reference/providers/mistral) | `mistral` | Cloud | Mistral and Magistral models | Easy |
| [**Cohere**](../reference/providers/cohere) | `cohere` | Cloud | Command models | Easy |
| [**xAI**](../reference/providers/xai) | `xai` | Cloud | Grok models | Easy |
| [**Ollama**](../reference/providers/ollama) | `ollama` | Local | Open models on your machine, no API key | Easy |
| [**Jlama**](../reference/providers/jlama) | `jlama` | In-process | A small open model run inside your JVM: no API key, no server (`llm4s-jlama`, Experimental) | Easy |
| [**IBM watsonx.ai**](../reference/providers/watsonx) | `watsonx` | Cloud Enterprise | Granite, Llama and Mistral models under IBM governance | Medium |
| [**Perplexity**](../reference/providers/perplexity) | `perplexity` | Cloud | Agent API: web-search answers with citations, from Perplexity's and other vendors' models (`llm4s-perplexity`) | Easy |
| [**Amazon Bedrock**](../reference/providers/bedrock) | `bedrock` | Cloud Enterprise | Models on AWS, through the Converse API (`llm4s-bedrock`) | Medium |
| **Requesty** | `requesty` | Cloud gateway | Many vendors' models behind one key; shares the [OpenAI](../reference/providers/openai) client | Easy |

Two pages cover every provider at once: [Thinking in conversation history](../reference/providers/thinking-history)
and [Citations and grounding sources](../reference/providers/citations).

Missing a vendor? See [Writing a Provider](writing-a-provider) to publish your own provider module.

## Choosing a provider

What each provider supports with LLM4S - chat, streaming, tool calling, vision, embeddings, workload identity - is in
the [compatibility matrix](../reference/compatibility-matrix), generated from the provider modules' code. Some
starting points:

- **No key, nothing leaves the machine** → [Ollama](#ollama-local-models), or [Jlama](#jlama-in-process) inside the JVM
- **A free tier to start with** → [Gemini](#google-gemini)
- **Your cloud account's governance and billing** → [Azure OpenAI](#azure-openai), [Vertex AI](#google-vertex-ai),
  [Bedrock](#amazon-bedrock) or [watsonx.ai](#ibm-watsonxai)
- **Many vendors' models behind one key** → [OpenRouter](#openrouter-and-zai) or Requesty
- **Web-search answers with citations** → [Perplexity](#perplexity)
- **Groq, Together, Fireworks, NVIDIA NIM, or a local vLLM, LM Studio or llama.cpp server** → the generic
  [OpenAI-compatible](#openai-compatible-endpoints) provider

## Provider Selection

### How It Works

Each provider you use is a **named section** under `llm4s.providers` in your own
`application.conf`. `llm4s.defaultProvider` names the default section, which
`Llm4sConfig.defaultProvider()` loads; `Llm4sConfig.provider(ProviderName("<name>"))` loads any section by name.
A section's API key comes from its own `apiKey` when it sets one, and otherwise from its
vendor's shared key, `llm4s.credentials.<provider>.apiKey`, which each provider module binds to
the vendor's conventional variable (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, ...). So with the
variable exported, a section needs only `provider` and `model`. The library reads no `LLM_MODEL`.
See [API keys](../getting-started/configuration#api-keys) for the full table and for a
second account.

```hocon
# src/main/resources/application.conf
llm4s {
  defaultProvider = "openai-main"          # the default: the name of a section below
  providers {
    openai-main {                     # key from OPENAI_API_KEY
      provider = "openai"
      model    = "gpt-5.6-luna"
    }

    claude {                          # key from ANTHROPIC_API_KEY
      provider = "anthropic"
      model    = "claude-sonnet-5-5"
    }
  }
}
```

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.types.ProviderModelTypes.ProviderName

val default = Llm4sConfig.defaultProvider()   // openai-main
val claude  = Llm4sConfig.provider(ProviderName("claude"))  // any section, by name
```

Only the section being loaded is validated, so a section with no key available - or whose
provider module is not on the classpath - fails only when it is loaded: with the file above and
just `OPENAI_API_KEY` set, `defaultProvider()` succeeds and `provider("claude")` fails with an
error naming `ANTHROPIC_API_KEY` and `claude`'s `apiKey`. See
[Named provider sections](../getting-started/configuration#named-provider-sections) and
[Switching providers](../getting-started/configuration#switching-providers) for the full story.

### Available Models

A section's `model` is the vendor's own model id, passed through as it is. Which ids each vendor serves changes
faster than this guide, so follow the vendor's model list (linked from each provider's page). The
[model registry](../reference/model-metadata) - the LiteLLM metadata bundled with `llm4s-core` - gives the context
window, prices and capabilities of the models it knows.

### Base URLs

A base URL is the `baseUrl` key of the named section (`endpoint` for Azure OpenAI). No `<PROVIDER>_BASE_URL`
variable is read by itself; bind one if you want the environment to override the URL - for a reverse proxy, a VPC
endpoint or a gateway:

```hocon
openai-main { provider = "openai", model = "gpt-5.6-terra", baseUrl = "https://proxy.example.com/openai" }
openai-main.baseUrl = ${?OPENAI_BASE_URL}   # optional: overrides the line above when set
```

In HOCON the later line wins, and `${?VAR}` with the variable unset leaves the earlier value in place. Each
provider's page gives its default; `openai-compatible` has none, Azure OpenAI takes its resource's `endpoint`,
Vertex AI an endpoint for its `location` and Bedrock one for its `region`; Jlama runs in the JVM and has no URL.

## Provider-specific keys

Every named section shares the built-in fields - `provider`, `model`, `baseUrl`, `apiKey` and
`headers` - and a provider may declare keys of its own. `headers` are sent by the
openai-compatible providers, Anthropic and Perplexity; the other providers, Gemini and Vertex AI
among them, ignore the key. Each provider's page lists its own keys:

| Provider | Its own keys |
|---|---|
| OpenAI, Requesty, OpenRouter | `organization`; OpenAI also `api`, `reasoningSummary`, `keepReasoning` ([which API a section uses](../reference/providers/openai#which-api-a-section-uses)) |
| Azure OpenAI | `endpoint` (required), `apiVersion`, `authentication`, `clientId` |
| Vertex AI | `project` (required), `location` |
| Generic `openai-compatible` | `contextWindow`, `reserveCompletion`, `registryProvider`, `streamUsage` |
| Perplexity | `webSearch`, `contextWindow`, `reserveCompletion` |
| IBM watsonx.ai | `projectId` or `spaceId` (one required), `apiVersion`, `iamUrl` |
| Amazon Bedrock | `region` (required), `profile`, `accessKeyId`, `secretAccessKey`, `sessionToken` |
| Jlama | `modelDir`, `threads` |

A required one that is missing fails the config with its name, the section and what it means; a
key that is neither built-in nor declared by the section's provider is ignored with a warning
naming it, so a misspelt key - or `organization` in an Anthropic section - shows up in the log
rather than silently doing nothing. `organization`, `endpoint`, `apiVersion`, `contextWindow` and
`reserveCompletion` were built-in fields that every section carried until
[#1133](https://github.com/llm4s/llm4s/issues/1133); the HOCON for the providers that use them is
unchanged.

## OpenAI

GPT and o-series models, with the Azure OpenAI and Requesty providers sharing the client (`llm4s-openai`). Which API a section uses, reasoning models and their summaries, streamed usage and costs: [OpenAI](../reference/providers/openai).

## Anthropic

Claude models (`llm4s-anthropic`): sampling, thinking, output length, prompt caching and web search are on the [Anthropic](../reference/providers/anthropic) page.

## Google Gemini

Gemini models through the Gemini API, with a free tier (`llm4s-gemini`): thinking and Google Search grounding are on the [Google Gemini](../reference/providers/gemini) page.

## Google Vertex AI

The same Gemini models from your own GCP project, with OAuth2 and Application Default Credentials (`llm4s-gemini`): [Google Vertex AI](../reference/providers/vertexai).

## IBM watsonx.ai

Granite, Llama and Mistral models under IBM governance (`llm4s-watsonx`, Beta): [IBM watsonx.ai](../reference/providers/watsonx).

## Perplexity

The Agent API: web-search answers with citations (`llm4s-perplexity`, Beta): [Perplexity](../reference/providers/perplexity).

## Amazon Bedrock

Models on AWS through the Converse API, with the AWS credentials chain and IAM roles (`llm4s-bedrock`, Beta): [Amazon Bedrock](../reference/providers/bedrock).

## Azure OpenAI

OpenAI models in your Azure deployment, with an API key or Microsoft Entra ID (`llm4s-openai`, and `llm4s-azure-identity` for Entra ID): [Azure OpenAI](../reference/providers/azure).

## DeepSeek

DeepSeek models and their reasoning content (`llm4s-openai-compatible`): [DeepSeek](../reference/providers/deepseek).

## OpenRouter and Z.ai

Both ship in `llm4s-openai-compatible`: [OpenRouter](../reference/providers/openrouter), many vendors' models behind one key, and [Z.ai](../reference/providers/zai), GLM models.

## OpenAI-compatible endpoints

Any server that speaks the OpenAI `/chat/completions` API - Groq, Together, Fireworks, xAI or NVIDIA NIM, vLLM, LM Studio, llama.cpp, or an internal gateway - works with `provider = "openai-compatible"` and configuration alone. The recipes, the context window, config policy and troubleshooting are on [OpenAI-compatible endpoints](../reference/providers/openai-compatible).

## Mistral

Mistral and Magistral models (`llm4s-openai-compatible`): [Mistral](../reference/providers/mistral).

## Cohere

Command models through Cohere's OpenAI-compatibility API (`llm4s-openai-compatible`): [Cohere](../reference/providers/cohere).

## xAI (Grok)

Grok models (`llm4s-openai-compatible`): [xAI (Grok)](../reference/providers/xai).

## Ollama (Local Models)

Open models on your machine, no API key; chat and embeddings (`llm4s-ollama`): [Ollama](../reference/providers/ollama).

## Jlama (in-process)

A small open model run inside your JVM, with no key and no server (`llm4s-jlama`, Experimental): [Jlama](../reference/providers/jlama).

## Thinking in conversation history

A model's reasoning is returned on the message it produced and sent back where its provider takes it; signed thinking is kept only while the conversation before it is unchanged. Per provider, and what remains: [Thinking in conversation history](../reference/providers/thinking-history).

## Citations and grounding sources

A model that searches the web reports its sources on `Completion.citations`; what each provider returns is on [Citations and grounding sources](../reference/providers/citations).

## Enterprise authentication

Where long-lived API keys are forbidden, each of the three clouds authenticates with the platform's own identity -
a managed identity, a workload identity or an IAM role - with no key in `application.conf`.

| Cloud | Provider | How it authenticates without a key |
|---|---|---|
| Microsoft Azure | `azure` (`llm4s-openai` + `llm4s-azure-identity`) | `authentication = "entra-id"`: Microsoft Entra ID tokens from `DefaultAzureCredential` ([details](../reference/providers/azure#azure-openai-with-microsoft-entra-id)) |
| AWS | `bedrock` (`llm4s-bedrock`) | The AWS default credentials chain: environment, `~/.aws` profile, an instance, task or IRSA role ([details](../reference/providers/bedrock#aws-bedrock-with-iam-roles)) |
| Google Cloud | `vertexai` (`llm4s-gemini`) | Application Default Credentials: `GOOGLE_APPLICATION_CREDENTIALS`, gcloud's login, the metadata server ([details](../reference/providers/vertexai#vertex-ai-with-application-default-credentials)) |

## API Key Management

**Never commit API keys.** Keep them in environment variables - the vendor's own variable is enough, since each
provider module binds it to the vendor's shared key - in a git-ignored `.env` file, or in your CI's secrets, and rotate
them on the provider's dashboard. For a second account, or in production where each section should say which account
it bills, bind the section's own key: `apiKey = ${?OPENAI_BATCH_API_KEY}`. The config-policy `prod` preset flags
sections without one. llm4s logs at INFO which path each key came from, never the value.

**Good:**

```scala
import org.llm4s.config.Llm4sConfig

// Keys come from the vendor's variable or the section's own ${?VAR} binding - never hardcoded
val providerConfig = Llm4sConfig.defaultProvider()
```

**Bad:**

```scala
// ❌ Never do this!
val key = "sk-proj-abc123..."  // Hardcoded
sys.env.get("OPENAI_API_KEY")  // Outside config boundary
```

## Multiple Providers in One App

Configure one named section per provider, then load the default or any section by name:

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.ProviderModelTypes.ProviderName

// conversation: the Conversation to send
for {
  registry <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  primaryConfig  <- Llm4sConfig.defaultProvider()      // llm4s.defaultProvider
  fallbackConfig <- Llm4sConfig.provider(ProviderName("claude"))     // llm4s.providers.claude
  primary  <- LLMConnect.getClient(primaryConfig)
  fallback <- LLMConnect.getClient(fallbackConfig)
} yield primary.complete(conversation).orElse(fallback.complete(conversation))
```

Each section is validated when it is loaded, so here both must have a key available;
a problem in either surfaces as the `Left` of this `for`. This enables fallback logic, A/B testing of provider
outputs, and cost optimisation. See [Switching providers](../getting-started/configuration#switching-providers).

## Troubleshooting

- **"Invalid API Key".** Check that the vendor's variable is set (`echo $OPENAI_API_KEY`) and that the section sets no
  `apiKey` of its own, which would win over it: the INFO log line `llm4s.providers.<name>: API key from <path>` says
  which was used. Check the key's prefix too: `sk-proj-` or `sk-` for OpenAI, `sk-ant-` for Anthropic.
- **"Connection refused"** from a local provider: check that Ollama is running (`curl http://localhost:11434/api/tags`)
  and start it with `ollama serve`.
- **"Model not found".** Check the `model` key of the section you selected, and that its `provider` is the one
  serving that model (`model = "gpt-5.6-terra"` under `provider = "openai"`; no `openai/` prefix), against the
  vendor's model list linked from its page.
- **"Rate limit exceeded".** Wait before retrying and batch requests ([reliability](reliability)), move off a free
  tier, or give a local model more resources or a GPU.

OpenAI-compatible endpoints have their own
[troubleshooting](../reference/providers/openai-compatible#troubleshooting-openai-compatible-endpoints).
