# Config Policy Module

This module provides a lightweight governance layer for LLM4S prompt/model configuration.

## What it includes

- `CatalogEnvironment` for tiered policy (dev / staging / prod).
- `ConfigPolicy` DSL with presets (`devSandbox`, `prodSafeDefaults`).
- `ConfigPolicyEngine` for evaluating provider config against policies.
- `CheckPolicies` CLI entrypoint for CI gating.
- `DoctorCli`: runs the doctor (`org.llm4s.doctor.DoctorCli` in the published `llm4s-doctor`) with every built-in provider module on the classpath (see [Doctor](../../docs/reference/doctor.md)).

## Doctor

The doctor is the published `llm4s-doctor` module (`org.llm4s.doctor`), which an application runs on its own
classpath; see [docs/reference/doctor.md](../../docs/reference/doctor.md). This module's `DoctorCli` forwards to it,
so from a checkout it runs with every built-in provider module on the classpath:

```bash
sbt "configPolicy/runMain org.llm4s.configpolicy.DoctorCli --config path/to/application.conf"
```

## Presets and the `openai-compatible` provider

| Preset | Allowed providers |
|---|---|
| `dev` / `dev-sandbox` (`ConfigPolicy.devSandbox`) | `openai`, `anthropic`, `ollama`, `gemini`, `deepseek`, `openai-compatible` |
| `prod` / `prod-safe` (`ConfigPolicy.prodSafeDefaults`) | `openai`, `anthropic`, `bedrock`, `azure`, `gemini`, `deepseek`, each limited to its vendor's current model generations; every chat section must set its own `apiKey` |

## Which models `prod` allows

The `prod` preset allows each provider's current model **generations**, not a list of releases, so it does not go
stale when a vendor ships a new model in a current family, and still refuses a retired generation. The families are
`ConfigPolicy.ModelFamilies` (checked 2026-11-24), matched as whole ids:

| Provider | Allowed | Examples allowed | Examples refused |
|---|---|---|---|
| `openai` | GPT-5 and GPT-6, every point release and variant | `gpt-5.6-luna`, `gpt-5.6-terra`, `gpt-6-luna` | `gpt-4o`, `gpt-4o-mini`, `gpt-4.1` |
| `anthropic` | Claude 5 and later in every tier; Opus and Sonnet from 4.6; Haiku 4.5 | `claude-sonnet-5-5`, `claude-haiku-5-5`, `claude-opus-4-8` | `claude-3-5-sonnet-latest`, `claude-sonnet-4-5` |
| `bedrock` | the same Claude families, bare or with a cross-region prefix | `us.anthropic.claude-sonnet-5-5` | `anthropic.claude-3-5-sonnet-20241022-v2:0` |
| `gemini` | Gemini 3, every point release and variant | `gemini-3.8-flash` | `gemini-2.5-pro` |
| `deepseek` | `deepseek-chat`, `deepseek-reasoner` | | |
| `azure` | any deployment name (the operator chooses it) | | |

`ConfigPolicy.prodModelPatterns` is the list as `<provider>/<pattern>`. The preset stays a production guard: a model
outside these generations, or a provider outside the list, needs an explicit decision in your own policy
(`withAllowedModelPatterns((ConfigPolicy.prodModelPatterns :+ "openai/gpt-4.1")*)`). When a vendor starts a new
generation, `ModelFamilies` gains one pattern.

Each provider's context cap is the largest input window among its current models in the bundled model metadata
(openai and azure 1050000, anthropic and bedrock 1000000, gemini 1048576, deepseek 163840), so no allowed model is
refused for its own native window.

## Explicit keys in prod

A chat section with no `apiKey` of its own uses its vendor's shared
`llm4s.credentials.<provider>.apiKey` (bound to `OPENAI_API_KEY` and the like by each provider
module). The `prod` preset's `ownApiKey` rule (`ConfigPolicy.withOwnApiKeyRequired`) flags every
such section - not only the default - for providers that require a key, so a section meant for a
second account cannot silently bill the default one. `CheckPolicies` reads each section's key
source with `Llm4sConfig.apiKeySourcesFrom` and applies `ConfigPolicyEngine.checkApiKeySources`.
The `dev` preset does not enable it.

The generic `openai-compatible` provider (from `llm4s-openai-compatible`) can point at any
endpoint, so the dev preset allows it - that is how local servers such as vLLM, LM Studio and
llama.cpp are reached - but the prod preset does not: a prod config naming it fails with
`[allowedProviders] Provider 'openai-compatible' is not allowed`. To use it in production, allow it
explicitly, and pin the endpoints and models it may use:

```scala
val policy = ConfigPolicy.prodSafeDefaults
  .withAllowedProviders("openai", "anthropic", "bedrock", "azure", "gemini", "deepseek", "openai-compatible")
  .withAllowedModelPatterns((ConfigPolicy.prodModelPatterns :+ "^openai-compatible/openai/gpt-oss-120b$")*)
  .withRequiredBaseUrlPattern(
    CatalogEnvironment.Prod,
    "^https://(api\\.openai\\.com/v1|api\\.groq\\.com/openai/v1)$"
  )
```

Note that `withAllowedProviders` and `withAllowedModelPatterns` replace the preset's lists rather
than adding to them, so repeat the entries you want to keep (`ConfigPolicy.prodModelPatterns` holds the
preset's patterns). Patterns are regular
expressions that must match the **whole** `<provider>/<model>` (or URL): `openai/gpt-4o` no longer
allows `openai/gpt-4o-mini`, nor a dated snapshot such as `openai/gpt-4o-2024-08-06` (write
`openai/gpt-4o(-.*)?` for those).

**End a base-URL pin with `/.*`, never a bare `.*`.** The pin `https://api\.openai\.com.*` accepts
`https://api.openai.com.evil.example/v1`, `https://api.openai.com:x@evil.example/` and the
trailing-dot host `https://api.openai.com./v1`; `https://api\.openai\.com/.*` rejects all three
(`ConfigPolicyProviderKeysSpec` pins both claims).

A base-URL pattern can be pinned per provider with
`withRequiredBaseUrlPattern(env, "openai-compatible", pattern)`, which **replaces** the
environment-wide pin for that provider (so a loose provider pin weakens a strict global one);
without one, the environment-wide pin is checked against every provider. Context caps work the
same way (`withMaxContextWindow(env, provider, max)`). Provider names are canonicalised like
provider ids (trimmed, `Locale.ROOT`, an alias such as `google` folded onto `gemini`), and a
per-provider cap or pin that names no registered provider and is not in `allowedProviders` is an
`[unknownProvider]` violation, so a typo cannot leave a provider silently unpinned.

The `prod` preset caps each provider at its current models' largest window (openai/azure 1050000, anthropic/bedrock
1000000, gemini 1048576, deepseek 163840) and keeps an environment-wide fallback of 1048576 for any
provider without an entry (one added with `withAllowedProviders`, such as `openai-compatible`);
a model above it needs an explicit per-provider cap. `dev` caps at 1048576. Per-provider recipes are in the
[OpenAI-compatible endpoints reference](../../docs/reference/providers/openai-compatible.md#config-policy).

## Run locally

```bash
sbt "configPolicy/runMain org.llm4s.configpolicy.CheckPolicies --env=dev"
```

Accepted `--env` values (matched case-insensitively):
- `dev`, `dev-sandbox`: evaluated against `CatalogEnvironment.Dev` using the `devSandbox` policy
- `staging`: evaluated against `CatalogEnvironment.Staging` using `prodSafeDefaults`
- `prod`, `prod-safe`: evaluated against `CatalogEnvironment.Prod` using `prodSafeDefaults`
- `permissive`, `none`: evaluated against `CatalogEnvironment.Prod` using `permissive`

An unknown `--env` prints an error message naming the accepted values to stderr and exits with code `2`.

With an explicit config file (recommended for reproducible checks):

```bash
sbt "configPolicy/runMain org.llm4s.configpolicy.CheckPolicies --env=dev --config config/examples/application-policy-smoke.conf"
```

The file takes the place of `application.conf` and is layered as the application would layer it:
`-D` system properties over the file over every module's `reference.conf`. So the check sees the
same vendor key bindings (`llm4s.credentials.<id>.apiKey`) a real load does.

`CheckPolicies` evaluates the named provider sections under `llm4s.providers` (see the
[configuration guide](../../docs/getting-started/configuration.md#named-provider-sections)); any
environment variables it sees are the ones those sections bind with `${?VAR}`, plus the vendor
key variables the provider modules bind under `llm4s.credentials`.

For ad-hoc checks without a config file there is the separate env engine, `EnvCheckPolicies`,
which reads `LLM_PROVIDER`, `LLM_MODEL`, `LLM_MAX_TOKENS`, `LLM_REASONING_BUDGET`, `LLM_REGION`
(or `AZURE_REGION`) and `OPENAI_BASE_URL` / `OPENAI_COMPATIBLE_BASE_URL` directly from the
environment. Those variables are this tool's own inputs: the llm4s library does not read them.

```bash
LLM_PROVIDER=openai LLM_MODEL=gpt-4o-mini \
  sbt "configPolicy/runMain org.llm4s.configpolicy.EnvCheckPolicies --env=prod --preset=prod-safe"
```

The exit code is `0` when every policy that ran passed and `1` when one failed. It is `2` for an unknown
preset, or when every policy in the preset is skipped for the chosen `--env` (for example `--env=production`
with `prod-safe`, whose policies apply only to `prod`), because then nothing was checked.

## CI

The workflow runs `CheckPolicies` as a **smoke test**: it proves the CLI and dev policy path work; it does not start a real Ollama server. The smoke config lives at `config/examples/application-policy-smoke.conf`.
