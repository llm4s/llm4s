---
layout: page
title: Configure a Provider
description: "Point LLM4S at a model: one named section in application.conf, llm4s.defaultProvider to pick it, and the vendor's API-key variable."
search_title: "Configure an LLM provider in LLM4S: the short version"
parent: Getting Started
nav_order: 3
type: start
---

# Configure a provider
{: .no_toc }

Step 3 of 5. One section in `application.conf`, one environment variable, and your code calls the model you chose.
{: .fs-6 .fw-300 }

1. TOC
{:toc}

---

## 1. Add the provider's module

`llm4s-core` ships no provider client. Add the module of the provider you call, at the same version as `llm4s-core`
([Installation](installation)):

| `provider = ...` | Module | Its key variable |
|---|---|---|
| `openai` | `llm4s-openai` | `OPENAI_API_KEY` |
| `anthropic` | `llm4s-anthropic` | `ANTHROPIC_API_KEY` |
| `gemini` | `llm4s-gemini` | `GOOGLE_API_KEY`, else `GEMINI_API_KEY` |
| `deepseek`, `mistral`, `openrouter`, `xai`, ... | `llm4s-openai-compatible` | `DEEPSEEK_API_KEY`, `MISTRAL_API_KEY`, ... |
| `ollama` | `llm4s-ollama` | none: a local server |
| `jlama` | `llm4s-jlama` | none: the model runs in your JVM |

[Configuration](configuration#named-provider-sections) lists every provider and its module.

## 2. Add a named section

Chat providers are named sections under `llm4s.providers`. You choose the section's name; `provider` says which
provider it is, and `model` is the model's name as that provider spells it. `llm4s.defaultProvider` names the section
your code loads by default:

```hocon
# src/main/resources/application.conf
llm4s {
  defaultProvider = "openai-main"     # the name of a section below
  providers {
    openai-main {
      provider = "openai"
      model    = "gpt-5.6-luna"
    }
  }
}
```

## 3. Set the vendor's API-key variable

```bash
export OPENAI_API_KEY=sk-...
```

The section has no `apiKey` line, and needs none. A section's key is, in order:

1. its own `apiKey`, if it sets one;
2. otherwise the vendor's shared key, `llm4s.credentials.<provider>.apiKey`. Each provider module binds it to the
   vendor's usual variable in its `reference.conf`: `llm4s-openai` binds `llm4s.credentials.openai.apiKey` to
   `OPENAI_API_KEY`, `llm4s-anthropic` binds `llm4s.credentials.anthropic.apiKey` to `ANTHROPIC_API_KEY`;
3. otherwise loading the section fails with a `ConfigurationError` naming both places:
   `set OPENAI_API_KEY, or set apiKey under llm4s.providers.openai-main in application.conf`.

When the key is found, llm4s logs at INFO where it came from (`llm4s.providers.openai-main: API key from
llm4s.credentials.openai.apiKey`), never the value.

## 4. Load it in your code

Your code reads the default section at the edge of the application and builds a client from it, as in
[First call](first-example):

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.llmconnect.model.{ Conversation, UserMessage }
import org.llm4s.model.ModelRegistryService

val answer = for {
  providerConfig <- Llm4sConfig.defaultProvider()
  registry       <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  client   <- LLMConnect.getClient(providerConfig)
  response <- client.complete(Conversation(Seq(UserMessage("What is Scala?"))))
} yield response.content
```

Only the section you load is checked: a second section with no key, or whose module is not on the classpath, fails
only when something loads it.

## Switch providers

Add a section per provider and point `llm4s.defaultProvider` at the one to use. The code does not change:

```hocon
llm4s {
  defaultProvider = "openai-main"
  defaultProvider = ${?LLM4S_PROVIDER}   # your own variable: used only when it is set
  providers {
    openai-main {
      provider = "openai"
      model    = "gpt-5.6-luna"
    }
    claude {                             # key from ANTHROPIC_API_KEY
      provider = "anthropic"
      model    = "claude-sonnet-5-5"
    }
  }
}
```

Then `export LLM4S_PROVIDER=claude`, or override it for one run with `-Dllm4s.defaultProvider=claude`: a JVM system
property wins over `application.conf`, which wins over the modules' `reference.conf`. To use several providers at
once, load a section by name with `Llm4sConfig.provider(ProviderName("claude"))`.

A section billed to a second account sets its own `apiKey`, which wins over the shared key **only when it is set**.
With `apiKey = ${?OPENAI_BATCH_API_KEY}` and that variable unset, the `?` leaves `apiKey` out, so the section quietly
uses `OPENAI_API_KEY` and bills the shared account. Where that must not happen, drop the `?`:
`apiKey = ${OPENAI_BATCH_API_KEY}`. An unset variable then fails every load of the configuration with
`Could not resolve substitution to a value: ${OPENAI_BATCH_API_KEY}`, for every section, until it is set. To keep the
other sections loading, keep the `?` and check that the variable is set before you start a workload that must bill the
second account.

## Where to go from here

- [Configuration](configuration): every provider's keys, rotating keys, timeouts, proxies, embeddings and tracing.
- [Configuration keys](../reference/configuration-keys): every `llm4s.*` key with its type, default and variable.
- [Configuration in code](configuration-in-code): configure LLM4S from a `Config` or values your application
  already has.

**Next:** [Try it with no API key](no-key), or go straight to [Next steps](next-steps).
