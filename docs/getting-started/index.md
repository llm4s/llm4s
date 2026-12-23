---
layout: page
title: Getting Started
description: "Get started with LLM4S in five steps: install it, make a first call, configure a provider, try it with no API key, and pick what to build next."
search_title: "Get started with LLM4S: Scala LLM framework for the JVM"
nav_order: 4
has_children: true
type: start
---

# Getting Started

Five steps, in order. The current release is **{{ site.data.project.latest_release }}**, for Scala 3.7.x on JDK 21.

1. **[Install](installation)**: add `llm4s-core` and a provider module to your build.
2. **[First call](first-example)**: build a client from configuration, send a prompt and read the `Result`.
3. **[Configure a provider](configure-a-provider)**: one named section, `llm4s.defaultProvider`, and the vendor's
   API-key variable.
4. **[Try it with no API key](no-key)**: one table of the four ways to run LLM4S with no key:
   [a model in your JVM (Jlama)](local-jlama), [a local Ollama server](ollama-quickstart),
   [a Codespace in your browser](playground) and [the REPL](repl).
5. **[Next steps](next-steps)**: where to go next, by what you want to build.

Also in this section, in the order of the sidebar:

- **[Build Tools](build-tools)**: a first call from [Scala CLI](scala-cli), [Maven](maven), [Gradle](gradle),
  [Mill](mill) or [JBang](jbang).
- **[Configuration](configuration)**: every provider, API keys and their rotation, timeouts, proxies, embeddings and
  tracing.
- **[Configuration in Code](configuration-in-code)**: configure LLM4S from a `Config` or values your application
  already has.
- **[Testing LLM code](../guide/testing-with-the-testkit)**: test code that calls a model, with no network and no API key.
- **[First-Run Troubleshooting](troubleshooting)**: the problems a first run most often hits, with their fixes.
- **[Using LLM4S from Scala 2.13](scala-2-13)**: call LLM4S from a Scala 2.13 project through the TASTy reader.
- **[AI Coding Assistants](../ai-assistants)**: `llms.txt` and a rules file that keep an assistant's llm4s code
  compiling.

## Quick start with the starter kit

The fastest way to a running project:

```bash
# 1. Use the starter template, on the current release, and move into the project it creates
sbt new llm4s/llm4s.g8 --llm4s_version={{ site.data.project.latest_release }}
cd <your project name>

# 2. Choose the template's OpenAI section and set its key
#    (or skip this step: the default is a local Ollama section, which needs Ollama running and `ollama pull llama3.2`)
export LLM4S_PROVIDER=openai-main
export OPENAI_API_KEY=sk-...

# 3. Run your first program, with a default prompt or your own
sbt run
sbt 'run "Explain what a monad is in Scala"'
```

`llm4s-core` ships no provider client, so the generated `build.sbt` adds `llm4s-ollama` and `llm4s-openai` next to it,
at the same version; add the module of any other provider you use
([Installation](installation#quick-start-with-the-starter-kit) shows how). Its `application.conf` holds
[named provider sections](configure-a-provider), with the local Ollama one as the default, and the
`LLM4S_PROVIDER` binding picks another. The project also has a logging backend, a `Main` with a small prompt
executor, an MUnit test, scalafmt and a GitHub Actions workflow; the
[template repository](https://github.com/llm4s/llm4s.g8) documents every option.

## Prerequisites

- **JDK 21**
- **Scala 3.7.x** (llm4s is built with 3.7.1)
- **sbt 1.10.6+**, or another [build tool](build-tools)
- An API key from OpenAI, Anthropic, Azure OpenAI or another provider, or [none at all](no-key)

## Need help?

- [First-Run Troubleshooting](troubleshooting) covers the common first-run errors.
- Ask in [Discord](https://discord.gg/4uvTPn6qww).
- Browse the [examples](/examples/).

**Ready?** [Start with installation →](installation)
