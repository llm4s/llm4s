# llm4s-watsonx

IBM watsonx.ai chat provider for llm4s. watsonx.ai is IBM's enterprise AI platform, serving Granite, Llama, Mistral
and other models. This module is chat-only and calls the watsonx.ai chat API (`/ml/v1/text/chat` and
`/ml/v1/text/chat_stream`). Beta (see [`docs/reference/v1-scope.md`](../../../docs/reference/v1-scope.md)), and
**never run against the live service**.

## Install

```scala
libraryDependencies += "org.llm4s" %% "llm4s-watsonx" % "<version>"
```

Brings in `llm4s-core`; there is no IBM SDK dependency. The provider registers itself through `META-INF/services`.
Which release carries which module is in the
[installation guide](../../../docs/getting-started/installation.md); this README describes `main`.

## Providers

| Kind | Id | Default base URL | Credentials |
|---|---|---|---|
| Chat | `watsonx` | `https://us-south.ml.cloud.ibm.com` (override with `baseUrl`) | an IBM Cloud API key, exchanged for an IAM token |

It contributes no embedding provider.

## Configuration

A minimal section needs `provider`, `model`, and `projectId` or `spaceId`:

```hocon
llm4s.defaultProvider = "watsonx-main"        # the default section
llm4s.providers {
  watsonx-main {
    provider  = "watsonx"
    model     = "ibm/granite-4-h-small"
    projectId = ${?WATSONX_PROJECT_ID}       # or spaceId for a deployment space
  }
}
```

`WATSONX_API_KEY` supplies the key (bound to `llm4s.credentials.watsonx.apiKey`). It is the only variable bound
automatically.

| Key | Meaning |
|---|---|
| `model` | required: a watsonx.ai model id, such as `ibm/granite-4-h-small` |
| `apiKey` | IBM Cloud API key; default `llm4s.credentials.watsonx.apiKey` |
| `projectId`, `spaceId` | set one of the two, not both |
| `baseUrl` | the region's endpoint; default `https://us-south.ml.cloud.ibm.com` |
| `apiVersion` | the `version` query parameter; default `2026-09-25` |
| `iamUrl` | the IAM token endpoint; default `https://iam.cloud.ibm.com/identity/token` |
| `timeouts` | `timeouts { request = 2m, stream = 10m }`, the defaults when absent |

`baseUrl` and `iamUrl` must be `https` (plain `http` only for `localhost`, `127.0.0.1` and `::1`). The details are
in the [watsonx.ai provider reference](../../../docs/reference/providers/watsonx.md).

## Minimal example

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.llmconnect.model.*
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.ProviderModelTypes.ProviderName

val reply = for {
  providerConfig  <- Llm4sConfig.provider(ProviderName("watsonx-main"))
  registryService <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registryService
  client     <- LLMConnect.getClient(providerConfig)
  completion <- client.complete(Conversation(Seq(UserMessage("Say hello in one word."))))
} yield completion.content
```

## What it supports

The module has **not been run against the live service**: its request and response shapes are cross-checked against
IBM's public pages and open-source clients. Until the probe suite below has been run, treat what follows,
tool calling and streaming above all, as unconfirmed.

- **Tool calling and streaming.** `complete` and `streamComplete`; streamed tool calls are reported once, whole.
- **Structured output.** `responseFormat` is sent as `response_format`; whether a model honours it depends on the
  model.
- **Reasoning.** `CompletionOptions.reasoning` is sent as `reasoning_effort` to OpenAI's gpt-oss models only.
- **Adjustments.** An option that is changed or not sent is reported on `Completion.adjustments`.
- **Input.** Text and inline images in a user message; image URLs and documents are refused before anything is sent.

## Tests

```bash
sbt watsonx/test   # unit tests, incl. Llm4sWatsonXModuleSpec, WatsonXChatOverHttpSpec
sbt "it/testOnly org.llm4s.llmconnect.smoke.WatsonXAssumptionProbeSpec"   # @Cloud: needs an IBM Cloud account
```

The probe suite reads `WATSONX_API_KEY` and `WATSONX_PROJECT_ID` (or `WATSONX_SPACE_ID`). Without credentials
every test is cancelled. It is also part of `sbt testSmoke`.

## See also

- [watsonx.ai provider reference](../../../docs/reference/providers/watsonx.md) - configuration and behaviour in full
- [Writing a provider](../../../docs/guide/writing-a-provider.md) - the provider SPI this module implements
- [Providers guide](../../../docs/guide/providers.md) and [configuration](../../../docs/getting-started/configuration.md)
- [1.0 Scope](../../../docs/reference/v1-scope.md) - stability and module maturity
