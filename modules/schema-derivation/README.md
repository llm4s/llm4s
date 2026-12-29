# llm4s-schema-derivation

The JSON schema for `completeStructured`, and typed tools, derived from a case class so that the type and its schema cannot drift apart.

**Experimental.** A new module, not part of the 1.0 frozen surface. It depends on `llm4s-core` only and adds no
dependency.

```scala
import org.llm4s.schema.*
import upickle.default.ReadWriter

@description("An invoice extracted from text")
case class Invoice(
  @description("Name of the vendor or supplier") vendor: String,
  @description("Total invoice amount as a decimal number") amount: Double,
  @description("ISO 4217 currency code, e.g. USD, EUR, GBP") currency: String
) derives SchemaOf, ReadWriter

val invoice = client.completeStructuredOf[Invoice](conversation)   // Result[Invoice]
```

## What it provides

| | |
|---|---|
| `SchemaOf[A]` | the schema of `A`; `derives SchemaOf` for case classes, enums and sealed traits, with or without fields |
| `SchemaOf[A].toJsonSchema(strict)` | the JSON Schema document `completeStructured` sends |
| `SchemaOf[A].definition` | the same schema as core's `SchemaDefinition`, which `ToolBuilder` takes as a tool's parameters (a sum type with fields is an `AnyOfSchema`) |
| `@description("...")` | the description the model sees, on a field or a type |
| `client.completeStructuredOf[A](conversation, options)` | `completeStructured` with the derived schema; for a sum type, its `anyOf` wrapped in a `value` property and unwrapped from the reply |
| `client.streamStructuredOf[A](conversation, options)(onPartial)` | `completeStructuredOf` streamed: `onPartial` sees `PartialOf[A]`'s typed partial value (a named tuple of `Option`s with `A`'s field names) as the reply arrives; see the [guide](../../docs/guide/structured-output.md#10-streaming-structured-output) |
| `PartialJson.parse(text)` | the value a prefix of a JSON document describes, closing what is still open |
| `import org.llm4s.schema.namedtuples.given` | a uPickle `ReadWriter` for named tuples, so `(sentiment: Sentiment, confidence: Double)` works wherever a case class does |
| `SchemaOf.string`, `SchemaOf.stringEnum` | schemas for types you write as strings yourself |
| `Tool.of[A, R](name, description)(a => Either[String, R])` | a `ToolFunction` from a function over a case class: the schema derived from `A`, the arguments decoded into it, argument errors as `SafeParameterExtractor`'s `ToolParameterError`s |
| `Tool.scoped[A, R](name, description)(a => R)` | the same tool from a function that returns `R` and ends the call early with `reject`, `ensure` or `.?`, reading `ToolScope.idempotencyKey`; these compile only inside it |
| `Tool.fromMethod(service.method)`, `Tools.derive[S](service)` | a `ToolFunction` from one method, or one per public method of a trait or class: parameters from its parameter list, name from `@toolName` or `snake_case`, description from `@description` or Scaladoc; unsupported methods refused at compile time |

## Supported and not

Supported: `String`, `Int`, `Long`, `Double`, `Float`, `Boolean`, `BigDecimal`, `BigInt`, `java.util.UUID`, `Option`, `List`, `Seq`,
`Vector`, `Set`, case classes (nested, generic, with `@upickle.implicits.key`), enums and sealed hierarchies of
singletons (with `@upickle.implicits.key` on a case, too), and sum types whose cases have fields: an `anyOf` of one
object per case, tagged with uPickle's discriminator (`"$type"` or the trait's `@upickle.implicits.key`), and named
tuples, described as the case class with the same fields.

Refused at compile time, naming the type: `Map` (`llm4s-core`'s schema model has a fixed set of properties), recursive
types (they need a `$ref`), and a sealed hierarchy nested in another or with a generic case. Also refused:
`Option` directly inside `Option` and tuples without names, which uPickle writes as JSON arrays. A type with a hand-written `given SchemaOf` is taken as that given describes it, even one that would otherwise be
refused. A recursion that runs through a hand-written given which itself derives its type is not visible at compile
time: building that schema throws an `IllegalStateException` naming the type, on first use, and never hangs.

The schema describes what uPickle's derived `ReadWriter` reads and writes, and the tests check that in both
directions. See the [guide](../../docs/guide/derived-schemas.md) for the details, the strict-mode behaviour and the
compile-time cost.

## Tests

`sbt schemaDerivation/test`. The golden specs pin the derived JSON for every shape, one of them against the hand-built
schema of `StructuredOutputExample`; `RoundTripSpec` validates what uPickle writes against the schema, reads
schema-conformant documents back, and reads every sample `SchemaSamples` generates from each golden schema; `CompileErrorsSpec` pins the refusals (including a recursive type whose type arguments grow, which must still
terminate); `RecursionGuardSpec` pins the run-time refusal of a recursion through hand-written givens, under a
timeout so that a deadlock fails it instead of hanging the build; `ExternalUseSpec` derives from a package outside `org.llm4s`, as user code does;
`TypedToolSpec` checks that a typed tool sends the hand-built calculator's and `add` tool's schemas and reports the argument errors a hand-written tool does; `DerivedToolsSpec`, `DerivedToolArgumentsSpec` and `DerivedToolsCompileErrorsSpec` check tools made from methods (names, descriptions from Scaladoc, the same argument errors as `Tool.of`, the compile-time refusals); `DerivedSchemasGuideSpec` compiles the guide; `PartialJsonSpec` checks every prefix of golden and random documents, `StreamStructuredSpec` streams a reply in chunks of every size and `PartialTypesSpec` pins the partial types, with `StreamingStructuredOutputGuideSpec` compiling the streaming section of the structured-output guide.

