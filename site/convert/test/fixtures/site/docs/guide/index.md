---
layout: page
title: User Guide
nav_order: 2
has_children: true
description: "The guide's index page: Liquid, a Scaladoc include, the lead paragraph and the table of contents."
search_title: "The LLM4S user guide"
since: 0.5.0
---

# User Guide
{: .no_toc }

Everything about LLM4S {{ site.data.project.latest_release }}, released {{ site.data.project.released | date: "%-d %B %Y" }}.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

## Modules

{% for m in site.data.project.modules %}
- `{{ m.name }}`: {{ m.tier }}
{% endfor %}

The client is {% include api.html t="org.llm4s.llmconnect.LLMClient" %}; its config, {% include api.html t="org.llm4s.config.Llm4sConfig$" text="the loader" %}.

See [Agents](agents/), [memory](agents/memory), [contributing](../reference/contributing.html#before-you-start) and
[the release post](/news/2026/11/25/llm4s-1.0.0/). Our [Discord]({{ site.discord_invite }}).

![A diagram](../image_assets/diagram.png)

<a href="{{ '/migrations/v0.2.9-to-v0.3.0' | relative_url }}">Old migration</a>

{% raw %}
Literal {{ not.liquid }} stays.
{% endraw %}
