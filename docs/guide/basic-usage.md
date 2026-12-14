---
layout: page
title: Basic Usage
description: "Create an LLM4S client, send a conversation, choose a model and handle the Result and LLMError values that every call returns in Scala."
search_title: "Call LLMs from Scala with LLM4S: clients and results"
parent: Calling Models
nav_order: 101
grand_parent: User Guide
type: guide
module: llm4s-core
---

# Basic Usage Guide
{: .no_toc }

Learn the fundamentals of LLM4S: creating clients, making LLM calls, and handling results.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Getting Started with LLM Calls

LLM4S makes it simple to integrate Large Language Models into your Scala applications. The core workflow is:

1. **Configure** a named provider section in your `application.conf`
2. **Create** an LLM client
3. **Send** messages to the LLM
4. **Handle** the result (success or error)

Let's walk through each step.

---

## Simple Client Creation Examples

### Minimal Example

The simplest way to get an LLM response:

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.{LLMClient, LLMConnect}
import org.llm4s.llmconnect.model.{Conversation, UserMessage}
import org.llm4s.model.ModelRegistryService

object SimpleExample extends App {
  // Step 1: Load the configured default named provider
  val startup = for {
    providerConfig <- Llm4sConfig.defaultProvider()
    registry       <- Llm4sConfig.modelRegistryService()
    given ModelRegistryService = registry
    client <- LLMConnect.getClient(providerConfig)
  } yield {
    // Step 2: Create a simple message
    val conversation = Conversation(Seq(UserMessage("What is Scala?")))
    
    // Step 3: Get a response
    val response = client.complete(conversation)
    
    // Step 4: Handle the result
    response match {
      case Right(completion) =>
        println(s"Response: ${completion.content}")
      case Left(error) =>
        println(s"Error: $error")
    }
  }
  
  // Execute and report any startup errors
  startup.left.foreach(err => println(s"Startup Error: $err"))
}
```

The fragments in the rest of this guide use the imports of this example, plus `org.llm4s.types.Result`
(and `org.llm4s.error.LLMError` where they name it), and a `client` built as above.

**Before running, add a provider module** next to `llm4s-core`: `llm4s-core` ships no provider, and each one is
its own artifact ([Providers](providers) names them all). For OpenAI:

```sbt
libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-core"   % "{{ site.data.project.latest_release }}",
  "org.llm4s" %% "llm4s-openai" % "{{ site.data.project.latest_release }}"
)
```

**Then configure a provider** in `src/main/resources/application.conf`:

```hocon
llm4s {
  defaultProvider = "openai-main"          # the default: the name of a section below
  providers {
    openai-main {
      provider = "openai"
      model    = "gpt-5.6-luna"
    }
  }
}
```

and export the vendor's key, which `llm4s-openai` binds for any OpenAI section without an
`apiKey` of its own:

```bash
export OPENAI_API_KEY=sk-proj-...
```

For Anthropic, use a section with `provider = "anthropic"`, export `ANTHROPIC_API_KEY`, and name
the section in `provider`. llm4s reads no `LLM_MODEL`. See
[Named provider sections](../getting-started/configuration#named-provider-sections) and
[API keys](../getting-started/configuration#api-keys).

### Multi-Provider Pattern

LLM4S resolves whichever named provider you configure as the default:

```scala
// Written against the LLMClient interface, not a provider
def processWithAnyProvider(client: LLMClient): Result[Completion] =
  client.complete(Conversation(Seq(UserMessage("What is Scala?"))))

val startup = for {
  providerConfig <- Llm4sConfig.defaultProvider()
  registry       <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  client <- LLMConnect.getClient(providerConfig)
} yield processWithAnyProvider(client)
```

The same code works with any configured named provider without modifications: change
`llm4s.defaultProvider`, or load another section with `Llm4sConfig.provider(ProviderName("<name>"))`. See
[Switching providers](../getting-started/configuration#switching-providers).

### With Explicit Model Selection

The model comes from the section's `model`; to use another one, load a section that names it with
`Llm4sConfig.provider(ProviderName("<name>"))`. To adjust the generation settings of one call, pass {% include api.html t="org.llm4s.llmconnect.model.CompletionOptions" %}:

```scala
val startup = for {
  providerConfig <- Llm4sConfig.defaultProvider()
  registry       <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  client <- LLMConnect.getClient(providerConfig)
} yield {
  val conversation = Conversation(Seq(UserMessage("Tell me about Scala")))
  
  // Adjust generation settings while keeping the configured default provider
  val response = client.complete(
    conversation,
    CompletionOptions(maxTokens = Some(512))
  )
  
  response.map(completion => println(completion.content))
}
```

---

## Understanding Result Types and Error Handling

### The Result Type

In LLM4S, operations return `Result[A]` instead of throwing exceptions. This is a type alias for `Either[LLMError, A]`:

```scala
type Result[+A] = Either[LLMError, A]
```

This approach provides:
- **Type-safe error handling** - Errors are part of the type signature
- **No surprise exceptions** - All failures are explicit
- **Composable operations** - Easy to chain operations with `for` comprehensions

### Pattern Matching on Results

The most common approach is pattern matching:

```scala
val result: Result[Completion] = client.complete(conversation)

result match {
  case Right(completion) =>
    // Success! Access the response
    println(s"Content: ${completion.content}")
    println(s"Model: ${completion.model}")
  case Left(error) =>
    // Handle the error
    println(s"Error: ${error.message}")
    println(s"Type: ${error.getClass.getSimpleName}")
}
```

### LLM Errors

All LLM operations return an {% include api.html t="org.llm4s.error.LLMError" %} on failure. It is an open trait in `org.llm4s.error`
with a `message`, an optional `code` and a `context` map, and each error says whether it is
retryable (the same request is worth sending again) or not:

```scala
import org.llm4s.error._

def handle(error: LLMError): Unit = error match {
  case _: AuthenticationError => // the key was rejected: fix the credentials
  case _: RateLimitError      => // wait, then retry
  case _: NetworkError        => // transient: retry
  case _: ConfigurationError  => // missing or invalid configuration
  case other                  => println(other.formatted)
}

// true for a RateLimitError, a NetworkError, a TimeoutError and a ServiceError with status 408, 429 or 5xx
def retryable(error: LLMError): Boolean = error.isRetryable
```

`isRetryable` answers for every error, and is `false` unless the error says otherwise: a custom `LLMError` is not
retried until it overrides the member. Every error also reports `httpStatus`, `retryAfter` (the delay the server
asked for) and `requestId`, `None` when it has none.

See the [Error Handling guide](error-handling) for every error type, when it is raised, and how
to handle, convert and test them.

### Using For-Comprehensions

For cleaner code, use Scala's `for` comprehensions:

```scala
val result = for {
  // Configure and create client
  providerConfig <- Llm4sConfig.defaultProvider()
  registry       <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  client <- LLMConnect.getClient(providerConfig)
  
  // Make the LLM call — complete takes a Conversation and optional CompletionOptions
  completion <- client.complete(
    Conversation(Seq(UserMessage("Hello, LLM!")))
  )
} yield {
  // All operations succeeded - work with the completion
  completion.content
}

// Execute
result match {
  case Right(content) => println(s"Success: $content")
  case Left(error) => println(s"Failed: ${error.message}")
}
```

This is much cleaner than nested pattern matches!

### Converting from Try to Result

If you have code using `Try`, convert it with the `toResult` extension:

```scala
import org.llm4s.syntax.toResult
import scala.util.Try

val tryValue = Try("123".toInt)
val result = tryValue.toResult  // Result[Int]
```

---

## Message Management

### User Messages

Send simple user queries:

```scala
val userMsg = UserMessage("What is Scala?")
val response = client.complete(Conversation(Seq(userMsg)))
```

### Assistant Messages

Include assistant responses for multi-turn conversations:

```scala
val conversation = Conversation(Seq(
  UserMessage("What is Scala?"),
  AssistantMessage("Scala is a functional programming language..."),
  UserMessage("Tell me more about its type system")
))

val response = client.complete(conversation)
```

### System Messages

Prepend a {% include api.html t="org.llm4s.llmconnect.model.SystemMessage" %} to the conversation to set context and behavior:

```scala
val conversation = Conversation(Seq(
  SystemMessage("You are a Scala expert. Answer concisely."),
  UserMessage("What is a monad?")
))

val response = client.complete(conversation)
```

To build the messages from typed values, with untrusted text (a document, an email, a tool's result) fenced off from
your instructions, use the `prompt"..."` and `system"..."` interpolators of `llm4s-prompt`: see
[Typed Prompts](prompts).

---

## Configuration Methods

### application.conf (Recommended)

Providers are named sections under `llm4s.providers` in your `src/main/resources/application.conf`,
with secrets bound from the environment by `${?VAR}`:

```hocon
llm4s {
  defaultProvider = "openai-main"
  providers {
    openai-main {
      provider = "openai"
      model    = "gpt-5.6-terra"
    }
  }
}
```

```bash
export OPENAI_API_KEY=sk-...
```

### Environment Variables

llm4s reads an environment variable only where a `${?VAR}` binding names it - in your own
`application.conf`, or in a module's `reference.conf`. A few settings are bound for you,
for example:

```bash
export OPENAI_API_KEY=sk-...                            # llm4s.credentials.openai.apiKey
export TRACING_MODE=console                             # llm4s.tracing.mode
export EMBEDDING_MODEL=openai/text-embedding-3-small    # llm4s.embeddings.model
```

`LLM_MODEL` is **not** among them. See
[Environment variables llm4s reads](../getting-started/configuration#environment-variables-llm4s-reads).

### System Properties

JVM system properties override `application.conf`, key for key:

```bash
java -Dllm4s.defaultProvider=claude \
     -Dllm4s.providers.openai-main.model=gpt-5.6-luna \
     -jar app.jar
```

---

## Common Patterns

### Handling Invalid Configuration

Always check startup results:

```scala
val startup = for {
  config   <- Llm4sConfig.defaultProvider()
  registry <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  client <- LLMConnect.getClient(config)
} yield client

startup match {
  case Right(client) =>
    // Use the client
    val result = client.complete(Conversation(Seq(UserMessage("Hello!"))))
  case Left(error) =>
    // Configuration failed - log and exit
    System.err.println(s"Startup failed: ${error.message}")
    System.exit(1)
}
```

### Retrying Failed Calls

For transient failures (rate limits, timeouts, server errors), wrap the client in `ReliableClient`, from
`llm4s-core`. It retries an error that is `isRetryable`, with exponential backoff, and returns any other error at
once:

```scala
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ Conversation, UserMessage }
import org.llm4s.reliability.{ ReliabilityConfig, ReliableClient }

val reliable: LLMClient = ReliableClient(client, "openai", ReliabilityConfig.default)
val response            = reliable.complete(Conversation(Seq(UserMessage("Hello!"))))
```

Retry policies, the circuit breaker and deadlines are in [Reliable LLM Calling](reliability).

### Logging Errors

Use SLF4J for consistent logging:

```scala
import org.slf4j.LoggerFactory

val logger = LoggerFactory.getLogger(getClass)

val response = client.complete(Conversation(Seq(UserMessage("Hello!"))))
response match {
  case Right(completion) =>
    logger.info(s"Got response: ${completion.content}")
  case Left(error) =>
    // LLMError is not a Throwable, so pass only the message string
    logger.error(s"LLM call failed: ${error.message}")
}
```
---

## Troubleshooting

### "Invalid API Key"

- Verify `OPENAI_API_KEY` (or the variable the section's own `apiKey` binds, which wins) is set and correct
- Check the API key has the right permissions on the provider's dashboard
- Ensure no extra whitespace in the key

### "Model not found"

- Verify the model name matches the provider's API
- Check the vendor's model list; the [model registry](../reference/model-metadata) shows the models LLM4S has metadata for
- Some models may not be available in your region or account

### "Configuration not found"

- Ensure the section's provider module (`llm4s-openai`, `llm4s-anthropic`, ...) is a dependency: without it the
  error says the provider is not registered and lists the providers that are
- Ensure `application.conf` (in `src/main/resources`) has a section under `llm4s.providers` and
  that `llm4s.defaultProvider` names it - `LLM_MODEL` is not read
- Ensure the vendor's variable (or the one the section's own `apiKey` binds) is exported in the
  shell that starts the JVM
- Check the error names the section you meant to load: `defaultProvider()` loads the one
  `llm4s.defaultProvider` names, and only that section is validated

### "Connection timeout"

- Verify internet connectivity
- Check if the provider's service is operational
- Try using a different network or VPN
- Raise the provider's timeout in configuration if needed: a section's `timeouts { request = 5m }` block (see [Timeouts](../getting-started/configuration#timeouts))

