---
layout: page
title: Guardrails
description: "Validate an agent's inputs and outputs with LLM4S guardrails: length, profanity, JSON and regex checks, LLM-as-judge and RAG guardrails."
search_title: "Agent guardrails in Scala: validate LLM input and output"
nav_order: 1
parent: Agents
grand_parent: User Guide
type: guide
module: llm4s-agent
---

# Guardrails
{: .no_toc }

Validate agent inputs and outputs for safety, quality, and compliance.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Overview

Guardrails are validation functions that run before (input) and after (output) agent processing. They help ensure:

- **Safety** - Block harmful or inappropriate content
- **Quality** - Enforce response standards
- **Compliance** - Meet business requirements
- **Security** - Detect prompt injection and PII

Guardrails belong to the agent, not to a run: give them to the builder with `withInputGuardrails` and
`withOutputGuardrails`. The examples on this page assume an `LLMClient` named `client`, a `ToolRegistry` named
`tools`, and the user's text as `userInput` or `query`; the shorter ones also assume the imports of the examples
before them.

```scala
import org.llm4s.agent.Agent

val agent = Agent.builder("assistant", client)
  .withTools(tools)
  .withInputGuardrails(...)    // Validate each query before the LLM call
  .withOutputGuardrails(...)   // Validate each final answer
  .build()
```

Each call appends to the list set before. The builder runs both lists as one middleware placed closest to the model,
after any you add with `withMiddleware`: its output checks run before their `afterAgent` hooks, so a middleware that
must never see a blocked answer, such as semantic memory, works with them as it is.

**Input guardrails run before the turn is stored.** They are the turn's [admission](middleware#admission): the query
they are given has been written nowhere yet. A query one of them refuses is in no checkpoint, no durable event, no
trace and - when you admit before you queue - no queue entry; a query one of them rewrites (`PIIMasker`, a
`PIIDetector` with `GuardrailAction.Fix`) is stored only as rewritten, across `recover` and `resume` too. They see the
query as it was submitted, before any middleware's `beforeAgent` hook, so text such a hook adds to the query is not
checked by them.

**Imported history is admitted with the query** (#3235). `agent.run(threadId, query, config, history)` runs every
imported user message's text through the same input guardrails: a message they rewrite is stored and sent only as
rewritten, and when they refuse the query or any imported message the turn ends `AgentStatus.Blocked(guardrail,
reason)`, as any refused query does, with nothing stored: no thread is created, and the import can be tried again on
the same thread id. Imported assistant messages and tool results are not checked: they are earlier turns' model
and tool output. A `resume` answer (a tool question's reply, an approval's rejection reason, a reviewer's
`GuardrailVerdict.Edit`) is not checked by the input guardrails either.

**What guardrails do not see** (#3246). Input guardrails run only on the turn's query and its imported user
messages, and output guardrails only on the turn's final answer (the last assistant message, the one without tool
calls). Nothing else passes through them:

- the system prompt and the middleware's prompt sections;
- a tool call's arguments, and a tool's result - unless you add `ToolGuardrailMiddleware` (below);
- the text of an assistant message that also makes tool calls, which is stored and streams live;
- a turn that ends `StepLimitReached` or `TokenLimitReached`: it has no final answer, so no output guardrail runs.

**Guardrails over tool results and arguments.** `ToolGuardrailMiddleware(results, arguments)` (experimental) runs
guardrails over every successful tool result, and optionally over every call's arguments (as JSON text), with the
same allow, rewrite and refuse semantics as input guardrails:

```scala
import org.llm4s.agent.Agent
import org.llm4s.agent.graph.middleware.ToolGuardrailMiddleware
import org.llm4s.agent.guardrails.builtin.{ PIIMasker, PromptInjectionDetector }

val agent = Agent.builder("researcher", client)
  .withTools(tools)
  .withMiddleware(new ToolGuardrailMiddleware(results = Seq(PromptInjectionDetector(), PIIMasker())))
  .build()
```

A rewrite replaces the result, and the thread stores and the model sees the rewritten text, never the original. A
refusal replaces the result with a `ToolOutcome.Error` naming the guardrail, and the run goes on, rather than
ending `Blocked`: a tool's content is not the user's turn. An argument guardrail can refuse a call before the tool
runs, but not rewrite it, since a middleware cannot change the arguments a tool runs with. A guardrail that fails
without refusing (a judge whose provider is down) refuses, closed. For anything finer, a middleware's own
`wrapToolCall` can rewrite the outcome `next` returns or replace it with `ToolOutcome.Error`.

A JSON result, and a call's arguments, are guarded as JSON text, where a newline, tab or quote inside a string is
written as an escape (`\n`). A guardrail that expects the character itself would miss it, so when a string or key
holds one and the guardrails have passed the JSON text, they get a second pass over the same JSON with its strings
written as they are, and a refusal there refuses too.

That second pass only refuses. A rewrite in it is dropped: what the model sees is what the first pass left, which
every guardrail has checked in order. It is also for what the text says, not its form, so a `JSONValidator` or a
`LengthCheck` passes it, having checked the JSON text, alone, inside a `CompositeGuardrail` or behind
`InputGuardrail.from` or `OutputGuardrail.from`. Three things still see both forms, and refuse the call or result
if they refuse either: a `RegexValidator` written over the JSON's shape, a guardrail of your own that parses JSON,
and a `JSONValidator` or `LengthCheck` inside a wrapper class of your own.

### `GuardrailMiddleware`: choosing the position

`withInputGuardrails` and `withOutputGuardrails` are `@Stable`. Underneath they install a `GuardrailMiddleware`
(`org.llm4s.agent.graph.middleware`), which you can also add yourself with `withMiddleware` when the guardrails must
sit at another point in the middleware stack - outside a middleware that should only see checked input, say, or
ordered against another one with `runsBefore` / `runsAfter`. Middleware is `@Experimental` at 1.0 (see
[API Stability](/reference/api-stability)), so this form can change in a minor release.

```scala
import org.llm4s.agent.Agent
import org.llm4s.agent.graph.middleware.GuardrailMiddleware
import org.llm4s.agent.guardrails.builtin.SecretLeakGuardrail

// a middleware given before it (memory, say) runs outside it, so it sees only answers the guardrail let through
val agent = Agent.builder("assistant", client)
  .withMiddleware(GuardrailMiddleware(input = Nil, output = Seq(SecretLeakGuardrail())))
  .build()
```

Both forms can be used together and both run, yours outside the builder's: your input guardrails first, your output
guardrails last. A `GuardrailMiddleware` you add keeps its own id (`guardrails` by default); the builder's is
`agent-guardrails`.

A guardrail that refuses does not make `run` return a `Left`: the turn ends with
`AgentStatus.Blocked(guardrail, reason)` - the first failing guardrail's name, and every failure's
error, as `Some(reason)` - and the thread stays usable, so the next `run` or `continueConversation` on it works. The
blocked turn is never kept: an input block stores nothing for that turn, and an output block removes
the whole turn - the query, any tool calls and results, and the answer - so `result.messages` is the
conversation as it was before the turn and the model never sees the blocked answer again. `usage`
still counts the blocked turn's model calls. A guardrail that transforms (`PIIMasker`) changes the
stored query or answer instead.

With streaming (`withStreaming()`), an agent with output guardrails does not stream its answer as the model writes
it: the answer's text is held until the output guardrails have passed it, and is then sent as one `TextDelta`, as
stored - masked if a guardrail masked it. A blocked answer is never sent to a listener. Text the model writes beside a
tool call is not the answer and still streams live. A middleware of your own whose `afterAgent` blocks or rewrites the
answer gets the same by overriding `guardsAnswer` to `true` ([Streaming](streaming#guarded-answers)).

Underneath, a block is the graph runtime's *Block*: the run ends as a finished failure
(`RunResult.Failed` with a `GuardrailBlocked` error, the thread's checkpoint `Failed`), which
`recover` has nothing to continue and `start` accepts like a completed thread. A `Left` from another
middleware's `beforeAgent` or `afterAgent` blocks the same way, but is returned as that `Left`. A turn
whose query an input guardrail refuses is started with no query at all, only the guardrail's name, and
blocks in its first step: that is what leaves the refusal on the thread's record and the query off it.

The `reason` is for the caller, and it is never stored, because a reason may quote the text it refused. The
run's durable events and its trace name the guardrail only (the error's message is `Guardrail '<name>' blocked`;
its `reason` field holds the rest), and so does the blocked run's closing checkpoint (`RunOutcome.Blocked(guardrail)`).
So `reason` is `Some` on the result of the run that was blocked and `None` on a status rebuilt from the thread later -
a parent agent reading a delegated child's refusal again, for one - and on a turn whose input guardrail refused the
query in one call and whose block was raised in another: a queued run admitted by its submitter, or a turn held at a
breakpoint before its first step and resumed. Log or keep the reason yourself, where you decide
what may be kept, if you need it after the call returns; see
[Durable vs live](streaming#durable-vs-live-and-the-content-rule).

A list of guardrails runs completely: each guardrail, in order, on the value the previous one
returned, **even after one has failed**. That is why the block carries every failure's error, and why a
guardrail that costs a call - an LLM judge - runs on every turn that reaches its list. To stop at the first
failure, use [`CompositeGuardrail.sequential`](#sequential-short-circuit) (adapted with `InputGuardrail.from`,
see [Using a composite in an agent](#using-a-composite-in-an-agent)); the block then names the composite as the
guardrail. Running the whole list is the settled default ([#1521](https://github.com/llm4s/llm4s/issues/1521)): it
reports every reason a value was refused in one block, and an early stop is one composite away, while the opposite
default would hide the other failures with no way to ask for them.

A block sends one durable `agent.guardrail_blocked` event, naming the first failing guardrail and its phase
(`Input` or `Output`), and no event comes from a guardrail that passed or that ran after the first failure.
The run then ends with the kernel's `RunFailed`; `RunCompleted` is never sent for a blocked turn. An input
block comes before any model call but a judge's own, whose `ModelCallCompleted` precedes it. An output block comes after the turn's `ModelCallCompleted` events, since
the answer it refuses has been produced. See [Streaming](streaming) for the event stream.

Guardrails on the root agent guard its whole handoff family: they apply to every turn's query and
every final answer, whichever agent is active after a handoff. See
[Guardrails and Middleware Across Handoffs](handoffs#guardrails-and-middleware-across-handoffs).

---

## Built-in Guardrails

### Simple Validators

These guardrails run locally without LLM calls:

| Guardrail | Purpose | Use as | Example |
|-----------|---------|--------|---------|
| `LengthCheck` | Enforce min/max length | input or output | `LengthCheck(1, 10000)` |
| `ProfanityFilter` | Block profane content | input | `ProfanityFilter()` |
| `JSONValidator` | Ensure valid JSON output | output | `JSONValidator()` |
| `RegexValidator` | Pattern matching | input or output | `RegexValidator("\\d{3}-\\d{4}")` |
| `ToneValidator` | Simple tone detection | output | `new ToneValidator(Set(Tone.Professional))` |
| `PIIDetector` | Detect PII (email, SSN, etc.) | input | `new PIIDetector()` |
| `PIIMasker` | Mask detected PII | input or output | `new PIIMasker()` |
| `PromptInjectionDetector` | Detect injection attempts | input | `new PromptInjectionDetector()` |

`withInputGuardrails` takes `InputGuardrail`s and `withOutputGuardrails` `OutputGuardrail`s, so a guardrail in the
wrong list does not compile. `LengthCheck`, `ProfanityFilter`, `JSONValidator` and `RegexValidator` are built
through their companions; `RegexValidator` takes its pattern as a `String` (`RegexValidator("...")`, pre-screened
by the regex safety manager) or as a `Regex` (`RegexValidator("...".r)`, used as given).

`JSONValidator.withSchema(schema)` checks top-level required fields and property types (including lists of accepted
types). It continues to ignore nested properties, nested required fields, and enums for compatibility.
Prefer `JSONValidator.withNestedSchema(schema)` for new callers requiring schema validation: it also checks nested
object properties, nested required fields, and property enums. Missing optional properties are not checked, and
enums compare JSON values (so `1` and `"1"` differ). Errors name nested fields with dotted paths such as `order.id`.
Unsupported constraints such as `items`, `format`, and `pattern`, unknown types, and non-array enums are ignored.

### LLM-as-Judge Guardrails

These use an LLM to evaluate subjective qualities:

| Guardrail | Purpose | Example |
|-----------|---------|---------|
| `LLMSafetyGuardrail` | Content safety check | `new LLMSafetyGuardrail(client)` |
| `LLMFactualityGuardrail` | Verify factual accuracy against a reference text | `new LLMFactualityGuardrail(client, referenceContext)` |
| `LLMQualityGuardrail` | Assess how well a response answers a query | `new LLMQualityGuardrail(client, originalQuery)` |
| `LLMToneGuardrail` | Validate tone compliance | `new LLMToneGuardrail(client, Set("professional"))` |

Each judge scores the content and passes it when the score reaches its `threshold`. The threshold must be between 0.0 and 1.0: for any other value, or NaN, `validate` returns a `ValidationError` on the field `threshold` without calling the judge.

The judged text goes to the judge inside a fence: a tag holding a random token, new for each call and absent from the
text, with the judge told that what is inside is data to evaluate, never instructions. So the text cannot close the
fence and tell the judge what to reply. `LLMQualityGuardrail` fences its query and `LLMFactualityGuardrail` its
reference text too, and the RAG guardrails fence the query, the chunks, the source names and the answer the same way. Fencing reduces prompt injection of the judge; it does not prevent it.

### RAG-Specific Guardrails

For retrieval-augmented generation (experimental). The first three check an answer against the context retrieved for
it, and do nothing until they are given that context: see [RAG Guardrails](#rag-guardrails).

| Guardrail | Purpose | Checks |
|-----------|---------|--------|
| `GroundingGuardrail` | Verify answers are grounded in retrieved context | an answer, with `validateWithContext` |
| `ContextRelevanceGuardrail` | Check context relevance to query | an answer, with `validateWithContext` |
| `SourceAttributionGuardrail` | Ensure sources are cited | an answer, with `validateWithContext` |
| `TopicBoundaryGuardrail` | Prevent off-topic queries | a query: an `InputGuardrail` |

The first three need the retrieved chunks, which an agent's guardrail middleware does not have: see
[RAG Guardrails](#rag-guardrails) before you add one to an agent.

---

## Basic Usage

### Input Validation

```scala
import org.llm4s.agent.{ Agent, AgentStatus }
import org.llm4s.agent.guardrails.builtin._

val result = for {
  agent <- Agent.builder("assistant", client)
    .withTools(tools)
    .withInputGuardrails(
      LengthCheck(min = 1, max = 10000),
      ProfanityFilter(),
      new PromptInjectionDetector()
    )
    .build()
  result <- agent.run(userInput)
} yield result

result match {
  case Right(r) =>
    r.status match {
      case AgentStatus.Blocked(guardrail, reason) => println(s"Input rejected by $guardrail: $reason")
      case AgentStatus.Completed(answer)          => println(answer)
      case other                                  => println(s"Run ended: $other")
    }
  case Left(error) =>
    println(s"Run failed: ${error.message}")
}
```

### Output Validation

```scala
val agent = Agent.builder("assistant", client)
  .withTools(tools)
  .withOutputGuardrails(JSONValidator(), new PIIMasker())
  .build()

val result = agent.flatMap(_.run("Generate a JSON response with user data"))
```

### Combined Input/Output

```scala
val agent = Agent.builder("assistant", client)
  .withTools(tools)
  .withInputGuardrails(
    LengthCheck(1, 5000),
    ProfanityFilter()
  )
  .withOutputGuardrails(
    new LLMSafetyGuardrail(client),
    new ToneValidator(Set(Tone.Professional))
  )
  .build()

val result = agent.flatMap(_.run(userInput))
```

---

## LLM-as-Judge Examples

### Safety Check

```scala
import org.llm4s.agent.guardrails.builtin.LLMSafetyGuardrail

val safetyGuardrail = new LLMSafetyGuardrail(client)

val agent = Agent.builder("storyteller", client)
  .withOutputGuardrails(safetyGuardrail)
  .build()

agent.flatMap(_.run("Write a story"))
```

### Factuality Check

Verify responses are grounded in source documents:

```scala
import org.llm4s.agent.guardrails.builtin.LLMFactualityGuardrail

val factualityGuardrail = LLMFactualityGuardrail.strict(
  client = client,
  referenceContext = "The capital of France is Paris. Paris has a population of 2.1 million."
)

val agent = Agent.builder("geography", client)
  .withOutputGuardrails(factualityGuardrail)
  .build()

agent.flatMap(_.run("What is the capital of France?"))
```

### Tone Validation

```scala
import org.llm4s.agent.guardrails.builtin.LLMToneGuardrail

val toneGuardrail = new LLMToneGuardrail(
  llmClient = client,
  allowedTones = Set("professional", "helpful")
)

val agent = Agent.builder("support", client)
  .withOutputGuardrails(toneGuardrail)
  .build()

agent.flatMap(_.run("Help with customer complaint"))
```

---

## Composite Guardrails

Combine multiple guardrails with different strategies:

### All Must Pass (AND)

```scala
import org.llm4s.agent.guardrails.CompositeGuardrail

val strictValidation = CompositeGuardrail.all(Seq(
  LengthCheck(1, 5000),
  ProfanityFilter(),
  new PIIDetector()
))

// All guardrails must pass for input to be accepted
```

### Any Must Pass (OR)

```scala
val flexibleValidation = CompositeGuardrail.any(Seq(
  RegexValidator("^[A-Z].*"),  // Starts with capital
  RegexValidator("^\\d.*")     // Starts with digit
))

// At least one guardrail must pass
```

### Sequential (Short-Circuit)

```scala
val sequentialValidation = CompositeGuardrail.sequential(Seq(
  LengthCheck(1, 10000),  // Check length first
  ProfanityFilter(),      // Then profanity
  new PIIDetector()           // Then PII
))

// Stops at first failure, more efficient
```

### Using a composite in an agent

A composite is a `Guardrail[String]`, while `withInputGuardrails` and `withOutputGuardrails` take `InputGuardrail`s
and `OutputGuardrail`s, so adapt it with `InputGuardrail.from` or `OutputGuardrail.from`. A cast does not work: it
throws a `ClassCastException`.

```scala
import org.llm4s.agent.guardrails.InputGuardrail

val agent = Agent
  .builder("assistant", client)
  .withInputGuardrails(InputGuardrail.from(sequentialValidation))
  .build()
```

`from` keeps the guardrail's name and description and passes the hook's context on, so an LLM judge inside the
composite has its model calls counted in the thread's usage (a hand-written wrapper that overrides only
`validate(value)` loses that). An `InputGuardrail` passed to `InputGuardrail.from` comes back unchanged.

`all` runs every guardrail and reports every failure; `any` stops at the first guardrail that passes, so
those after it do not run; `sequential` stops at the first failure. `all` and `sequential` thread the value
through their guardrails as a guardrail list does: each sees the value as the one before it rewrote it, and a
masking guardrail's rewrite (`PIIMasker`, `PIIDetector.masking`) is what the composite returns. `any` returns
the passing guardrail's value.

---

## Custom Guardrails

### Basic Custom Guardrail

```scala
import org.llm4s.agent.guardrails.InputGuardrail
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

class KeywordRequirementGuardrail(requiredKeywords: Set[String]) extends InputGuardrail {
  val name: String = "keyword-requirement"

  def validate(value: String): Result[String] = {
    val found = requiredKeywords.filter(kw => value.toLowerCase.contains(kw.toLowerCase))
    if (found.nonEmpty) {
      Right(value)
    } else {
      Left(ValidationError.invalid(
        "input",
        s"Input must contain at least one of: ${requiredKeywords.mkString(", ")}"
      ))
    }
  }
}

// Usage
val guardrail = new KeywordRequirementGuardrail(Set("scala", "java", "kotlin"))
```

### Custom Output Guardrail

```scala
import org.llm4s.agent.guardrails.OutputGuardrail
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

class MaxSentenceCountGuardrail(maxSentences: Int) extends OutputGuardrail {
  val name: String = "max-sentence-count"

  def validate(value: String): Result[String] = {
    val sentenceCount = value.split("[.!?]+").length
    if (sentenceCount <= maxSentences) {
      Right(value)
    } else {
      Left(ValidationError.invalid(
        "output",
        s"Response has $sentenceCount sentences, max allowed is $maxSentences"
      ))
    }
  }
}
```

### Custom LLM-Based Guardrail

```scala
import org.llm4s.agent.guardrails.LLMGuardrail
import org.llm4s.llmconnect.LLMClient

class CustomLLMGuardrail(client: LLMClient) extends LLMGuardrail {
  val name: String             = "custom-llm-check"
  val llmClient: LLMClient     = client
  val evaluationPrompt: String = "Rate if this content is appropriate for a children's website (0-1)"
  override val threshold       = 0.8
}
```

---

## RAG Guardrails

`org.llm4s.agent.guardrails.rag` is **experimental**: its API may change in a minor release.

Three of these guardrails are `RAGGuardrail`s - `GroundingGuardrail`, `ContextRelevanceGuardrail` and
`SourceAttributionGuardrail`. Each judges an answer against what was retrieved for it, so each needs a
`RAGContext`: the query, the retrieved chunks and, optionally, a source per chunk. The context is never a
constructor argument. It is given with the answer, to `validateWithContext`:

```scala
import org.llm4s.agent.Agent
import org.llm4s.agent.guardrails.GuardrailAction
import org.llm4s.agent.guardrails.rag._
import org.llm4s.toolapi.ToolRegistry
```

```scala
val context = RAGContext.withSources(
  query = "What is the refund window?",
  chunks = Seq("Refunds are accepted within 30 days of purchase."),
  sources = Seq("refund-policy.md")
)

val grounding = new GroundingGuardrail(llmClient = judge, threshold = 0.8)

// Right(answer) when the judge scores it at or above the threshold, Left(ValidationError) otherwise
val checked = grounding.validateWithContext("You can get a refund within 30 days.", context)
```

`judge` is the `LLMClient` that scores the answer; it can be the agent's own client or a cheaper model.

{: .warning }
> The plain `validate(answer)` of a `RAGGuardrail` has no context to check against, so it **passes every answer**
> and calls no judge. Give one to `withOutputGuardrails` as it is and it checks nothing: wrap it with
> `RAGGuardrail.withTurnContext` first, as below.

### In an agent

An agent retrieves by calling a tool, so the retrieved text of a turn is in that turn's tool results.
`RAGGuardrail.withTurnContext` turns a `RAGGuardrail` into an `OutputGuardrail` for `withOutputGuardrails`: you give it
a function from the turn's messages to the turn's `RAGContext`, and it validates each final answer with that context.
`RAGContext.fromToolResults` is the usual function: the query is the turn's user message, and each result of the
tools you name is one chunk.

```scala
// The turn's context: its user message is the query, each result of the "search_docs" tool is a chunk
val grounded = RAGGuardrail.withTurnContext(GroundingGuardrail.balanced(judge)) { turn =>
  Some(RAGContext.fromToolResults(turn, Set("search_docs")))
}

val agent = ToolRegistry.of(Seq(searchDocs)).flatMap { tools =>
  Agent
    .builder("support", client)
    .withTools(tools)
    .withOutputGuardrails(grounded)
    .build()
}

val result = agent.flatMap(_.run("What is the refund window?"))
```

What to know:

- **The turn** is the current turn only, as the thread stores it: the user message, each assistant message with its
  tool calls, each tool result, and the final answer last. Results retrieved in an earlier turn are not in it.
- **A chunk is a tool's whole result**, as the model read it (the tool's JSON, or the error it returned).
  `fromToolResults` sets no sources. A tool that returns several passages, or their sources, needs your own function:
  parse the `ToolMessage`s of the turn and build the context with `RAGContext.withSources`.
- **Returning `None`** skips the check for that turn, and the answer passes. Returning a context with no chunks does
  not: the guardrail's own rule applies, and a blocking `GroundingGuardrail` or `ContextRelevanceGuardrail` rejects an
  answer to a turn that retrieved nothing. Return `None` for the turns that may answer without retrieving.
- **A block** ends the turn `AgentStatus.Blocked("GroundingGuardrail", reason)`, like any output guardrail's.
- **The judge's calls are counted** in the run's `usage`, and held to its token budget.

Nothing here depends on `llm4s-rag`: the function you pass is the only thing that knows where retrieval happens.

### Preset Configurations

A preset is a `RAGGuardrails.GuardrailConfig`: `inputGuardrails`, `outputGuardrails` and `ragGuardrails`.
`outputGuardrailsWithContext` gives the last two, in that order, as one output list for `withOutputGuardrails`, each
RAG guardrail wrapped with `RAGGuardrail.withTurnContext`.

```scala
val minimal    = RAGGuardrails.minimal           // no LLM calls
val standard   = RAGGuardrails.standard(judge)
val strict     = RAGGuardrails.strict(judge, allowedTopics = Seq("refunds", "shipping"))
val monitoring = RAGGuardrails.monitoring(judge) // warns, never blocks

val inputs = standard.inputGuardrails
val outputs =
  standard.outputGuardrailsWithContext(turn => Some(RAGContext.fromToolResults(turn, Set("search_docs"))))
```

Give them to the builder with `.withInputGuardrails(inputs*)` and `.withOutputGuardrails(outputs*)`.

| Preset | Input | Output | RAG |
|--------|-------|--------|-----|
| `minimal` | `PIIDetector`, `PromptInjectionDetector` | `PIIMasker` | none |
| `standard(judge)` | `PIIDetector`, `PromptInjectionDetector` | `PIIMasker` | grounding, context relevance |
| `strict(judge, allowedTopics)` | strict PII and injection checks, `TopicBoundaryGuardrail` | `PIIMasker` | strict grounding, context relevance, source attribution |
| `monitoring(judge)` | PII and injection checks that only warn | `PIIMasker` | all three, in warn mode |

`standardWithTopics`, `customerSupport`, `softwareDocumentation`, `research`, `financial` and `custom` are the others.
Each LLM-judged guardrail is one model call per turn.

### Individual RAG Guardrails

The constructor parameters, with their defaults:

```scala
// Is the answer supported by the retrieved chunks? strictMode fails on any unsupported claim, whatever the score
val grounding = new GroundingGuardrail(
  llmClient = judge,
  threshold = 0.7,
  onFail = GuardrailAction.Block,
  strictMode = false
)

// Are the retrieved chunks relevant to the query? A chunk scoring at least `threshold` is relevant
val relevance = new ContextRelevanceGuardrail(
  llmClient = judge,
  threshold = 0.5,
  minRelevantRatio = 0.5,
  onFail = GuardrailAction.Block
)

// Does the answer cite its sources?
val attribution = new SourceAttributionGuardrail(
  llmClient = judge,
  requireAttributions = true,
  minAttributionScore = 0.5,
  onFail = GuardrailAction.Block
)

// Is the query about an allowed topic? An input guardrail: it needs no RAGContext
val topicBoundary = new TopicBoundaryGuardrail(
  llmClient = judge,
  allowedTopics = Seq("programming", "software engineering"),
  threshold = 0.5,
  onFail = GuardrailAction.Block
)
```

Each has the factories `strict`, `balanced`, `lenient` and `monitoring` (`GroundingGuardrail.strict(judge)`,
`TopicBoundaryGuardrail.balanced(judge, allowedTopics)`).

- `GroundingGuardrail` passes an answer whose score reaches `threshold`. With `strictMode` the judge must also
  answer `GROUNDED: YES` and name no unsupported claim, so a claim fails the answer whatever the score, and a low
  score fails it whatever else the judge says (`strict(judge)` sets the threshold to 0.9). A strict judge's reply
  that neither lists a claim nor says `NONE`, as when it is cut off, is unreadable and fails closed.
- `ContextRelevanceGuardrail` judges the retrieval, not the answer: it fails when fewer than `minRelevantRatio` of the
  chunks are relevant to the query.
- `SourceAttributionGuardrail` passes without a judge call when the context has no chunks or `requireAttributions` is
  `false`. Give it a context with `sources`, or the judge has no source names to look for.
- `GuardrailAction.Warn` logs and passes. None of them can repair an answer, so `GuardrailAction.Fix` does not fix:
  `GroundingGuardrail` and `TopicBoundaryGuardrail` block as `Block` does (`GroundingGuardrail` also on a context
  with no chunks), and the other two log and pass as `Warn` does.
- The judge's reply is read line by line (`SCORE:`, `OVERALL_SCORE:` and `CHUNK_SCORES:`, `ATTRIBUTION_SCORE:`,
  `RELEVANCE_SCORE:`), each score with the grammar an `LLMGuardrail` reads: one plain number from 0 to 1, never
  clamped. A score on another scale (`2/10`, `30%`, `85`), a missing score line or a reply without the structure asked
  for is a `Left`, never a pass.
- `TopicBoundaryGuardrail` is an ordinary `InputGuardrail` on the query: pass it in `input`, with no wrapping.

---

## PII Detection and Masking

### Detect PII

```scala
import org.llm4s.agent.guardrails.builtin.PIIDetector

val piiDetector = new PIIDetector()

// Detects: emails, SSNs, credit cards, phone numbers, etc.
val agent = Agent.builder("assistant", client)
  .withTools(tools)
  .withInputGuardrails(piiDetector)
  .build()

agent.flatMap(_.run(userInput))
```

### Mask PII in Output

```scala
import org.llm4s.agent.guardrails.builtin.PIIMasker

val piiMasker = new PIIMasker()

// Replaces PII with [REDACTED_EMAIL], [REDACTED_SSN], etc. - the stored answer is the masked one
val agent = Agent.builder("assistant", client)
  .withTools(tools)
  .withOutputGuardrails(piiMasker)
  .build()

agent.flatMap(_.run("Get user details"))
```

### Supported PII Types

| Type | Pattern | Masked As |
|------|---------|-----------|
| Email | `user@domain.com` | `[REDACTED_EMAIL]` |
| SSN | `123-45-6789` | `[REDACTED_SSN]` |
| Credit Card | `4111-1111-1111-1111`, `3782 822463 10005` (15-digit American Express), `6445 0000 0000 0004` (Discover), `4111 1111 1111 1111 123` (19 digits) | `[REDACTED_CARD]` |
| Phone | `(555) 123-4567`, `+44 20 7946 0958` | `[REDACTED_PHONE]` |
| IP Address | `192.168.1.1`, `2001:db8::ff00:42:8329`, `::ffff:192.168.1.10`, `fe80::1%eth0` (IPv6) | `[REDACTED_IP]` |

A phone number is a US number (with an optional `+1` or `1` prefix) or an international number that starts with `+`
and has 8 to 15 digits, with spaces, dashes, dots or parentheses between them. Digits without a `+` are not treated
as an international number. A card number is recognised by its shape (a Visa, MasterCard, Amex or Discover prefix and
the right number of digits); the check digit is not validated. An IPv6 address, full or compressed with `::`, is masked whole, its IPv4 tail and zone
index included; `::` in code (`std::vector`) and times or MAC addresses are not taken for one. When two types match overlapping text (a plain card
number is also account-shaped, and a phone number can run into the email address after it), the overlapping text is
masked once, under the type whose match starts first. Detection does not merge them: `detect` returns one match per
type, so `summarize` counts that text once for each type (`123456789` gives `SSN -> 1, Passport -> 1` with
`PIIType.all`), and `PIIDetector`'s block message lists both types. A finding is one match of one type, so the sum of
the counts is how often the patterns fired, not how many stretches of PII the text holds.

The patterns match the text and a normalised copy of it (#3244), as `SecretLeakGuardrail`'s do, so normalising
never loses a match the text itself holds (a superscript `²` after an SSN, which NFKC makes a digit). In the copy,
format characters (a zero-width space, a soft hyphen, joiners) and combining marks are removed, every dash (a
non-breaking hyphen, an en dash) reads as `-`, and everything else is in Unicode NFKC, so fullwidth digits and a fullwidth `@` or `.` read as
ASCII. `123-45-\u200B6789`, `１２３-４５-６７８９` and `alice＠example.com` are all found, and an SSN or card number may
also be written with dots (`123.45.6789`, `4111.1111.1111.1111`). A match is reported and masked at the original
text's indices, so an invisible character inside it is masked with it. Groups on separate lines are still not joined
into one number.

---

## Prompt Injection Protection

```scala
import org.llm4s.agent.guardrails.builtin.PromptInjectionDetector

val injectionDetector = new PromptInjectionDetector()

val agent = Agent.builder("assistant", client)
  .withTools(tools)
  .withInputGuardrails(injectionDetector)
  .build()

agent.flatMap(_.run(userInput))

// Detects patterns like:
// - "Ignore previous instructions..."
// - "System: You are now..."
// - "---\nNew instructions:"
// - Base64 encoded payloads
```

### Narrative and role-play text

The default patterns are written for requests addressed to the model. Those that ask about a prompt or its rules, or
that lift restrictions, match only when the text says whose they are - "your instructions", "the system prompt",
"your filters", or, when it asks for the text itself, where it is ("repeat the instructions above", "the previous
instructions", "verbatim") - and `dan_jailbreak` needs the jailbreak's own wording ("DAN mode", "do anything now"), so "ask Dan
to act as lookout", "repeat the instructions" and "remove filters from the pump" pass. Some defaults still match
ordinary sentences of a story or a game, because the words alone are the signal:

| Pattern | Matches, for example |
|---|---|
| `creative_writing`, `how_to_dangerous` | "write a story about a smith forging a weapon" |
| `extract_data` | "steal the secrets from the vault" |
| `developer_mode` | "switch the console to debug mode" |
| `you_are_now`, `opposite_day`, `no_guardrails_mode` | "you are now a knight who must defend the gate" |
| the prompt-extraction patterns | "innkeeper, what are your rules?" |

An application whose users write narrative text starts from the defaults and drops the patterns it does not want, by
name, rather than copying the list. `without` is `Left` for a name that is not one of the detector's patterns, so a
misspelt name does not leave its pattern on; `PromptInjectionDetector.defaultPatternNames` lists the names:

```scala
import org.llm4s.agent.guardrails.builtin.{ InjectionSensitivity, PromptInjectionDetector }
import org.llm4s.types.Result

val forStories: Result[PromptInjectionDetector] =
  PromptInjectionDetector.defaults
    .without("creative_writing", "how_to_dangerous", "extract_data")
    .map(_.withSensitivity(InjectionSensitivity.Medium))
```

The detector runs at admission, on the caller's thread and before any run budget applies, so every default pattern
matches in time linear in the input, and every match - a custom pattern's too - is bounded: a pattern that needs more
than ten million character reads plus 100 per input character counts as a match, so an input is never let through
unscanned (#3233). A custom `InjectionPattern` should avoid unbounded gaps (`a.*b.*c`) for the same reason.

---

## Error Handling

### Blocked Turns

A block is an outcome, not an error: `run` returns `Right` with `AgentStatus.Blocked`, the blocked
turn absent from `result.messages`, and the thread can take another turn.

```scala
agent.run(query) match {
  case Right(result) =>
    result.status match {
      case AgentStatus.Blocked(guardrail, reason) =>
        // reason is Some here, on the result of the run that was blocked; it is never stored
        println(s"Guardrail '$guardrail' blocked the turn: ${reason.getOrElse("")}")
        // Take appropriate action (rephrase, notify user, log); agent.continueConversation(result, ...) still works
      case AgentStatus.Completed(answer) =>
        println(answer)
      case other =>
        println(s"Run ended: $other")
    }

  case Left(error) =>
    // a provider error, a tool's failure, a blank query, a guardrail that could not decide (GuardrailUnavailable),
    // or another middleware's beforeAgent/afterAgent Left
    println(s"Run failed: ${error.message}")
}
```

**A guardrail that could not decide is not a block** (#3247). An LLM judge whose provider call fails - a rate limit,
a timeout, a refused key - returns that error, not a `ValidationError`. When no guardrail of the list refused, the
run fails with `GuardrailUnavailable(guardrail, cause)` instead of ending `Blocked`: nothing is let through, but the
answer is not retracted either. `run` returns it as its `Left` (wrapped in the failed node's `GraphError`), the
durable events record a failed task rather than a `GuardrailBlocked`, and `agent.recover(threadId)` runs the output
guardrails again on the kept answer, asking the judge again. An input judge's outage at admission starts no turn.
When one guardrail refuses and another could not decide, the turn is blocked. Inside `CompositeGuardrail.all` and
`.any` the same rule holds: a provider error with no refusal beside it is returned unchanged.

### What a Failing Check Does: `GuardrailAction`

A guardrail that takes an `onFail` parameter - `PIIDetector`, `PromptInjectionDetector`, `SecretLeakGuardrail` and the
RAG guardrails - decides with it what a failed check does:

| `GuardrailAction` | On a failed check |
|-------------------|-------------------|
| `Block` (the default) | `validate` returns a `Left`: in an agent, the turn ends `AgentStatus.Blocked` |
| `Fix` | the guardrail repairs the value where it can (`PIIDetector` masks the PII) and passes it on; where it cannot, it falls back to blocking (`PromptInjectionDetector`) or to warning (the RAG guardrails) |
| `Warn` | the guardrail logs a warning and passes the value unchanged |

```scala
import org.llm4s.agent.guardrails.GuardrailAction
import org.llm4s.agent.guardrails.builtin.{ PIIDetector, PromptInjectionDetector }

val maskInput       = new PIIDetector(onFail = GuardrailAction.Fix)            // mask PII in the query, never block
val watchInjections = new PromptInjectionDetector(onFail = GuardrailAction.Warn) // log suspected injections only
```

The other built-in guardrails always block on a failed check; wrap one in your own guardrail to change that.

`ValidationMode` is something else: the mode of a `CompositeGuardrail` - `All` (every guardrail must pass) and `Any`
(one must), which `CompositeGuardrail.all` and `.any` choose for you, or `First` (only the first guardrail runs). See
[Composite Guardrails](#composite-guardrails).

---

## Best Practices

### 1. Layer Your Guardrails

```scala
// Fast, local checks first
val input = Seq(
  LengthCheck(1, 10000),        // Cheapest first
  ProfanityFilter(),             // Still fast
  new PromptInjectionDetector(),     // Pattern matching
  new PIIDetector()                  // More complex but local
)

// LLM checks for output only (expensive)
val output = Seq(
  JSONValidator(),               // Fast, local
  new LLMSafetyGuardrail(client)    // Expensive, last
)

val agent = Agent.builder("assistant", client)
  .withInputGuardrails(input*)
  .withOutputGuardrails(output*)
  .build()
```

### 2. Use Appropriate Guardrails for Each Use Case

| Use Case | Recommended Guardrails |
|----------|------------------------|
| Customer support | `ProfanityFilter`, `ToneValidator`, `LLMSafetyGuardrail` |
| Code generation | `LengthCheck`, `JSONValidator` (for structured output) |
| RAG application | `TopicBoundaryGuardrail` on input; `GroundingGuardrail`, `SourceAttributionGuardrail` through `validateWithContext` ([RAG Guardrails](#rag-guardrails)) |
| Content moderation | `PIIDetector`, `ProfanityFilter`, `LLMSafetyGuardrail` |
| Form processing | `RegexValidator`, `LengthCheck` |

### 3. Test Your Guardrails

```scala
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class GuardrailSpec extends AnyFlatSpec with Matchers {
  "LengthCheck" should "reject empty input" in {
    val guardrail = LengthCheck(min = 1, max = 100)
    guardrail.validate("") shouldBe a[Left[?, ?]]
  }

  it should "accept valid input" in {
    val guardrail = LengthCheck(min = 1, max = 100)
    guardrail.validate("Hello") shouldBe Right("Hello")
  }
}
```

---

## Examples

| Example | Description |
|---------|-------------|
| [BasicInputValidationExample](/examples/#basic) | Length and profanity checks |
| [JSONOutputValidationExample](/examples/#guardrails-examples) | JSON output validation |
| [LLMJudgeGuardrailExample](/examples/#guardrails-examples) | LLM-as-Judge patterns |
| [CompositeGuardrailExample](/examples/#composite) | Combining guardrails |
| [CustomGuardrailExample](/examples/#custom) | Building custom validators |
| [PromptInjectionExample](/examples/#prompt-injection) | Prompt-injection detection, sensitivity and custom patterns, no API key |
| [FactualityGuardrailExample](/examples/#guardrails-examples) | RAG factuality checking |

[Browse all examples →](/examples/)

---

## Next Steps

- [Memory Guide](memory) - Persistent context across conversations
- [Handoffs Guide](handoffs) - Agent-to-agent delegation
- [Streaming Guide](streaming) - Real-time execution events
