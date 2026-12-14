---
layout: page
title: Configuration and Credentials
description: "Configure LLM4S providers from application.conf or from code, and choose where each API key comes from: environment, a mounted file, Vault or AWS."
search_title: "LLM4S configuration and API key guides"
parent: User Guide
nav_order: 80
has_children: true
type: guide
module: llm4s-core
---

# Configuration and Credentials

How an application tells LLM4S which providers to use and where their keys come from.
{: .fs-6 .fw-300 }

- **[Configuration](../getting-started/configuration)** - Named provider sections in `application.conf`, keys from the environment, precedence and per-section validation
- **[Configuration in Code](../getting-started/configuration-in-code)** - Configure LLM4S from the config your application already has: a Typesafe Config, plain values, ciris or zio-config
- **[Secrets and API Keys](secrets)** - Choose a key source (config, environment, key file, custom provider, Vault, AWS Secrets Manager), with caching, rotation and failure behaviour

Every key the modules define is listed in [Configuration Keys](../reference/configuration-keys), and
[Doctor](../reference/doctor) checks an application's configuration and providers from its own classpath.
