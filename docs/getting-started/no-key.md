---
layout: page
title: Try It With No API Key
description: "Four ways to run LLM4S with no API key: a model inside your JVM, a local Ollama server, a browser Codespace, or the REPL's offline session."
search_title: "Try LLM4S with no API key: Jlama, Ollama, Codespaces, REPL"
parent: Getting Started
nav_order: 4
has_children: true
type: start
---

# Try it with no API key
{: .no_toc }

Step 4 of 5. No model provider's account, key or API charges: pick one of four ways to run LLM4S without a cloud
provider.
{: .fs-6 .fw-300 }

| | [In your JVM (Jlama)](local-jlama) | [Local server (Ollama)](ollama-quickstart) | [In the browser (Codespaces)](playground) | [In the REPL](repl) |
|---|---|---|---|---|
| **What answers** | A small open model run inside your JVM by `llm4s-jlama` | Any model Ollama serves, through `llm4s-ollama` | A small model (`qwen2.5:0.5b`) in an Ollama container beside the codespace | Replies you script (`Session.offline`), or a local Ollama model (`Session.ollama`) |
| **You install** | JDK 21 and Scala CLI or sbt | Ollama, then `ollama pull <model>` | Nothing locally; you need a GitHub account, and GitHub can bill use past its free monthly allowance ([details](playground#start-a-codespace)) | JDK 21 and Scala CLI or sbt |
| **Network** | Once, to download the model from Hugging Face | Once per model, for `ollama pull` | A browser | None for the offline session |
| **Tool calling** | No | Yes, with a model that supports it | Yes, with a model that supports it | Scripted, with `Reply.toolCall` |
| **Good for** | A first answer with no daemon; offline tests and demos | Real local work: larger models, a GPU | Trying the repository's samples with nothing on your machine | Learning the API shape in a few lines |

Jlama and Ollama each need their provider module beside `llm4s-core`, as any provider does: `llm4s-jlama` or
`llm4s-ollama`. The REPL helpers are in `llm4s-repl`, whose offline session needs no provider module at all.

## Which one?

- **You want an answer in five minutes and nothing running in the background:** [Jlama](local-jlama). Its 1B
  default model is for learning and tests, not real work.
- **You will keep working locally:** [Ollama](ollama-quickstart), the recommended local server. A section for it is
  `provider = "ollama"` and a `model`, with `baseUrl` defaulting to `http://localhost:11434`.
- **You cannot install anything:** the [Codespaces playground](playground) runs the samples in your browser, on
  GitHub's free monthly Codespaces allowance ([how far it goes](playground#start-a-codespace)).
- **You want to see what the calls look like before choosing a provider:** the [REPL](repl), with an offline session.

For tests, a scripted client is better than any model: the [Testing LLM code](../guide/testing-with-the-testkit) shows `llm4s-testkit`.

**Next:** [Next steps](next-steps).
