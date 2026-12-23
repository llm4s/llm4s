---
layout: page
title: Testing and Evaluation
description: "Test code that calls an LLM without the network, test your own agent stores against the contract suites, and score a model's answers over a golden set."
search_title: "Test and evaluate LLM code in Scala with LLM4S"
parent: User Guide
nav_order: 380
has_children: true
type: guide
---

# Testing and Evaluation

Tests check that your code does the right thing with whatever the model says; evaluation measures how good the
model's answers are.
{: .fs-6 .fw-300 }

- **[Testing LLM Code](testing-with-the-testkit)** - Script an `LLMClient` in your tests with `llm4s-testkit`, record and replay a provider's HTTP, run integration tests against a local model, and keep live calls out of CI
- **[Store Contract Suites](agents/contract-suites)** - Test your own `Checkpointer`, `RunQueue`, `LongTermStore` or `FileBackend` with the suites in `llm4s-agent-testkit`
- **[Evaluation](evaluation)** - Run a prompt, a function or an agent over a golden set, score every answer and an agent's tool calls, bound the calls and cost, and keep a diffable run record (experimental)

To measure a retrieval pipeline, see [RAG Evaluation](rag-evaluation). To test a provider module you are writing, see
[Writing a Provider](writing-a-provider).
