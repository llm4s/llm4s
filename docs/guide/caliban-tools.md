---
layout: page
title: Caliban GraphQL APIs as Tools
description: "Turn a Caliban GraphQL API into LLM4S tools, either one tool per selected field or a guarded graphql_query tool with depth and cost limits."
search_title: "Expose Caliban GraphQL APIs as LLM agent tools"
parent: Tools and MCP
nav_order: 5
grand_parent: User Guide
type: guide
module: llm4s-caliban
since: 1.2.0
---

# Caliban GraphQL APIs as tools
{: .no_toc }

`llm4s-caliban` turns a [Caliban](https://ghostdogpr.github.io/caliban/) `GraphQL[Any]` API into tools a model can
call, in either of two modes:

1. **Field tools** — one tool per selected query or mutation field, with each parameter schema derived from Caliban's
   introspection schema.
2. **Query tool** — a single `graphql_query` tool that takes a GraphQL query string and validates it against the schema
   with depth, cost, and operation guards before any resolver runs.

Mutations are opt-in in both modes. The module is Experimental.

1. TOC
{:toc}

---

## Installation

```scala
libraryDependencies += "org.llm4s" %% "llm4s-caliban" % "{{ site.data.project.latest_release }}"
```

It depends on `llm4s-core`, `caliban` 2.10, and `zio` 2.1, not on the agent runtime: the tools are plain
`ToolFunction`s in a `ToolRegistry`.

## Mode 1: One tool per selected field

Use `CalibanTools.query` and `CalibanTools.mutation` to pick the root fields you want to expose, then build a
`ToolRegistry` with `CalibanTools.registry`:

```scala
import caliban.{ GraphQL, RootResolver, graphQL }
import caliban.schema.Annotations.GQLDescription
import caliban.schema.ArgBuilder.auto.*
import caliban.schema.Schema.auto.*
import org.llm4s.caliban.{ CalibanOptions, CalibanTools }
import org.llm4s.toolapi.ToolRegistry
import org.llm4s.types.Result

final case class Book(id: String, title: String, year: Int)
final case class BookArgs(@GQLDescription("The book identifier") id: String)
final case class Queries(
  @GQLDescription("Look up a book by id")
  book: BookArgs => Option[Book]
)

val api: GraphQL[Any] = graphQL(RootResolver(Queries(args => Some(Book(args.id, "Dune", 1965)))))

val tools: Result[ToolRegistry] = CalibanTools.registry(
  api,
  CalibanTools.query("get_book", "book")
)
```

For each selected field, `CalibanTools` executes GraphQL introspection against the API and derives the tool's JSON
Schema from the field's arguments:

| GraphQL type | JSON Schema |
|---|---|
| `String`, `ID` | `string` |
| `Int`, `Long`, `BigInt` | `integer` |
| `Float`, `BigDecimal` | `number` |
| `Boolean` | `boolean` |
| Custom scalar | `string` (annotated with the scalar name) |
| `Enum` | `string` with `enum` values |
| `[T]` | `array` of `T` |
| `InputObject` | `object` with its input fields |
| Non-null without default | `required` |
| Nullable or has default value | optional and nullable (`type: [..., "null"]` in strict mode); in Caliban, annotate Scala default args with `@GQLDefault` so GraphQL introspection exposes them |

Recursive input objects are refused at build time with a `ValidationError` naming the argument path.

### Selection sets

For scalar and enum return types, no selection set is sent. For objects, interfaces, and unions, a default selection
set is derived from the introspection schema up to `CalibanOptions.maxSelectionDepth` (default `3`), avoiding cycles,
and checked against `maxDepth` and `maxCost` at build time (failing with a `ValidationError` naming the tool and limit
if it exceeds either). Use `.withSelection("id title")` to choose exact fields; selections are parsed and validated
against the introspected schema at build time.

### Argument checking and errors

Before executing any resolver, each field tool checks that:

- the arguments value is a JSON object (or `null` when nothing is required),
- every required argument is present and non-null,
- no unknown argument is supplied,
- every scalar, enum, list, and input object field matches its GraphQL type.

Failures, throwing resolvers, failed ZIO effects, and timeouts are returned as tool errors the model can read; nothing
throws. Both successful results and error messages are limited to `maxOutputChars` (default `2000`) without splitting
UTF-16 surrogate pairs. A truncated successful result is returned as a JSON object with `truncated: true`,
`originalChars`, and `content` (the truncated JSON text ending with the omitted character count).

## Mode 2: Guarded `graphql_query` tool

When you want the model to compose its own read-only queries, use `CalibanTools.queryTool`:

```scala
import org.llm4s.caliban.{ CalibanOptions, CalibanTools }
import org.llm4s.toolapi.{ ToolFunction, ToolRegistry }
import org.llm4s.types.Result

val options = CalibanOptions.default
  .withMaxDepth(4)
  .withMaxCost(40.0)

val registry: Result[ToolRegistry] =
  CalibanTools.queryTool(api, options).flatMap(tool => ToolRegistry.of(Seq(tool)))
```

The tool accepts:

| Argument | Required | Description |
|---|---|---|
| `query` | yes | Non-empty GraphQL document string |
| `variables` | no | JSON object mapping variable names to values |
| `operationName` | no | Operation to run when the document defines more than one |

Every document passes through Caliban's validation phase before any resolver runs:

- **Operation guard**: mutations are refused unless `allowMutations = true`; subscriptions are always refused.
- **Depth limit**: `Wrappers.maxDepth(options.maxDepth)` (default `8`).
- **Cost limit**: `CostEstimation.maxCost(options.maxCost)(CostEstimation.costDirective)` (default `100.0`). Each
  unannotated field costs `1.0`; fields annotated with `@GQLCost(weight, multipliers)` use their configured cost.
- **Timeout**: `Wrappers.timeout(options.timeout)` (default `30.seconds`).

## Mutations are opt-in

Both modes are read-only by default (`CalibanOptions.default.allowMutations == false`):

- Passing a `CalibanTools.mutation(...)` tool without `.withAllowMutations(true)` returns `Left(ValidationError)`.
- Sending a `mutation { ... }` document to `graphql_query` without `.withAllowMutations(true)` returns a tool error
  before any resolver runs.

Mutation field tools default to `requiresApproval = true`, so you can gate them with `ApprovalMiddleware`:

```scala
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.caliban.{ CalibanOptions, CalibanTools }

val getBook = CalibanTools.query("get_book", "book")
val addBook = CalibanTools.mutation("add_book", "addBook")
val gated   = CalibanTools.requiringApproval(getBook, addBook)

val approval = new ApprovalMiddleware(call => Option.when(gated(call.spec.name))("modifies catalog data"))
val options  = CalibanOptions.default.withAllowMutations(true)
```

## Sample

Run the self-contained sample (no API key and no network required):

```bash
sbt "samples/runMain org.llm4s.samples.caliban.CalibanToolsExample"
```
