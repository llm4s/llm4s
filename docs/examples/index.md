---
layout: page
title: Examples
description: "A gallery of working LLM4S examples in Scala, from a basic LLM call and streaming to agents, RAG, tools and observability, each with its run command."
search_title: "LLM4S examples: runnable Scala samples"
nav_order: 4
has_children: true
---

# Example Gallery
{: .no_toc }

Explore working examples of LLM4S features, each with its run command. This page lists a selection; every runnable
sample is in [`modules/samples`](https://github.com/llm4s/llm4s/tree/main/modules/samples/src/main).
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
- [An agent that calls two tools](cookbook/tool-calling)
- [A guardrailed chatbot](cookbook/guardrails)
- [Stream tokens](cookbook/streaming)
- [Fall back between providers](cookbook/fallback)
- [Cache repeated calls](cookbook/caching)
- [Evaluate an answer with a judge](cookbook/judge)
- [Keyword search](cookbook/document-qa)
- [Memory](cookbook/memory)
- [Several agents in one graph](cookbook/multi-agent-graph)

---

## Quick Navigation

| Category | Description |
|----------|-------------|
| [Playground](#playground) | Offline demo — no API key needed |
| [Jupyter Notebooks](#jupyter-notebooks) | Almond notebooks, offline: completion, streaming, structured output, a tool, RAG |
| [Java Offline Example](#java-offline-example) | Test application code with a scripted model |
| [Basic Examples](#basic-examples) | Getting started, streaming, tracing collection, structured output, named providers, model listing |
| [Agent Examples](#agent-examples) | Multi-turn agents, persistence, human review, permission rules, built-in tools, adaptive windowing, restart recovery |
| [Tool Examples](#tool-examples) | Tool calling, built-in tools, parallel execution, typed tools |
| [Guardrails Examples](#guardrails-examples) | Input/output validation, LLM-as-Judge |
| [Handoff Examples](#handoff-examples) | Agent-to-agent delegation |
| [Memory Examples](#memory-examples) | Short/long-term memory, vector search, RAG |
| [Streaming Examples](#streaming-examples) | Real-time responses, streamed structured output, agent event streams |
| [Reasoning Examples](#reasoning-examples) | Extended thinking modes |
| [Context Management](#context-management) | Token windows, compression, history digests, tool-output externalization |
| [Embeddings](#embeddings) | Vector search, RAG, query transformation, document loading |
| [RAG in a Box](#rag-in-a-box) | Production RAG server (external project) |
| [MCP Examples](#mcp-examples) | Model Context Protocol |
| [Model Examples](#model-examples) | Model metadata, capability-typed clients, and provider comparison |
| [Effect Systems](#effect-systems) | Ox direct style and agents from cats-effect, ZIO and Pekko Streams |
| [Reliability and Caching](#reliability-and-caching) | Retries, circuit breakers, semantic and embedding caches |
| [Other Examples](#other-examples) | Knowledge graphs, speech, actions, metrics, image generation and processing, Jev, a terminal chat client |

---

## Jupyter Notebooks

**Files:** [`modules/samples/notebooks`](https://github.com/llm4s/llm4s/tree/main/modules/samples/notebooks)

Two notebooks for the [Almond](https://almond.sh) Scala kernel. `getting-started.ipynb` makes a completion, streams an
answer into one updating cell output, reads structured output with `derives SchemaOf` and runs a typed tool;
`rag.ipynb` embeds a handful of documents into the in-memory vector store, searches them and answers a question. Both
run with `ScriptedLLMClient`, without an API key or network access beyond Maven Central, and CI executes them.

See [Jupyter Notebooks](../guide/notebooks) for installing Almond, configuration inside a notebook and known limits.

## Java Offline Example

**File:** [`JavaOfflineExample.java`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/java/org/llm4s/samples/java/JavaOfflineExample.java)

A support-ticket classifier accepts a `JLlmClient` and runs against `FakeLlmClient`, without an API key or network
access. It demonstrates a `BILLING` reply, an unknown reply falling back to `OTHER`, and a `RATE_LIMIT` failure
handled through `LlmResult`. The program also prints the prompts recorded by the fake.

```bash
sbt "samples/runMain org.llm4s.samples.java.JavaOfflineExample"
sbt "samples/testOnly org.llm4s.samples.java.JavaOfflineExampleSpec"
```

See [Testing your Java code](../guide/java#testing-your-code) for scripting replies, failures and checking calls.

## Java AI Service Example

**File:** [`JavaAiServiceExample.java`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/java/org/llm4s/samples/java/JavaAiServiceExample.java)

An annotated `SupportAssistant` interface that `Llm4s.aiService` implements: a templated system message, an enum and a
record as return types, an `LlmResult` for explicit failure handling and a `@MemoryId` conversation, all answered by
`FakeLlmClient`, without an API key or network access.

```bash
sbt "samples/runMain org.llm4s.samples.java.JavaAiServiceExample"
sbt "samples/testOnly org.llm4s.samples.java.JavaAiServiceExampleSpec"
```

See [Java AI services](../guide/java-ai-services) for the annotations, return types, memory and tools.

## Playground

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/playground/`

### CliPlaygroundDemo {#cli-playground-demo}

**File:** [`CliPlaygroundDemo.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/playground/CliPlaygroundDemo.scala)

Fully offline playground demo — no API key or network access required.
Replays 6 pre-recorded scenarios with ANSI-coloured output, then drops into an
interactive prompt loop so you can type your own queries and see simulated traced
responses in real time.

```bash
sbt "samples/runMain org.llm4s.samples.playground.CliPlaygroundDemo"
```

**What it demonstrates:**
- Simple text completion
- Multi-turn conversation
- Tool calling
- Agent pipeline (multi-step orchestration)
- Error handling and recovery
- Token usage awareness
- Interactive REPL-style prompt loop (Scenario 7)

**Perfect for:** First-time users and workshop attendees exploring LLM4S before wiring up a real provider

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/playground/CliPlaygroundDemo.scala)

---

## Basic Examples

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/basic/`

### TraceCollectorExample {#trace-collector}

**File:** [`TraceCollectorExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/TraceCollectorExample.scala)

Records hand-written trace events in an in-memory `TraceStore` and queries them in the same process. No model call, API key, trace server, or network access is needed.

```bash
sbt "samples/runMain org.llm4s.samples.basic.TraceCollectorExample"
```

**What it demonstrates:**
- `TraceCollectorTracing` recording custom events, a tool call, completion data, token usage, and an error
- Reading spans for a trace and querying `TraceStore` pages
- Combining collectors with `TracingComposer` and comparing the spans added by a second event

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/TraceCollectorExample.scala)

---

### BasicLLMCallingExample {#basic-llm-calling}

**File:** [`BasicLLMCallingExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/BasicLLMCallingExample.scala)

Simple multi-turn conversations demonstrating system, user, and assistant messages.

```bash
sbt "samples/runMain org.llm4s.samples.basic.BasicLLMCallingExample"
```

**What it demonstrates:**
- Creating a conversation with multiple message types
- System message for setting assistant behavior
- Multi-turn context with AssistantMessage
- Token usage tracking
- Error handling with Result types

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/BasicLLMCallingExample.scala)

---

### StreamingExample {#streaming}

**File:** [`StreamingExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/StreamingExample.scala)

Compare streaming vs non-streaming responses with performance metrics.

```bash
sbt "samples/runMain org.llm4s.samples.basic.StreamingExample"
```

**What it demonstrates:**
- Real-time token-by-token output
- Performance comparison (streaming vs batch)
- Chunk processing
- Measuring response times

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/StreamingExample.scala)

---

### AdvancedStreamingExample

**File:** [`AdvancedStreamingExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/AdvancedStreamingExample.scala)

Streaming with progress indicators, throughput metrics and a histogram of chunk delays.

```bash
sbt "samples/runMain org.llm4s.samples.basic.AdvancedStreamingExample"
```

**What it demonstrates:**
- Advanced error handling during streaming
- Metrics accumulated across chunks
- Progress tracking
- Stream termination handling

---

### BasicLLMCallingWithTrace

**File:** [`BasicLLMCallingWithTrace.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/BasicLLMCallingWithTrace.scala)

Basic LLM calls with integrated tracing for observability.

```bash
# Configure tracing
export TRACING_MODE=console
sbt "samples/runMain org.llm4s.samples.basic.BasicLLMCallingWithTrace"
```

**What it demonstrates:**
- Console tracing integration
- Token usage tracking
- Request/response logging
- Performance metrics

---

### EnhancedTracingExample

**File:** [`EnhancedTracingExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/EnhancedTracingExample.scala)

Advanced tracing with detailed token usage and agent result snapshots.

```bash
export TRACING_MODE=console
sbt "samples/runMain org.llm4s.samples.basic.EnhancedTracingExample"
```

**What it demonstrates:**
- Detailed trace information
- Tracing an agent result
- Token usage analysis
- Multi-level tracing

---

### LangfuseSampleTraceRunner

**File:** [`LangfuseSampleTraceRunner.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/LangfuseSampleTraceRunner.scala)

Production-grade tracing with Langfuse backend.

```bash
export TRACING_MODE=langfuse
export LANGFUSE_PUBLIC_KEY=pk-lf-...
export LANGFUSE_SECRET_KEY=sk-lf-...
sbt "samples/runMain org.llm4s.samples.basic.LangfuseSampleTraceRunner"
```

**What it demonstrates:**
- Langfuse integration
- Production observability
- Trace persistence
- Analytics dashboard

[Learn more about Langfuse →](https://langfuse.com)

---

### OllamaExample {#ollama}

**File:** [`OllamaExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/OllamaExample.scala)

Using local Ollama models instead of cloud providers.

```bash
# Start Ollama
ollama serve &
ollama pull llama2

# Run example - the samples' default section is ollama-local;
# OLLAMA_MODEL and OLLAMA_BASE_URL are bound by the samples' application.conf
export OLLAMA_MODEL=llama2
sbt "samples/runMain org.llm4s.samples.basic.OllamaExample"
```

**What it demonstrates:**
- Local model execution
- No API key required
- Provider flexibility
- Cost-free development

---

### OllamaStreamingExample

**File:** [`OllamaStreamingExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/OllamaStreamingExample.scala)

Streaming responses with local Ollama models.

```bash
export OLLAMA_MODEL=llama2   # read by the samples' application.conf
sbt "samples/runMain org.llm4s.samples.basic.OllamaStreamingExample"
```

To enable raw provider exchange logging and write timestamped JSONL files to a specific directory:

```bash
export OLLAMA_MODEL=llama2
sbt "samples/runMain org.llm4s.samples.basic.OllamaStreamingExample /tmp/my-provider-exchanges"
```

**What it demonstrates:**
- Local streaming
- Ollama-specific features
- Performance characteristics
- Raw provider exchange logging to JSONL

---

### AgentLLMCallingExample

**File:** [`AgentLLMCallingExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/AgentLLMCallingExample.scala)

Making LLM calls from within an agent context.

```bash
sbt "samples/runMain org.llm4s.samples.basic.AgentLLMCallingExample"
```

**What it demonstrates:**
- Agent-based LLM calls
- Context management
- Tracing an agent result

---
### ProviderFallbackExample

**File:** [`ProviderFallbackExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/ProviderFallbackExample.scala)

LLM calls with automatic provider fallback for reliability.

```bash
sbt "samples/runMain org.llm4s.samples.basic.ProviderFallbackExample"
```
**What it demonstrates:**
- Multiple provider configurations
- Automatic fallback on failure
- Enhanced reliability

---

### ProviderDiscoveryExample

**File:** [`ProviderDiscoveryExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/ProviderDiscoveryExample.scala)

Inspect providers and embedding providers discovered from the classpath, and compare with explicit registration.

```bash
sbt "samples/runMain org.llm4s.samples.basic.ProviderDiscoveryExample"
```

**What it demonstrates:**
- Dynamic provider discovery via `ProviderRegistry.discover()`
- Inspecting `ProviderRegistryReport` (`report.describe`, `ids`, `embeddingIds`)
- Contrasting classpath discovery with explicit module registration (`ProviderRegistry.ofModules`)
- Diagnosing missing providers, collisions, and load failures without API keys or network access

---



### StructuredOutputExample {#structured-output}

**File:** [`StructuredOutputExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/StructuredOutputExample.scala)

Extracts an invoice from free text with `completeStructured`. The JSON schema is derived from the `Invoice` case class with `SchemaOf`, so the type is written once. OpenAI and Gemini enforce the schema while generating; Anthropic gets it as a system-message instruction.

**Needs:** the default provider: Ollama with the samples' `ollama-local` section, or any section you select (see [Choosing a Provider](#choosing-a-provider)). Use OpenAI or Gemini to see the schema enforced.

```bash
sbt "samples/runMain org.llm4s.samples.basic.StructuredOutputExample"
```

---

### RetryCompletionExample {#retry-completion}

**File:** [`RetryCompletionExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/RetryCompletionExample.scala)

One completion through a `ReliableClient`, which retries a transient failure (a rate limit, a timeout, a 5xx) and returns any other error at once.

**Needs:** the default provider: Ollama with the samples' `ollama-local` section, or any section you select (see [Choosing a Provider](#choosing-a-provider)).

```bash
export OLLAMA_MODEL=llama2
sbt "samples/runMain org.llm4s.samples.basic.RetryCompletionExample"
```

---

### DefaultNamedProviderExample {#default-named-provider}

**File:** [`DefaultNamedProviderExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/DefaultNamedProviderExample.scala)

Loads the provider that `llm4s.defaultProvider` names, sends one prompt and prints the reply: the named-providers configuration path in a few lines.

**Needs:** the default provider: Ollama with the samples' `ollama-local` section, or any section you select (see [Choosing a Provider](#choosing-a-provider)).

```bash
sbt "samples/runMain org.llm4s.samples.basic.DefaultNamedProviderExample"
```

---

### Llm4sConfigProviderExample {#llm4s-config-provider}

**File:** [`Llm4sConfigProviderExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/Llm4sConfigProviderExample.scala)

Reads a typed `ProviderConfig` with `Llm4sConfig.defaultProvider()`, builds a client from it and prints the provider and model it selected.

**Needs:** the default provider: Ollama with the samples' `ollama-local` section, or any section you select (see [Choosing a Provider](#choosing-a-provider)).

```bash
sbt "samples/runMain org.llm4s.samples.basic.Llm4sConfigProviderExample"
```

---

### ProviderKeyValidationMain {#provider-key-validation}

**File:** [`ProviderKeyValidationMain.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/ProviderKeyValidationMain.scala)

A small credentials check: it sends a fixed prompt ("Reply with exactly: CONNECTED") through the configured provider. A successful run shows that config loading, client creation, authentication and a completion all work.

**Needs:** the provider whose key you want to check, configured in the samples' `application.local.conf`.

```bash
sbt "samples/runMain org.llm4s.samples.basic.ProviderKeyValidationMain"
```

---

### ParallelNamedProvidersExample {#parallel-named-providers}

**File:** [`ParallelNamedProvidersExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/ParallelNamedProvidersExample.scala)

Sends the same prompt to six named providers at once (`openai-main`, `anthropic-main`, `gemini-main`, `deepseek-main`, `mistral-main`, `ollama-local`) and prints each reply or error.

**Needs:** a section for each provider you want answering, in the samples' `application.local.conf`, with its API key. Only `ollama-local` is there by default; the others fail with their configuration error.

```bash
sbt "samples/runMain org.llm4s.samples.basic.ParallelNamedProvidersExample"
```

---

### SerialNamedProvidersExample {#serial-named-providers}

**File:** [`SerialNamedProvidersExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/SerialNamedProvidersExample.scala)

The same six named providers as [ParallelNamedProvidersExample](#parallel-named-providers), called one after another.

**Needs:** as for [ParallelNamedProvidersExample](#parallel-named-providers).

```bash
sbt "samples/runMain org.llm4s.samples.basic.SerialNamedProvidersExample"
```

---

### NamedProviderModelListingExample {#named-provider-model-listing}

**File:** [`NamedProviderModelListingExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/NamedProviderModelListingExample.scala)

Lists the models of the `ollama-local` section through the provider's model-listing capability. Sections are loaded one by one with `Llm4sConfig.providerConfigs()`, so a broken section elsewhere is logged and does not stop the listing.

**Needs:** a running Ollama server. No API key.

```bash
sbt "samples/runMain org.llm4s.samples.basic.NamedProviderModelListingExample"
```

---

### ParallelNamedProviderModelListingExample {#parallel-model-listing}

**File:** [`ParallelNamedProviderModelListingExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/ParallelNamedProviderModelListingExample.scala)

Lists the models of every section under `llm4s.providers` in parallel. A section that fails to load (an unset key, a provider module missing from the classpath) is reported as FAILED with its error, and the others are still listed.

**Needs:** the provider sections you want listed. With only the default config, it lists Ollama's models.

```bash
sbt "samples/runMain org.llm4s.samples.basic.ParallelNamedProviderModelListingExample"
```

---

### SerialNamedProviderModelListingExample {#serial-model-listing}

**File:** [`SerialNamedProviderModelListingExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/SerialNamedProviderModelListingExample.scala)

The same listing as [ParallelNamedProviderModelListingExample](#parallel-model-listing), one section at a time.

**Needs:** as for [ParallelNamedProviderModelListingExample](#parallel-model-listing).

```bash
sbt "samples/runMain org.llm4s.samples.basic.SerialNamedProviderModelListingExample"
```

---

### GeminiTestExample {#gemini-test}

**File:** [`GeminiTestExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/GeminiTestExample.scala)

Exercises the Google Gemini provider: a plain completion, a streamed one and a tool call.

**Needs:** a Gemini section selected as the default provider, and `GOOGLE_API_KEY` (or `GEMINI_API_KEY`).

```bash
export GOOGLE_API_KEY=...
export LLM4S_PROVIDER=gemini-main
sbt "samples/runMain org.llm4s.samples.basic.GeminiTestExample"
```

---

### DeepSeekTestExample {#deepseek-test}

**File:** [`DeepSeekTestExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/DeepSeekTestExample.scala)

The same three checks against DeepSeek: a plain completion, a streamed one and a tool call.

**Needs:** a DeepSeek section selected as the default provider, and `DEEPSEEK_API_KEY`.

```bash
export DEEPSEEK_API_KEY=...
export LLM4S_PROVIDER=deepseek-main
sbt "samples/runMain org.llm4s.samples.basic.DeepSeekTestExample"
```

---

### VertexAIExample {#vertex-ai}

**File:** [`VertexAIExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/VertexAIExample.scala)

A completion through Gemini on Google Cloud's Vertex AI. The sample's Scaladoc shows the `vertexai` section to add (`project`, `location`, `model`).

**Needs:** a GCP project with Vertex AI, and credentials: `gcloud auth application-default login`, `GOOGLE_ACCESS_TOKEN`, `GOOGLE_APPLICATION_CREDENTIALS` or Workload Identity.

```bash
sbt "samples/runMain org.llm4s.samples.basic.VertexAIExample"
```

---

## Agent Examples

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/agent/`

### HumanReviewOfflineExample {#human-review-offline}

**File:** [`HumanReviewOfflineExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/HumanReviewOfflineExample.scala)

Approves, rejects, and edits three payment tool calls during a suspended agent run. A scripted model and in-memory tool make the whole review-and-resume flow offline: no API key, network, or keyboard input is needed.

```bash
sbt "samples/runMain org.llm4s.samples.agent.HumanReviewOfflineExample"
```

**What it demonstrates:**
- `ApprovalMiddleware` suspending a run for tool-call review
- Matching approve, reject, and edited decisions to their call IDs and resuming the thread
- The tool results visible to the model after review and the payments actually executed

See the [human-in-the-loop guide](../guide/agents/human-review) for the approval model.

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/HumanReviewOfflineExample.scala)

---

### PermissionRulesExample {#permission-rules}

**File:** [`PermissionRulesExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/PermissionRulesExample.scala)

Runs allow, deny, and ask permission rules against an in-memory file tool and a scripted model. It needs no API key and never writes to a real filesystem.

```bash
sbt "samples/runMain org.llm4s.samples.agent.PermissionRulesExample"
```

**What it demonstrates:**
- `PermissionRule.allow`, `deny`, and `ask` for tool resources and operations
- Matching write paths such as `/src/**`, `/etc/**`, and `/deploy/**`
- Denied tool results, approval decisions, and the final agent answer

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/PermissionRulesExample.scala)

---

### SingleStepAgentExample {#single-step}

**File:** [`SingleStepAgentExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/SingleStepAgentExample.scala)

A plain agent run with a step limit, printing the messages the run produced. (For step-level events, see the [streaming examples](#streaming-examples).)

```bash
sbt "samples/runMain org.llm4s.samples.agent.SingleStepAgentExample"
```

**What it demonstrates:**
- `Agent.builder(...).withMaxSteps(n)`
- Tool calling in a run
- Reading `AgentResult.messages`

**Perfect for:** Understanding what a run produces

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/SingleStepAgentExample.scala)

---

### MultiStepAgentExample {#multi-step}

**File:** [`MultiStepAgentExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/MultiStepAgentExample.scala)

Complete agent execution from start to finish with automatic tool calling.

```bash
sbt "samples/runMain org.llm4s.samples.agent.MultiStepAgentExample"
```

**What it demonstrates:**
- Automatic agent execution
- Tool calling loop
- Conversation completion
- Final response generation

**Perfect for:** Production-ready agent patterns

---

### MultiTurnConversationExample {#multi-turn}

**File:** [`MultiTurnConversationExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/MultiTurnConversationExample.scala)

Functional, immutable multi-turn conversation API.

```bash
sbt "samples/runMain org.llm4s.samples.agent.MultiTurnConversationExample"
```

**What it demonstrates:**
- `continueConversation()` pattern
- Immutable results, a conversation carried by its thread
- No `var` or mutation
- Clean functional style

**Key code:**
```scala
val result2 = agent.continueConversation(result1, "Follow-up question")
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/MultiTurnConversationExample.scala)

---

### LongConversationExample {#long-conversation}

**File:** [`LongConversationExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/LongConversationExample.scala)

Long conversations with automatic context window pruning.

```bash
sbt "samples/runMain org.llm4s.samples.agent.LongConversationExample"
```

**What it demonstrates:**
- `runMultiTurn()` helper method
- Automatic token management
- Context window pruning strategies
- Memory-efficient conversations

**Key code:**
```scala
val config = ContextWindowConfig(
  maxMessages = Some(20),
  pruningStrategy = PruningStrategy.OldestFirst
)
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/LongConversationExample.scala)

---

### OfflineContextWindowExample {#offline-context-window}

**File:** [`OfflineContextWindowExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/OfflineContextWindowExample.scala)

What `ContextWindowMiddleware` sends versus what the thread stores. The same eight-turn conversation runs against a scripted model under `OldestFirst`, `MiddleOut` and `RecentTurnsOnly(2)` with `maxMessages = 6`; for each, the sample prints how many messages the thread stores, how many the last model call received, and the first user message the model still saw.

**Needs:** nothing: no API key, no server.

```bash
sbt "samples/runMain org.llm4s.samples.agent.OfflineContextWindowExample"
```

---

### ConversationPersistenceExample {#persistence}

**File:** [`ConversationPersistenceExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/ConversationPersistenceExample.scala)

Save a run's messages and load them as the `history` of a new thread.

```bash
sbt "samples/runMain org.llm4s.samples.agent.ConversationPersistenceExample"
```

**What it demonstrates:**
- Saving a completed run's messages to disk
- Loading them as `history` on a new thread
- JSON serialization
- Session management

**Key code:**
```scala
Files.writeString(path, write(result.messages))
agent.run(newThreadId, "Next question", RunConfig(), history = loaded)
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/ConversationPersistenceExample.scala)

---

### MCPAgentExample

**File:** [`MCPAgentExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/MCPAgentExample.scala)

Agents with Model Context Protocol (MCP) tool integration.

```bash
sbt "samples/runMain org.llm4s.samples.agent.MCPAgentExample"
```

**What it demonstrates:**
- MCP tool integration in agents
- External tool servers
- Protocol fallback handling

---

### BuiltinToolsAgentExample

**File:** [`BuiltinToolsAgentExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/BuiltinToolsAgentExample.scala)

Agent using built-in tools (DateTime, Calculator, web search, etc.).

```bash
sbt "samples/runMain org.llm4s.samples.agent.BuiltinToolsAgentExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/BuiltinToolsAgentExample.scala)

---

### DeepResearchExample {#deep-research}

**File:** [`DeepResearchExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/harness/DeepResearchExample.scala)

The first harness exit example ([design §4.38](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime/4.38-stage-3-slice-p2-exit-examples.md)):
`HarnessProfile.deepAgents` on state files, with a skill and an `AGENTS.md` the application ships
(`StaticFileBackend`), permission rules, offload of a long fetched page, summarisation, semantic memory, a typed
answer and the SQLite checkpointer. Its first "process" stops once the first tool result is committed; the second
`recover`s the run from the same file and prints the report the agent wrote.

```bash
sbt "samples/runMain org.llm4s.samples.harness.DeepResearchExample"
```

**What it demonstrates:**
- Tool policy: reads anywhere, writes under `/research/` and to `/report.md`, fetches from one site
- Context management: offload to `/large_tool_results`, read back by path; summarisation
- Streaming: the plan (`TodosUpdated`) and the answer (`TextDelta`) through `EventHandlers`
- Checkpoint and `recover` in a fresh runtime; persisted artifacts read back from SQLite

`DeepResearchAcceptanceSpec` runs the same agent on a scripted model, with a crash at each point that matters.

---

### CodingWorkspaceExample {#coding-workspace}

**File:** [`CodingWorkspaceExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/harness/CodingWorkspaceExample.scala)

The second harness exit example: a coding agent in a workspace container (`WorkspaceFileBackend`, `execute`), under
rules that allow writes under `/src/` and ask before `execute`. The run suspends when the agent asks to run its
check; a fresh runtime over the same SQLite file shows you the command, asks you to approve it, and `resume`s the
run with your answer: an approved command runs once, a rejected one not at all.
Needs Docker and the workspace-runner image (`sbt workspaceRunner/Docker/publishLocal`).

```bash
sbt "samples/runMain org.llm4s.samples.harness.CodingWorkspaceExample llm4s/workspace-runner:<tag>"
```

`CodingWorkspaceAcceptanceSpec` runs the same agent on a scripted model over an in-memory workspace;
`CodingWorkspaceIntegrationSpec` (`sbt testWorkspace`) runs the scenario against the container.

---

### ParallelDeepResearchExample {#parallel-deep-research}

**File:** [`ParallelDeepResearchExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/harness/ParallelDeepResearchExample.scala)

The subagents exit example ([design §4.49](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime/4.49-stage-4-slice-p2-exit-example.md)):
deep research ported to parallel specialists. A lead on `HarnessProfile.deepAgents` gives each question to a typed
`researcher` subagent (granted the lead's `fetch_page`), all in one message, at most two at once, and has a `critic`
subagent review the draft before it answers with a typed brief. Its first "process" stops once the first child's
report is committed; the second `recover`s the lead from the same SQLite file without running the finished child
again, and asks you about any fetch outside the allowed site.

```bash
sbt "samples/runMain org.llm4s.samples.harness.ParallelDeepResearchExample"
```

**What it demonstrates:**
- `TypedAgent[I, O]` specialists through `task_<id>` tools: typed input and typed reports, nothing else crosses
- `DelegationConfig(maxConcurrentChildren = 2)` bounding a batch of three
- A child's approval suspending the lead, answered through `Agent.resume`; a child's failure as a tool error
- The merged stream (`nested = true`): `TaskStarted`, each child's text, `TaskEnded`
- `recover` in a fresh runtime that reuses finished children, and `forget` deleting every child thread

`ParallelDeepResearchAcceptanceSpec` runs the same agent on a scripted model: parallel, crash, failure, approval,
cancel, streams and cleanup.

---

### AdaptiveWindowingExample {#adaptive-windowing}

**File:** [`AdaptiveWindowingExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/AdaptiveWindowingExample.scala)

Runs multi-turn agents whose context window comes from `PruningStrategy.AdaptiveWindowing`: balanced, cost-optimised and quality-optimised settings, then a multi-model production setup. The window follows the model's context size and prices.

**Needs:** the default provider: Ollama with the samples' `ollama-local` section, or any section you select (see [Choosing a Provider](#choosing-a-provider)).

```bash
sbt "samples/runMain org.llm4s.samples.agent.AdaptiveWindowingExample"
```

---

### ResearcherAgentExample {#researcher-agent}

**File:** [`ResearcherAgentExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/ResearcherAgentExample.scala)

An agent that plans a research strategy, searches the web, news, images and videos with the four Brave Search tools, choosing which to use, and writes up a report.

**Needs:** the default provider: Ollama with the samples' `ollama-local` section, or any section you select (see [Choosing a Provider](#choosing-a-provider)), and `BRAVE_SEARCH_API_KEY`.

```bash
export BRAVE_SEARCH_API_KEY=your-brave-api-key
sbt "samples/runMain org.llm4s.samples.agent.ResearcherAgentExample"
```

---

### SqliteRestartRecoveryExample {#sqlite-restart-recovery}

**File:** [`SqliteRestartRecoveryExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/durable/SqliteRestartRecoveryExample.scala)

Restart and recovery with the SQLite checkpointer. A run fetching three reports in parallel stops part-way, as after `kill -9`; a second "process" opens the same file, waits for the dead run's claim to expire, and finishes the run, reusing the two fetches that had completed. Pass a path to keep the database file.

**Needs:** nothing: no API key, no server.

```bash
sbt "samples/runMain org.llm4s.samples.durable.SqliteRestartRecoveryExample"
```

---

### OfflineRecoverExample {#offline-recover}

**File:** [`OfflineRecoverExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/OfflineRecoverExample.scala)

Continuing a failed run with `agent.recover`. A scripted model calls `read_config` and `deploy` in one turn; `deploy` returns `ToolOutcome.Fatal`, so the run fails with `GraphError.ToolFailed`. Once the target is reachable, `recover` finishes the same thread: `read_config` is not run again and the model is not asked again for that turn.

**Needs:** nothing: no API key, no server.

```bash
sbt "samples/runMain org.llm4s.samples.agent.OfflineRecoverExample"
```

---

## Tool Examples

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/toolapi/`

### WeatherToolExample {#weather}

**File:** [`WeatherToolExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/toolapi/WeatherToolExample.scala)

Simple tool definition and execution.

```bash
sbt "samples/runMain org.llm4s.samples.toolapi.WeatherToolExample"
```

**What it demonstrates:**
- Basic tool creation with `ToolBuilder`
- Parameter schema definition
- Tool execution
- Return value handling

**Key code:**
```scala
val toolSafe: Result[ToolFunction[WeatherResult]] =
  ToolBuilder[WeatherResult]("get_weather", "Get current weather for a location", schema)
    .withHandler(weatherHandler)
    .build()
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/toolapi/WeatherToolExample.scala)

---

### MultiToolExample {#multi-tool}

**File:** [`MultiToolExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/toolapi/MultiToolExample.scala)

Multiple tools with different parameter types.

```bash
sbt "samples/runMain org.llm4s.samples.toolapi.MultiToolExample"
```

**What it demonstrates:**
- Calculator tool
- Search tool
- Multiple tools in one registry
- Tool precedence and selection

**Key code:**
```scala
val tools: Result[ToolRegistry] = ToolRegistry.of(Seq(calculatorTool, searchTool))
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/toolapi/MultiToolExample.scala)

---

### ErrorMessageDemonstration

**File:** [`ErrorMessageDemonstration.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/toolapi/ErrorMessageDemonstration.scala)

Error handling in tool execution with helpful messages.

```bash
sbt "samples/runMain org.llm4s.samples.toolapi.ErrorMessageDemonstration"
```

**What it demonstrates:**
- Tool validation errors
- Helpful error messages
- Error recovery patterns

---

### ImprovedErrorMessageDemo

**File:** [`ImprovedErrorMessageDemo.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/toolapi/ImprovedErrorMessageDemo.scala)

Enhanced error reporting for better debugging.

```bash
sbt "samples/runMain org.llm4s.samples.toolapi.ImprovedErrorMessageDemo"
```

**What it demonstrates:**
- Detailed error context
- Stack traces
- Debugging information

---

### BuiltinToolsExample

**File:** [`BuiltinToolsExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/toolapi/BuiltinToolsExample.scala)

Using the built-in tools library (DateTime, Calculator, UUID, JSON, HTTP, etc.).

```bash
sbt "samples/runMain org.llm4s.samples.toolapi.BuiltinToolsExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/toolapi/BuiltinToolsExample.scala)

---

### ParallelToolExecutionExample

**File:** [`ParallelToolExecutionExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/toolapi/ParallelToolExecutionExample.scala)

Executing multiple tool calls in parallel with different strategies.

```bash
sbt "samples/runMain org.llm4s.samples.toolapi.ParallelToolExecutionExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/toolapi/ParallelToolExecutionExample.scala)

---

### TypedCalculatorExample {#typed-calculator}

**File:** [`TypedCalculatorExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/toolapi/TypedCalculatorExample.scala)

The built-in calculator tool three ways: built by hand, as a typed tool whose schema is derived from a case class (`Tool.of`), and with a named tuple for its arguments. It prints the three schemas so you can compare them.

**Needs:** nothing: no API key, no server.

```bash
sbt "samples/runMain org.llm4s.samples.toolapi.TypedCalculatorExample"
```

---

## Guardrails Examples

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/guardrails/`

### BasicInputValidationExample {#basic}

**File:** [`BasicInputValidationExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/BasicInputValidationExample.scala)

Basic input validation with built-in guardrails.

```bash
sbt "samples/runMain org.llm4s.samples.guardrails.BasicInputValidationExample"
```

**What it demonstrates:**
- LengthCheck guardrail for input size validation
- ProfanityFilter for content filtering
- Declarative validation before agent processing
- Clear error messages for validation failures

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/BasicInputValidationExample.scala)

---

### CustomGuardrailExample {#custom}

**File:** [`CustomGuardrailExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/CustomGuardrailExample.scala)

Build custom guardrails for application-specific validation.

```bash
sbt "samples/runMain org.llm4s.samples.guardrails.CustomGuardrailExample"
```

**What it demonstrates:**
- Implementing custom InputGuardrail trait
- Keyword requirement validation
- Reusable validation logic
- Testing validation success and failure cases

**Key code:**
```scala
class KeywordRequirementGuardrail(requiredKeywords: Set[String]) extends InputGuardrail {
  def validate(value: String): Result[String] = {
    // Custom validation logic
  }
}
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/CustomGuardrailExample.scala)

---

### CompositeGuardrailExample {#composite}

**File:** [`CompositeGuardrailExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/CompositeGuardrailExample.scala)

Combine multiple guardrails with different composition strategies.

```bash
sbt "samples/runMain org.llm4s.samples.guardrails.CompositeGuardrailExample"
```

**What it demonstrates:**
- Sequential composition (all must pass in order)
- All composition (all must pass; every failure is reported)
- Any composition (at least one must pass)
- Error accumulation and reporting

**Key code:**
```scala
val allGuardrails = CompositeGuardrail.all(Seq(
  LengthCheck(min = 10, max = 1000),
  ProfanityFilter(),
  customGuardrail
))
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/CompositeGuardrailExample.scala)

---

### PromptInjectionExample {#prompt-injection}

**File:** [`PromptInjectionExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/PromptInjectionExample.scala)

Blocks prompt-injection attempts with the built-in `PromptInjectionDetector`, which matches regular expressions and needs no model call. The sample uses a scripted model, so it runs with no API key and no network.

```bash
sbt "samples/runMain org.llm4s.samples.guardrails.PromptInjectionExample"
```

**What it demonstrates:**
- A normal question passing and instruction-override, role-manipulation and system-prompt attacks being blocked
- Normalisation: an attack in fullwidth letters or split by a zero-width space still matches
- Sensitivity: the `strict` preset blocks a medium-severity attack that `InjectionSensitivity.Low` lets through
- A custom `InjectionPattern` added to `InjectionPattern.default`
- The detector as an agent's input guardrail: a blocked query ends the run `AgentStatus.Blocked` before the model is called

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/PromptInjectionExample.scala)

---

### JSONOutputValidationExample

**File:** [`JSONOutputValidationExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/JSONOutputValidationExample.scala)

Validate LLM outputs are valid JSON.

```bash
sbt "samples/runMain org.llm4s.samples.guardrails.JSONOutputValidationExample"
```

**What it demonstrates:**
- Output guardrails (run after LLM response)
- JSON format validation
- Structured output enforcement
- Integration with agent workflows

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/JSONOutputValidationExample.scala)

---

### MultiTurnToneValidationExample

**File:** [`MultiTurnToneValidationExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/MultiTurnToneValidationExample.scala)

Validate conversational tone across multiple turns.

```bash
sbt "samples/runMain org.llm4s.samples.guardrails.MultiTurnToneValidationExample"
```

**What it demonstrates:**
- ToneValidator for output validation
- Maintaining consistent tone
- Multi-turn conversation with guardrails
- Professional/friendly tone enforcement

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/MultiTurnToneValidationExample.scala)

---

### FactualityGuardrailExample

**File:** [`FactualityGuardrailExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/FactualityGuardrailExample.scala)

LLM-as-Judge guardrail for validating factual accuracy of responses.

```bash
sbt "samples/runMain org.llm4s.samples.guardrails.FactualityGuardrailExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/FactualityGuardrailExample.scala)

---

### LLMJudgeGuardrailExample

**File:** [`LLMJudgeGuardrailExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/LLMJudgeGuardrailExample.scala)

Using LLM-as-Judge for content safety, quality, and tone validation.

```bash
sbt "samples/runMain org.llm4s.samples.guardrails.LLMJudgeGuardrailExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/LLMJudgeGuardrailExample.scala)

---

### OfflineToolGuardrailExample {#offline-tool-guardrail}

**File:** [`OfflineToolGuardrailExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/guardrails/OfflineToolGuardrailExample.scala)

Guardrails on tool calls and tool results with `ToolGuardrailMiddleware`, with a scripted model. A `fetch_page` tool reads three pages: a card number in one is masked before the model sees it, a prompt injection in another is refused, and a call to a blocked host is refused before the tool runs. Each refusal is an error the model reads, and every run still ends with an answer.

**Needs:** nothing: no API key, no server.

```bash
sbt "samples/runMain org.llm4s.samples.guardrails.OfflineToolGuardrailExample"
```

---

## Handoff Examples

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/handoff/`

### SimpleTriageHandoffExample

**File:** [`SimpleTriageHandoffExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/handoff/SimpleTriageHandoffExample.scala)

Basic agent-to-agent handoff for routing queries to specialists.

```bash
sbt "samples/runMain org.llm4s.samples.handoff.SimpleTriageHandoffExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/handoff/SimpleTriageHandoffExample.scala)

---

### MathSpecialistHandoffExample

**File:** [`MathSpecialistHandoffExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/handoff/MathSpecialistHandoffExample.scala)

Handoff to a math specialist agent for complex calculations.

```bash
sbt "samples/runMain org.llm4s.samples.handoff.MathSpecialistHandoffExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/handoff/MathSpecialistHandoffExample.scala)

---

### ContextPreservationExample

**File:** [`ContextPreservationExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/handoff/ContextPreservationExample.scala)

Preserving conversation context when handing off between agents.

```bash
sbt "samples/runMain org.llm4s.samples.handoff.ContextPreservationExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/handoff/ContextPreservationExample.scala)

---

## Memory Examples

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/memory/`

### BasicMemoryExample

**File:** [`BasicMemoryExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/memory/BasicMemoryExample.scala)

Getting started with the memory system for recording facts and retrieving context.

```bash
sbt "samples/runMain org.llm4s.samples.memory.BasicMemoryExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/memory/BasicMemoryExample.scala)

---

### ConversationMemoryExample

**File:** [`ConversationMemoryExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/memory/ConversationMemoryExample.scala)

Using memory to maintain context across conversation turns.

```bash
sbt "samples/runMain org.llm4s.samples.memory.ConversationMemoryExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/memory/ConversationMemoryExample.scala)

---

### MemoryWithAgentExample

**File:** [`MemoryWithAgentExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/memory/MemoryWithAgentExample.scala)

Integrating memory with agent workflows for personalized responses.

```bash
sbt "samples/runMain org.llm4s.samples.memory.MemoryWithAgentExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/memory/MemoryWithAgentExample.scala)

---

### SQLiteMemoryExample

**File:** [`SQLiteMemoryExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/memory/SQLiteMemoryExample.scala)

Persistent memory storage using SQLite backend.

```bash
sbt "samples/runMain org.llm4s.samples.memory.SQLiteMemoryExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/memory/SQLiteMemoryExample.scala)

---

### VectorMemoryExample

**File:** [`VectorMemoryExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/memory/VectorMemoryExample.scala)

Semantic memory search using embeddings and vector store.

```bash
sbt "samples/runMain org.llm4s.samples.memory.VectorMemoryExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/memory/VectorMemoryExample.scala)

---

### DocumentQAExample (RAG)

**File:** [`DocumentQAExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/rag/DocumentQAExample.scala)

Complete RAG (Retrieval-Augmented Generation) pipeline demonstrating document Q&A with semantic search.

```bash
# With mock embeddings (no API key needed for embeddings), answering with
# the default ollama-local section - or select another, see "Running Examples"
sbt "samples/runMain org.llm4s.samples.rag.DocumentQAExample"

# With real OpenAI embeddings: EMBEDDING_MODEL is bound by llm4s-core, and
# OPENAI_API_KEY by llm4s-openai (the key OpenAI chat sections use too)
export EMBEDDING_MODEL=openai/text-embedding-3-small
export OPENAI_API_KEY=sk-...
sbt "samples/runMain org.llm4s.samples.rag.DocumentQAExample"
```

**What it demonstrates:**
- Document loading and text extraction
- Text chunking with configurable size and overlap
- Embedding generation (mock or real via OpenAI/VoyageAI)
- Vector storage with SQLite backend
- Semantic similarity search
- RAG prompt construction with context
- Answer generation with source citations

**Key code:**
```scala
// Ingest documents
val chunks = ChunkingUtils.chunkText(document.text, config.chunkSize, config.chunkOverlap)
s.store(Memory.fromKnowledge(content = chunk, source = fileName, chunkIndex = Some(idx)))

// Query with semantic search, then answer from what it found
store.search(query, config.topK, MemoryFilter.ByType(MemoryType.Knowledge))
client.complete(conversation)
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/rag/DocumentQAExample.scala)

---

### MemoryConsolidationExample {#memory-consolidation}

**File:** [`MemoryConsolidationExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/memory/MemoryConsolidationExample.scala)

An `LLMMemoryManager` fills its store with conversations, user facts, entity facts and knowledge, then has the model consolidate related memories into fewer entries, and prints the result with its metadata.

**Needs:** the default provider: Ollama with the samples' `ollama-local` section, or any section you select (see [Choosing a Provider](#choosing-a-provider)).

```bash
sbt "samples/runMain org.llm4s.samples.memory.MemoryConsolidationExample"
```

---

## Context Management

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/context/`

Token windows, compression, digests and tool-output externalization. Each example below runs one part of the
pipeline on its own; `ContextPipelineExample` runs them together through `ContextManager`.

### ContextPipelineExample {#context-pipeline}

End-to-end context management pipeline with compaction and squeezing.

```bash
sbt "samples/runMain org.llm4s.samples.context.ContextPipelineExample"
```

---

### DeterministicCompressionExample {#deterministic-compression}

**File:** [`DeterministicCompressionExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/context/DeterministicCompressionExample.scala)

`DeterministicCompressor` on five fixtures, from mostly prose to large tool outputs: tool outputs are externalized or compacted first, then optional text rules (filler cleanup, repetition squeeze) run until the cap is met or nothing more can be removed.

**Needs:** nothing: no API key, no server.

```bash
sbt "samples/runMain org.llm4s.samples.context.DeterministicCompressionExample"
```

---

### HistoryDigestExample {#history-digest}

**File:** [`HistoryDigestExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/context/HistoryDigestExample.scala)

`HistoryCompressor.compressToDigest` replaces older messages with `[HISTORY_SUMMARY]` digests and keeps the last K messages as they are. It reports the token counts for several budgets and values of K.

**Needs:** no API key and no model call. It reads the model name of the default provider section to count tokens.

```bash
sbt "samples/runMain org.llm4s.samples.context.HistoryDigestExample"
```

---

### LlmDigestSqueezeExample {#llm-digest-squeeze}

**File:** [`LlmDigestSqueezeExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/context/LlmDigestSqueezeExample.scala)

`LLMCompressor.squeezeDigest` has the model rewrite `[HISTORY_SUMMARY]` digests down to a token cap, leaving recent messages untouched, and reports the reduction for several caps and kinds of content.

**Needs:** the default provider: Ollama with the samples' `ollama-local` section, or any section you select (see [Choosing a Provider](#choosing-a-provider)).

```bash
sbt "samples/runMain org.llm4s.samples.context.LlmDigestSqueezeExample"
```

---

### ToolExternalizationExample {#tool-externalization}

**File:** [`ToolExternalizationExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/context/ToolExternalizationExample.scala)

`ToolOutputCompressor` on large tool outputs (JSON, logs, a stack trace, a base64 image, a database result): each is compressed inline or moved into an in-memory `ArtifactStore` with a pointer, depending on the size threshold.

**Needs:** nothing: no API key, no server.

```bash
sbt "samples/runMain org.llm4s.samples.context.ToolExternalizationExample"
```

---

### TokenWindowExample {#token-window}

**File:** [`TokenWindowExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/context/tokens/TokenWindowExample.scala)

Token counting and conversation trimming, checked against real calls. It works with OpenAI, Anthropic and Azure OpenAI models.

**Needs:** an OpenAI, Anthropic or Azure section selected as the default provider, with its API key.

```bash
export OPENAI_API_KEY=sk-...
export LLM4S_PROVIDER=openai-main
sbt "samples/runMain org.llm4s.samples.context.tokens.TokenWindowExample"
```

---


## Embeddings

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/embeddingsupport/`

### QueryTransformerExample {#query-transformer}

**File:** [`QueryTransformerExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/rag/QueryTransformerExample.scala)

Compares retrieval results before and after abbreviation expansion and a scripted LLM query rewrite, then chains transformers and propagates an intentional failure. It runs offline with scripted embeddings and model responses, so no API key is needed.

```bash
sbt "samples/runMain org.llm4s.samples.rag.QueryTransformerExample"
```

**What it demonstrates:**
- `QueryTransformer` implementations and transformed-query inspection
- Abbreviation expansion, LLM rewriting, and chained transformers around the same document set
- Ranking differences and deterministic error propagation

See [RAG query transformers](../guide/rag-query-transformers) for the pipeline model.

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/rag/QueryTransformerExample.scala)

---

### DocumentLoaderExample {#document-loader}

**File:** [`DocumentLoaderExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/rag/DocumentLoaderExample.scala)

Explores text, file, and directory loaders, loader composition, filtering, and the places where ingestion fits into RAG. The runnable local demonstrations need no API key; provider-backed `RAG.builder()` ingestion is included only as commented code.

```bash
sbt "samples/runMain org.llm4s.samples.rag.DocumentLoaderExample"
```

**What it demonstrates:**
- Building a `TextLoader` from in-memory documents
- `FileLoader` and recursive `DirectoryLoader` extension filtering
- Combining loaders with `++` and filtering documents
- Where build-time and ingest-time RAG loading would be used

See the [document loader guide](../guide/document-loaders) for supported sources and ingestion behavior.

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/rag/DocumentLoaderExample.scala)

---

### EmbeddingExample {#embedding-example}

Complete embedding pipeline with similarity search and visualization.

```bash
sbt "samples/runMain org.llm4s.samples.embeddingsupport.EmbeddingExample"
```

**What it demonstrates:**
- Creating embeddings from text
- Similarity scoring
- Vector search
- Result visualization
- Chunking and preprocessing

[View all embedding examples →](#embeddings)

---

### EvalDatasetExample

[EvalDatasetExample.scala](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/rag/EvalDatasetExample.scala) builds a golden set of evaluation questions without an API key. It validates inputs before storing them, selects questions by tag and ID, and shows how a snapshot stays fixed as the dataset grows. A JSONL round trip ends with five imported examples and one skipped line.

```bash
sbt "samples/runMain org.llm4s.samples.rag.EvalDatasetExample"
```

### HybridSearchExample {#hybrid-search}

**File:** [`HybridSearchExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/rag/HybridSearchExample.scala)

Runs one query through `HybridSearcher` with each fusion strategy (`VectorOnly`, `KeywordOnly`, `RRF`,
`WeightedScore`) and prints the rank, id and scores of each result. Fully offline: the embeddings are
hand-written 3-dimensional vectors, so no API key or network is needed.

```bash
sbt "samples/runMain org.llm4s.samples.rag.HybridSearchExample"
```

**What it demonstrates:**
- `HybridSearcher.inMemory()` and indexing a document into both the vector store and the keyword index
- A query where vector and keyword search disagree about the best document
- How RRF and weighted-score fusion reconcile the two lists, and how the weights move the winner

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/rag/HybridSearchExample.scala)

---

### S3LoaderExample {#s3-loader}

**File:** [`S3LoaderExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/rag/S3LoaderExample.scala)

Load and ingest documents from AWS S3 buckets with full PDF/DOCX support.

```bash
# First, set AWS credentials
export AWS_ACCESS_KEY_ID=your-key
export AWS_SECRET_ACCESS_KEY=your-secret
# and an embedding model, as provider/model
export EMBEDDING_MODEL=ollama/nomic-embed-text

sbt "samples/runMain org.llm4s.samples.rag.S3LoaderExample"
```

**What it demonstrates:**
- Loading documents from S3 buckets
- PDF and DOCX extraction from cloud storage
- Incremental sync with change detection via ETags
- Using S3Loader with RAG.sync()
- LocalStack testing setup

**Key Code:**
```scala
import org.llm4s.rag.loader.s3.S3Loader

// Load all supported documents from S3
val loader = S3Loader(
  bucket = "my-documents",
  prefix = "docs/",
  region = "us-east-1"
)

// Sync with change detection
rag.sync(loader) match {
  case Right(stats) =>
    println(s"Added: ${stats.added}, Updated: ${stats.updated}")
  case Left(err) =>
    // The bucket could not be listed: no credentials, missing bucket, access denied.
    // Nothing was deleted from the index.
    println(s"Error: ${err.message}")
}
```

A listing that fails - on the first page or a later one - is a `Left`, never a successful sync
of 0 documents; an empty bucket is `Right` with 0. An object that is listed but cannot be read
(a transient `GetObject` error) keeps its indexed version rather than being deleted as gone.
With no AWS credentials the example ends with:

```text
Sync failed: Failed to list S3 objects from s3://my-documents/docs/: Unable to load credentials from any of the providers in the chain ...
Common issues:
  - Check AWS credentials are configured
  ...
Skipping the example query: the index was not synced.
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/rag/S3LoaderExample.scala)

---

### DocumentExtractionInspector {#document-extraction-inspector}

**File:** [`DocumentExtractionInspector.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/rag/DocumentExtractionInspector.scala)

Shows what `llm4s-rag`'s `TikaDocumentExtractor` makes of a file or a directory of files, so you can check
extraction quality before indexing. For each file it prints the MIME type Tika detects, the `MediaType` it resolves
to, the extractor used (PDFBox, POI, UTF-8 text or the Tika fallback), the character and line counts, the extractor's
metadata and a 200-character preview. A file that cannot be extracted is reported with its error and the run carries
on. Fully offline: no API key or network.

```bash
# No argument: writes sample .txt, .md, .html, .docx and .pdf files (and one corrupt PDF) to a temp dir
sbt "samples/runMain org.llm4s.samples.rag.DocumentExtractionInspector"

# A single file, or every file under a directory
sbt "samples/runMain org.llm4s.samples.rag.DocumentExtractionInspector /path/to/report.pdf"
sbt "samples/runMain org.llm4s.samples.rag.DocumentExtractionInspector /path/to/docs"
```

**What it demonstrates:**
- `TikaDocumentExtractor.detectMimeType` and `extract`, and `MediaType.fromMimeType` from `llm4s-media`
- That detection reads content before the file name: a `.pdf` holding plain text is detected as `text/plain`
- Extraction failures surfacing as `Result` values rather than exceptions

Sample output for the generated DOCX:

```text
== /tmp/llm4s-extraction-.../report.docx
   MIME type : application/vnd.openxmlformats-officedocument.wordprocessingml.document
   Media type: unrecognised
   Extractor : Apache POI (XWPF)
   Format    : application/vnd.openxmlformats-officedocument.wordprocessingml.document
   Characters: 46
   Lines     : 2
   Metadata  : byteLength=2294, filename=report.docx, mimeType=application/vnd.openxmlformats-officedocument.wordprocessingml.document
   Preview   : Quarterly report Revenue grew in every region.
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/rag/DocumentExtractionInspector.scala)

---

## RAG in a Box

**Repository:** [github.com/llm4s/rag_in_a_box](https://github.com/llm4s/rag_in_a_box)

RAG in a Box is a production-ready RAG server built on the LLM4S framework. It provides a complete solution for document ingestion, semantic search, and AI-powered question answering.

**Key Features:**
- REST API for document management and querying
- Multi-format document support (text, markdown, PDF, URLs)
- Configurable chunking strategies (simple, sentence, markdown, semantic)
- Hybrid search with RRF fusion (vector + keyword)
- Vue.js admin dashboard with document browser and analytics
- Docker Compose and Kubernetes deployment options
- JWT authentication, Prometheus metrics, health checks

**Current Status:**
- 194 backend tests, 8 frontend E2E specs
- Security scanning (OWASP, Anchore)
- Comprehensive documentation

[View RAG in a Box →](https://github.com/llm4s/rag_in_a_box)

---

## MCP Examples

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/mcp/`

### OfflineMCPRoundTripExample {#offline-mcp-round-trip}

**File:** [`OfflineMCPRoundTripExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/mcp/OfflineMCPRoundTripExample.scala)

An MCP round trip in one command. It starts `DemonstrationMCPServer`'s tools on a free loopback port, lists them through an `MCPToolRegistry`, calls `currency_convert` directly, then hands the registry to an agent whose scripted model calls the same tool. The registry and the server are closed however the run ends.

**Needs:** nothing: no API key, no other process.

```bash
sbt "samples/runMain org.llm4s.samples.mcp.OfflineMCPRoundTripExample"
```

### MCPToolExample {#mcp-tool}

Basic MCP tool usage with automatic protocol fallback.

```bash
sbt "samples/runMain org.llm4s.samples.mcp.MCPToolExample"
```

**What it demonstrates:**
- MCP server connection
- Tool discovery
- Protocol handling (stdio, HTTP, SSE)
- Tool execution

[View all MCP examples →](#mcp-examples)

---

## Streaming Examples

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/streaming/`

### StreamingStructuredOutputExample {#streaming-structured-output}

**File:** [`StreamingStructuredOutputExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/StreamingStructuredOutputExample.scala)

Streams a fixed invoice reply in 8-character chunks and prints each partial structured value before the complete `Invoice` is returned. `ScriptedLLMClient` makes it offline and repeatable: no API key or network access is needed.

```bash
sbt "samples/runMain org.llm4s.samples.basic.StreamingStructuredOutputExample"
```

**What it demonstrates:**
- `streamStructuredOf[Invoice]` and its partial-value callback
- Optional named-tuple fields becoming available as JSON arrives
- Deriving `SchemaOf` and `ReadWriter` for nested line items

See [streaming structured output](../guide/structured-output#10-streaming-structured-output) for the API details.

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/StreamingStructuredOutputExample.scala)

---

### BasicStreamingExample

Fundamental streaming with chunk processing.

```bash
sbt "samples/runMain org.llm4s.samples.streaming.BasicStreamingExample"
```

### StreamingWithProgressExample

Streaming with real-time progress feedback.

```bash
sbt "samples/runMain org.llm4s.samples.streaming.StreamingWithProgressExample"
```

### Agent event streams

`agent.stream` with `withStreaming()`: text deltas live, model and tool events as they commit. See the
[streaming guide](../guide/agents/streaming).

| Example | Shows |
|---------|-------|
| `StreamingAgentExample` | `withStreaming()`, printing `TextDelta`, attempt resets |
| `StreamingWithToolsExample` | `ToolCallStarted`/`ToolCallResult` live, `ToolExecuted` durable with duration |
| `EventCollectionExample` | collecting one run's events, replaying the durable ones |
| `AgentStreamIOExample` (`samples/catseffect`) | fs2 stream of `AgentStreamItem` |
| `AgentStreamZIOExample` (`samples/zio`) | ZStream of `AgentStreamItem` |

```bash
sbt "samples/runMain org.llm4s.samples.streaming.StreamingAgentExample"
```

### OfflineEventStreamExample {#offline-event-stream}

**File:** [`OfflineEventStreamExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/streaming/OfflineEventStreamExample.scala)

Live versus durable events with a scripted model. The agent calls a `get_time` tool, then answers in several text deltas; a listener built with `EventHandlers` hears `ToolCallStarted` and each `TextDelta` live, and a replay of the thread with `runtime.subscribe(threadId, afterSeq = 0)` shows only the durable events, such as `agent.model_call_completed` and `agent.tool_executed`, with no text.

**Needs:** nothing: no API key, no server.

```bash
sbt "samples/runMain org.llm4s.samples.streaming.OfflineEventStreamExample"
```

---

## Reasoning Examples

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/reasoning/`

### ReasoningModesExample

**File:** [`ReasoningModesExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/reasoning/ReasoningModesExample.scala)

Using extended thinking/reasoning modes with OpenAI's reasoning models (the gpt-5 family) and Anthropic Claude.

```bash
sbt "samples/runMain org.llm4s.samples.reasoning.ReasoningModesExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/reasoning/ReasoningModesExample.scala)

---

## Model Examples

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/model/`

### CapabilityTypedClientExample {#capability-typed-client}

**File:** [`CapabilityTypedClientExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/capability/CapabilityTypedClientExample.scala)

Checks at the edge that a client supports both vision and structured output, then captions an image and extracts a structured `Caption`. The model is scripted, so the sample needs no API key even though its model literal is `openai/gpt-4o`.

```bash
sbt "samples/runMain org.llm4s.samples.capability.CapabilityTypedClientExample"
```

**What it demonstrates:**
- The checked `model"openai/gpt-4o"` literal and runtime registry validation
- Requiring `Vision & StructuredOutput` capabilities with `requireCapabilities`
- Passing a `Capable[Vision]` or `Capable[StructuredOutput]` to focused helper methods

See [capability-typed clients](../guide/capabilities) for the type-safety model.

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/capability/CapabilityTypedClientExample.scala)

---

### ModelMetadataExample

**File:** [`ModelMetadataExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/model/ModelMetadataExample.scala)

Querying model capabilities, pricing, and context limits.

```bash
sbt "samples/runMain org.llm4s.samples.model.ModelMetadataExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/model/ModelMetadataExample.scala)

### CostTrackingExample

**File:** [`CostTrackingExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/metrics/CostTrackingExample.scala)

What a call costs, at three levels: per request (`Completion.estimatedCost`), per agent run
(`AgentResult.usage` after a real `Agent.run` that calls a tool), and per session (a `CostTracker`
the client reports to). It also shows how to price a model the registry does not know, with a
`ModelRegistryService` built from your own `ModelMetadata` (an immutable snapshot, so nothing global
changes), and how `MetricsCollector.compose` feeds several collectors from one client. A model with no price
shows as *unknown*, never as a guessed number.

```bash
sbt "samples/runMain org.llm4s.samples.metrics.CostTrackingExample"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/metrics/CostTrackingExample.scala)

### MultiProviderComparisonExample

**File:** [`MultiProviderComparisonExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/MultiProviderComparisonExample.scala)

The same prompt against several providers, side by side: each one's answer, the tokens it reported and the
latency of the call. Providers are *named sections* under `llm4s.providers` in your configuration
(`openai-main`, `anthropic-main`, `gemini-main` by default; pass other names as arguments), not
`provider/model` strings. A provider that is not configured, or has no key, is reported with the reason and
the others still run.

```bash
sbt "samples/runMain org.llm4s.samples.basic.MultiProviderComparisonExample"
sbt "samples/runMain org.llm4s.samples.basic.MultiProviderComparisonExample openai-main ollama-local"
```

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/basic/MultiProviderComparisonExample.scala)

---

## Effect Systems

The same agent from cats-effect, ZIO and Apache Pekko Streams, through `llm4s-effect`, `llm4s-zio` and `llm4s-pekko`.

### DirectStyleExample {#direct-style}

**File:** [`DirectStyleExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/direct/DirectStyleExample.scala)

Uses `llm4s-ox` direct style for streamed replies, bounded fan-out, a provider race, and a rate-limit-aware retry. Every client is a `ScriptedLLMClient`, so this example needs no API key or model server.

```bash
sbt "samples/runMain org.llm4s.samples.direct.DirectStyleExample"
```

**What it demonstrates:**
- Streaming a completion as an Ox `Flow` and stopping after a fixed number of chunks
- Running four summarizations with `parComplete` and combining results in an `either` block
- Racing providers under a timeout and retrying after a rate-limit `retry-after` duration

See [direct style](../guide/direct-style) for setup and the surrounding API.

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/direct/DirectStyleExample.scala)

---

### CatsEffectAgentExample {#cats-effect-agent}

**File:** [`CatsEffectAgentExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/catseffect/CatsEffectAgentExample.scala)

Runs an agent as a cats-effect `IO` and streams it with fs2, through `llm4s-effect`.

**Needs:** the default provider: Ollama with the samples' `ollama-local` section, or any section you select (see [Choosing a Provider](#choosing-a-provider)).

```bash
sbt "samples/runMain org.llm4s.samples.catseffect.CatsEffectAgentExample"
```

---

### ZIOAgentExample {#zio-agent}

**File:** [`ZIOAgentExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/zio/ZIOAgentExample.scala)

Runs an agent as a ZIO effect and streams it with ZIO Streams, through `llm4s-zio`.

**Needs:** the default provider: Ollama with the samples' `ollama-local` section, or any section you select (see [Choosing a Provider](#choosing-a-provider)).

```bash
sbt "samples/runMain org.llm4s.samples.zio.ZIOAgentExample"
```

---

### AgentStreamPekkoExample {#pekko-agent-stream}

**File:** [`AgentStreamPekkoExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/pekko/AgentStreamPekkoExample.scala)

An agent turn as an Apache Pekko Streams `Source`: text deltas print as they arrive, then the turn's result. Cancelling the stream cancels the run.

**Needs:** the default provider: Ollama with the samples' `ollama-local` section, or any section you select (see [Choosing a Provider](#choosing-a-provider)).

```bash
sbt "samples/runMain org.llm4s.samples.pekko.AgentStreamPekkoExample"
```

---

## Reliability and Caching

Retries, circuit breakers and caches around a client.

### ReliableClientExample {#reliable-client}

**File:** [`ReliableClientExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/reliability/ReliableClientExample.scala)

Three `ReliableClient` configurations on a mock client: exponential-backoff retries, a circuit breaker that opens after repeated failures, and a deadline for a hanging request. A fourth part wraps the real default provider.

**Needs:** nothing for the first three parts. The last uses the default provider: Ollama with the samples' `ollama-local` section, or any section you select (see [Choosing a Provider](#choosing-a-provider)).

```bash
sbt "samples/runMain org.llm4s.samples.reliability.ReliableClientExample"
```

---

### ErrorRecoveryExample {#error-recovery}

**File:** [`ErrorRecoveryExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/reliability/ErrorRecoveryExample.scala)

What `ReliableClient` retries and what it does not, in four deterministic scenarios on a scripted client: a flaky 503 that recovers, a `ValidationError` returned after one attempt, attempts running out, and a circuit that opens and lets one call through after its recovery timeout.

**Needs:** nothing: no API key, no server.

```bash
sbt "samples/runMain org.llm4s.samples.reliability.ErrorRecoveryExample"
```

---

### SemanticCachingSample {#semantic-caching}

**File:** [`SemanticCachingSample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/cache/SemanticCachingSample.scala)

Semantic response caching with a similarity threshold and a TTL: a similar question is a cache hit, a different one or an expired entry is a miss.

**Needs:** an OpenAI section selected as the default provider, and `OPENAI_API_KEY`.

```bash
export OPENAI_API_KEY=sk-...
export LLM4S_PROVIDER=openai-main
sbt "samples/runMain org.llm4s.samples.cache.SemanticCachingSample"
```

---

### EmbeddingCacheExample {#embedding-cache}

**File:** [`EmbeddingCacheExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/cache/EmbeddingCacheExample.scala)

`CachedEmbeddingClient` with a counting provider: the second embedding of the same text is served from the cache, and a batch with one new text sends only that text.

**Needs:** an embedding provider, for example `EMBEDDING_MODEL=openai/text-embedding-3-small` with `OPENAI_API_KEY`.

```bash
export EMBEDDING_MODEL=openai/text-embedding-3-small
export OPENAI_API_KEY=sk-...
sbt "samples/runMain org.llm4s.samples.cache.EmbeddingCacheExample"
```

---

## Other Examples

### InMemoryKnowledgeGraphExample {#in-memory-knowledge-graph}

**File:** [`InMemoryKnowledgeGraphExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/knowledge/InMemoryKnowledgeGraphExample.scala)

Builds a small company graph, explores neighbors and traversals, queries nodes by label and properties, and saves and reloads the graph as JSON. It needs no API key, model, database, or container.

```bash
sbt "samples/runMain org.llm4s.samples.knowledge.InMemoryKnowledgeGraphExample"
```

**What it demonstrates:**
- Upserting nodes and directed edges with `InMemoryGraphStore`
- Directional neighbors, bounded breadth-first traversal, and filtered subgraph queries
- Graph statistics and a JSON save/reload round trip with `JsonGraphStore`

See the [knowledge graph guide](../guide/knowledge-graph) for store and query semantics.

[View source →](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/knowledge/InMemoryKnowledgeGraphExample.scala)

---

### Interactive Assistant

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/assistant/`

**AssistantAgentExample** - Interactive terminal assistant with session management.

```bash
sbt "samples/runMain org.llm4s.samples.assistant.AssistantAgentExample"
```

Commands: `/help`, `/new`, `/save`, `/sessions`, `/quit`

---

### Speech

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/`

**SpeechSamples** - Speech-to-text (Vosk, Whisper) and text-to-speech integration.

```bash
sbt "samples/runMain org.llm4s.samples.SpeechSamples"
```

**AudioPipelineExample** - The offline audio toolkit on a tone it generates: validation, `AudioConverter.sttPreprocessor(16000)` (mono, 16 kHz, silence trimmed), a `filter` whose failure is a `Left`, and a WAV write and read back. Needs no model, no API key and no audio command.

```bash
sbt "samples/runMain org.llm4s.samples.speech.AudioPipelineExample"
```

---

### Actions

**Location:** `modules/samples/src/main/scala/org/llm4s/samples/actions/`

**SummarizationExample** - Text summarization workflow.

```bash
sbt "samples/runMain org.llm4s.samples.actions.SummarizationExample"
```

---

### TranslationExample {#translation}

**File:** [`TranslationExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/actions/TranslationExample.scala)

A reusable translation function with a formal or informal tone, chosen by changing the system prompt.

**Needs:** the default provider: Ollama with the samples' `ollama-local` section, or any section you select (see [Choosing a Provider](#choosing-a-provider)).

```bash
sbt "samples/runMain org.llm4s.samples.actions.TranslationExample"
```

---

### PrometheusMetricsExample {#prometheus-metrics}

**File:** [`PrometheusMetricsExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/metrics/PrometheusMetricsExample.scala)

Starts a Prometheus endpoint, makes LLM calls that record metrics, and prints them in Prometheus format (`curl http://localhost:9090/metrics`).

**Needs:** `llm4s.metrics.enabled = true` and an OpenAI section in the samples' `application.local.conf`, selected as the default provider, and `OPENAI_API_KEY`.

```bash
export OPENAI_API_KEY=sk-...
export LLM4S_PROVIDER=openai-main
sbt "samples/runMain org.llm4s.samples.metrics.PrometheusMetricsExample"
```

---

### ImageGenerationExample {#image-generation}

**File:** [`ImageGenerationExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/imagegeneration/ImageGenerationExample.scala)

Image generation with Stable Diffusion: one image, several, custom size and seed, error handling, and saving to disk. An opt-in last part uses OpenAI's GPT Image model when the default provider is OpenAI.

**Needs:** a Stable Diffusion WebUI API at `http://localhost:7860`. The OpenAI part needs an OpenAI default provider.

```bash
sbt "samples/runMain org.llm4s.samples.imagegeneration.ImageGenerationExample"
```

---

### LocalImageProcessingExample {#local-image-processing}

**File:** [`LocalImageProcessingExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/imageprocessing/LocalImageProcessingExample.scala)

`llm4s-image`'s local processor on a test image the sample draws itself: `analyzeImage`, `resizeImage` keeping the aspect ratio, `preprocessImage` with a crop, a rotation and grayscale, `convertFormat` to JPEG, and an out-of-bounds crop returned as a `Left`. The outputs are saved to a temporary directory so you can open them.

**Needs:** nothing: no API key and no network.

```bash
sbt "samples/runMain org.llm4s.samples.imageprocessing.LocalImageProcessingExample"
```

---

### JevTicketTriageExample {#jev-ticket-triage}

**File:** [`JevTicketTriageExample.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/jev/JevTicketTriageExample.scala)

Routes support tickets with Jev: Jev answers narrow typed questions with probabilities and a confidence, and ordinary code decides where each ticket goes. See the [Jev guide](../guide/jev).

**Needs:** `TYPESAFE_API_KEY`.

```bash
export TYPESAFE_API_KEY=...
sbt "samples/runMain org.llm4s.samples.jev.JevTicketTriageExample"
```

---

### ChatTuiMain {#chat-tui}

**File:** [`ChatTuiMain.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/chat/tui/ChatTuiMain.scala)

A streaming chat client in the terminal, built on TermFlow, with one `read_file` tool. `sbt chatTuiDemo` runs it too.

**Needs:** the default provider, or `LLM_MODEL=<provider>/<model>`, which this sample reads itself.

```bash
sbt "samples/runMain org.llm4s.samples.chat.tui.ChatTuiMain"
```

---

## Running Examples

### Basic Run Command

```bash
sbt "samples/runMain <fully-qualified-class-name>"
```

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

## Learning Paths

### Beginner Path
1. [BasicLLMCallingExample](#basic-llm-calling)
2. [StreamingExample](#streaming)
3. [WeatherToolExample](#weather)
4. [SingleStepAgentExample](#single-step)

### Intermediate Path
1. [MultiTurnConversationExample](#multi-turn)
2. [MultiToolExample](#multi-tool)
3. [LongConversationExample](#long-conversation)
4. [ConversationPersistenceExample](#persistence)

### Advanced Path
1. [ContextPipelineExample](#context-pipeline)
2. [EmbeddingExample](#embedding-example)
3. [MCPToolExample](#mcp-tool)
4. Interactive Assistant

---

## Next Steps

- **[User Guide](../guide/basic-usage)** - Learn concepts in depth
- **[API Reference](/api/)** - Detailed API documentation
- **[Discord Community](https://discord.gg/4uvTPn6qww)** - Get help and share projects

---

**Found a useful example pattern?** Share it in our [Discord](https://discord.gg/4uvTPn6qww)!
