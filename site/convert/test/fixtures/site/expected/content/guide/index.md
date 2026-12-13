---
title: User Guide
description: "The guide's index page: Liquid, a Scaladoc include, the lead paragraph and the table of contents."
sidebar:
  label: User Guide
  order: 2
head:
  - tag: title
    content: The LLM4S user guide
  - tag: meta
    attrs:
      property: og:title
      content: The LLM4S user guide
  - tag: meta
    attrs:
      property: og:image
      content: https://llm4s.org/next/image_assets/social/guide.png
  - tag: meta
    attrs:
      name: twitter:image
      content: https://llm4s.org/next/image_assets/social/guide.png
editUrl: https://github.com/llm4s/llm4s/edit/main/docs/guide/index.md
---

<span id="user-guide"></span>

<div class="lead">

Everything about LLM4S 1.0.0, released 25 November 2026.

</div>


## Modules


- `llm4s-core`: Stable

- `llm4s-rag`: Beta


The client is <a href="https://llm4s.org/scaladoc/org/llm4s/llmconnect/LLMClient.html" title="org.llm4s.llmconnect.LLMClient (API reference)"><code>LLMClient</code></a>; its config, <a href="https://llm4s.org/scaladoc/org/llm4s/config/Llm4sConfig$.html" title="org.llm4s.config.Llm4sConfig (API reference)"><code>the loader</code></a>.

See [Agents](/next/guide/agents/), [memory](/next/guide/agents/memory/), [contributing](/next/contribute/contributing/#before-you-start) and
[the release post](/next/news/2026/11/25/llm4s-1.0.0/). Our [Discord](https://discord.gg/example).

![A diagram](/next/image_assets/diagram.png)

<a href="/next/migrations/v0.2.9-to-v0.3.0/">Old migration</a>


Literal {{ not.liquid }} stays.
