---
layout: page
title: Examples
description: "Every runnable LLM4S sample in Scala and Java, by topic: what it shows, what it needs to run, the modules it uses and its run command."
search_title: "LLM4S examples: runnable Scala samples"
nav_order: 7
has_children: true
type: reference
---

# Example Gallery
{: .no_toc }

Every runnable sample in [`modules/samples`](https://github.com/llm4s/llm4s/tree/main/modules/samples/src/main), grouped
by topic, each with what it shows, what it needs to run and its run command. Start with the cookbook if you want a
complete program for a common task.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Start with the cookbook

The [cookbook](cookbook) has complete programs for the things you would actually build, one page each, with the
problem, the program, how to run it, what to change for a real provider and the pitfalls. Each runs with no API key
and is run in CI:

- [Classify text into an enum](cookbook/structured-output)
- [Extract data from an email](cookbook/email-extraction)
- [Summarise a long document](cookbook/summarise)
- [Answer questions over a folder of files](cookbook/folder-qa)
- [Call tools from an agent](cookbook/tool-calling)
- [A guardrailed chatbot](cookbook/guardrails)
- [Stream tokens](cookbook/streaming)
- [Fall back between providers](cookbook/fallback)
- [Cache repeated calls](cookbook/caching)
- [Evaluate an answer with a judge](cookbook/judge)
- [Keyword search](cookbook/document-qa)
- [Memory](cookbook/memory)
- [Several agents in one graph](cookbook/multi-agent-graph)
- [Evaluate an agent's tool use](cookbook/agent-eval)

---

## Running Examples

### Basic Run Command

```bash
sbt "samples/runMain <fully-qualified-class-name>"
```

Each sample below gives its own command. A sample that needs nothing runs offline, with a scripted model; the others
say what to set or start first.

### Choosing a Provider

The samples load their provider with `Llm4sConfig.defaultProvider()`, from
[`modules/samples/src/main/resources/application.conf`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/resources/application.conf).
Nothing reads `LLM_MODEL`. Out of the box the default is the
`ollama-local` section, using the model `llama3:latest`; `OLLAMA_MODEL` and `OLLAMA_BASE_URL`
override it. Pull the default model once, or name one you already have (`ollama list`):

```bash
ollama pull llama3                 # the samples' default model
# or: export OLLAMA_MODEL=llama3.2 # a model already installed
sbt "samples/runMain org.llm4s.samples.basic.BasicLLMCallingExample"
```

To use a cloud provider, add a section to
`modules/samples/src/main/resources/application.local.conf` (git-ignored, and included by the
samples' `application.conf`):

```hocon
llm4s.providers {
  openai-main {
    provider = "openai"
    model    = "gpt-5.6-terra"
  }
}
```

and select it with `LLM4S_PROVIDER`, which the samples' `application.conf` binds to
`llm4s.defaultProvider`. The section needs no `apiKey`: `llm4s-openai` binds `OPENAI_API_KEY`
to OpenAI's shared key.

```bash
export OPENAI_API_KEY=sk-...
export LLM4S_PROVIDER=openai-main
sbt "samples/runMain org.llm4s.samples.basic.BasicLLMCallingExample"
```

Only the section being loaded is validated, so a section whose key you have not set does no
harm until you select it. See [Configuration](../getting-started/configuration#running-the-samples) for more.

The chat-tui sample is the exception: `ChatTuiConfig` reads `LLM_MODEL=<provider>/<model>` and
the matching API-key variable itself, and falls back to `Llm4sConfig.defaultProvider()` when
`LLM_MODEL` is unset.

### Browse Source

All examples are in the [samples directory](https://github.com/llm4s/llm4s/tree/main/modules/samples/src/main/scala/org/llm4s/samples) on GitHub.

---

## Sample catalogue

<a id="other-examples"></a>

The list is generated from the samples themselves, not written by hand: `sbt generateSamplesCatalogue` reads each
sample's Scaladoc for its description and what it needs, and its imports for the modules it uses, into
`docs/_data/samples.yml`, and Quick Checks fails when that file is stale. To change an entry, change the sample's
Scaladoc. **Modules** names the llm4s modules to add to a build of your own (each brings the modules it depends on);
a sample that needs a provider also needs that provider's module. In a run command, `<name>` is an argument you
must give and `[name]` one you may.

### Quick Navigation

{% include samples-catalogue.md part="index" %}

{% include samples-catalogue.md %}

---

## Beyond the samples

### Full-stack chat with Laminar

**Files:** [`examples/chat-laminar`](https://github.com/llm4s/llm4s/tree/main/examples/chat-laminar)

A Scala.js [Laminar](https://laminar.dev) chat page and an http4s backend sharing their message types. The reply
streams in as it is generated, tool calls appear as they happen, and follow-up messages continue the conversation.
It runs offline with a scripted model, or with Ollama. It is its own sbt build, so run it from its directory:

```bash
sbt ui/fastLinkJS server/run
```

### Jupyter Notebooks

**Files:** [`modules/samples/notebooks`](https://github.com/llm4s/llm4s/tree/main/modules/samples/notebooks)

Two notebooks for the [Almond](https://almond.sh) Scala kernel. `getting-started.ipynb` makes a completion, streams an
answer into one updating cell output, reads structured output with `derives SchemaOf` and runs a typed tool;
`rag.ipynb` embeds a handful of documents into the in-memory vector store, searches them and answers a question. Both
run with `ScriptedLLMClient`, without an API key or network access beyond Maven Central, and CI executes them.

See [Jupyter Notebooks](../guide/notebooks) for installing Almond, configuration inside a notebook and known limits.

### RAG in a Box

**Repository:** [github.com/llm4s/rag_in_a_box](https://github.com/llm4s/rag_in_a_box)

RAG in a Box is a RAG server built on LLM4S: a REST API for document ingestion, semantic and hybrid search and
question answering, with an admin dashboard and Docker Compose and Kubernetes deployments.

---

Learning paths by goal and by level are on [Next steps](../getting-started/next-steps#learning-paths).

---

## Next Steps

- **[User Guide](../guide/basic-usage)** - Learn concepts in depth
- **[API Reference](/api/)** - Detailed API documentation
- **[Discord Community](https://discord.gg/4uvTPn6qww)** - Get help and share projects

---

**Found a useful example pattern?** Share it in our [Discord](https://discord.gg/4uvTPn6qww)!
