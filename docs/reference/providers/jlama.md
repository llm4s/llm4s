---
layout: page
title: Jlama
description: "Configure the Jlama provider in LLM4S: a small open model run inside your JVM, with no API key and no server, for tests and demos."
search_title: "Jlama in-process provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 17
type: reference
module: llm4s-jlama
---

# Jlama
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

`llm4s-jlama` (Experimental) runs a small model inside your own JVM with [Jlama](https://github.com/tjake/Jlama), a
pure-Java inference engine: no API key, no server to install. It is for learning, offline tests and demos; for real
workloads use [Ollama](ollama) or a cloud provider.
[First answer, no key, no server](../../getting-started/local-jlama) is the walk-through.

```hocon
llm4s.providers.local {
  provider = "jlama"
  model    = "tjake/Llama-3.2-1B-Instruct-JQ4"   # a Hugging Face model id, owner/name
}
```

| Key | Required | Meaning |
|---|---|---|
| `model` | yes | A Hugging Face model id Jlama can load, `owner/name`; the `tjake/*-Jlama-*` and `*-JQ4` models are pre-quantised for it |
| `modelDir` | no | Where models are downloaded to and loaded from; default `~/.cache/llm4s/jlama` |
| `threads` | no | How many threads Jlama computes with; default the physical core count. Jlama's pool is JVM-wide, so the first model loaded sets it |

- **JVM flags.** Jlama uses the JDK's incubating Vector API: run the JVM with
  `--add-modules=jdk.incubator.vector --enable-preview` (in sbt, `run / fork := true` and
  `run / javaOptions ++= Seq(...)`). Without them Jlama logs a warning and runs much slower.
- **First call.** The model is downloaded on the first call, not when the client is built, then loaded from
  `modelDir` on every later run; one model stays in memory per client until `close()`.
- **Supported:** `complete` and `streamComplete`, text only. **Not supported:** tool calling (a request with tools
  is refused), images and other media parts, and `responseFormat`, which is not read.
