---
layout: page
title: Structured Output
description: "Get a typed value instead of free text with completeStructured: describe the type, set options and handle replies that do not comply."
search_title: "Structured output from LLMs in Scala with LLM4S"
parent: Calling Models
nav_order: 106
grand_parent: User Guide
type: guide
module: [llm4s-core, llm4s-zio-schema]
---

# Structured Output with completeStructured
{: .no_toc }

Ask a model for a typed value instead of free text, and know what you get back when it does not comply.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## 1. What it does

`LLMClient.completeStructured[A]` sends a conversation, asks the provider for JSON that matches a schema,
and returns the reply as a value of type `A`:

```scala
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ Conversation, UserMessage }
import org.llm4s.toolapi.Schema
import org.llm4s.types.Result
import upickle.default.{ macroRW, ReadWriter }

final case class Invoice(vendor: String, amount: Double, currency: String)
object Invoice { implicit val rw: ReadWriter[Invoice] = macroRW }

val invoiceSchema =
  Schema
    .`object`[Invoice]("An invoice extracted from text")
    .withRequiredField("vendor", Schema.string("Name of the vendor or supplier"))
    .withRequiredField("amount", Schema.number("Total invoice amount as a decimal number"))
    .withRequiredField("currency", Schema.string("ISO 4217 currency code, e.g. USD, EUR, GBP"))

def extractInvoice(client: LLMClient, text: String): Result[Invoice] =
  client.completeStructured[Invoice](
    Conversation(Seq(UserMessage(s"Extract the invoice from this text:\n$text"))),
    invoiceSchema
  )
```

The snippets below build on these definitions (`Invoice`, `invoiceSchema` and `extractInvoice`) and import
what else they use.

The result is a `Result[Invoice]`: `Right(Invoice("Acme Supplies Ltd", 1250.0, "GBP"))` for a reply of
`{"vendor":"Acme Supplies Ltd","amount":1250.0,"currency":"GBP"}`. Other replies that can be deserialised
as `Invoice` also return `Right`; replies that cannot be deserialised return `Left` (section 7).
A runnable version that builds the client from configuration is `StructuredOutputExample`:

```bash
sbt "samples/runMain org.llm4s.samples.basic.StructuredOutputExample"
```

Use it for extraction, classification, routing and any step whose output a program, not a person, reads.
`completeStructured` makes one non-streaming `complete` call; to show the value while the model writes it, see
[Streaming structured output](#10-streaming-structured-output).

## 2. Describing the type

Two things describe `A`, and they have to agree:

- **The schema**, an `ObjectSchema[A]` built with `Schema.\`object\``, `withRequiredField` and `withProperty`.
  It is what the provider is shown. The same builders define tool parameters; see
  [Agents and tools](agents/).
- **A uPickle reader**, an implicit `upickle.default.Reader[A]` (a `ReadWriter` from `macroRW` is the usual way).
  It is what turns the reply into `A`.

Nothing checks that the two match, and some mismatches are never reported. A field the case class has but
the schema lacks fails to parse when the reply omits it (section 7), unless the field has a default, which
the reader fills in silently. A field the schema has but the case class lacks is worse: the provider returns
it, the reader ignores it as an extra key, and the result is `Right(A)` with that value dropped. Keep the
schema and the case class in step by hand, and test the pair on a sample reply.

The schema is a closed object: `additionalProperties` is `false` unless you pass `true` to `ObjectSchema`.

`llm4s-schema-derivation` removes the need to keep the two in step: `client.completeStructuredOf[A](conversation)`
derives the schema from `A` (`derives SchemaOf`); see [Derived Schemas](derived-schemas).

### Sum types

When the answer is one of several shapes ("refund this amount", "escalate to this team" or "reply with this
text"), make `A` an enum or sealed trait whose cases have fields, deriving `SchemaOf` and `ReadWriter`, and call
`completeStructuredOf[A]`. The derived schema is a JSON Schema `anyOf` of one object per case, each tagged with
the discriminator uPickle writes (`"$type"`, or the trait's `@upickle.implicits.key`), so the reply reads back into
the right case. Because OpenAI's strict mode refuses an `anyOf` at the root, the request asks for
`{"value": <the case>}` and the reply is unwrapped before it is read; the caller only sees `A`. The request is a
`ResponseFormat.JsonSchema` that core's `ObjectSchema` could not express, sent the same way to every provider
(section 8). [Derived Schemas: Sum types](derived-schemas#sum-types) has the example, compiled, and the exact
shape of the schema.

## 3. Fenced and prose-wrapped replies

Models often wrap JSON in a markdown fence or write a sentence around it. Before parsing, the reply is
normalised: a surrounding code fence is stripped, and if the rest is still not JSON, the first balanced
`{...}` that parses as JSON is taken from it. An array in the text before it, such as the citation `[1]`, is passed
over. Both of these give the same `Invoice`:

````text
```json
{"vendor":"Acme Supplies Ltd","amount":1250.0,"currency":"GBP"}
```

Sure! Here is the invoice you asked for: {"vendor":"Acme Supplies Ltd","amount":1250.0,"currency":"GBP"}. Let me
know if you need anything else.
````

The recovery is bounded: it tries at most 16 places where a `{` or `[` starts, so a long reply full of braces
that are not JSON is not searched forever. If it finds nothing, the trimmed text goes on to the parser, which
reports the failure.

The routine is public: `org.llm4s.llmconnect.JsonReply`. `JsonReply.extract(reply)` returns the JSON text it
finds (or the trimmed reply, when there is none), and `JsonReply.parse(reply)` reads that text as a `ujson.Value`,
returning a `ValidationError` when the reply holds no JSON. They don't know that you expect an object, so they take the
first `{...}` or `[...]`, a citation included:

```scala
import org.llm4s.llmconnect.JsonReply

val reply = "Sure! Here it is: {\"vendor\":\"Acme Supplies Ltd\",\"amount\":1250.0,\"currency\":\"GBP\"} Anything else?"

JsonReply.extract(reply) // {"vendor":"Acme Supplies Ltd","amount":1250.0,"currency":"GBP"}
JsonReply.parse(reply)   // Right(the ujson value)
```

Code that calls `complete` and parses the reply itself gets the same recovery by reading it through `JsonReply`
(section 6). An agent finds the JSON in its answer the same way; see
[Agents: A union as the answer](agents/#a-union-as-the-answer).

## 4. What is sent, and why every property is required

`completeStructured` turns your schema into JSON Schema with `strict = true`, wraps it in
`ResponseFormat.JsonSchema(schema)` and sets that as the `responseFormat` of the call.

`strict = true` lists **every** property under `required`, including a property you declared optional:

```scala
import org.llm4s.toolapi.Schema

val note =
  Schema
    .`object`[Map[String, String]]("A note")
    .withRequiredField("vendor", Schema.string("Vendor"))
    .withProperty(Schema.property("note", Schema.string("Free-text note"), required = false))

note.toJsonSchema(strict = true)("required")  // ["vendor", "note"]
note.toJsonSchema(strict = false)("required") // ["vendor"]
```

So `required = false` does nothing through `completeStructured`: the provider is told `note` is required, and a
model that follows the schema always includes it. If you need a value that may be absent, make the field's
type allow it (`Schema.nullable(...)`, with an `Option` in the case class) instead of leaving the field out.

The `name` and `strict` fields of the format are the defaults, `"response"` and `true`. They are not parameters
of `completeStructured`; section 6 shows how to set them.

## 5. Options

`completeStructured` keeps every option you pass and replaces only `responseFormat`:

```scala
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, UserMessage }
import org.llm4s.types.Result

def deterministic(client: LLMClient, text: String): Result[Invoice] =
  client.completeStructured[Invoice](
    Conversation(Seq(UserMessage(text))),
    invoiceSchema,
    CompletionOptions().withTemperature(0.0).withMaxTokens(256)
  )
```

Temperature, token limit and the rest are passed to `complete` as given. The provider client may still
adjust them for the model, as it does for any `complete` call: OpenAI reasoning models, for example, omit
sampling parameters, and an option the model does not support can be dropped. A `responseFormat` you set
yourself is overwritten by the schema's, so `completeStructured` is not a way to request plain JSON mode; call `complete`
with `ResponseFormat.Json` for that.

## 6. Choosing the schema name or strictness

For a name other than `"response"`, or `strict = false`, call `complete` with your own format and read the
reply yourself:

```scala
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.{ JsonReply, LLMClient }
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, ResponseFormat, UserMessage }
import org.llm4s.types.Result

def withCustomFormat(client: LLMClient, text: String): Result[Invoice] = {
  val format = ResponseFormat.JsonSchema(
    invoiceSchema.toJsonSchema(strict = false),
    name = "invoice",
    strict = false
  )
  for {
    completion <- client.complete(Conversation(Seq(UserMessage(text))), CompletionOptions().withResponseFormat(format))
    json = JsonReply.extract(completion.content) // strips a code fence or prose, as completeStructured does
    invoice <- scala.util.Try(upickle.default.read[Invoice](json)).toEither.left.map(e =>
      ValidationError("invoice", e.getMessage)
    )
  } yield invoice
}
```

`name` and `strict` only mean something to providers that have an equivalent (section 8). Where there is none,
as with Ollama, they are ignored.

## 7. When the reply is not usable

A reply that cannot become an `A` is a `ValidationError` whose `field` is `"structured_output"`:

| The reply | `error.message` contains |
|---|---|
| text with no JSON in it | `Response is not valid JSON` |
| the JSON value `null` | `Response does not match expected schema: got JSON null` |
| JSON of the wrong shape (an array for an object, a missing field, a wrong type) | `Response does not match expected schema`, then the JSON path (`$['amount']`) and the reader's reason |

The reply is deserialised, not validated against the schema. A missing field or a wrong type fails because
the uPickle reader for `A` fails on it, but a constraint the reader does not check is not checked at all: an
enum, a numeric or string bound, or `additionalProperties = false` (extra keys are ignored). A reply that
breaks one of those still comes back as `Right(A)`, which matters most where the provider does not enforce
the schema (section 8). Check such constraints on the result yourself.

A failed provider call is a different error, returned unchanged (a `NetworkError`, `RateLimitError` and so on;
see [Error Handling](error-handling)). Telling the two apart is a pattern match:

```scala
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

def describe(result: Result[Invoice]): String = result match {
  case Right(invoice)                                                     => s"ok: ${invoice.vendor}"
  case Left(error: ValidationError) if error.field == "structured_output" => s"model reply rejected: ${error.message}"
  case Left(error)                                                        => s"call failed: ${error.message}"
}
```

A rejected reply is often worth one retry. A failed call is handled by whatever retry you already use
(a `ReliableClient` retries transient provider errors, but never a `ValidationError`):

```scala
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.types.Result

def retryOnce(client: LLMClient, text: String): Result[Invoice] =
  extractInvoice(client, text) match {
    case Left(error: ValidationError) if error.field == "structured_output" => extractInvoice(client, text)
    case other                                                                => other
  }
```

A `ValidationError` is not retryable, so decide per call site whether a retry is
reasonable. A model that refuses, or answers in prose again, will fail again.

## 8. What each provider does with the schema

The format is a request, not a guarantee. This is what each client does with `ResponseFormat.JsonSchema`,
taken from its code:

| Provider | What is sent | Enforced? |
|---|---|---|
| OpenAI, Azure OpenAI | `response_format` of type `json_schema`, with your `name` and `strict` | Yes: the provider constrains generation to the schema |
| Requesty | The same OpenAI `json_schema` shape, with your `name` and `strict` | Depends on the routed model: Requesty is a multi-provider router, so enforcement is up to the backend model or fallback it selects |
| Z.ai | `response_format` of type `json_object`, with the schema in the system message as an instruction, reported `Adjusted` | **No**: Z.ai documents no `json_schema`; the model is asked, nothing enforces it |
| openai-compatible: generic, DeepSeek, OpenRouter, Mistral, xAI | The same OpenAI `json_schema` shape, with your `name` and `strict` | The server decides: a server that ignores `response_format` returns unconstrained text |
| Cohere (through its OpenAI-compatibility API) | `response_format` of type `json_object` carrying the `schema`; `name` and `strict` are not sent | Cohere's own mechanism |
| Gemini, Vertex AI | `responseMimeType: application/json`, and the schema as `responseSchema` where Google's `Schema` message can hold it, else as `responseJsonSchema` | Yes, by Gemini, for the keywords Google lists: in `responseJsonSchema`, `exclusiveMinimum`, `multipleOf`, `uniqueItems`, `const`, `pattern` and `minLength` are sent but not enforced |
| Ollama | The schema as the top-level `format` field of `/api/chat` | Yes, on Ollama 0.5 or later; an older server rejects or ignores it. `name` and `strict` are ignored |
| Anthropic | To Opus 4.1 and later, Sonnet and Haiku 4.5 and later and the Claude 5 models: `output_config.format` of type `json_schema`, with `additionalProperties: false` on each object and the numeric, length and array bounds (`minimum`, `maxLength`, `uniqueItems`, ...) removed, reported `Adjusted`. To older models: the schema appended to the system prompt as an instruction, reported `Adjusted` | Yes on the newer models, apart from the removed bounds; **no** on the older ones |
| watsonx (Beta) | `response_format` of type `json_schema`, with your `name` and `strict` (`ResponseFormat.Json` as `json_object`) | Depends on the model; `llm4s-watsonx` ships unverified against the live service (see [watsonx.ai](providers#ibm-watsonxai)) |
| Perplexity | `response_format` of type `json_schema`, with your `name` and `strict`; `ResponseFormat.Json` is refused with a `ValidationError` | The routed model decides |
| Jlama | **Nothing.** `responseFormat` is reported `Dropped` in `Completion.adjustments` | **No** |
| AWS Bedrock | The schema appended to the system prompt as an instruction to answer with JSON only, reported `Adjusted` | **No**: best effort |

For Jlama, `completeStructured` still parses whatever comes back, so a model that happens to answer
in JSON works and one that does not gives a `ValidationError`. Ask for JSON in the prompt yourself when you
use it.

## 9. Limits and gotchas

- **The model registry can switch the schema off.** The OpenAI, Anthropic, Gemini, Vertex AI and Bedrock
  clients check the options against the model registry first. When the registry records that a model does not
  support response schemas, the schema is dropped without an error (and with it Anthropic's prompt
  instruction), and `completeStructured` then parses an unconstrained reply.
- **Every property is required** (section 4), whatever you declared.
- **Integers above 2^53.** A uPickle `Long` field reads a number such as 9007199254740993 exactly, because
  `completeStructured` reads `A` from the reply's text. A reader that starts from `ujson.Value` (the circe,
  play-json, zio-json and jsoniter-scala bridges) and every tool argument get the rounded double instead, so send
  large identifiers as strings there; see [Numbers](json-libraries#numbers).
- **One call, no repair.** There is no automatic retry inside `completeStructured`. It does not stream; `streamStructuredOf`
  does (section 10).
- **The content goes to the provider.** The conversation and the schema are sent to whichever provider the client
  talks to, like any other completion.
- **The schema is JSON Schema, not your case class.** A type uPickle can read but `ObjectSchema` cannot describe
  (a map with free keys, a recursive type) needs a schema that matches what the model should produce, and a
  reader that accepts it. A sum type is described by `completeStructuredOf` ([Sum types](#sum-types)).

## 10. Streaming structured output

`completeStructured` shows nothing until the whole reply has arrived. For a long object, such as an invoice with
thirty line items, `llm4s-schema-derivation`'s `client.streamStructuredOf[A]` streams it instead: it sends the request
`completeStructuredOf[A]` sends, through `streamComplete`, and calls your function with the value so far each time it
changes. The result is the finished value, read exactly as `completeStructuredOf` reads it, with the same errors.

```scala
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.Conversation
import org.llm4s.schema.*
import org.llm4s.types.Result
import upickle.default.ReadWriter

case class LineItem(sku: String, quantity: Int, price: BigDecimal) derives SchemaOf, ReadWriter
case class Order(vendor: String, currency: String, items: List[LineItem]) derives SchemaOf, ReadWriter

def extractOrder(client: LLMClient, conversation: Conversation): Result[Order] =
  client.streamStructuredOf[Order](conversation) { p =>
    p.vendor.foreach(vendor => println(s"vendor: $vendor")) // p.vendor: Option[String]
    println(s"rows: ${p.items.getOrElse(Nil).size}")        // p.items: Option[List[(sku: Option[String], ...)]]
  }
```

The value passed to the function is a named tuple with `Order`'s field names, so `p.vendor` compiles and `p.vendr`
does not. Each field is `None` until the model starts writing it, then holds what has arrived:

| Field type | Partial value |
|---|---|
| `String` | the text so far |
| a case class | its own named tuple of `Option`s |
| `List`, `Vector`, `Seq` | the elements so far; the last one partial when it is a string or a case class |
| `Option[T]` | `Some(None)` once the model writes `null`, else `T`'s partial value in a `Some` |
| anything else: numbers, `Boolean`, `BigDecimal`, enums, sum types, `Set` | the value, only once complete |

Each value extends the one before it: a string only grows, a list only gains elements, and a number is shown only
once complete, never `1` while `12.5` is still arriving. A value the model writes with the wrong type (a number for a
string) is left out, and the result is then the `ValidationError` of section 7. Text before the first `{`, such as a
code fence, and thinking deltas are not parsed. The function runs on the thread that streams, so keep it quick.

To name the partial type in a signature, take it from its instance:

```scala
val orders = summon[PartialOf[Order]]

def render(p: orders.Out): String =
  s"${p.vendor.getOrElse("...")}: ${p.items.getOrElse(Nil).size} rows"
```

`A` must be a case class with fields; a sum type (which `completeStructuredOf` accepts) does not compile, and nor does
a field type that has neither a partial form nor a uPickle `Reader`. Field access by name needs Scala 3.7's default
source level. The reply is parsed again on each chunk with `PartialJson`, which is public if you need it on its own,
so the cost grows with the square of the reply's length: fine for structured output, slow for many megabytes.
`StreamingStructuredOutputExample` in `modules/samples` prints a growing invoice from a scripted stream, with no API key:

```bash
sbt "samples/runMain org.llm4s.samples.basic.StreamingStructuredOutputExample"
```

## 11. Types with a zio-schema Schema

A ZIO application often has a `zio.schema.Schema` for its domain types already. Add `llm4s-zio-schema`, and the same
`Schema` describes the type to the model and reads the reply, for `completeStructuredOf` and for typed tools:

```sbt
libraryDependencies += "org.llm4s" %% "llm4s-zio-schema" % "{{ site.data.project.latest_release }}"
```

```scala
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.Conversation
import org.llm4s.schema.{ completeStructuredOf, Tool }
import org.llm4s.schema.zioschema.given
import org.llm4s.toolapi.ToolFunction
import org.llm4s.types.Result
import zio.schema.{ DeriveSchema, Schema }
import zio.schema.annotation.{ description, validate }
import zio.schema.validation.Validation

@description("A product review")
case class Review(
  @description("Short headline") @validate(Validation.minLength(1) && Validation.maxLength(80)) title: String,
  @description("Stars") @validate(Validation.between(1, 5)) rating: Int,
  @description("Topics") tags: List[String]
)
object Review { given Schema[Review] = DeriveSchema.gen }

def review(client: LLMClient, conversation: Conversation): Result[Review] =
  client.completeStructuredOf[Review](conversation)

val publish: Result[ToolFunction[String]] =
  Tool.of[Review, String]("publish_review", "Publishes a review")(r => Right(s"Published ${r.title}"))
```

The module brings zio-schema 1.6.6 and not its derivation: `DeriveSchema` is in `dev.zio:zio-schema-derivation`, which
you have if you derive your schemas. The properties of the schema sent for `Review`:

```json
{
  "title": {"type": "string", "description": "Short headline", "minLength": 1, "maxLength": 80},
  "rating": {"type": "integer", "description": "Stars", "minimum": 1, "maximum": 5},
  "tags": {"type": "array", "description": "Topics", "items": {"type": "string", "description": "string"}}
}
```

A validation is checked again when the reply is read, so one that breaks it is a `Left(ValidationError)` naming the
field and the bound (`$['rating']: 7 must be at least 1 and at most 5`), and a tool call that breaks it is an error the
model sees and can correct.

Records, enums, sums, options, collections and scalars get the JSON Schema, and the JSON, that
[`derives SchemaOf, ReadWriter`](derived-schemas) gives the same type. It is not the JSON of zio-schema's own
`JsonCodec`, which writes sums and decimals differently. An `Option` field the reply leaves out is read as `None`. A `null`
for any other field, and a number an `Int` or `Long` cannot hold exactly, is an error. In addition:

| In the `Schema` | For the model |
|---|---|
| `@description`, or Scaladoc where the derivation reads it | the description |
| `@fieldName`, `@caseName`, `@discriminatorName` | the names written and read |
| `@validate` with `minLength`, `maxLength`, `regex`, `greaterThan`, `lessThan`, `equalTo`, `between`, joined by `&&` | `minLength`, `maxLength`, `pattern`, `minimum`, `maximum`, `exclusiveMinimum`, `exclusiveMaximum` |
| `@transientField`, `@transientCase` | left out |
| `transform`, `transformOrFail` | the type it is written as; a failure to read is reported |
| `java.time` dates, times, instants and durations | ISO-8601 text |

A `Schema` is a value, so what the model cannot be told is refused when the schema is built, not at compile time: the
call returns a `Left` naming the type or the field, before anything is sent. That is a `Map`, an `Either`, a tuple, an
`Option` directly inside an `Option`, a recursive type, a sealed trait nested in another, a sum under
`@noDiscriminator` or with a field of the discriminator's name, a validation JSON Schema has no
keyword for (such as a choice between two lengths, or a bound on a `BigDecimal`, which is written as a string), and
`@caseName` on a case of a Scala 3 `enum`, which zio-schema 1.6.6 gives to every plain case of it: use a sealed trait
there.

`streamStructuredOf` (section 10) takes such a type too. Its partial values are read by the case class's own field names,
so a field under `@fieldName` is only in the finished value.

Import uPickle's `ReadWriter` by name next to these givens, not `upickle.default.*`, whose instances for `String` and
the other scalars would be ambiguous with them.

## Related

- [Error Handling](error-handling): every `LLMError`, and how to combine results.
- [Providers](providers): configuring each provider.
- `StructuredOutputExample` in `modules/samples`: the runnable version of section 1.
