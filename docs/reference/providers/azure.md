---
layout: page
title: Azure OpenAI
description: "Configure the Azure OpenAI provider in LLM4S: endpoint, deployment, API version, reasoning deployments, streamed usage and Microsoft Entra ID."
search_title: "Azure OpenAI provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 5
type: reference
module: llm4s-openai
---

# Azure OpenAI
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

1. TOC
{:toc}

Azure OpenAI ships in `llm4s-openai` with OpenAI itself; see
[OpenAI](openai). It runs on OpenAI's Java SDK (`com.openai:openai-java`), which covers
Azure too: requests go to `<endpoint>/openai/deployments/<deployment>/chat/completions` with an
`api-key` header and the `api-version` query parameter. `apiVersion` accepts the wire form
(`2024-10-21`) or the constant name (`V2024_10_21`); an endpoint ending in `/openai/v1` uses
Azure's unified v1 API.

## Setup

1. **Create resource** in [Azure Portal](https://portal.azure.com)
2. **Deploy model** (e.g., gpt-5.6-terra) to get deployment name
3. **Get credentials** from Azure Portal → Keys & Endpoint
4. **Add a named section** to `application.conf` (below) and export the key, which
   `llm4s-openai` binds to `llm4s.credentials.azure.apiKey` under the openai SDK's name, and the
   endpoint the section binds:

```bash
export AZURE_OPENAI_API_KEY=your-azure-key
export AZURE_API_BASE=https://your-resource.openai.azure.com
```

## Configuration

In `application.conf`:

```hocon
llm4s {
  defaultProvider = "azure-main"
  providers {
    azure-main {
      provider   = "azure"
      model      = "gpt-5.6-terra"           # your deployment name
      endpoint   = ${?AZURE_API_BASE}        # required: your resource's endpoint
      # apiKey   = ${?AZURE_TEAM_API_KEY}    # optional; default: AZURE_OPENAI_API_KEY
      apiVersion = "2024-10-21"              # optional; default V2025_01_01_PREVIEW
    }
  }
}
```

| Key | Required | Meaning |
|-----|----------|---------|
| `model` | yes | The deployment name you chose when deploying the model |
| `endpoint` | yes | The Azure OpenAI resource endpoint |
| `apiKey` | no | The resource key; default `AZURE_OPENAI_API_KEY` |
| `apiVersion` | no | Azure API version, wire form or constant name |
| `authentication` | no | `api-key` (default) or `entra-id`: keyless [Microsoft Entra ID](#azure-openai-with-microsoft-entra-id) |
| `clientId` | no | With `entra-id`, the client id of a user-assigned managed identity |

## Available Models

The models of your Azure OpenAI resource, each deployed under a deployment name, which is what a section's `model`
names (see below).

## Reasoning deployments

`reasoning_effort` works as for [OpenAI](openai#reasoning-models), with one difference: the model
llm4s sees is the **deployment name**, which need not name the model behind it. So:

- a deployment named after a model the registry knows (`gpt-5.6-luna`, `gpt-6.1-terra`, `gpt-6-luna`) is
  treated as that model, and one named after an Azure fine-tuned model
  (`o4-mini-2025-04-16.ft-...`) as its base model;
- any other deployment (`prod-reasoner`, or a fine-tune deployed under a name of your own) gets `reasoning_effort` whenever you ask for a
  reasoning effort, since asking is the only sign it is a reasoning model. The request then
  also follows the reasoning-model rules: `max_completion_tokens`, and no sampling parameters.
  Asking for reasoning on such a deployment that is not a reasoning model gets an error from
  Azure; leave `reasoning` and `thinking` unset for it.

## Streamed token usage

Streamed completions report token usage when `apiVersion` is `2024-09-01-preview` or later
(including the default `2025-01-01-preview`, the GA `2024-10-21` and the unified v1 API): only
those versions accept `stream_options`, so it is not sent for older ones, such as
`2024-02-15-preview`, and their streams report no usage.

## Costs

Billed by Azure for the resource; see
[Azure OpenAI pricing](https://azure.microsoft.com/en-us/pricing/details/cognitive-services/openai-service/).

## Azure OpenAI with Microsoft Entra ID

Azure Policy can disable key ("local") authentication on an Azure OpenAI resource. Such a
resource takes Microsoft Entra ID tokens instead, and so does llm4s
([#2274](https://github.com/llm4s/llm4s/issues/2274)). Add `llm4s-azure-identity` beside
`llm4s-openai`:

```scala
// build.sbt - same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-azure-identity" % llm4sVersion
```

and set `authentication = "entra-id"` in the section, with no `apiKey`:

```hocon
llm4s.defaultProvider = "azure-prod"
llm4s.providers {
  azure-prod {
    provider       = "azure"
    endpoint       = "https://my-resource.openai.azure.com"
    model          = "gpt-5.6-terra"       # the deployment name
    authentication = "entra-id"
    # clientId     = ${?AZURE_CLIENT_ID}   # a user-assigned managed identity
  }
}
```

The token comes from Azure's `DefaultAzureCredential`, which tries, in turn, environment
credentials (`AZURE_TENANT_ID`, `AZURE_CLIENT_ID` and a secret or certificate), workload identity
on AKS, a managed identity, and a developer's `az login`. It is requested for the
`https://cognitiveservices.azure.com/.default` scope, cached, and fetched again five minutes before
it expires, so no request carries an expired token; one the service rejects with a 401 is
dropped, and the next request fetches a new one. The identity needs the **Cognitive Services
OpenAI User** role on the resource.

Such a section takes no API key: setting `apiKey` as well is an error, and the shared
`AZURE_OPENAI_API_KEY` is not used. Without `llm4s-azure-identity` on the classpath, loading the
section fails with a configuration error naming it. `llm4s-azure-identity` brings Azure's
`azure-identity` (with `azure-core`, MSAL4J, Netty and Reactor), which is why it is a module of its
own: `llm4s-openai` alone puts no Azure SDK on your classpath.

In code, any `AccessTokenProvider` authenticates a config - its one method, `current()`, returns the bearer token
as a `Secret`, so your own is a lambda such as `() => readToken().map(Secret.token)` - and `AzureEntraId` makes
one from Azure's `DefaultAzureCredential` or from any other `TokenCredential`:

```scala
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.llmconnect.auth.azure.AzureEntraId
import org.llm4s.llmconnect.config.AzureConfig
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }

def azureClient(using ModelRegistryService) =
  val tokens = AzureEntraId.defaultCredential() // or AzureEntraId.tokenProvider(anyTokenCredential)
  LLMConnect.getClient(AzureConfig.keyless(BaseUrl("https://my-resource.openai.azure.com"), ModelName("gpt-5.6-terra"), tokens))
```

Embeddings take the same tokens: `OpenAIEmbeddingProvider.fromConfig(config, tokens)`, with the
resource's v1 API as the base URL (`https://my-resource.openai.azure.com/openai/v1`) and the
embedding deployment's name as the model. When the service rejects a token with a 401, the
embedding request is sent once more with a new one. From Java, `Llm4s.azureOpenAi().entraId()` (or
`.entraId(clientId)`, or `.tokenProvider(tokens)`) replaces `.apiKey(...)`. With the Spring Boot
starter, the properties are the section's keys: `llm4s.providers.azure-prod.authentication=entra-id`
and `llm4s.providers.azure-prod.client-id=...`.
