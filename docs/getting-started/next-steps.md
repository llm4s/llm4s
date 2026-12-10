---
layout: page
title: Next Steps
description: "Where to go after a first LLM4S call, by goal: agents, tools and MCP, conversations, RAG, production and tests, then the community and contributing."
search_title: "Learn LLM4S: where to go after your first LLM call"
parent: Getting Started
nav_order: 5
redirect_from:
  - /learn/
---

# Next steps
{: .no_toc }

Step 5 of 5. You have made a first call and configured a provider; pick what you want to build next.
{: .fs-6 .fw-300 }

1. TOC
{:toc}

---

Before you pick, read [Concepts](../guide/concepts): one page on how clients, conversations, `Result`, provider
sections, modules, tools, agents, streaming and tracing fit together. If you would rather build one application from
start to finish, [Build a support assistant](../tutorials/support-assistant/) takes it from a first call to typed
answers, tools, an agent, tests and a served, observed service, with exercises a test suite checks.

## Pick a goal

| You want to... | Read | Then run |
|---|---|---|
| Understand the basics: conversations, streaming, errors as values, typed answers | [Basic usage](../guide/basic-usage), [Error handling](../guide/error-handling), [Structured output](../guide/structured-output) | [BasicLLMCallingExample](/examples/#basic-llm-calling), [StreamingExample](/examples/#streaming), [StructuredOutputExample](/examples/#structured-output) |
| Build an agent | [Agents](../guide/agents/), [Custom tools](../guide/custom-tools), [Guardrails](../guide/agents/guardrails), [Handoffs](../guide/agents/handoffs) | [SingleStepAgentExample](/examples/#single-step), [WeatherToolExample](/examples/#weather) |
| Connect tools and MCP servers | [Built-in tools](../guide/builtin-tools), [Typed tools](../guide/derived-schemas), [MCP](../guide/mcp) | [MultiToolExample](/examples/#multi-tool), [MCPToolExample](/examples/#mcp-tool) |
| Hold a long conversation | [Multi-turn conversations](../guide/agents/#multi-turn-conversations), [Context window pruning](../guide/context-window-pruning), [Streaming events](../guide/agents/streaming) | [MultiTurnConversationExample](/examples/#multi-turn), [LongConversationExample](/examples/#long-conversation), [ConversationPersistenceExample](/examples/#persistence) |
| Answer from your own documents (RAG) | [Embeddings](../guide/embeddings), [Vector stores](../guide/vector-store), [RAG evaluation](../guide/rag-evaluation), [RAG for the enterprise](../guide/patterns/rag-enterprise) | [EmbeddingExample](/examples/#embedding-example), [HybridSearchExample](/examples/#hybrid-search) |
| Run it in production | [Reliability](../guide/reliability), [Observability](../guide/observability/), [Production monitoring](../guide/patterns/production-monitoring), [Security](../guide/patterns/security-best-practices), [Production deployment](../guide/production-deployment) | [ReliableClientExample](/examples/#reliable-client) |
| Test code that calls a model | [Testing Guide](testing-guide), [The testkit](../guide/testing-with-the-testkit) | |
| Call it from Java, Spring Boot or Kotlin | [Java](../guide/java), [Spring Boot](../guide/spring-boot), [Kotlin](../guide/kotlin) | |
| Bring code over from another library | [Coming from another library](../guide/coming-from), [Coming from Python](../guide/for-python-developers) | |

The [cookbook](/examples/cookbook) has complete programs for common tasks, and [Examples](/examples/) lists every
runnable sample with its command.

## Examples by level
{: #learning-paths }

The samples in the [examples gallery](/examples/), in an order that builds on itself.

**Beginner**
1. [BasicLLMCallingExample](/examples/#basic-llm-calling)
2. [StreamingExample](/examples/#streaming)
3. [WeatherToolExample](/examples/#weather)
4. [SingleStepAgentExample](/examples/#single-step)

**Intermediate**
1. [MultiTurnConversationExample](/examples/#multi-turn)
2. [MultiToolExample](/examples/#multi-tool)
3. [LongConversationExample](/examples/#long-conversation)
4. [ConversationPersistenceExample](/examples/#persistence)

**Advanced**
1. [ContextPipelineExample](/examples/#context-pipeline)
2. [EmbeddingExample](/examples/#embedding-example)
3. [MCPToolExample](/examples/#mcp-tool)
4. [Interactive Assistant](/examples/#interactive-assistant)

## Learn with others

LLM4S is free and open: the code, this documentation, the weekly Dev Hour and the Discord.

- **[LLM4S Dev Hour](/events/)**: a weekly mob-programming session on Discord. Code, debug and learn together,
  whether it is your first contribution or your hundredth.
- **[Discord]({{ site.discord_invite }})**: ask questions, find an issue to work on and share what you build.
- **[Good first issues](https://github.com/llm4s/llm4s/issues?q=is%3Aissue+is%3Aopen+label%3A%22good+first+issue%22)**:
  issues scoped for newcomers.

**Mentorship programs** pair contributors with LLM4S mentors on a scoped project. LLM4S took part in Google Summer of
Code 2025 under the Scala Center ([the 2025 cohort](/gsoc/2025/)). The roadmap lists three tracks for 2026, each
with a public list of project ideas: [LFX Mentorship](https://github.com/llm4s/llm4s/blob/main/LFX%20Mentorship/Project%20Ideas/2026.md),
[European Summer of Code](https://github.com/llm4s/llm4s/blob/main/European%20Summer%20of%20Code/Project%20Ideas/2026.md)
and [Google Summer of Code](https://github.com/llm4s/llm4s/blob/main/Google%20Summer%20of%20Code/Project%20Ideas/2026.md)
([how they map to the roadmap](/reference/roadmap#community-mentorship-tracks-2026)). Each program runs its own
selection.

## Make your first contribution

Your pull requests are reviewed in public by the maintainers, against the same CI, tests and coverage floors as
everyone else's. The [contributing guide](/contribute/contributing) has the details; in short:

1. Read the contributing guide and the [code of conduct](https://github.com/llm4s/llm4s/blob/main/CODE_OF_CONDUCT.md).
2. Pick a good first issue and comment that you would like to work on it.
3. Fork the repository, build it with `sbt compile` and run the tests with `sbt test`.
4. Keep the change small, add tests, and format with `sbt scalafmtAll`.
5. Sign off every commit (`git commit -s`) and open the pull request.
6. Answer review comments; ask on Discord or at Dev Hour whenever you are stuck.

[Contribute](/contribute/) lists open issues by label and area, and the contributor guides.
