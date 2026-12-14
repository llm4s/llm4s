---
layout: page
title: "0.4.1 to 0.5.0 in detail: configuration"
description: "The per-change notes for 0.5.0 configuration: named provider sections, shared vendor credentials and embedding config."
search_title: "LLM4S 0.5.0 configuration migration notes"
parent: Migrations
nav_order: 63
cites_issues: all
type: upgrade
---

# 0.4.1 to 0.5.0 in detail: configuration
{: .no_toc }

The per-change detail behind [Upgrading from 0.4.1 to 0.5.0](0-4-1-to-0-5-0), for configuration and credentials. Start
from that page: it is grouped by what you use and links here.
{: .fs-6 .fw-300 }

## On this page
{: .no_toc .text-delta }

- [Configuration and credentials](#group-configuration-and-credentials)
  - [Provider configs: build with `apply`, change with `with*`](#provider-configs-build-with-apply-change-with-with)
  - [Vendor credentials: a shared API key per provider](#vendor-credentials-a-shared-api-key-per-provider)
  - [From `LLM_MODEL` to named provider sections](#from-llm_model-to-named-provider-sections)
  - [Named providers: provider-specific keys; Vertex AI `project` and `location`](#named-providers-provider-specific-keys-vertex-ai-project-and-location)
- [RAG, embeddings and vector stores](#group-rag-embeddings-and-vector-stores)
  - [Slice 4 follow-up: embedding dimensions move into the provider](#slice-4-follow-up-embedding-dimensions-move-into-the-provider)
  - [Slice 4 (PR 5): embedding config moves into the provider](#slice-4-pr-5-embedding-config-moves-into-the-provider)
  - [Slice 4 (PR 4): embedding providers join the SPI](#slice-4-pr-4-embedding-providers-join-the-spi)

## Configuration and credentials {#group-configuration-and-credentials}

### Provider configs: build with `apply`, change with `with*` {#provider-configs-build-with-apply-change-with-with}

In 0.5.0 ([#1388](https://github.com/llm4s/llm4s/issues/1388)). `OpenAIConfig`,
`AnthropicConfig` and `OllamaConfig` follow the growth-prone pattern (pass 5 below), so a new field
no longer breaks Java and Kotlin callers. The constructor and `copy` are private:

- **Scala**: `OpenAIConfig(...)` with the full field list, positional or named, still compiles.
  Replace `config.copy(baseUrl = url)` with `config.withBaseUrl(url)`; each field has a setter
  (`withApiKey`, `withModel`, `withOrganization`, `withContextWindow`, ...), and `OpenAIConfig`'s
  `Option` fields take the value or an `Option`.
- **Java and Kotlin**: call the companion's short `apply` and chain setters instead of the
  constructor - `OpenAIConfig.apply(apiKey, "gpt-4o").withOrganization("org-1")`,
  `AnthropicConfig.apply(apiKey, model)`, `OllamaConfig.apply(model, baseUrl)`. It takes the default
  base URL and a context window from the model name; `fromValues` still consults the bundled model
  catalogue.

### Vendor credentials: a shared API key per provider {#vendor-credentials-a-shared-api-key-per-provider}

[#1132](https://github.com/llm4s/llm4s/issues/1132), part of the modularisation programme
([#1126](https://github.com/llm4s/llm4s/issues/1126)); in 0.5.0. `0.4.1` and earlier
behave as before.

**Credentials belong to a vendor, keyed by provider id; clients belong to a use.** Each provider
module now binds its vendor's conventional API-key variable to a shared key,
`llm4s.credentials.<provider>.apiKey`, in its own `reference.conf`. A client - a chat section, an
embeddings block, the Cohere reranker - that sets no `apiKey` of its own uses it. So with
`OPENAI_API_KEY` set, a chat section needs only `provider` and `model`, and OpenAI embeddings need
no extra line.

This is additive: configs that set `apiKey` keep working unchanged, because a client's own key
always wins. Configs that failed for want of an `apiKey` line now load.

#### Resolution order {#resolution-order}

For a client of provider *P*:

1. its own `apiKey`: `llm4s.providers.<name>.apiKey`, `llm4s.embeddings.<P>.apiKey`, or
   `llm4s.rerank.cohere.apiKey`;
2. otherwise `llm4s.credentials.<P>.apiKey`, where *P* is the canonical id - a
   `provider = "google"` section uses `llm4s.credentials.gemini`;
3. otherwise a `ConfigurationError` naming both places:
   `apiKey: set OPENAI_API_KEY, or set apiKey under llm4s.providers.openai-main in application.conf`.

The credentials block holds `apiKey` only: `baseUrl`, `endpoint`, `model` and `apiVersion` are
never defaulted from it. Where each key came from is logged at INFO - for example
`llm4s.providers.openai-main: API key from llm4s.credentials.openai.apiKey` - and the value never
is.

```hocon
# before
openai-main {
  provider = "openai"
  model    = "gpt-4o-mini"
  apiKey   = ${?OPENAI_API_KEY}
}
llm4s.embeddings.openai.apiKey = ${?OPENAI_API_KEY}

# after - with OPENAI_API_KEY exported
openai-main {
  provider = "openai"
  model    = "gpt-4o-mini"
}
```

The old lines still work and may stay. A section for a **second account** keeps its own key:
`apiKey = ${?OPENAI_BATCH_API_KEY}`. If that variable is unset, the section now falls back to the
shared key instead of failing - see [Explicit keys in production](#explicit-keys-in-production).

#### Variables bound {#variables-bound}

| Provider id | Variable | Module |
|---|---|---|
| `openai` | `OPENAI_API_KEY` | `llm4s-openai` |
| `azure` | `AZURE_OPENAI_API_KEY` | `llm4s-openai` |
| `requesty` | `REQUESTY_API_KEY` | `llm4s-openai` |
| `anthropic` | `ANTHROPIC_API_KEY` | `llm4s-anthropic` |
| `gemini` | `GOOGLE_API_KEY`, else `GEMINI_API_KEY` (Google's SDK precedence) | `llm4s-gemini` |
| `deepseek`, `zai`, `openrouter`, `mistral` | `DEEPSEEK_API_KEY`, `ZAI_API_KEY`, `OPENROUTER_API_KEY`, `MISTRAL_API_KEY` | `llm4s-openai-compatible` |
| `cohere` | `COHERE_API_KEY` | `llm4s-openai-compatible` and `llm4s-rag` |
| `voyage` | `VOYAGE_API_KEY` | `llm4s-voyage` |

None for `openai-compatible` (it has no vendor), `ollama` (no key) or `vertexai` (OAuth2:
Application Default Credentials, or a service-account file named by `apiKey`).

#### Moved bindings {#moved-bindings}

- **Voyage**: `llm4s.embeddings.voyage.apiKey = ${?VOYAGE_API_KEY}` became
  `llm4s.credentials.voyage.apiKey = ${?VOYAGE_API_KEY}`. `VOYAGE_API_KEY` works as before, and an
  explicit `llm4s.embeddings.voyage.apiKey` still wins.
- **Cohere reranker**: `llm4s.rerank.cohere.apiKey = ${?COHERE_API_KEY}` became
  `llm4s.credentials.cohere.apiKey = ${?COHERE_API_KEY}`, shared with the Cohere chat provider, so
  one `COHERE_API_KEY` serves both. An explicit `llm4s.rerank.cohere.apiKey` still wins.
- **Azure**: if you exported `AZURE_API_KEY` for a section without its own `apiKey`, rename it
  to `AZURE_OPENAI_API_KEY` - the openai SDK's name, and the one now bound - or keep an
  `apiKey = ${?AZURE_API_KEY}` line in the section.

#### New: `RerankerConfigLoader` {#new-rerankerconfigloader}

`llm4s-rag`'s `reference.conf` has bound `llm4s.rerank` since #337, but no code read it.
`org.llm4s.config.RerankerConfigLoader.load(source)` / `.default()` now does, returning
`Result[Option[RerankProviderConfig]]` for `RAG.build(..., resolveRerankerConfig = ...)` or
`RerankerFactory.fromConfig`.

#### Explicit keys in production {#explicit-keys-in-production}

`llm4s-config-policy`'s `prod` preset (`ConfigPolicy.prodSafeDefaults`) gains the rule
`ownApiKey` (`ConfigPolicy.withOwnApiKeyRequired`, checked by
`ConfigPolicyEngine.checkApiKeySources` and run by `CheckPolicies`): every chat section whose
provider requires a key must set its own `apiKey`, so a section meant for a second account cannot
silently bill the default one. A `prod` check of a config that relies on the shared key now fails;
add `apiKey = ${?VAR}` to each section. `Llm4sConfig.apiKeySources()` / `apiKeySourcesFrom(source)`
report each section's `ApiKeySource` (`Section(path)` or `Credentials(path)`) for checks of your own.

#### Source breaks {#source-breaks-1}

These are deliberate removals ahead of the MiMa baseline:

1. **`EmbeddingConfigSpec.apiKeyPath` is removed**, with the loader code that resolved it. The
   shared `llm4s.credentials.<id>.apiKey` replaces it for every provider: bind your vendor's
   variable there in your module's `reference.conf` instead of declaring a path.
2. **`EmbeddingConfigSpec.apiKeyEnv` is a `Seq[String]`**, not an `Option[String]`:
   `apiKeyEnv = Some("X")` becomes `apiKeyEnv = Seq("X")`. It lists the variables your module
   binds to `llm4s.credentials.<id>.apiKey`, highest precedence first, and is used only to word
   the missing-key error.
3. **`ProviderConfigSpec` gained `apiKeyEnv: Seq[String]`** (last, with a default), and
   `ProviderConfigSpec.apiKeyAndDefaultBaseUrl` an optional second parameter for it. Positional
   construction still compiles; a pattern match on `ProviderConfigSpec` needs one more binder.
4. **`OpenAIConfigKeys.AZURE_API_KEY` is now `AZURE_OPENAI_API_KEY`**, with the value
   `"AZURE_OPENAI_API_KEY"`.
5. **The missing-`apiKey` messages changed.** Chat: `apiKey: set <VAR>, or set apiKey under
   llm4s.providers.<name> in application.conf`. Embeddings: `Missing <id> embeddings apiKey: set
   <VAR>, or set apiKey under llm4s.embeddings.<id> in application.conf`. Code matching the old
   text needs updating.

For provider authors: bind `llm4s.credentials.<id>.apiKey = ${?<VENDOR>_API_KEY}` in your module's
`reference.conf`, using the name the vendor's own SDK or docs use, and declare the same variable
as `apiKeyEnv` on your `ProviderConfigSpec` or `EmbeddingConfigSpec`. Your module's round-trip spec
should prove the two agree.

### From `LLM_MODEL` to named provider sections {#from-llm_model-to-named-provider-sections}

> **API keys: superseded** by [Vendor credentials](#vendor-credentials-a-shared-api-key-per-provider).
> Provider modules now bind each vendor's API-key variable (`OPENAI_API_KEY`, ...), so the
> `apiKey = ${?OPENAI_API_KEY}` lines below, and the embeddings binding, are optional. What this
> note says about `LLM_MODEL` and base-URL variables still holds.

Since [#903](https://github.com/llm4s/llm4s/pull/903) (in 0.3.2) removed legacy single-provider
loading, **nothing in llm4s reads `LLM_MODEL`**, nor a provider's API-key or base-URL variable
(`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `GOOGLE_API_KEY`, `AZURE_API_BASE`, `OLLAMA_BASE_URL`, ...).
No `reference.conf` binds them. Setting them has no effect, and an application that relied on them
fails at startup with a configuration error. The documentation kept teaching them until
[#1132](https://github.com/llm4s/llm4s/issues/1132)'s follow-up.

Configure providers as named sections in your own `application.conf`, binding secrets from the
environment with `${?VAR}` - you choose the variable names:

```hocon
# src/main/resources/application.conf
llm4s {
  providers {
    provider = "openai-main"          # the default: the name of a section below

    openai-main {
      provider = "openai"
      model    = "gpt-4o-mini"
      apiKey   = ${?OPENAI_API_KEY}
    }
  }
}
```

| Before | After |
|---|---|
| `LLM_MODEL=openai/gpt-4o-mini` | a section with `provider = "openai"`, `model = "gpt-4o-mini"`, selected by `llm4s.providers.provider` |
| `OPENAI_API_KEY=...` read automatically | `apiKey = ${?OPENAI_API_KEY}` in that section, and the same variable exported |
| `OPENAI_BASE_URL`, `OLLAMA_BASE_URL`, ... | `baseUrl = "..."` (or `baseUrl = ${?OLLAMA_BASE_URL}`) in the section; an Ollama section defaults to `http://localhost:11434` |
| switching model by changing `LLM_MODEL` | a second section, selected by changing `provider`, by `-Dllm4s.providers.provider=<name>`, by your own `provider = ${?LLM4S_PROVIDER}` binding, or loaded directly with `Llm4sConfig.provider("<name>")` |
| `Llm4sConfig.provider()` | `Llm4sConfig.defaultProvider()` |

Two things to know:

- **Only the section you load is validated** (since
  [#1132](https://github.com/llm4s/llm4s/issues/1132)'s follow-up; in 0.5.0). A
  section whose required `apiKey` is unset, or whose provider module is not on the classpath,
  fails `provider("<that section>")` - and `defaultProvider()` when it is the default - but not
  a load of any other section. Up to 0.4.1 every section was validated on every load, so each
  environment had to fill in every section or ship a config without it. `Llm4sConfig.providers()`,
  which returns every section, still validates them all.
- **OpenAI embeddings do not see `OPENAI_API_KEY` either.** With
  `EMBEDDING_MODEL=openai/<model>` (which *is* bound, by llm4s-core's `reference.conf`), add
  `llm4s.embeddings.openai.apiKey = ${?OPENAI_API_KEY}`. Since #1132's follow-up the key no longer
  falls back to `llm4s.openai.apiKey`, the pre-#903 chat key that nothing else read: if you set
  that, set `llm4s.embeddings.openai.apiKey` instead.

Variables that `reference.conf` files do bind - `TRACING_MODE`, `LANGFUSE_*`, `OTEL_SERVICE_NAME`,
`OTEL_EXPORTER_OTLP_ENDPOINT`, `EMBEDDING_MODEL`, `VOYAGE_API_KEY` and others - still work; see
[the variables llm4s reads](../getting-started/configuration#environment-variables-llm4s-reads).
Two tools read `LLM_MODEL` themselves: the chat-tui sample (`ChatTuiConfig`) and the config-policy
env check (`EnvCheckPolicies`).

### Named providers: provider-specific keys; Vertex AI `project` and `location` {#named-providers-provider-specific-keys-vertex-ai-project-and-location}

A named provider section can now carry keys of the provider's own, declared by the provider
rather than squeezed into the shared fields ([#1215](https://github.com/llm4s/llm4s/issues/1215)).
In 0.5.0.

#### Vertex AI: `endpoint` becomes `project`, `organization` becomes `location` {#vertex-ai-endpoint-becomes-project-organization-becomes-location}

Vertex AI used to read its GCP project from `endpoint` and its region from `organization`. It
now has keys named for what they are:

```hocon
# before
vertex-main {
  provider     = "vertexai"
  model        = "gemini-2.0-flash"
  endpoint     = "my-gcp-project"
  organization = "europe-west4"
}

# after
vertex-main {
  provider = "vertexai"
  model    = "gemini-2.0-flash"
  project  = "my-gcp-project"
  location = "europe-west4"      # optional, default us-central1
}
```

The old spellings were kept as deprecated aliases until 0.7.0, which removed them
([note](0-6-0-to-0-7-0-providers-and-config#vertex-ai-no-longer-reads-endpoint-and-organization)). Setting both
`project` and a *different* `endpoint` (or `location` and a different `organization`) is an
error rather than a guess. A missing project is now reported as
`- project: the GCP project ID that owns your Vertex AI resources (set it in application.conf under llm4s.providers.<name>.project)`.

#### Unknown keys are reported {#unknown-keys-are-reported}

A key in a section that is neither a built-in field nor one the provider declares used to be
ignored silently. It is still ignored - existing configs keep loading - but now with a warning
that names it and lists the keys the provider accepts, which is how a typo like `regoin` shows
up. An extra key whose value is an object or list is an error, since none takes one.

#### The missing-`baseUrl` hint no longer suggests a variable nothing reads {#the-missing-baseurl-hint-no-longer-suggests-a-variable-nothing-reads}

A section missing a required `baseUrl` used to say `set <PROVIDER>_BASE_URL`, for example
`set OLLAMA_BASE_URL`, though nothing read such a variable for a named section. It now says
where to set the key - `baseUrl: set it in application.conf under llm4s.providers.<name>.baseUrl (e.g. ...)`.
Where the provider has a conventional variable (`ProviderConfigSpec.baseUrlEnv`), the message
shows the binding that makes it read, since a named section reads none by itself:
`openai-compatible` adds `to read it from OPENAI_COMPATIBLE_BASE_URL, add baseUrl = ${?OPENAI_COMPATIBLE_BASE_URL} to the section`.
Code matching on the old message text needs updating.

#### Source breaks {#source-breaks-4}

- `RawNamedProviderSection` and `NamedProviderConfig` gained a trailing `extras` parameter with
  a default, so construction by name or position still compiles; pattern matches that list
  every field (`case NamedProviderConfig(a, b, ...)`) need one more.
- `ProviderConfigSpec` gained `baseUrlEnv` and `extras`, both defaulted.
- `VertexAIProvider.configSpec` no longer sets `requiresEndpoint`. Code that builds a
  `NamedProviderConfig` by hand and passes it straight to `VertexAIProvider.buildConfig`,
  skipping validation, must set `extras = Map("project" -> ..., "location" -> ...)`: the
  deprecated aliases are resolved by validation, not by `buildConfig`.

#### For provider authors {#for-provider-authors}

Declare provider-specific keys in `ProviderConfigSpec.extras` and read them from
`NamedProviderConfig.extras` - see [CONTRIBUTING](https://github.com/llm4s/llm4s/blob/main/CONTRIBUTING.md#provider-specific-config-keys).

## RAG, embeddings and vector stores {#group-rag-embeddings-and-vector-stores}

### Slice 4 follow-up: embedding dimensions move into the provider {#slice-4-follow-up-embedding-dimensions-move-into-the-provider}

One of the two items deferred from slice 4 ([#1131](https://github.com/llm4s/llm4s/issues/1131)),
and the precursor to carving `llm4s-ollama` ([#1132](https://github.com/llm4s/llm4s/issues/1132)).
`ModelDimensionRegistry` was the last central provider list on the embedding side: a map in
`llm4s-core` covering `openai`, `voyage` and `local`. It had no `ollama` entry, so the documented

```bash
EMBEDDING_MODEL=ollama/nomic-embed-text
```

failed at `Llm4sConfig.textEmbeddingModel()` with `Unknown model 'nomic-embed-text' for
provider 'ollama'`, and `RAGASFactory.fromConfigs` papered over the same gap with
`.getOrElse(1536)` for a model that is 768-dimensional.

#### Declaring dimensions {#declaring-dimensions}

An embedding provider now declares the dimensions of the models it knows, alongside its
`configSpec`:

```scala
object JinaEmbeddings extends EmbeddingProviderDescriptor:
  val id = ProviderId("jina")

  override val modelDimensions = Map(
    "jina-embeddings-v3" -> 1024
  )
```

A provider whose model names have variants overrides `dimensionsOf(model)` instead - Ollama
folds a `:latest` tag onto the untagged name, and no other tag, because other tags of one model
can differ in size. A model a provider does not declare still embeds; only a caller that needs
its dimensionality up front is told it is unknown.

#### Source-compatible signature changes {#source-compatible-signature-changes}

`ModelDimensionRegistry.getDimension`, `RAGASFactory.fromConfigs` and
`RAGASFactory.basicFromConfigs` take an implicit `ProviderRegistry`, resolved to
`ProviderRegistry.default` when none is in scope. Existing call sites compile unchanged; a
caller with its own registry now reaches the providers in it.

`ModelDimensionRegistry.localDimension(model)` answers the local non-text encoders
(`openclip-vit-b32`, `wav2vec2-base`, `timesformer-base`), which have no descriptor because
nothing can be configured with them. `getDimension("local", ...)` still works.

#### Behaviour changes {#behaviour-changes-4}

- `RAGASFactory.fromConfigs` and `basicFromConfigs` return the lookup's `Left` for an embedding
  model its provider does not declare, instead of assuming 1536 dimensions. Build the
  `EmbeddingModelConfig` yourself and call `RAGASFactory.create` or `basic` for such a model.
- `getDimension` for an unregistered provider returns the registry's "not registered" error,
  naming the embedding providers that are, rather than "Unknown model".
- `voyage-3-large` resolves to 1024, its default output size, not 1536.

### Slice 4 (PR 5): embedding config moves into the provider {#slice-4-pr-5-embedding-config-moves-into-the-provider}

The fifth slice 4 change ([#1131](https://github.com/llm4s/llm4s/issues/1131)), and the
follow-up PR 4 named. PR 4 made an embedding provider *resolvable* from its own module;
its configuration was still core's business:

```scala
final private case class EmbeddingsOllamaSection(apiKey: …, baseUrl: …, model: …)
implicit private val embeddingsOllamaSectionReader = …
private val DefaultOllamaEmbeddingBaseUrl = "http://localhost:11434"
private def buildOllamaEmbeddings(…) = …
// plus two `match` arms
```

— a typed case class, a PureConfig reader, a default, a builder and two dispatch arms per
provider. A third-party embedding provider could be registered and then had nothing to be
configured *with*.

**Nothing changes for users.** `EMBEDDING_MODEL`, `EMBEDDING_PROVIDER`, `OPENAI_API_KEY`,
`VOYAGE_API_KEY`, `OLLAMA_EMBEDDING_BASE_URL` and every `llm4s.embeddings.<id>` key behave
exactly as before.

#### The section shape is core's; what it means is the provider's {#the-section-shape-is-cores-what-it-means-is-the-providers}

`llm4s-core` now parses one uniform shape - `apiKey`, `baseUrl`, `model` - for whichever
provider was selected, and hands it to the descriptor:

```scala
def buildConfig(section: EmbeddingProviderSection, modelOverride: Option[String]): Result[EmbeddingProviderConfig]
```

Everything it needs arrives in `section`, already typed. A descriptor reads no configuration
itself: raw config access stays in `org.llm4s.config`, which is the boundary AGENTS.md sets.

Most providers never implement it. Declaring an `EmbeddingConfigSpec` is enough, and the
default implementation resolves the three fields against it:

```scala
object JinaEmbeddings extends EmbeddingProviderDescriptor:
  val id = ProviderId("jina")

  override val configSpec = EmbeddingConfigSpec(
    requiresApiKey = true,
    defaultBaseUrl = Some("https://api.jina.ai/v1"),
    apiKeyEnv      = Some("JINA_API_KEY")   // named in the error when it is missing
  )
```

#### Defaults are code, environment bindings are HOCON {#defaults-are-code-environment-bindings-are-hocon}

They used to be both. `reference.conf` said `baseUrl = "http://localhost:11434"` and
`EmbeddingsConfigLoader` said `DefaultOllamaEmbeddingBaseUrl`, with nothing keeping them in
step. The default now lives only in the descriptor's `EmbeddingConfigSpec`, and each
provider's `reference.conf` block is reduced to the environment variables it binds:

```hocon
ollama {
  baseUrl = ${?OLLAMA_EMBEDDING_BASE_URL}
  model   = ${?OLLAMA_EMBEDDING_MODEL}
}
```

That block is keyed by **provider id**, so it travels with the provider when the provider moves
to its own module - HOCON merges these across jars. `ProviderId` canonicalises (trim, lowercase)
but does not restrict, so an id containing a dot is legal and must be quoted as a single HOCON
key; `EmbeddingConfigSpec.sectionPath` / `fieldPath` build the path that way, and the paths
named in errors are the paths to write:

```hocon
llm4s.embeddings."acme.embeddings" { apiKey = ${?ACME_API_KEY} }
```

(Chat config cannot do this: it is keyed by the user's *instance* name, which is why
`ProviderConfigSpec.defaultBaseUrl` is code and says so.)

#### A key that lives somewhere else {#a-key-that-lives-somewhere-else}

> **Superseded:** `apiKeyPath` was removed in favour of the shared
> `llm4s.credentials.<id>.apiKey` - see
> [Vendor credentials](#vendor-credentials-a-shared-api-key-per-provider). `apiKeyEnv` is now a
> `Seq[String]`.

A provider whose key is kept outside its own `llm4s.embeddings.<id>` section declares where to
look instead of the loader special-casing it, and that declaration is also what makes the error
name the place the key is really set:

```scala
override val configSpec = EmbeddingConfigSpec(
  requiresApiKey = true,
  apiKeyPath     = Some("llm4s.acme.apiKey"),
  apiKeyEnv      = Some("ACME_API_KEY"),
  …
)
```

> Missing acme embeddings apiKey (llm4s.acme.apiKey / ACME_API_KEY)

OpenAI was the case this was written for, reading `llm4s.openai.apiKey`; it no longer uses it
(its key is its own `llm4s.embeddings.openai.apiKey`), and no provider in this repository does.

`apiKeyPath` is a *declaration*, not a read: `EmbeddingsConfigLoader` resolves it and hands
the value back in the section before calling `buildConfig`. The provider owns the knowledge of
*where* its key lives; `org.llm4s.config` keeps sole ownership of *reading* it.

#### The embedding config entry points take the registry {#the-embedding-config-entry-points-take-the-registry}

```scala
def embeddings()(using ProviderRegistry): Result[(String, EmbeddingProviderConfig)]
def loadTextEmbeddingModel()(using ProviderRegistry): Result[TextEmbeddingModelSettings]
def textEmbeddingModel()(using ProviderRegistry): Result[TextEmbeddingModelSettings]
```

Binary-incompatible, source-compatible, as in PRs 3 and 4. Without it an application's own
registry could not reach the loader, and a provider it registered explicitly would resolve for
`EmbeddingClient.from` but not for its configuration.

All three resolve through the same registry, so a provider configurable by one is configurable
by all of them: `textEmbeddingModel` now goes through `embeddings` rather than calling the
loader a second time.

#### Error messages {#error-messages}

Unknown providers now produce the registry's message, which names what *is* registered and the
scan that found it. Missing-field errors name the config path and the environment variable the
descriptor declared. The provider is named by its canonical id (`openai`, not `OpenAI`) - the
spelling that appears in config.

### Slice 4 (PR 4): embedding providers join the SPI {#slice-4-pr-4-embedding-providers-join-the-spi}

The fourth slice 4 change ([#1131](https://github.com/llm4s/llm4s/issues/1131)), and the last
unchecked item on that issue's list. PRs 2 and 3 made a *chat* provider self-describing and
discoverable. `EmbeddingClient.from` was still the shape the slice exists to delete:

```scala
provider.toLowerCase match
  case "openai" => Right(new EmbeddingClient(OpenAIEmbeddingProvider.fromConfig(cfg)))
  case "voyage" => ...
  case "ollama" => ...
  case other    => Left(EmbeddingError(...))
```

so an embedding provider was an edit to `llm4s-core` no matter where its code lived. It is now
resolved through the same `ProviderRegistry`.

#### Declaring an embedding provider {#declaring-an-embedding-provider}

`EmbeddingProviderDescriptor` is the embedding counterpart of `ProviderDescriptor`, and
`Llm4sProviderModule` gained a second list:

```scala
object JinaEmbeddings extends EmbeddingProviderDescriptor:
  val id = ProviderId("jina")

  def build(config: EmbeddingProviderConfig): Result[EmbeddingProvider] =
    Right(JinaEmbeddingProvider.fromConfig(config))

final class JinaProviderModule extends Llm4sProviderModule:
  override def embeddingProviders: Seq[EmbeddingProviderDescriptor] = Seq(JinaEmbeddings)
```

Registration is otherwise identical to PR 3 - the same `META-INF/services` file, the same
`ServiceLoader` scan, the same escape hatches. A module declares whichever halves it has; both
default to empty.

> **If your module delegates**, forward *both* lists. Every `Llm4sProviderModule` member
> defaults to `Nil`, so a module that forwards only `chatProviders` contributes no embedding
> providers and fails silently rather than at compile time.

#### Why a separate trait, not a method on `ProviderDescriptor` {#why-a-separate-trait-not-a-method-on-providerdescriptor}

The two provider sets overlap without either containing the other: OpenAI and Ollama supply a
chat client *and* an embedding provider, Voyage supplies only embeddings, Anthropic only chat.
Folding embeddings into `ProviderDescriptor` would force an embedding-only provider to implement
`buildConfig` and `buildClient` only to fail them.

The ids therefore live in **two namespaces**, and the same id can appear in both — `ollama` names
a chat client and an embedding provider that share nothing but a base URL. `ids` and
`embeddingIds` list them separately, and a provider that supplies no embeddings fails as such:

> Embedding provider 'anthropic' (from llm4s.embeddings.model) is not registered. Registered
> embedding providers: ollama, openai, voyage. If you expected 'anthropic', add the dependency
> that supplies it, or register it explicitly with ProviderRegistry.ofEmbeddings(...).

Each half names the registration call that accepts its own descriptor type - `of` for chat,
`ofEmbeddings` for embeddings - because following the other one is a compile error.

#### `EmbeddingClient.from` takes the registry {#embeddingclientfrom-takes-the-registry}

```scala
def from(provider: String, cfg: EmbeddingProviderConfig)(using
  ModelRegistryService,
  ProviderRegistry
): Result[EmbeddingClient]
```

Binary-incompatible, source-compatible: existing call sites resolve `ProviderRegistry.default`
through the companion's given, exactly as the `Llm4sConfig` methods did in PR 3. An application
that registers its own passes it:

```scala
given ProviderRegistry = ProviderRegistry.default.withEmbeddingProvider(JinaEmbeddings)
EmbeddingClient.from("jina", cfg)
```

`ProviderRegistry` gained `findEmbedding`, `resolveEmbedding`, `embeddingIds`,
`canonicalEmbeddingId`, `withEmbeddingProvider` and `ofEmbeddings`; `ProviderModuleReport` gained
`embeddingProviderIds`. The unknown-provider failure is still an `EmbeddingError` with code
`400`, now carrying the registry's diagnostics as its message.

#### What did *not* change {#what-did-not-change-5}

`EmbeddingProvider` itself, `EmbeddingProviderConfig`, and each provider's `fromConfig` are
untouched - `OpenAIEmbeddingProvider.fromConfig(cfg)` still works and is still the direct route.
The three built-in objects simply *are* their own descriptors now.

Embedding **configuration** is not part of this change: `llm4s.embeddings` still has typed
`openai` / `voyage` / `ollama` sections in `EmbeddingsConfigLoader`, so a third-party embedding
provider is reachable through `EmbeddingClient.from` but still needs its config built by the
application. Moving config binding into the descriptor, as PR 2 did for chat, is the follow-up.
