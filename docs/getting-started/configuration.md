---
layout: page
title: Configuration
description: "Configure LLM4S providers in application.conf: named provider sections, API keys from the environment, precedence and per-section validation."
search_title: "Configure LLM4S providers and API keys in Scala"
parent: Getting Started
nav_order: 7
type: guide
module: llm4s-core
---

# Configuration Guide
{: .no_toc }

Configure LLM4S for multiple providers, environments, and use cases.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## How configuration is loaded

`Llm4sConfig` reads [Typesafe Config](https://github.com/lightbend/config) through PureConfig,
with this precedence (highest first):

1. **JVM system properties** - `-Dllm4s.defaultProvider=claude`
2. **Your `application.conf`** - `src/main/resources/application.conf`, or a file named with
   `-Dconfig.file=/path/to/app.conf` (or `-Dconfig.resource=prod.conf` for another resource)
3. **`reference.conf`** - the defaults shipped in each llm4s module on the classpath

Environment variables are **not** a layer of their own. llm4s reads one only where a `${?VAR}`
substitution names it: in a module's `reference.conf` (tracing, embeddings, tools, and each
provider module's vendor API key - see
[Environment variables llm4s reads](#environment-variables-llm4s-reads)), or in your own
`application.conf`. Each provider module binds its vendor's conventional key variable -
`llm4s-openai` binds `OPENAI_API_KEY`, `llm4s-anthropic` binds `ANTHROPIC_API_KEY` - to a shared
key under `llm4s.credentials` (see [API keys](#api-keys)). Nothing reads `LLM_MODEL`.

`${?VAR}` means "the value of `VAR` if it is set, otherwise leave the key unset". A second line
for the same key overrides the first only when the variable is set, which gives you a default
with an environment override:

```hocon
model = "gpt-5.6-luna"
model = ${?OPENAI_MODEL}   # used only when OPENAI_MODEL is set
```

---

## Named provider sections

Chat providers are configured as named sections under `llm4s.providers`. You choose each
section's name; `provider` inside it says which provider it is, and `llm4s.defaultProvider`
names the section `Llm4sConfig.defaultProvider()` loads.

**1. Add llm4s and the module for your provider:**

```scala
// build.sbt
libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-core"   % llm4sVersion,
  "org.llm4s" %% "llm4s-openai" % llm4sVersion  // the module for your provider
)
```

| `provider = ...` | Module |
|---|---|
| `openai`, `azure`, `requesty` | `llm4s-openai` |
| `anthropic` | `llm4s-anthropic` |
| `gemini`, `vertexai` | `llm4s-gemini` |
| `ollama` | `llm4s-ollama` |
| `bedrock` | `llm4s-bedrock` |
| `watsonx` | `llm4s-watsonx` |
| `perplexity` | `llm4s-perplexity` |
| `jlama` | `llm4s-jlama` (a model run inside your JVM; see [First answer, no key, no server](local-jlama)) |
| `deepseek`, `zai`, `openrouter`, `mistral`, `cohere`, `xai`, `openai-compatible` | `llm4s-openai-compatible` |

**2. Add a section to `src/main/resources/application.conf`:**

```hocon
llm4s {
  defaultProvider = "openai-main"          # the default: the name of a section below
  providers {
    openai-main {
      provider = "openai"
      model    = "gpt-5.6-luna"
    }
  }
}
```

**3. Set your vendor's API-key variable:**

```bash
export OPENAI_API_KEY=sk-...
```

The section needs no `apiKey` line: `llm4s-openai` binds `OPENAI_API_KEY` to OpenAI's shared
key, `llm4s.credentials.openai.apiKey`, and a section without a key of its own uses that one.
See [API keys](#api-keys) for a second account or a variable of your own.

**4. Load it at the edge of your application:**

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.llmconnect.model.{ Conversation, UserMessage }
import org.llm4s.model.ModelRegistryService

val result = for {
  providerConfig <- Llm4sConfig.defaultProvider()
  registry       <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  client   <- LLMConnect.getClient(providerConfig)
  response <- client.complete(Conversation(Seq(UserMessage("What is Scala?"))))
} yield response.content
```

If `OPENAI_API_KEY` is unset, `defaultProvider()` returns a `ConfigurationError` naming both
places a key can come from:
`apiKey: set OPENAI_API_KEY, or set apiKey under llm4s.providers.openai-main in application.conf`.
This exact configuration is exercised by `DocumentedProviderConfigSpec` in `modules/openai`.

Other `Llm4sConfig` calls read the same sections:

```scala
Llm4sConfig.provider(ProviderName("openai-main"))   // any section, by name
Llm4sConfig.defaultProviderName()     // the value of llm4s.defaultProvider
Llm4sConfig.providerConfigs()         // every section by name, each a Right(config) or the Left(error) loading it
Llm4sConfig.listModels()              // model discovery for the default section
Llm4sConfig.listModels(ProviderName("openai-main")) // ... or for a named one
```

### API keys

Credentials belong to a vendor; sections belong to a use. A client's key is, in order:

1. its own `apiKey` - in its chat section `llm4s.providers.<name>`, its embeddings block
   `llm4s.embeddings.<provider>` or the reranker block `llm4s.rerank.cohere`;
2. otherwise its vendor's shared key, `llm4s.credentials.<provider>.apiKey`, which the provider
   module binds to the vendor's conventional variable;
3. otherwise a `ConfigurationError` naming both.

An alias resolves to its canonical provider's key: a `provider = "google"` section uses
`llm4s.credentials.gemini`. When a key is resolved, llm4s logs at INFO where it came from - for
example `llm4s.providers.openai-main: API key from llm4s.credentials.openai.apiKey` - and never
the value.

| Provider id | Shared key bound to | Module |
|---|---|---|
| `openai` | `OPENAI_API_KEY` | `llm4s-openai` |
| `azure` | `AZURE_OPENAI_API_KEY` | `llm4s-openai` |
| `requesty` | `REQUESTY_API_KEY` | `llm4s-openai` |
| `anthropic` | `ANTHROPIC_API_KEY` | `llm4s-anthropic` |
| `gemini` (alias `google`) | `GOOGLE_API_KEY`, else `GEMINI_API_KEY` | `llm4s-gemini` |
| `deepseek` | `DEEPSEEK_API_KEY` | `llm4s-openai-compatible` |
| `zai` | `ZAI_API_KEY` | `llm4s-openai-compatible` |
| `openrouter` | `OPENROUTER_API_KEY` | `llm4s-openai-compatible` |
| `mistral` | `MISTRAL_API_KEY` | `llm4s-openai-compatible` |
| `xai` | `XAI_API_KEY` | `llm4s-openai-compatible` |
| `perplexity` | `PERPLEXITY_API_KEY` | `llm4s-perplexity` |
| `watsonx` | `WATSONX_API_KEY` | `llm4s-watsonx` |
| `cohere` | `COHERE_API_KEY` (chat, reranker and embeddings) | `llm4s-openai-compatible`, `llm4s-rag`, `llm4s-cohere` |
| `voyage` | `VOYAGE_API_KEY` | `llm4s-voyage` |
| `jina` | `JINA_API_KEY` | `llm4s-jina` |
| `typesafe` | `TYPESAFE_API_KEY` (the Jev decision client; not a chat or embeddings provider) | `llm4s-jev` |

`ollama` and `jlama` take no key, the generic `openai-compatible` provider has no vendor, `vertexai`
authenticates with OAuth2 (Application Default Credentials, or a service-account file named by
its `apiKey`), and `bedrock` authenticates with AWS credentials (the AWS default credential chain,
a `profile`, or explicit keys), so none of them has a shared key.

A section for a **second account** sets its own key, which wins over the shared one:

```hocon
llm4s.providers {
  openai-main {                          # uses OPENAI_API_KEY
    provider = "openai"
    model    = "gpt-5.6-luna"
  }

  openai-batch {                         # billed to another account
    provider = "openai"
    model    = "gpt-5.6-luna"
    apiKey   = ${?OPENAI_BATCH_API_KEY}
  }
}
```

The same form reads a variable of your own choosing - `apiKey = ${?MY_TEAM_OPENAI_KEY}`. Note that
if `OPENAI_BATCH_API_KEY` is unset, `openai-batch` falls back to the shared `OPENAI_API_KEY`
and bills the default account. In production, give every section its own `apiKey`; the
config-policy `prod` preset flags any section that does not (see
[Production deployment](../guide/production-deployment)).

### Rotating keys: apiKeyFile and ApiKeyProvider

A key that a secret manager rotates - mounted as a file by Vault Agent, the Secrets Store CSI driver
or a Kubernetes secret volume - goes in `apiKeyFile` instead of `apiKey`:

```hocon
llm4s.providers.openai-main {
  provider   = "openai"
  model      = "gpt-5.6-luna"
  apiKeyFile = "/var/run/secrets/llm4s/openai-api-key"
}
```

The file holds the key alone (surrounding whitespace and a leading byte-order mark are dropped). It
is read when the section is loaded - a missing, unreadable, empty or UTF-16 file, or a key with a
control character other than a tab or a character above U+00FF, fails the load with a `ConfigurationError` naming the path - and the client checks it again before every request (one `stat`), re-reading it whenever its
modification time, size or identity changes. A key rewritten in place, or swapped in through a
symbolic link as Kubernetes does, is sent from the next request on, without rebuilding the client or
restarting the application. The INFO line names the file, never the key.

A section sets `apiKeyFile` or `apiKey` (or `auth`), never two of them, and with `apiKeyFile` the
vendor's shared key is not used. Every built-in provider that takes an API key re-reads the file per
request as above: `openai`, `requesty`, `azure` (its `api-key` header), `anthropic`, `gemini`,
`openai-compatible`, `openrouter`, `deepseek`, `zai`, `mistral`, `cohere`, `xai`, `perplexity`, and `watsonx`, which
exchanges a rotated key for a new IAM token at the next request. A provider from another module whose
config cannot take an `ApiKeyProvider` reads the file once, when the section is loaded, and logs that
it does. A provider that takes no API key (`ollama`, `bedrock`, `vertexai`) refuses `apiKeyFile` with a
`ConfigurationError`. On a POSIX file system, a key file readable by its group or by others is
logged once as a WARN naming the path; mount it with mode `0400`.

`apiKeyFile` is accepted in every config block that takes an `apiKey`: an embeddings block
(`llm4s.embeddings.<id>`), the reranker's block (`llm4s.rerank.cohere`), a speech provider's block
(`llm4s.speech.openai`, `.elevenlabs`, `.azure`), `llm4s.jev`, an MCP server's section
(`llm4s.mcp.servers.<name>`, which has no shared key to fall back to; see [MCP](../guide/mcp#declaring-servers-in-applicationconf)),
and the vendor's shared credentials
(`llm4s.credentials.<id>`), which every client of the vendor falls back to. The precedence is the
same as for `apiKey`: the client's own key or key file, then the shared key or key file, then an
error naming both. So one mounted file can serve a vendor's chat sections, its embeddings, its
speech clients and the reranker. Azure Speech's shared entry is `llm4s.credentials.azure-speech`
(bound to `AZURE_SPEECH_KEY`), not `llm4s.credentials.azure`, which is Azure OpenAI's key. Image
generation and vision have no config block: their configs are built in code, and
`withApiKeyProvider` takes an `ApiKeyProvider.file` or a secret store's provider, as the speech and
Jev configs' setter does.

```hocon
llm4s {
  credentials.openai.apiKeyFile = "/var/run/secrets/llm4s/openai-api-key"   # every OpenAI client
  embeddings.voyage.apiKeyFile  = "/var/run/secrets/llm4s/voyage-api-key"   # Voyage embeddings only
  rerank.cohere.apiKeyFile      = "/var/run/secrets/llm4s/cohere-api-key"   # the Cohere reranker only
}
```

The embedding providers (`openai`, `voyage`, `jina`, `cohere`, `mistral`, `ollama`) and the Cohere reranker
re-read the file per request, as the chat clients above do; a chat section that falls back to a
shared `apiKeyFile` is treated as if it set that file itself. A block or credentials entry that sets
both `apiKey` and `apiKeyFile` is refused - a provider module's `reference.conf` binds
`llm4s.credentials.<id>.apiKey` to the vendor's variable, so with a shared `apiKeyFile`, leave that
variable unset. The safety rules are the same: the path is logged, never the key; a file over 64 KiB
is refused; a group- or world-readable file is logged as a WARN.

A key your code fetches - from Vault's API, AWS Secrets Manager or GCP Secret Manager - comes from an
`ApiKeyProvider`, which the client asks for the key on every request. `current()` is on the request
path, so it caches:

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.error.ConfigurationError
import org.llm4s.llmconnect.{ LLMClient, LLMConnect }
import org.llm4s.llmconnect.auth.ApiKeyProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.ProviderModelTypes.{ ApiKey, ProviderName }
import org.llm4s.types.Result

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*

/** The key `fetch` returns, fetched again once it is older than `maxAge`. */
class SecretStoreKey(fetch: () => Result[String], maxAge: FiniteDuration) extends ApiKeyProvider:
  private val cached = AtomicReference(Option.empty[(ApiKey, Instant)])

  def current(): Result[ApiKey] =
    cached.get() match
      case Some((key, fetchedAt)) if Instant.now().isBefore(fetchedAt.plusMillis(maxAge.toMillis)) => Right(key)
      case _ =>
        fetch().map { value =>
          val key = ApiKey(value.trim)
          cached.set(Some(key -> Instant.now()))
          key
        }

// Your secret store's client goes here - for AWS Secrets Manager, `GetSecretValue` on the secret's id.
val fetchOpenAIKey: () => Result[String] = () => Left(ConfigurationError("connect the secret store"))

val rotating: Result[LLMClient] = for {
  providerConfig <- Llm4sConfig.provider(ProviderName("openai-main"))
  registry       <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  // A provider whose client cannot take one (Ollama, Bedrock, Vertex AI) is a ConfigurationError here.
  config <- providerConfig.withApiKeyProvider(SecretStoreKey(fetchOpenAIKey, 5.minutes))
  client <- LLMConnect.getClient(config)
} yield client
```

Applied this way, the section must still resolve a key of its own when it loads. To take the key
from the provider alone, with no `apiKey` or vendor variable set, load the section with
`Llm4sConfig.provider(ProviderName("openai-main"), keys)` instead ([Secrets](../guide/secrets#how-a-provider-is-attached)).

`ApiKeyProvider.file(path)` is the provider `apiKeyFile` sets, and `ApiKeyProvider.static(key)` one
that never changes. A key created as an `ApiKey` is registered for redaction, so an error that echoes
a rotated key is scrubbed of it.

### Workload identity (SPIFFE)

A section can authenticate with a workload identity token - typically a SPIFFE JWT-SVID that
[`spiffe-helper`](https://github.com/spiffe/spiffe-helper) keeps fresh in a file - instead of an
API key. Put an `auth` block in the section, with `identityTokenFile` (re-read on every exchange,
so rotation is picked up) and the keys the provider needs. A relative `identityTokenFile` is
resolved against the process's working directory when the configuration is loaded, so prefer an
absolute path. The path must name a regular file of at most 64 KiB (a symbolic link to one is
followed, as Kubernetes projected volumes rotate tokens that way); anything else fails the exchange
with an `AuthenticationError` that names the path but never quotes the file. For `openai-compatible`
and `openai` llm4s reads the file itself; for `anthropic` the Anthropic SDK reads it. Keep the file
readable only by the workload where the platform allows it. A section sets `apiKey` or `auth`, never both, and a section with `auth` may not set
an `Authorization` header either: the exchanged token is the request's bearer. With `auth`, the
shared `llm4s.credentials.<id>.apiKey` is not used.

**Reading from the socket on macOS.** `llm4s-spiffe` brings the Unix socket transport for Linux only. On macOS, add
`io.spiffe:grpc-netty-macos-aarch64:0.10.1` (Apple silicon) or `io.spiffe:grpc-netty-macos:0.10.1` (Intel) as a
runtime dependency of your application.

**Databricks model serving** (the generic `openai-compatible` provider; the SVID is exchanged at
the workspace's RFC 8693 endpoint, the token cached until shortly before it expires, and refreshed
once if a request is rejected with 401):

```hocon
databricks-main {
  provider = "openai-compatible"
  baseUrl  = "https://<workspace>.cloud.databricks.com/serving-endpoints"
  model    = "<serving endpoint name>"
  auth {
    identityTokenFile = "/var/run/secrets/spiffe/databricks"
    tokenUrl = "https://<workspace>.cloud.databricks.com/oidc/v1/token"
    clientId = ${?DATABRICKS_CLIENT_ID}   # the service principal, for a service-principal federation policy
    scope    = "all-apis"
  }
}
```

The optional `audience` key sets the RFC 8693 `audience` parameter, for a token endpoint that needs one.
`tokenUrl` and `baseUrl` must be `https` (plain `http` only for a loopback host). The exchanged
token is sent as the bearer of every request to `baseUrl`, a host you choose, so no host is
allow-listed: make sure `tokenUrl` and `baseUrl` belong to the same trusted service. The token is cached for the
reply's `expires_in`; a reply without one is taken to live until the access token's `exp` claim if
it is a JWT, and otherwise for 5 minutes.

**OpenAI** (the OpenAI SDK's workload identity federation):

```hocon
openai-wif {
  provider = "openai"
  model    = "gpt-5.6-luna"
  auth {
    identityTokenFile  = "/var/run/secrets/spiffe/openai"
    identityProviderId = ${?OPENAI_IDENTITY_PROVIDER_ID}
    serviceAccountId   = ${?OPENAI_SERVICE_ACCOUNT_ID}
  }
}
```

**Anthropic** (the Anthropic SDK's workload identity federation; `identityTokenFile` only, not a
literal `identityToken`):

```hocon
anthropic-wif {
  provider = "anthropic"
  model    = "claude-sonnet-5-5"
  auth {
    identityTokenFile = "/var/run/secrets/spiffe/anthropic"
    federationRuleId  = ${?ANTHROPIC_FEDERATION_RULE_ID}
    organizationId    = ${?ANTHROPIC_ORGANIZATION_ID}
    serviceAccountId  = ${?ANTHROPIC_SERVICE_ACCOUNT_ID}
    workspaceId       = ${?ANTHROPIC_WORKSPACE_ID}
  }
}
```

A `${?VAR}` that is unset leaves its key out, and a missing required key is reported when the
section is loaded. With `auth`, `baseUrl` must be the vendor's own API host over `https`, because the
exchanged token is a vendor credential sent with every request (plain `http` is accepted only for a
loopback host, for tests): for OpenAI `api.openai.com` or a data-residency host (`us.`, `eu.` or
`ae.api.openai.com`), for Anthropic `api.anthropic.com`, where the SDK also posts the identity token
(`<baseUrl>/v1/oauth/token`). A proxy or gateway `baseUrl` needs an `apiKey` instead.

The Anthropic SDK reads `identityTokenFile` itself, so llm4s's own checks on a token file it reads (a regular file
of at most 64 KiB, read with a bounded read) do not guard the SDK's reads. Building the client applies them once: a
path that is a directory, a FIFO, a device or a file larger than 64 KiB is refused then, as a `ConfigurationError`
naming `workloadIdentity.identityTokenFile`. A path that does not exist yet is accepted, because an identity agent
may write it after the application starts. Point it at the file the agent keeps fresh.

Request each SVID for the audience its relying party expects (`jwt_audience` in `spiffe-helper`).
Other providers reject an `auth` block. The `prod` config-policy preset's `ownApiKey` rule accepts
a section that authenticates this way.

Model listing works for an `openai-compatible` section with `auth` (it exchanges once). For
`openai` and `anthropic` sections with `auth` it is not supported - their SDKs perform the exchange
only inside a client - and the lister returns a `ConfigurationError` saying so; list models from a
section with an `apiKey`.

### Section keys

| Key | Meaning |
|---|---|
| `provider` | Required. The provider id, e.g. `openai`, `anthropic`, `ollama` (table above) |
| `model` | Required. The model name as the provider spells it, e.g. `gpt-5.6-luna` |
| `apiKey` | The API key; required by every cloud provider. Optional in the section when the vendor's shared key is set ([API keys](#api-keys)) |
| `apiKeyFile` | A file holding the API key, instead of `apiKey`. Re-read when it changes (no restart) by every built-in provider that takes a key ([Rotating keys](#rotating-keys-apikeyfile-and-apikeyprovider)) |
| `baseUrl` | Overrides the provider's default endpoint (`ollama`: `http://localhost:11434`); **required** for `openai-compatible`. Checked when the section is loaded: an absolute `http` or `https` URL with a host, or a `ConfigurationError` naming the key (a blank value counts as unset) |
| `headers` | Extra HTTP headers, sent on every request by the generic `openai-compatible` provider, `anthropic`, `perplexity` and `ollama`, and by the OpenAI-format and Ollama model listers; the other chat providers ignore it |
| `timeouts` | How long a request and a stream may take: `timeouts { request = 3m, stream = 15m }`. Every provider that makes HTTP calls reads it; see [Timeouts](#timeouts) |
| `organization` | OpenAI, Requesty and OpenRouter: the OpenAI organisation id, sent as `OpenAI-Organization` |
| `api` | OpenAI: `responses` or `chat-completions`, the API the section uses; unset, the client chooses ([which API a section uses](../reference/providers/openai#which-api-a-section-uses)) |
| `reasoningSummary` | OpenAI, Responses API only: `auto`, `concise` or `detailed`, the reasoning summary to ask for; unset, none ([details](../reference/providers/openai#which-api-a-section-uses)) |
| `keepReasoning` | OpenAI, Responses API only: `false` keeps the model's reasoning out of the thread and later requests; default `true` ([details](../reference/providers/openai#reasoning-kept-across-a-thread)) |
| `endpoint`, `apiVersion` | Azure OpenAI: the resource endpoint (required) and API version |
| `project`, `location` | Vertex AI: the GCP project id (required) and region (default `us-central1`) |
| `region`, `profile`, `accessKeyId`, `secretAccessKey`, `sessionToken` | AWS Bedrock: the AWS region (required, never defaulted); a shared-config profile; or explicit credentials, with a session token for temporary ones. With none of the credential keys the AWS default credential chain is used. `baseUrl` overrides the endpoint |
| `projectId`, `spaceId` | IBM watsonx.ai: the project (required unless `spaceId` names a deployment space instead) |
| `contextWindow`, `reserveCompletion`, `registryProvider`, `streamUsage` | Generic `openai-compatible` endpoints ([details](../guide/providers#openai-compatible-endpoints)) |

The first seven keys are shared by every provider (`apiKeyFile` by every one that takes an API key). The rest belong to the providers named, which
declare them ([provider-specific keys](../guide/providers#provider-specific-keys)); in a section for
any other provider such a key is ignored with a warning naming it, as a misspelt key is.

Each provider module's `reference.conf` has a commented example section, and the
[provider guide](../guide/providers) covers each provider in detail.

### Timeouts

Every provider section, and every embedding section, accepts an optional `timeouts` block:

```hocon
llm4s.providers.my-openai {
  provider = "openai"
  model    = "gpt-5.6-terra"
  timeouts {
    request = 3m      # a call that returns one response: a completion, an embedding
    stream  = 15m     # a streamed completion
  }
}

llm4s.embeddings.openai.timeouts.request = 30s
```

Each value is a duration (`30s`, `2m`, `1500ms`, `1h`) and is optional: **a value you leave out keeps
that client's own default, so a section without the block behaves exactly as it did before.** A value
must be positive and finite; `0s`, a negative value, `Inf` and anything that is not a duration are
refused when the section is loaded, naming the key (`llm4s.providers.my-openai.timeouts.request`). A
misspelt key inside the block (`reqest = 3m`) is refused too, rather than silently leaving the default
in force. In an embedding section only `request` has a meaning, since an embedding call does not stream.
The usual precedence applies: `-D` system properties, then `application.conf`, then a module's
`reference.conf`; to take a value from the environment, bind it yourself with
`timeouts.request = ${?MY_REQUEST_TIMEOUT}`, which leaves the default in force while the variable is unset.

| Provider | `request` default | `stream` default | What the timeout bounds |
|---|---|---|---|
| `openai-compatible`, `deepseek`, `zai`, `openrouter`, `mistral`, `cohere` (chat) | 2 minutes | 5 minutes | the wait for the response to begin |
| `gemini`, `vertexai`, `ollama`, `watsonx` (chat) | 2 minutes | 10 minutes | the wait for the response to begin |
| `perplexity` | 5 minutes | 10 minutes | the wait for the response to begin |
| `openai`, `azure`, `requesty`, `anthropic` | the SDK's own default | the SDK's own default | the one request, including a streamed body |
| `bedrock` | the AWS SDK's own default | no limit | the one request, including a streamed body |
| Embeddings: `openai`, `ollama` | 2 minutes | n/a | the wait for the response to begin |
| Embeddings: `voyage`, `jina`, `cohere`, `mistral` | 2 minutes | n/a | the wait for the response to begin |
| Embeddings: `bedrock` | 2 minutes | n/a | each call to the service; Titan takes one text per call |

Five things to know:

- **The HTTP-based clients bound the wait for the response to begin**, not the time a stream may then
  run. A stream whose server has begun answering is not cut by `stream`.
- **The OpenAI, Azure, Requesty and Anthropic clients use their vendor's SDK**, with the SDK's own
  retries turned off, so a call is one request and `request` bounds that request, a streamed body
  included: a `request = 30s` call fails within about 30 seconds. `request` and `stream` are
  independent: a short `request` does not cut a stream. No client retries on its own; to retry, wrap it
  in [`ReliableClient`](../guide/reliability), which gives each attempt the full `request`.
- **Bedrock uses the AWS SDK**, also with its retries turned off. `request` becomes the SDK's API-call
  timeout, so a `request = 30s` call fails within 30 seconds; `stream` is a deadline on the whole
  `ConverseStream` call, so unlike the HTTP-based clients it does cut a stream that is still running.
  Either expiry is a `TimeoutError`.
- **The workload identity token exchange of an `openai-compatible` section with `auth`** (see
  [Workload identity](#workload-identity-spiffe)) follows that section's `timeouts.request`, so a
  slow token endpoint is given up on when a slow completion would be; with `request` unset it uses
  the request default, 2 minutes.
- **Model listing, the Vertex AI token request and the watsonx IAM token exchange keep their own fixed
  timeouts**, which the block does not change. That includes the exchange model listing makes for an
  `openai-compatible` section with `auth`.

### Examples for other providers

```hocon
llm4s {
  defaultProvider = "claude"
  providers {
    claude {                              # key from ANTHROPIC_API_KEY
      provider = "anthropic"
      model    = "claude-sonnet-5-5"
    }

    gemini-main {                         # key from GOOGLE_API_KEY or GEMINI_API_KEY
      provider = "gemini"
      model    = "gemini-3.8-flash"
    }

    azure-main {                          # key from AZURE_OPENAI_API_KEY
      provider   = "azure"
      model      = "gpt-5.6-terra"
      endpoint   = ${?AZURE_API_BASE}      # https://<resource>.openai.azure.com
      apiVersion = ${?AZURE_API_VERSION}   # optional
    }

    ollama-local {
      provider = "ollama"
      model    = "llama3.2"
      baseUrl  = ${?OLLAMA_BASE_URL}       # optional override; the default is http://localhost:11434
    }
  }
}
```

**Only the section you load is validated.** A section with no key available, or
whose provider module is not on the classpath, fails when it is loaded - by
`provider("<name>")`, or by `defaultProvider()` when it is the default - and not otherwise.
With the example above and `ANTHROPIC_API_KEY` alone set, `defaultProvider()` loads `claude`
while `provider("gemini-main")` fails with a `ConfigurationError` naming `GOOGLE_API_KEY`,
`GEMINI_API_KEY` and `gemini-main`'s `apiKey`. `Llm4sConfig.providerConfigs()` loads every section and
reports each one's error separately, as a `Left` under the section's name. (Up to 0.4.1 every section was
validated on every load.)

---

### Identity token from the SPIFFE Workload API

When a pod has only the SPIRE agent's socket (for example from the `csi.spiffe.io` driver), add the `llm4s-spiffe`
module and name the socket instead of a token file:

```hocon
auth {
  identityTokenSocket   = "unix:///run/spire/agent.sock"  # optional: defaults to SPIFFE_ENDPOINT_SOCKET
  identityTokenAudience = "databricks"                    # audience of the SVID
  identityTokenSpiffeId = "spiffe://example.org/my-app"   # optional: when the workload has several
  tokenUrl = "https://<workspace>/oidc/v1/token"
  clientId = "<service principal>"
  scope    = "all-apis"
}
```

Each call to the agent has a 10 second deadline. To wait for the agent at startup, call
`SpiffeWorkloadApi.await(socket, audience, limit)`. The Anthropic provider does not support the socket, because its
SDK reads the token from a file. A failed fetch reports the gRPC status code, such as `UNAVAILABLE` (no agent reached)
or `PERMISSION_DENIED` (no identity for this workload).

Unix sockets work on Linux out of the box. On macOS, also add one runtime dependency:

```sbt
// Apple silicon; on Intel use "grpc-netty-macos"
libraryDependencies += "io.spiffe" % "grpc-netty-macos-aarch64" % "0.10.1" % Runtime
```

**Logging.** java-spiffe (`io.spiffe`) and gRPC (`io.grpc`) log through `java.util.logging`; to see them in an SLF4J
backend, add `jul-to-slf4j`. gRPC's Netty transport uses SLF4J when it is on the classpath. Keep `io.grpc` above `DEBUG`
in production: its frame logging can include the bytes of a response, and here the response holds the token.

## Corporate networks: a proxy and a custom CA

Behind an outbound proxy, or behind TLS inspection that re-signs traffic with a corporate CA, the first call fails with
`connection timed out` or `PKIX path building failed`. One `llm4s.http` block fixes both for every provider client: the
JDK client in core (the OpenAI-compatible providers, Ollama, Gemini, Vertex AI, watsonx.ai, the embedding providers
and the model listers), the `openai-java` SDK (OpenAI, Azure OpenAI), the `anthropic-java` SDK and the AWS SDK (Bedrock)
([#2273](https://github.com/llm4s/llm4s/issues/2273)).

```hocon
llm4s.http {
  proxy {
    url           = "http://proxy.corp:3128"        # bound to HTTPS_PROXY; an http proxy, with its port
    username      = ${?LLM4S_PROXY_USER}            # Basic proxy authentication, if the proxy asks for it
    password      = ${?LLM4S_PROXY_PASSWORD}
    nonProxyHosts = ["localhost", "127.*", "*.internal"]   # bound to NO_PROXY; reached directly
  }
  tls {
    trustStore         = "/etc/pki/corp-ca.p12"     # PKCS12 or JKS; trusted in addition to the JDK's CAs
    trustStorePassword = ${?LLM4S_TRUSTSTORE_PASSWORD}
    keyStore           = "/etc/pki/client.p12"      # optional: a client certificate, for mTLS gateways
    keyStorePassword   = ${?LLM4S_KEYSTORE_PASSWORD}
  }
}
```

- Core's `reference.conf` binds `HTTPS_PROXY`, `NO_PROXY`, `LLM4S_PROXY_USER`, `LLM4S_PROXY_PASSWORD`,
  `LLM4S_TRUSTSTORE`, `LLM4S_TRUSTSTORE_PASSWORD`, `LLM4S_KEYSTORE` and `LLM4S_KEYSTORE_PASSWORD`, so in a container
  the variables alone are enough. A `user:password@` in the proxy URL is read as the credentials too.
- `nonProxyHosts` entries are a host (`ollama.local`), a domain suffix (`*.internal` or `.internal`), a prefix
  (`10.*`) or `*`. The default is the loopback addresses, so a local Ollama is reached directly; setting the list
  replaces that default. CIDR ranges are not supported.
- The trust store **adds** CAs: the public CAs of the JDK stay trusted.
- An unknown key, a proxy URL that is not `http://host:port`, or a store that cannot be opened (missing, corrupt, wrong
  password) fails the load with a `ConfigurationError` naming the key. Passwords never appear in an error, a log line
  or a `toString`.

A section that needs a different route - a gateway reached through another proxy, or directly - sets its own `http`
block, whose keys take precedence over `llm4s.http` one by one:

```hocon
llm4s.providers.internal-gateway {
  provider = "openai-compatible"
  model    = "llama-3-70b"
  baseUrl  = "https://llm.internal.corp/v1"
  http.proxy.url = ""                               # no proxy for this section
}
```

An HTTP client of your own - a tool, a vector store, an MCP transport - takes the same settings through
`Llm4sHttpClient.create`:

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.http.{ HttpClientOptions, Llm4sHttpClient }

val routedClient = Llm4sConfig.httpNetwork().map(network => Llm4sHttpClient.create(HttpClientOptions(network)))
```

An HTTP MCP server takes it through `MCPHttpOptions`, which also carries the headers and the bearer key sent with
every request. The transport never closes a client it was given:

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.http.{ HttpClientOptions, Llm4sHttpClient }
import org.llm4s.mcp.{ MCPHttpOptions, MCPServerConfig }

val mcpServer = Llm4sConfig.httpNetwork().map { network =>
  val client = Llm4sHttpClient.create(HttpClientOptions(network))
  MCPServerConfig.streamableHTTP("docs", "https://mcp.example.com/mcp",
    http = MCPHttpOptions().withHttpClient(client).withHeader("X-Tenant", "acme"))
}
```

Java builders take the same settings with `proxy`, `proxyCredentials`, `nonProxyHosts`, `trustStore` and `keyStore`
(see [the Java guide](../guide/java#behind-a-proxy-or-a-corporate-ca)); the Spring Boot starter binds the
`llm4s.http.*` properties (`llm4s.http.proxy.url`, `llm4s.http.proxy.non-proxy-hosts`, `llm4s.http.tls.trust-store`,
...).

What is not covered:

- **PAC files and Kerberos/NTLM proxy authentication.** Configure the JVM instead: `-Djava.net.useSystemProxies=true`
  for the operating system's proxy settings, and the JDK's `jdk.http.auth.*` properties for the schemes it supports.
- **Basic proxy authentication over an `https` tunnel in the JDK client.** The JDK disables Basic for `CONNECT` by
  default; start the JVM with `-Djdk.http.auth.tunneling.disabledSchemes=""` to allow it. The `openai-java`,
  `anthropic-java` and AWS SDK clients authenticate the tunnel without it.
- **Bedrock's credential lookups** (instance metadata, STS) use the AWS SDK's own clients and are not routed through
  `llm4s.http`; the AWS SDK reads `HTTPS_PROXY` for those itself.
- **Clients you build yourself** with `Llm4sHttpClient.create()` keep the JVM's defaults; pass the settings as above.

### Your own HTTP client

A service that already has a tuned HTTP stack - connection pool, proxy, request logging, tracing - can hand it to the
provider clients instead: implement `org.llm4s.http.Llm4sHttpClient` over it (one method, `send`) and pass it with
`LlmClientOptions.withHttpClient` ([#2341](https://github.com/llm4s/llm4s/issues/2341)).

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.llmconnect.{ LLMConnect, LlmClientOptions }
import org.llm4s.model.ModelRegistryService

val http: Llm4sHttpClient = Llm4sHttpClient.create() // or your own implementation of the trait

val client = for {
  providerConfig <- Llm4sConfig.defaultProvider()
  registry       <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  client <- LLMConnect.getClient(providerConfig, LlmClientOptions.default.withHttpClient(http))
} yield client
```

- **You own it.** Closing the LLM client does not close a supplied HTTP client; close it when your application stops.
- **The section's `llm4s.http` proxy and TLS settings do not apply to it**: configure them on your own stack.
- **SDK-free providers use it**: `ollama`, `gemini`, `vertexai`, `watsonx`, `openai-compatible` and its dialects
  (`deepseek`, `zai`, `openrouter`, `mistral`, `cohere`, `xai`). Providers built on a vendor SDK (`openai`, `azure`,
  `requesty`, `anthropic`, `bedrock`) keep the SDK's transport and ignore it. A descriptor's
  `features.customHttpClient` says which: it is `false` unless the provider opts in, so a third-party provider that
  predates the option does not claim it. Embedding providers do not take one yet.

To use an sttp 4 backend you already have, `llm4s-sttp`'s `SttpLlm4sHttpClient(backend)` is the implementation; see
[Your HTTP Client](../guide/http-transport), which also shows a provider call tested against sttp's stub backend.

---

## Switching providers

Your code calls `Llm4sConfig.defaultProvider()` and does not change. To use a different
provider, point `llm4s.defaultProvider` at another section:

- **Edit the file**: `defaultProvider = "claude"`.
- **Bind it to a variable of your own**:

  ```hocon
  llm4s.defaultProvider = "openai-main"
  llm4s.defaultProvider = ${?LLM4S_PROVIDER}   # your binding; any variable name works
  ```

  then `export LLM4S_PROVIDER=claude`.
- **Override it for one run**: `sbt -Dllm4s.defaultProvider=claude run`, or
  `java -Dllm4s.defaultProvider=claude -jar app.jar`.
- **Load a section by name** instead of the default: `Llm4sConfig.provider(ProviderName("claude"))`. This is
  how an application uses several providers at once.

For per-environment setups (local Ollama in development, a cloud provider in production), keep
one file per environment - `application.conf` plus `prod.conf` that starts with
`include "application.conf"` - and pick one with `-Dconfig.resource=prod.conf`. This is a
matter of taste, not a requirement: a section an environment has no key for does no harm
there unless it is loaded.

---

## Using a config your application already has

`Llm4sConfig`'s methods read the process-wide `application.conf`. When your application already
holds its configuration as a Typesafe `Config` - Play's `Configuration.underlying`, a Pekko
`ActorSystem.settings.config`, one config per tenant, or one parsed per test case - pass it to
`Llm4sConfig.from`. It returns an `Llm4sSettings` with the same methods (`defaultProvider()`,
`provider(name)`, `providers()`, `embeddings()`, `tracing()`, `modelRegistryService()`, ...):

```scala
import com.typesafe.config.{ Config, ConfigFactory }
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.{ LLMClient, LLMConnect }
import org.llm4s.types.Result

// In a Play or Pekko app this is the Config the framework already loaded.
val appConfig: Config = ConfigFactory.parseString(
  """llm4s.defaultProvider = "openai-main"
    |llm4s.providers {
    |  openai-main { provider = "openai", model = "gpt-5.6-luna" }
    |}""".stripMargin
)

val llmClient: Result[LLMClient] = for {
  settings <- Llm4sConfig.from(appConfig)
  registry <- settings.modelRegistryService()
  cfg      <- settings.defaultProvider()
  client   <- LLMConnect.getClient(cfg)(using registry)
} yield client
```

The given config takes the place of `application.conf` and nothing else changes, exactly as
`ConfigFactory.load(config)` would: JVM system properties still override it, every llm4s
module's `reference.conf` still sits beneath it - so the shared `llm4s.credentials.<id>.apiKey`
fallback (`OPENAI_API_KEY` above) and each module's defaults apply - and `${?VAR}`
substitutions are resolved against the process environment. A config that is already loaded
and resolved is accepted as is. Two `Llm4sSettings` in one JVM never see each other's
configuration. `from` returns a `Left(ConfigurationError)` when the config cannot be resolved,
such as a `${VAR}` substitution with no value.
`MCPServersConfigLoader.load(config)` and `MCPToolRegistry.fromConfig(config)` in `llm4s-mcp` read a given config
the same way (see [MCP](../guide/mcp#declaring-servers-in-applicationconf)).

`Llm4sSettings` is the one implementation of every read: each `Llm4sConfig` method calls the method of the same
name on the `Llm4sSettings` of the process-wide configuration, so the two cannot differ. Both are `@Stable`, and so
is `Llm4sConfig.from`: it takes a Typesafe `Config`, a third-party type, but it is the documented entry point at the
application edge and Typesafe Config is a core dependency.

To skip HOCON altogether - values from ciris, zio-config or your own code - see
[Configuration in Code](configuration-in-code): each provider's `fromValues` and
`ModelRegistryService.default()`.

---

## Running the samples

The repository's samples read `modules/samples/src/main/resources/application.conf`, which
defines one section, `ollama-local`, as the default, and binds three variables of its own:

| Variable | Bound by the samples' `application.conf` to |
|---|---|
| `LLM4S_PROVIDER` | `llm4s.defaultProvider` - which section to use |
| `OLLAMA_MODEL` | `llm4s.providers.ollama-local.model` (default `llama3:latest`) |
| `OLLAMA_BASE_URL` | `llm4s.providers.ollama-local.baseUrl` (default `http://localhost:11434`) |

These are the samples' bindings, not the library's: your own application reads them only if
its `application.conf` binds them.

With the default section, the model must be in your Ollama install: run `ollama pull llama3`
once, or name a model you already have (`ollama list`) with `export OLLAMA_MODEL=<model>`.

To run a sample against another provider, add a section to
`modules/samples/src/main/resources/application.local.conf` - git-ignored and included by the
samples' `application.conf` - and select it:

```hocon
# modules/samples/src/main/resources/application.local.conf
llm4s.providers {
  openai-main {
    provider = "openai"
    model    = "gpt-5.6-luna"
  }
}
```

```bash
export OPENAI_API_KEY=sk-...
export LLM4S_PROVIDER=openai-main
sbt "samples/runMain org.llm4s.samples.basic.BasicLLMCallingExample"
```

The chat-tui sample is the exception: `ChatTuiConfig` reads `LLM_MODEL=<provider>/<model>` and
the matching API-key variable itself, and falls back to `Llm4sConfig.defaultProvider()` when
`LLM_MODEL` is unset.

---

## Embeddings Configuration

LLM4S supports multiple embedding providers for RAG (Retrieval-Augmented Generation) workflows.

### Unified Format (Recommended)

Embeddings are configured separately from chat providers, under `llm4s.embeddings`. Select
the provider and model with `llm4s.embeddings.model` in `provider/model-name` form, which core's
`reference.conf` binds to `EMBEDDING_MODEL`:

```bash
# OpenAI embeddings (the same OPENAI_API_KEY the chat sections use)
EMBEDDING_MODEL=openai/text-embedding-3-small
OPENAI_API_KEY=sk-...

# Voyage AI embeddings
EMBEDDING_MODEL=voyage/voyage-3
VOYAGE_API_KEY=pa-...

# Jina AI embeddings
EMBEDDING_MODEL=jina/jina-embeddings-v3
JINA_API_KEY=jina_...

# Cohere embeddings
EMBEDDING_MODEL=cohere/embed-english-v3.0
COHERE_API_KEY=...

# Amazon Bedrock embeddings (AWS credentials, no API key)
EMBEDDING_MODEL=bedrock/amazon.titan-embed-text-v2:0
AWS_REGION=eu-west-1

# Mistral embeddings
EMBEDDING_MODEL=mistral/mistral-embed
MISTRAL_API_KEY=...

# Ollama embeddings (local, no API key needed)
EMBEDDING_MODEL=ollama/nomic-embed-text
```

The key follows the same [order](#api-keys) as a chat section's: `llm4s.embeddings.<provider>.apiKey`
if you set it, otherwise the vendor's shared `llm4s.credentials.<provider>.apiKey`. So one
`OPENAI_API_KEY` serves both OpenAI chat and OpenAI embeddings. To bill embeddings to another
account, give the block its own key:

```hocon
llm4s.embeddings.openai.apiKey = ${?OPENAI_EMBEDDINGS_API_KEY}
```

Each embedding provider comes from its module: `openai` from `llm4s-openai`, `voyage` from
`llm4s-voyage`, `jina` from `llm4s-jina`, `cohere` from `llm4s-cohere`, `bedrock` from `llm4s-bedrock`, `mistral` from `llm4s-openai-compatible` and `ollama` from `llm4s-ollama`. Without the module, the provider id fails with an error naming the
registered embedding providers.

Default base URLs are used automatically:
- OpenAI: `https://api.openai.com/v1`
- Voyage: `https://api.voyageai.com/v1`
- Jina: `https://api.jina.ai/v1`
- Cohere: `https://api.cohere.com` (the API root; the provider posts to `/v2/embed`)
- Bedrock: the runtime endpoint of `region`
- Mistral: `https://api.mistral.ai` (the API root; the provider posts to `/v1/embeddings`)
- Ollama: `http://localhost:11434`

Override base URLs if needed - each module's `reference.conf` binds a variable for it:
```bash
OPENAI_EMBEDDING_BASE_URL=https://custom.openai.com/v1   # llm4s-openai
VOYAGE_EMBEDDING_BASE_URL=https://custom.voyage.ai/v1    # llm4s-voyage
JINA_EMBEDDING_BASE_URL=https://custom.jina.ai/v1        # llm4s-jina
COHERE_EMBEDDING_BASE_URL=https://custom.cohere.com      # llm4s-cohere
MISTRAL_EMBEDDING_BASE_URL=https://custom.mistral.ai     # llm4s-openai-compatible
OLLAMA_EMBEDDING_BASE_URL=http://embeddings-host:11434   # llm4s-ollama
```

The `openai` provider posts to `<baseUrl>/embeddings`, or `<baseUrl>/v1/embeddings` when the base URL does not end
in `/v1`. For a gateway with another path, set `path`. It is added to the base URL as it is, so this one posts to
`https://gateway.example.com/serving/embeddings`:

```hocon
llm4s.embeddings.openai {
  baseUrl = "https://gateway.example.com/serving"
  path    = "/embeddings"                           # or OPENAI_EMBEDDING_PATH
}
```

### Available Models

**OpenAI:**
- `text-embedding-3-small` - Fast, cost-effective (1536 dimensions)
- `text-embedding-3-large` - Higher quality (3072 dimensions)
- `text-embedding-ada-002` - Legacy model (1536 dimensions)

**Voyage AI:**
- `voyage-3` - General purpose
- `voyage-3-large` - Higher quality
- `voyage-code-2` - Code-optimized

Voyage embeds queries and documents differently. Every request is sent with an `input_type` of `document`
or `query`, taken from the request's `purpose` (see [Queries and documents](#queries-and-documents) below).
Requests that do not say get `document`.

**Jina AI:**
- `jina-embeddings-v3` - Multilingual, 8192-token context (1024 dimensions)
- `jina-embeddings-v4` - (2048 dimensions)

Jina embeds queries and documents differently. The provider built from `EMBEDDING_MODEL` follows each
request's `purpose` (see [Queries and documents](#queries-and-documents) below): a document is sent with the
`retrieval.passage` task and a query with `retrieval.query`. To send one task whatever the request says, for
example `text-matching`, build the provider with the typed `JinaTask` setting:
`JinaEmbeddingProvider.fromConfig(config, JinaTask.TextMatching)`. An explicit task wins over the purpose.

**Cohere:**
- `embed-v4.0` - (1536 dimensions)
- `embed-english-v3.0`, `embed-multilingual-v3.0` - (1024 dimensions)
- `embed-english-light-v3.0`, `embed-multilingual-light-v3.0` - (384 dimensions)

Cohere embeds queries and documents differently. The provider built from `EMBEDDING_MODEL` follows each
request's `purpose` (see [Queries and documents](#queries-and-documents) below): a document is sent with
`input_type` `search_document` and a query with `search_query`. To send one input type whatever the request
says, for example `classification`, build the provider with the typed `CohereInputType` setting:
`CohereEmbeddingProvider.fromConfig(config, CohereInputType.Classification)`. An explicit input type wins over
the purpose. Texts are sent in requests of at most 96, Cohere's limit, and the vectors keep the model's default
size.

**Amazon Bedrock:**
- `amazon.titan-embed-text-v2:0` - (1024 dimensions, or 256 or 512)
- `cohere.embed-english-v3`, `cohere.embed-multilingual-v3` - (1024 dimensions)
- `cohere.embed-v4:0` - (1536 dimensions, or 256, 512 or 1024)

The block `llm4s.embeddings.bedrock` takes the `region`, the AWS credentials, `dimensions` and `normalize`: see
[Bedrock embeddings](../reference/providers/bedrock#embeddings).

**Google Vertex AI:**
- `gemini-embedding-001` - Default, unified multilingual model (3072 dimensions; 1 text per request on Vertex AI)
- `text-embedding-005` - English and code (768 dimensions)
- `text-multilingual-embedding-002` - Multilingual (768 dimensions)

Vertex AI embeds queries and documents differently via `task_type` (`RETRIEVAL_DOCUMENT` / `RETRIEVAL_QUERY`, see
[Queries and documents](#queries-and-documents) below). The block `llm4s.embeddings.vertexai` takes `project`,
`location` and optional `outputDimensionality`, and authenticates with OAuth2 / Application Default Credentials: see
[Vertex AI embeddings](../reference/providers/gemini#vertex-ai-embeddings).

**Mistral:**
- `mistral-embed` - Text (1024 dimensions)
- `codestral-embed` - Code (1536 dimensions)

**Ollama (local):**
- `nomic-embed-text` - General purpose (768 dimensions)
- `mxbai-embed-large` - Higher quality (1024 dimensions)
- `all-minilm` - Lightweight (384 dimensions)

**Install Ollama embedding model:**

```bash
ollama pull nomic-embed-text
```

`EMBEDDING_MODEL` is the only selector. The older `EMBEDDING_PROVIDER` variable (`llm4s.embeddings.provider`)
was removed in 0.7.0: a configuration that still sets `llm4s.embeddings.provider` and no model fails to load,
asking for `EMBEDDING_MODEL=provider/model` (see the
[migration note](https://github.com/llm4s/llm4s/blob/v1.1.0/docs/reference/migration.md#the-legacy-embedding-provider-selector-is-removed)).

### Using Embeddings in Code

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.agent.memory.LLMEmbeddingService
import org.llm4s.model.ModelRegistryService

// Core logic depends on injected service
class RAGService(embeddingService: LLMEmbeddingService) {
  def processDocuments(docs: Seq[String]): Unit = {
    // Use embeddingService...
  }
}

// Configuration boundary
object RAGApplication extends App {
  val startup = for {
    // 1. Load config
    cfg      <- Llm4sConfig.embeddings()
    model    <- Llm4sConfig.textEmbeddingModel() // the same model, with its dimensions
    registry <- Llm4sConfig.modelRegistryService()
    given ModelRegistryService = registry

    // 2. Build dependencies
    client <- EmbeddingClient.from(cfg)
    
    // 3. Create service
    service = LLMEmbeddingService(client, model)
  } yield new RAGService(service)

  startup.fold(
    err => println(s"Startup failed: $err"),
    service => println("RAG Service started successfully")
  )
}
```

### Queries and documents

Several embedding models embed a search query differently from a document, so a query only finds what was
indexed if the two were embedded on matching sides. An `EmbeddingRequest` says which it is with its `purpose`:

```scala
import org.llm4s.llmconnect.model.{ EmbeddingRequest, InputPurpose }

val indexing  = EmbeddingRequest(chunks, model)                            // a document: the default
val searching = EmbeddingRequest(Seq(question), model, InputPurpose.Query) // a query
```

Each provider maps the purpose onto its own parameter:

| Provider | `Document` | `Query` |
|---|---|---|
| Voyage | `input_type` `document` | `input_type` `query` |
| Jina | `task` `retrieval.passage` | `task` `retrieval.query` |
| Cohere, Cohere on Bedrock | `input_type` `search_document` | `input_type` `search_query` |
| Vertex AI | `task_type` `RETRIEVAL_DOCUMENT` | `task_type` `RETRIEVAL_QUERY` |
| OpenAI, Ollama, Mistral, Titan on Bedrock | nothing sent: these models embed both alike | nothing sent |

`RAG` and the benchmark `RAGPipeline` already do this: what they ingest is embedded as documents and the
question they answer as a query. Code that does not say keeps embedding documents.

- **An explicit setting wins.** A Jina task, a Cohere input type, or a Vertex AI task type passed to the provider's
  `fromConfig` is sent for every request, whatever its purpose, because it can be one the purpose cannot express
  (`text-matching`, `classification`, `clustering`, `SEMANTIC_SIMILARITY`, `CODE_RETRIEVAL_QUERY`, ...).
- **Caching keeps the two apart.** `CachedEmbeddingClient`'s key includes the request's purpose, so a
  query and a document with the same text never share an entry (see the [caching guide](../guide/caching)).

### System Properties (Alternative)

When running via sbt, use system properties for reliable configuration:

```bash
sbt -Dllm4s.embeddings.model=ollama/nomic-embed-text \
    "run"
```

---

## Tracing Configuration

### Console Tracing (Development)

```bash
TRACING_MODE=console
```

Console tracing is the default. It prints each event to stdout as metadata only - event type, model, ids, tool
names, durations, token counts and costs - and withholds queries, model output, tool input/output, custom event data
and error messages (`Query: [withheld: 42 chars]`). To print those too, while developing:

```bash
LLM4S_TRACING_CONSOLE_CAPTURE_CONTENT=true   # llm4s.tracing.console.captureContent = true
```

Keep it off wherever stdout is collected into logs; see [Data protection](../guide/data-protection).

### Langfuse (Production)

Langfuse tracing needs the `llm4s-observability` module on the classpath:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-observability" % "<version>"
```

```bash
TRACING_MODE=langfuse
LANGFUSE_PUBLIC_KEY=pk-lf-...
LANGFUSE_SECRET_KEY=sk-lf-...
LANGFUSE_URL=https://cloud.langfuse.com
```

That module's `reference.conf` binds the `LANGFUSE_*` variables under
`llm4s.tracing.langfuse`, so they can equally be set there in `application.conf`. Both keys are
required: without one, `Tracing.fromSettings` returns a `ConfigurationError` naming
`llm4s.tracing.langfuse.publicKey (LANGFUSE_PUBLIC_KEY)` and/or `secretKey`. Without the module, `TRACING_MODE=langfuse` gives
an error naming the `llm4s-observability` artifact.

Traces are private to your Langfuse project. `llm4s.tracing.langfuse.public = true` (no variable
is bound to it) sends them public instead: readable, messages included, by anyone holding a
trace's URL.

Get keys from [Langfuse](https://langfuse.com):

1. Sign up at langfuse.com
2. Create a project
3. Navigate to Settings → API Keys
4. Copy public and secret keys


### OpenTelemetry

OpenTelemetry provides distributed tracing for observability across your infrastructure.

**Setup:**

```bash
TRACING_MODE=opentelemetry
OTEL_SERVICE_NAME=llm4s-agent
OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4317
```

OpenTelemetry tracing needs the `llm4s-observability-otel` module on the classpath.

**Settings** (`llm4s.tracing.mode` is bound in core's `reference.conf`, the rest in `llm4s-observability-otel`'s):

| Config key | Variable | Default | Description |
|----------|----------|---------|-------------|
| `llm4s.tracing.mode` | `TRACING_MODE` | `console` | Must be `opentelemetry` |
| `llm4s.tracing.opentelemetry.serviceName` | `OTEL_SERVICE_NAME` | `llm4s-agent` | Service name for trace identification |
| `llm4s.tracing.opentelemetry.endpoint` | `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | OpenTelemetry Collector endpoint; with `http/protobuf`, the full URL |
| `llm4s.tracing.opentelemetry.protocol` | `OTEL_EXPORTER_OTLP_PROTOCOL` | `grpc` | `grpc` or `http/protobuf`; any other value is an error |
| `llm4s.tracing.opentelemetry.headers` | (none) | (empty) | Headers sent with every export |
| `llm4s.tracing.opentelemetry.captureContent` | `OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT` | `false` | Record prompts and completions as `gen_ai.input.messages` / `gen_ai.output.messages`, registered credentials scrubbed |

To export over OTLP/HTTP, for a collector or a proxy that does not take gRPC, set the protocol and the endpoint
together. The endpoint is the full URL, path included: the OpenTelemetry SDK appends `/v1/traces` to
`OTEL_EXPORTER_OTLP_ENDPOINT`, but llm4s uses it as given, and logs a warning at startup if it has no path.

```bash
TRACING_MODE=opentelemetry
OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf
OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4318/v1/traces
```

llm4s builds the OTLP exporter itself, so the OpenTelemetry SDK's own
`OTEL_EXPORTER_OTLP_HEADERS` variable is **not** read. Set headers in `application.conf`,
binding secrets as usual:

```hocon
llm4s.tracing.opentelemetry.headers {
  Authorization = ${?OTEL_AUTH_HEADER}   # e.g. "Bearer <token>"
}
```

**Example Configuration:**

```bash
# Local Jaeger (via Docker)
TRACING_MODE=opentelemetry
OTEL_SERVICE_NAME=llm4s-agent
OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4317

# Cloud Provider with Authentication
TRACING_MODE=opentelemetry
OTEL_SERVICE_NAME=llm4s-runner
OTEL_EXPORTER_OTLP_ENDPOINT=https://otel-collector.example.com:4317
OTEL_AUTH_HEADER="Bearer sk-otel-token"   # bound by the headers block above
```

**Spans Generated** (names and attributes follow the OpenTelemetry GenAI semantic conventions; an excerpt):

```
Span: chat gpt-5.6-terra
  ├─ gen_ai.operation.name: chat
  ├─ gen_ai.provider.name: openai
  ├─ gen_ai.request.model: gpt-5.6-terra
  ├─ gen_ai.usage.input_tokens: 150
  └─ gen_ai.usage.output_tokens: 50

Span: execute_tool web_search
  ├─ gen_ai.tool.name: web_search
  ├─ duration_ms: 1234
  └─ success: true

Span: invoke_agent assistant
  ├─ gen_ai.operation.name: invoke_agent
  ├─ status: completed
  ├─ message_count: 5
  ├─ gen_ai.usage.input_tokens: 420
  └─ gen_ai.usage.output_tokens: 96
```

Prompts, completions and tool arguments are recorded only with `captureContent` (below).

**Setting Up Jaeger (Local Development):**

```bash
# Start Jaeger all-in-one
docker run -d \
  -p 6831:6831/udp \
  -p 6832:6832/udp \
  -p 5778:5778 \
  -p 16686:16686 \
  -p 14268:14268 \
  -p 14250:14250 \
  -p 9411:9411 \
  jaegertracing/all-in-one:latest

# Configure LLM4S
export TRACING_MODE=opentelemetry
export OTEL_SERVICE_NAME=llm4s-dev
export OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4317

# View traces at http://localhost:16686
```

**Code Usage:**

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.trace.{ TraceEvent, Tracing }
import org.llm4s.types.ProviderModelTypes.ModelName

// Build the tracer that llm4s.tracing.mode selects. fromSettings fails if the mode's
// backend - here llm4s-observability-otel - is not on the classpath. To run untraced
// instead, write the fallback here: Tracing.fromSettings(settings).getOrElse(new NoOpTracing()).
val result = for {
  settings <- Llm4sConfig.tracing()
  tracer   <- Tracing.fromSettings(settings)
  _        <- tracer.traceEvent(TraceEvent.CustomEvent("query_received", ujson.Obj("tools" -> 1)))
  _        <- tracer.traceTokenUsage(usage, ModelName("gpt-5.6-terra"), "completion")
  _         = tracer.close() // always shut down to flush pending spans
} yield ()
```

### Trace files (no tracing service)

`TRACING_MODE=file` writes every trace to a local file as OTLP JSON Lines, so you can capture and inspect what a run
did with nothing else running ([#2948](https://github.com/llm4s/llm4s/issues/2948)). It is served by
`llm4s-observability-otel`, from the same spans as the `opentelemetry` mode.

```bash
TRACING_MODE=file
LLM4S_TRACE_DIR=./llm4s-traces                             # the default
OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT=true    # optional: record prompts and completions too
```

**Message content is off by default** - the files are plain text on disk - and one setting turns it on:
`llm4s.tracing.file.captureContent = true`, or the variable above. With it, model calls traced through
`TracingLLMClient` carry their prompts and completions, and `ToolExecuted` events their input and output, with every
credential llm4s holds scrubbed, as in [OpenTelemetry](#opentelemetry). An agent run's own spans carry no message content in either mode.

| Config key | Variable | Default | Description |
|----------|----------|---------|-------------|
| `llm4s.tracing.mode` | `TRACING_MODE` | `console` | Must be `file` |
| `llm4s.tracing.file.dir` | `LLM4S_TRACE_DIR` | `llm4s-traces` (relative to the working directory) | The trace directory, created on demand |
| `llm4s.tracing.file.serviceName` | `OTEL_SERVICE_NAME` | `llm4s-agent` | `service.name` on every span's resource |
| `llm4s.tracing.file.captureContent` | `OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT` | `false` | Record message content, registered credentials scrubbed |

**What goes where.** A placed trace - an agent run and everything under it, delegated child runs included - is
appended to `<dir>/<trace-id>.jsonl`, named by its 32-hex-character trace id, one line per span as each span ends, so
the file grows while the run runs. Two processes that share the directory and a trace append to the same file. An
event with no placement - an embedding call, a model call made outside an agent, a cache hit - is a trace of its own,
so rather than one file each, a tracing instance appends all of them to one
`<dir>/unplaced-<yyyyMMddTHHmmssZ>-<8 hex>.jsonl`, named by when the tracing started; each span in it keeps its own
trace id. A directory that cannot be created, or is not a writable directory, makes `Tracing.fromSettings` return a
`ConfigurationError`.

Each line is one OTLP/JSON `ExportTraceServiceRequest` (the shape of the
[OpenTelemetry file exporter](https://opentelemetry.io/docs/specs/otel/protocol/file-exporter/)'s `TracesData`):
the resource, the `org.llm4s` scope and the spans, with hex trace and span ids, integer enums and 64-bit integers as
strings. Any tool that reads OTLP JSON can read a file, and a collector can replay it. One line, wrapped here:

```json
{"resourceSpans":[{"resource":{"attributes":[{"key":"service.name","value":{"stringValue":"llm4s-agent"}},
  {"key":"telemetry.sdk.language","value":{"stringValue":"java"}}, ...]},
 "scopeSpans":[{"scope":{"name":"org.llm4s","attributes":[]},"spans":[{"traceId":"503a5152f54a37fc9996c1c20f7cbd18",
  "spanId":"7ed1cf6553a22979","parentSpanId":"1dd2f34725c5d86b","name":"chat gpt-x","kind":3,
  "startTimeUnixNano":"1795600800010000000","endTimeUnixNano":"1795600800850000000",
  "attributes":[{"key":"gen_ai.operation.name","value":{"stringValue":"chat"}},
   {"key":"gen_ai.usage.input_tokens","value":{"intValue":"12"}}, ...],
  "events":[],"links":[],"status":{},"flags":769}],"schemaUrl":"https://opentelemetry.io/schemas/1.37.0"}]}]}
```

Each line is written whole: appends are serialised within the JVM and take an exclusive lock on the file where the
file system supports one, so processes appending to one file do not interleave inside a line. There is no rotation
or retention: delete old files yourself.

In code, without configuration:

```scala
import java.nio.file.Paths
import org.llm4s.llmconnect.config.FileTracingConfig
import org.llm4s.trace.OpenTelemetryTracing

val tracing = OpenTelemetryTracing.toFiles(
  FileTracingConfig(Paths.get("traces")).withCaptureContent(true)
) // Result[OpenTelemetryTracing]; close() it when done
```

### Other tracing backends

`console` and `none` are built into `llm4s-core`; every other mode is served by a
`org.llm4s.trace.spi.TracingBackend` that a module registers in
`META-INF/services/org.llm4s.trace.spi.TracingBackend` - `langfuse` by `llm4s-observability`,
`opentelemetry` and `file` by `llm4s-observability-otel`. A mode llm4s has no name for, such as
`TRACING_MODE=datadog`, is read as `TracingMode.Named("datadog")` and goes to whichever backend
declares that mode, or declares it as an alias (`otel` is an alias `llm4s-observability-otel`'s
backend declares; core knows none). With no such backend, `Tracing.fromSettings` returns an error
listing the available modes. For `langfuse` and `opentelemetry` the error also names the module to
add, since llm4s knows which of its own modules serves them:

```text
Tracing mode 'opentelemetry' is configured but no TracingBackend for it is on the classpath.
Add the 'org.llm4s' %% 'llm4s-observability-otel' dependency. Available modes: console, noop.
```

That hint is only a message: dispatch never consults it, and a third-party mode needs no entry in
it. See the
[observability guide](../guide/observability/tracing#adding-a-tracing-backend) to write one.

### Disable Tracing

```bash
TRACING_MODE=none
```

---

## Environment variables llm4s reads

These are the variables bound by a `${?VAR}` in some llm4s module's `reference.conf`, so they
work without any configuration of your own. Each sets the config key beside it, which you can
also set in `application.conf` or with `-D`.

The [Configuration keys](../reference/configuration-keys) reference lists every `llm4s.*` key a
module's `reference.conf` defines, with its type, default, variable, artifact and meaning. It is
generated from the `reference.conf` files, so it is never out of date.

| Variable | Config key | Bound by |
|---|---|---|
| `TRACING_MODE` | `llm4s.tracing.mode` (`console` - the default - or `none`, both built in; `langfuse`, `opentelemetry`, `file`, or the mode of any other `TracingBackend` on the classpath) | `llm4s-core` |
| `LANGFUSE_URL`, `LANGFUSE_PUBLIC_KEY`, `LANGFUSE_SECRET_KEY`, `LANGFUSE_ENV`, `LANGFUSE_RELEASE`, `LANGFUSE_VERSION` | `llm4s.tracing.langfuse.*` | `llm4s-observability` |
| `OTEL_SERVICE_NAME`, `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_EXPORTER_OTLP_PROTOCOL` | `llm4s.tracing.opentelemetry.serviceName`, `.endpoint`, `.protocol`; `OTEL_SERVICE_NAME` also `llm4s.tracing.file.serviceName` | `llm4s-observability-otel` |
| `OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT` | `llm4s.tracing.opentelemetry.captureContent` and `llm4s.tracing.file.captureContent` (`false` by default: spans carry no prompt or completion content) | `llm4s-observability-otel` |
| `LLM4S_TRACE_DIR` | `llm4s.tracing.file.dir` (`llm4s-traces` by default), the directory `TRACING_MODE=file` writes trace files to | `llm4s-observability-otel` |
| `EMBEDDING_MODEL` | `llm4s.embeddings.model` | `llm4s-core` |
| `LLM4S_TRACING_CONSOLE_CAPTURE_CONTENT` | `llm4s.tracing.console.captureContent` (`false` by default: console tracing prints no prompt or completion content) | `llm4s-core` |
| `LLM4S_EXCHANGE_LOGGING_ENABLED`, `LLM4S_EXCHANGE_LOGGING_DIR` | `llm4s.exchangeLogging.*` | `llm4s-core` |
| `HTTPS_PROXY`, `NO_PROXY`, `LLM4S_PROXY_USER`, `LLM4S_PROXY_PASSWORD` | `llm4s.http.proxy.url`, `.nonProxyHosts`, `.username`, `.password` ([Corporate networks](#corporate-networks-a-proxy-and-a-custom-ca)) | `llm4s-core` |
| `LLM4S_TRUSTSTORE`, `LLM4S_TRUSTSTORE_PASSWORD`, `LLM4S_KEYSTORE`, `LLM4S_KEYSTORE_PASSWORD` | `llm4s.http.tls.trustStore`, `.trustStorePassword`, `.keyStore`, `.keyStorePassword` | `llm4s-core` |
| `LLM4S_MODEL_REGISTRY_RESOURCE`, `LLM4S_MODEL_REGISTRY_FILE`, `LLM4S_MODEL_REGISTRY_URL` | `llm4s.modelRegistry.*` | `llm4s-core` |
| `WORKSPACE_DIR`, `WORKSPACE_IMAGE`, `WORKSPACE_PORT` | `llm4s.workspace.*` | `llm4s-workspace-client` |
| `BRAVE_SEARCH_API_KEY`, `EXA_API_KEY` and the other `BRAVE_*`, `EXA_*` variables, `DUCK_DUCK_GO_SEARCH_API_URL` | `llm4s.tools.*` | `llm4s-agent-tools` |
| `OPENAI_API_KEY` | `llm4s.credentials.openai.apiKey` (OpenAI chat sections and embeddings) | `llm4s-openai` |
| `AZURE_OPENAI_API_KEY` | `llm4s.credentials.azure.apiKey` | `llm4s-openai` |
| `REQUESTY_API_KEY` | `llm4s.credentials.requesty.apiKey` | `llm4s-openai` |
| `ANTHROPIC_API_KEY` | `llm4s.credentials.anthropic.apiKey` | `llm4s-anthropic` |
| `GOOGLE_API_KEY`, else `GEMINI_API_KEY` | `llm4s.credentials.gemini.apiKey` | `llm4s-gemini` |
| `DEEPSEEK_API_KEY`, `ZAI_API_KEY`, `OPENROUTER_API_KEY`, `MISTRAL_API_KEY`, `XAI_API_KEY` | `llm4s.credentials.<provider>.apiKey` | `llm4s-openai-compatible` |
| `COHERE_API_KEY` | `llm4s.credentials.cohere.apiKey` (Cohere chat, the Cohere reranker and Cohere embeddings) | `llm4s-openai-compatible`, `llm4s-rag`, `llm4s-cohere` |
| `VOYAGE_API_KEY` | `llm4s.credentials.voyage.apiKey` | `llm4s-voyage` |
| `JINA_API_KEY` | `llm4s.credentials.jina.apiKey` | `llm4s-jina` |
| `PERPLEXITY_API_KEY` | `llm4s.credentials.perplexity.apiKey` | `llm4s-perplexity` |
| `WATSONX_API_KEY` | `llm4s.credentials.watsonx.apiKey` | `llm4s-watsonx` |
| `SPEECH_TTS_MODEL`, `SPEECH_TTS_VOICE`, `SPEECH_STT_MODEL` | `llm4s.speech.tts.model`, `.tts.voice`, `.stt.model` (`provider/model`, for example `openai/tts-1`) | `llm4s-speech` |
| `OPENAI_API_KEY`, `OPENAI_SPEECH_BASE_URL`; `ELEVENLABS_API_KEY`, `ELEVENLABS_BASE_URL`, `ELEVENLABS_MODEL_ID`; `AZURE_SPEECH_KEY`, `AZURE_SPEECH_REGION`, `AZURE_SPEECH_TTS_BASE_URL`, `AZURE_SPEECH_STT_BASE_URL` | the keys to `llm4s.credentials.openai.apiKey`, `.elevenlabs.apiKey` and `.azure-speech.apiKey`; the rest to `llm4s.speech.openai.*`, `llm4s.speech.elevenlabs.*`, `llm4s.speech.azure.*` | `llm4s-speech` |
| `TYPESAFE_API_KEY` | `llm4s.credentials.typesafe.apiKey` (the Jev decision client) | `llm4s-jev` |
| `TYPESAFE_BASE_URL`, `TYPESAFE_DEFAULT_MODEL` | `llm4s.jev.baseUrl`, `llm4s.jev.model` | `llm4s-jev` |
| `OPENAI_EMBEDDING_BASE_URL`, `OPENAI_EMBEDDING_PATH` | `llm4s.embeddings.openai.baseUrl`, `.path` | `llm4s-openai` |
| `VOYAGE_EMBEDDING_BASE_URL` | `llm4s.embeddings.voyage.baseUrl` | `llm4s-voyage` |
| `JINA_EMBEDDING_BASE_URL` | `llm4s.embeddings.jina.baseUrl` | `llm4s-jina` |
| `COHERE_EMBEDDING_BASE_URL` | `llm4s.embeddings.cohere.baseUrl` | `llm4s-cohere` |
| `AWS_REGION` | `llm4s.embeddings.bedrock.region` (a chat section binds it itself) | `llm4s-bedrock` |
| `MISTRAL_EMBEDDING_BASE_URL` | `llm4s.embeddings.mistral.baseUrl` | `llm4s-openai-compatible` |
| `OLLAMA_EMBEDDING_BASE_URL` | `llm4s.embeddings.ollama.baseUrl` | `llm4s-ollama` |
| `RERANK_PROVIDER`, `COHERE_RERANK_BASE_URL`, `COHERE_RERANK_MODEL` | `llm4s.rerank.*`, read by `RerankerConfigLoader` | `llm4s-rag` |
| `LLM4S_CHECKPOINTER` | `llm4s.agent.checkpointer.kind` (`memory` - the default, built in - `sqlite`, `postgres`, or the kind of any other `CheckpointerBackend` on the classpath) | `llm4s-agent` |
| `LLM4S_RUNTIME_LABEL` | `llm4s.agent.runtime.claims.label` (names the runtime holding a thread's claim in the logs) | `llm4s-agent` |
| `LLM4S_WORKER_LABEL` | `llm4s.agent.worker.label` (names an `AgentWorker` in its queue leases and logs) | `llm4s-agent` |
| `LLM4S_CHECKPOINTER_SQLITE_PATH` | `llm4s.agent.checkpointer.sqlite.path` | `llm4s-agent-checkpoint-sqlite` |
| `LLM4S_CHECKPOINTER_POSTGRES_URL`, `LLM4S_CHECKPOINTER_POSTGRES_USER`, `LLM4S_CHECKPOINTER_POSTGRES_PASSWORD` | `llm4s.agent.checkpointer.postgres.url`, `.user`, `.password` | `llm4s-agent-checkpoint-postgres` |
| `PGVECTOR_HOST`, `PGVECTOR_PORT`, `PGVECTOR_DATABASE`, `PGVECTOR_USER`, `PGVECTOR_PASSWORD`, `PGVECTOR_TABLE`, ... | `llm4s.rag.permissions.pg.*` | `llm4s-rag` |
| `CHROMA_URL`, `CHROMA_TENANT`, `CHROMA_DATABASE`, `CHROMA_COLLECTION`, `CHROMA_AUTH_TOKEN` | `llm4s.vectorstore.chroma.*`, read by `ChromaVectorStoreConfigLoader` | `llm4s-vectorstore-chroma` |
| `ELASTICSEARCH_URL`, `ELASTICSEARCH_INDEX`, `ELASTICSEARCH_API_KEY`, `ELASTICSEARCH_USERNAME`, `ELASTICSEARCH_PASSWORD` | `llm4s.vectorstore.elasticsearch.*`, read by `ElasticsearchVectorStoreConfigLoader` | `llm4s-vectorstore-elasticsearch` |
| `OPENSEARCH_URL`, `OPENSEARCH_INDEX`, `OPENSEARCH_USERNAME`, `OPENSEARCH_PASSWORD`, `OPENSEARCH_TOKEN` | `llm4s.vectorstore.opensearch.*`, read by `OpenSearchVectorStoreConfigLoader` | `llm4s-vectorstore-elasticsearch` |
| `REDIS_HOST`, `REDIS_PORT`, `REDIS_TLS`, `REDIS_USERNAME`, `REDIS_PASSWORD`, `REDIS_VECTOR_INDEX` | `llm4s.vectorstore.redis.*`, read by `RedisVectorStoreConfigLoader` | `llm4s-vectorstore-redis` |

**Not read by llm4s** unless your `application.conf` binds them: `LLM_MODEL`, `LLM4S_PROVIDER`,
every chat provider's endpoint and model variable (`AZURE_API_BASE`, `AZURE_API_VERSION`,
`OPENAI_BASE_URL`, `OLLAMA_BASE_URL`, ...), `AZURE_API_KEY` (the Azure key is
`AZURE_OPENAI_API_KEY`, the openai SDK's name), `CO_API_KEY`, anything for the generic
`openai-compatible` provider, and `OTEL_EXPORTER_OTLP_HEADERS`. A shared key sets only `apiKey`:
`baseUrl`, `endpoint`, `model` and `apiVersion` always come from the section. `LLM_MODEL` was
removed with legacy single-provider loading in [#903](https://github.com/llm4s/llm4s/issues/903).

The embeddings sample's variables - `EMBEDDING_INPUT_PATH`, `EMBEDDING_INPUT_PATHS`, `EMBEDDING_QUERY`, `CHUNK_SIZE`,
`CHUNK_OVERLAP`, `CHUNKING_ENABLED`, `MAX_ROWS_PER_FILE`, `TOP_DIMS_PER_ROW`, `GLOBAL_TOPK`, `SHOW_GLOBAL_TOP`, `COLOR`,
`TABLE_WIDTH`, `ENABLE_EXPERIMENTAL_STUBS` and `LLM4S_EMBEDDINGS_LOCAL_{IMAGE,AUDIO,VIDEO}_MODEL` - are bound by the
samples' own `application.conf` under `llm4s.samples.embeddings`, not by a library module
([#2265](https://github.com/llm4s/llm4s/issues/2265)).

The example agent service's variables - `PORT`, `LLM4S_SERVICE_MODEL`, `LLM4S_SERVICE_TOOL_DELAY` and
`LLM4S_SERVICE_METRICS` - are bound by `modules/deploy-service`'s own `reference.conf` (unpublished) under
`llm4s.deploy-service`; see [`deploy/README.md`](https://github.com/llm4s/llm4s/blob/main/deploy/README.md).

---

## Environment-specific configuration

Keep the provider structure in HOCON and inject secrets from the environment. One
`application.conf` can serve every environment, since only the selected section's variables need
to be set, or you can keep one file per environment:

```hocon
# src/main/resources/application.conf - development
llm4s {
  defaultProvider = "ollama-local"
  providers {
    ollama-local {
      provider = "ollama"
      model    = "llama3.2"
      baseUrl  = "http://localhost:11434"
    }
  }
  tracing.mode = "console"
}
```

```hocon
# src/main/resources/prod.conf - production
include "application.conf"

llm4s {
  providers = null                     # drop the development sections
  defaultProvider = "claude"
  providers {
    claude {
      provider = "anthropic"
      model    = "claude-sonnet-5-5"
      apiKey   = ${?ANTHROPIC_API_KEY}   # explicit in production: which account this bills
    }
  }
  tracing.mode = "langfuse"            # llm4s-observability; LANGFUSE_PUBLIC_KEY / LANGFUSE_SECRET_KEY from the environment
}
```

```bash
java -Dconfig.resource=prod.conf -jar app.jar
```

`providers = null` matters: without it the included `ollama-local` section would stay, and be
validated, in production.

---

## Configuration Best Practices

### ✅ DO

1. **Keep secrets in environment variables** - the vendor's own variable (`OPENAI_API_KEY`), or
   one you bind with `apiKey = ${?VAR}` in a section; in production, give each section its own
2. **Keep structure in `application.conf`**: provider sections, models, defaults
3. **Add `.env` files to `.gitignore`** if you use them to export variables
4. **Use different configs** for dev/staging/prod
5. **Validate configuration** at startup

```scala
import org.llm4s.config.Llm4sConfig

object ApplicationBoundary {
  def validateAndStart(): Unit = {
    // Fail fast at startup if config is invalid
    Llm4sConfig.defaultProvider().fold(
      error => {
        Console.err.println(s"FATAL: Configuration error: ${error.formatted}")
        System.exit(1)
      },
      config => {
        println(s"Configuration loaded for model: ${config.model}")
        // startApplication(config)
      }
    )
  }
}
```

### ❌ DON'T

1. **Don't hardcode API keys** in source code or `application.conf`
2. **Don't commit .env files** to version control
3. **Don't use System.getenv() directly** (use Llm4sConfig)
4. **Don't mix production keys** in development
5. **Don't skip validation** - fail fast on bad config

---

## Validation Example

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.model.ModelRegistryService

object ValidateConfig extends App {
  println("Validating LLM4S configuration...")

  // Perform validation at the application edge
  val validationResult = for {
    providerConfig <- Llm4sConfig.defaultProvider()
    registry       <- Llm4sConfig.modelRegistryService()
    given ModelRegistryService = registry
    client <- LLMConnect.getClient(providerConfig)
  } yield (providerConfig, client)

  validationResult match {
    case Right((config, client)) =>
      println(s"✅ Model: ${config.model}")
      println(s"✅ Provider: ${config.getClass.getSimpleName}")
      println(s"✅ Client ready: ${client.getClass.getSimpleName}")
      println("✅ Configuration valid!")

    case Left(error) =>
      Console.err.println(s"❌ Configuration error: ${error.formatted}")
      System.exit(1)
  }
}
```

---

## Troubleshooting

### Problem: "missing required fields: apiKey"

**Symptoms:**
```
ConfigurationError: Provider 'openai-main' (provider = openai) is missing required fields:
  - apiKey: set OPENAI_API_KEY, or set apiKey under llm4s.providers.openai-main in application.conf
```

**Root causes:**
1. Neither the vendor's variable (`OPENAI_API_KEY`) nor a section `apiKey` is set in this process
2. The provider's module is missing, so nothing binds its variable (see the table in
   [Named provider sections](#named-provider-sections))
3. The section binds its own variable (`apiKey = ${?OTHER_VAR}`) that is unset, and the
   vendor's variable is unset too
4. `.env` file not loaded in the shell that starts the JVM

The error names the section it is about, and only a section being loaded is validated. If it
names a section you did not ask for, check `llm4s.defaultProvider` (and any
`-Dllm4s.defaultProvider` override): that is the section `defaultProvider()` loads. The one
call that validates every section is `Llm4sConfig.providerConfigs()`, which reports each separately.

**Debug steps:**
```bash
# Is the vendor's variable set in this shell?
echo $OPENAI_API_KEY

# Does the section set a key of its own? (an apiKey line wins over OPENAI_API_KEY)
grep -n apiKey src/main/resources/application.conf
```

### Problem: "Configured provider '...' was not found"

**Symptoms:**
```
ConfigurationError: Configured provider 'openai-main' was not found
```

**Fix:** `llm4s.defaultProvider` (or the name passed to `Llm4sConfig.provider(...)`) must
match a section name exactly. Check for a typo, and for an `LLM4S_PROVIDER`-style override
selecting a section this file does not define. If `llm4s.defaultProvider` is absent
altogether, `defaultProvider()` fails with "No default provider configured under
llm4s.defaultProvider" - set it, or call `Llm4sConfig.provider(ProviderName("<name>"))`.

### Problem: "Unknown provider" / provider not registered

**Symptoms:** an error naming `llm4s.providers.<name>.provider` and listing the registered
providers.

**Fix:** the section's `provider = "..."` id comes from a module that is not on the classpath.
Add it (see the table in [Named provider sections](#named-provider-sections)), or fix the id's
spelling.

### Problem: "Configuration not loading from application.conf"

**Symptoms:** `defaultProvider()` behaves as if your sections were not there.

**Debug:**
```scala
import com.typesafe.config.ConfigFactory

val config = ConfigFactory.load()
println(config.hasPath("llm4s.defaultProvider"))    // Should be true
println(config.getString("llm4s.defaultProvider"))  // Should name your section
```

**Common causes:**
- application.conf not in `src/main/resources/` (or not on the runtime classpath)
- `-Dconfig.file` / `-Dconfig.resource` pointing somewhere else
- HOCON syntax error (missing quotes, wrong nesting)
- A `-D` system property overriding the key (system properties have the highest precedence)

### Problem: "Provider mismatch"

**Symptoms:**
```
import org.llm4s.error.AuthenticationError

Left(AuthenticationError("Invalid API key"))
```

**Root cause:** the section's own `apiKey` binds a variable holding another provider's key, or
the vendor's variable holds the wrong key. The INFO line `llm4s.providers.<name>: API key from
<path>` says which place the key came from.

```hocon
# ❌ Wrong: an OpenAI section reading the Anthropic key
openai-main {
  provider = "openai"
  model    = "gpt-5.6-terra"
  apiKey   = ${?ANTHROPIC_API_KEY}
}
```

### Problem: "Rate limiting / 429 errors"

**Symptoms:**
```
import org.llm4s.error.RateLimitError

Left(RateLimitError("Rate limit exceeded"))
```

**Solutions:**

1. **Retry with backoff:** wrap the client in `ReliableClient`, which retries a recoverable error such as a
   `RateLimitError` (honouring the provider's `Retry-After`), and adds a circuit breaker and a deadline. Build it
   once and keep it, as every `LLMClient`:
```scala
import scala.concurrent.duration._
import org.llm4s.llmconnect.LLMClient
import org.llm4s.reliability.{ ReliabilityConfig, ReliableClient, RetryPolicy }

def reliable(client: LLMClient): LLMClient =
  ReliableClient(
    client,
    "openai-main",
    ReliabilityConfig(retryPolicy = RetryPolicy.exponentialBackoff(maxAttempts = 4, baseDelay = 2.seconds))
  )
```
   See the [fallback recipe](/examples/cookbook/fallback) for a second provider when the first still fails.

2. **Use a cheaper model for testing** - change the section's `model`:
```hocon
openai-main {
  provider = "openai"
  model    = "gpt-5.6-luna"   # development; gpt-5.6-terra in production
}
```

3. **Switch to Ollama for development** - point `llm4s.defaultProvider` at an
   `ollama-local` section (see [Switching providers](#switching-providers)); free, no rate limits.

### Problem: "Slow responses or timeouts"

**Symptoms:** Requests take 30+ seconds or timeout.

**Solutions:**

1. **Raise (or lower) the timeouts.** Each client has a default (see [Timeouts](#timeouts)):
   two minutes for a completion, and five or ten minutes for a stream. A section's
   `timeouts { request = 5m, stream = 20m }` block changes them per provider.

2. **Use streaming for long responses:**
```scala
// Non-streaming: waits for full response
client.complete(Conversation(Seq(UserMessage("Your query"))))

// Streaming: get tokens as they arrive
client.streamComplete(Conversation(Seq(UserMessage("Your query"))))(chunk => chunk.contentDelta.foreach(print))
```

3. **Reduce response length:**
```scala
client.complete(
  Conversation(Seq(UserMessage("Your query"))),
  CompletionOptions().withMaxTokens(500)  // Limit response length
)
```

### Problem: "OutOfMemoryError with embeddings"

**Symptoms:** JVM crashes when processing large document collections.

**Solutions:**

1. **Batch embeddings instead of loading all at once:**
```scala
import org.llm4s.llmconnect.model.EmbeddingRequest

val documents: List[String] = loadDocuments()
val batchSize = 100

val embeddings = documents.grouped(batchSize).flatMap { batch =>
  embedder.embed(EmbeddingRequest(batch, embeddingModel)) match {
    case Right(response) => response.embeddings
    case Left(err) =>
      println(s"Batch failed: $err")
      List.empty
  }
}.toList
```

2. **Increase JVM heap:**
```bash
export SBT_OPTS="-Xmx4G -Xss4M"
sbt run
```

3. **Use a local embedding model (smaller memory footprint):**
```bash
EMBEDDING_MODEL=ollama/nomic-embed-text
```

---

## Next Steps

Configuration complete! Now you can:

1. **[Explore features →](next-steps)** - Dive into agents, tools, and more
2. **[Browse examples →](/examples/)** - See configuration in action
3. **[User guide →](../guide/basic-usage)** - Learn core concepts
4. **[Observability →](../guide/observability)** - Set up tracing

---

## Additional Resources

- **[Llm4sConfig API](/api/#entry-points)** - Detailed API documentation
- **[Environment variables llm4s reads](#environment-variables-llm4s-reads)** - Complete list
- **[Production Guide](../guide/production-deployment)** - Production best practices
- **[Discord Community](https://discord.gg/4uvTPn6qww)** - Get help with configuration

---

**Ready to build?** [Explore what's next →](next-steps)
