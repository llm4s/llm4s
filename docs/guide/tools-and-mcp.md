---
layout: page
title: Tools and MCP
description: "Give a model tools in LLM4S: the built-in tools, your own tools, tapir endpoints as tools, and the tools of a Model Context Protocol server."
search_title: "LLM tools and MCP in Scala with LLM4S"
parent: User Guide
nav_order: 250
has_children: true
type: guide
---

# Tools and MCP

A tool is a function the model can ask your code to call. The tool API is part of `llm4s-core` and works without the
agent runtime: a `ToolRegistry` executes the calls a completion asks for, and an [agent](agents/) runs that loop for you.
{: .fs-6 .fw-300 }

- **[Built-in Tools](builtin-tools)** - Calculator, date and time, UUID, JSON, files, HTTP, shell and web search tools, the bundles that hold them, and what each one can do
- **[Build Your Own Tool](custom-tools)** - Write a tool with `ToolBuilder`: the `Schema` DSL, reading arguments, returning errors, registering it with an agent and testing it
- **[Tapir Endpoints as Tools](tapir-tools)** - `llm4s-tapir` turns the tapir endpoints a service already has into tools, with each schema derived from its endpoint
- **[Caliban GraphQL APIs as Tools](caliban-tools)** - `llm4s-caliban` turns a Caliban GraphQL API into field tools from introspection or a guarded `graphql_query` tool
- **[MCP Client and Server](mcp)** - `llm4s-mcp`: give an agent the tools of a Model Context Protocol server, and serve your own tools to MCP clients
