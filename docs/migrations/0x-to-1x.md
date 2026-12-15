---
layout: page
title: Migrating from 0.x to 1.0
description: "The upgrade path to LLM4S 1.0 from any 0.x release: the Scalafix rule for your starting version, then the notes from 0.7.0 to 1.0.0."
search_title: "Migrate LLM4S from 0.x to 1.0"
parent: Migrations
nav_order: 10
type: upgrade
---

# Migrating from 0.x to 1.0
{: .no_toc }

The upgrade path to 1.0 from any 0.x release: the Scalafix rule for the release you are on, then the notes from
0.7.0 to 1.0.0.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Upgrading to 1.1.0

**1.1.0** is the first 1.x minor release. Upgrade to 1.0.0 first, as below; then [Upgrading from 1.0 to 1.1](1-0-to-1-1)
and its [RAG and memory](1-0-to-1-1-rag-and-memory) page list what changed. The frozen modules' `@Stable` APIs did not
break; the notes are behaviour changes, deprecations and changes to Beta and Experimental modules. From code still
compiling against 1.0.x, `Llm4sMigrateFrom_1_0` adds the fields that positional patterns now need:

```bash
sbt "scalafixAll dependency:Llm4sMigrateFrom_1_0@org.llm4s::llm4s-scalafix:1.1.0"
```

## Upgrading to 1.0.0

**1.0.0** is released. Every 0.x release could break source or binary compatibility, each break listed under the
CHANGELOG's *Breaking changes* with a note in the [Migration Guide](../reference/migration); **0.7.0** set the
binary-compatibility baseline (MiMa) for the seven frozen modules, `llm4s-agent` included, and 1.0.0 followed it with
no release in between. From 1.0.0 the frozen modules are source and binary compatible across 1.x: what that covers is
in the [Compatibility and Deprecation Policy](../reference/compatibility-policy).

**Scalafix.** The mechanical source breaks since 0.4.1 have Scalafix rules
([Scalafix: migration rules](../reference/scalafix#migration-rules)), published from 1.0.0 as
`org.llm4s::llm4s-scalafix`. Run the one umbrella rule for the version you start from, while your code still compiles
against that version, with [sbt-scalafix](../reference/scalafix#running-a-migration-rule) and
`semanticdbEnabled := true` in the build:

```bash
sbt "scalafixAll dependency:Llm4sMigrateFrom_0_7@org.llm4s::llm4s-scalafix:1.0.0"
```

That is the rule for 0.7.x; from 0.6.x it is `Llm4sMigrateFrom_0_6`, and from 0.5.x `Llm4sMigrateFrom_0_5`. Then set
the llm4s version to 1.0.0 and compile: a rule reports a lint where it cannot rewrite safely, and the rest is fixed
by hand from the compiler's errors and the [CHANGELOG](https://github.com/llm4s/llm4s/blob/main/CHANGELOG.md)'s
*Breaking changes*.

**Before 0.7.0 there are no upgrade pages.** The API was not stable before 1.0, so the notes between 0.x releases
were removed from the site; they remain in the repository at the
[v1.1.0 tag](https://github.com/llm4s/llm4s/blob/v1.1.0/docs/migrations).

---

## From 0.7.0 to 1.0.0

0.7.0 is the baseline, so little changed after it: a frozen API found wrong was fixed before 1.0.0 made the promise.
Nothing in the frozen modules changed binary-incompatibly. The Scalafix rule `Llm4sMigrateFrom_0_7` rewrites the
mechanical part ([Scalafix: migration rules](../reference/scalafix#migration-rules)).

- [An error's `provider` is a `ProviderId`](0-7-0-to-1-0#an-errors-provider-is-a-providerid-2936):
  `RateLimitError(ProviderId("openai"))`, and `error.provider.asString` where a `String` is wanted; a provider
  module passes its `ProviderId` to `HttpErrorMapper`, `PartEncoding`, `ensureSuccess` and `mapServiceError` too. The
  one source break; the rule `ErrorProviderIdTyped` rewrites it.
- [A cut-off answer ends `Truncated`, Anthropic's `max_tokens` default, and reported penalties](0-7-0-to-1-0#a-cut-off-answer-ends-truncated-anthropics-max_tokens-default-and-reported-penalties-2933):
  behaviour, not signatures. An agent with `withOutput` whose answer is cut off ends `AgentStatus.Truncated` where
  0.7.0 returned a `Left`, and `llm4s-anthropic` no longer sends `max_tokens = 2048` when `maxTokens` is unset;
  the OpenRouter client no longer fits a Claude model's thinking budget under 2048.
