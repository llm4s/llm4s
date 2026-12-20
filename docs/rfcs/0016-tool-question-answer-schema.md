---
layout: page
title: "RFC 0016: An answer schema on ToolQuestion, sent as AG-UI's responseSchema"
search_title: "RFC 0016: an answer schema on ToolQuestion"
description: "An optional answer schema on ToolQuestion, stored with the question and sent as AG-UI's responseSchema."
parent: RFCs
grand_parent: Reference
nav_exclude: true
cites_issues: all
type: project
module: llm4s-agent
---

# RFC 0016: An answer schema on ToolQuestion, sent as AG-UI's responseSchema

- **Status:** Proposed; implemented for 1.2.0, which is not released yet
- **Author(s):** @Somay-kousis
- **Tracking issue:** [#3456](https://github.com/llm4s/llm4s/issues/3456)
- **Pull request:** [#4008](https://github.com/llm4s/llm4s/pull/4008); the implementation is the pull request that closes [#3456](https://github.com/llm4s/llm4s/issues/3456)

## Summary

A tool that asks a question (`AgentTool.Asking`) can declare the JSON Schema of the answer it takes. The pending
question carries that schema, rendered, and the AG-UI adapter sends it as the `input_required` interrupt's
`responseSchema`, so a front end can build a form for the answer instead of a free-text box. A tool that declares
none behaves, and stores, exactly as today.

This needs an RFC on two counts from the
[RFC process](https://github.com/llm4s/llm4s/blob/main/docs/rfcs/README.md#when-an-rfc-is-required):

1. **A change to a Frozen module's public API.** `ToolQuestion`, `ToolQuestionRequest` and `AgentTool.Asking` are
   `@Experimental` types in the frozen `llm4s-agent`. The review of the AG-UI design ruled that this rule covers
   `@Experimental` members of a Frozen module ([#3449](https://github.com/llm4s/llm4s/pull/3449), "The RFC is
   required, not optional").
2. **A change to a published wire format.** A pending tool question is stored in the checkpoint, and it gains an
   optional key.

[RFC 0012](0012-agui-protocol) does not cover it: it lists this as a follow-up with its own issue (Open questions).

## Motivation

The AG-UI interrupts page says an `input_required` interrupt's `responseSchema` should be set. Today llm4s cannot set
it. `ToolQuestion` holds only the question's and the answer's codecs
(`graph/tool/AgentTool.scala:246`), and a codec carries no schema, so the AG-UI design (decision 4's interrupts table)
sends none for a tool question. The maintainer asked for this follow-up in the review of #3449 (on design line 299).

Without it, a front end shown a tool question knows the question's JSON (`metadata.llm4s.question`) but not the shape
of a valid answer. It either hard-codes a form per tool, or offers raw JSON input and lets the runtime refuse an answer
that does not decode. Approvals already send a schema (`AguiInterrupt.approvalSchema`); questions are the gap.

## Detailed design

### `ToolQuestion` (llm4s-agent, `@Experimental`)

`ToolQuestion` becomes a growth-prone type
([RFC 0002](https://github.com/llm4s/llm4s/blob/main/docs/rfcs/README.md#index)):
a private constructor, the existing two-argument `apply` kept, a new `apply` and `with*` setters.

```scala
@Experimental
final case class ToolQuestion[Q, Ans] private (
  questionCodec: ReadWriter[Q],
  answerCodec: ReadWriter[Ans],
  /** The JSON Schema of the answer, when the tool declares one; AG-UI sends it as `responseSchema`. */
  answerSchema: Option[SchemaDefinition[Ans]]
):
  def withAnswerSchema(schema: SchemaDefinition[Ans]): ToolQuestion[Q, Ans]
  def withAnswerSchema(schema: Option[SchemaDefinition[Ans]]): ToolQuestion[Q, Ans]

@Experimental
object ToolQuestion:
  def apply[Q, Ans](questionCodec: ReadWriter[Q], answerCodec: ReadWriter[Ans]): ToolQuestion[Q, Ans] // as today
  def apply[Q, Ans](
    questionCodec: ReadWriter[Q],
    answerCodec: ReadWriter[Ans],
    answerSchema: Option[SchemaDefinition[Ans]]
  ): ToolQuestion[Q, Ans]
```

The schema is typed by the answer, so a schema for another type does not compile. `SchemaDefinition` is core's
(`org.llm4s.toolapi`, `@Stable`), the type a tool's arguments already use (`AgentToolSpec.schema`).

### `AgentTool.Asking`: where the schema is declared

`llm4s-agent` derives no schema from a type, so the tool's author passes it. Two auxiliary constructors keep every
existing asking tool compiling and add the declaration:

```scala
abstract class Asking[A, Q: ReadWriter, Ans: ReadWriter](
  base: AgentToolSpec[A],
  answerSchema: Option[SchemaDefinition[Ans]]
) extends AgentTool[A]:
  def this(base: AgentToolSpec[A]) = this(base, None)                        // every tool written today
  def this(base: AgentToolSpec[A], answerSchema: SchemaDefinition[Ans]) = this(base, Some(answerSchema))
  final val spec: AgentToolSpec[A] = base.withQuestion[Q, Ans](answerSchema) // private[tool], gains the schema
```

```scala
final case class Pick(choice: String, reason: Option[String])

object Deploy extends AgentTool.Asking[DeployArgs, String, Pick](
      deploySpec,
      Schema.`object`[Pick]("The environment to deploy to")
        .withRequiredField("choice", Schema.string("One of the listed environments").withEnum(Seq("staging", "prod")))
        .withOptionalField("reason", Schema.string("Why"))
    ):
  ...
```

A user of `llm4s-schema-derivation` passes `SchemaOf[Pick].definition`. The shape (a context-bounded abstract class
with auxiliary constructors that forward `None` and `Some`) compiles with the build's Scala 3.7.1.

`AgentMiddleware.Asking` also builds a `ToolQuestion`; it keeps `None` (see Open questions).

### The pending question carries the schema, rendered

`ToolQuestionRequest` (`graph/toolloop/ToolLoop.scala:171`), the stored form of a pending tool question, gains a last
field, its setters, and an `apply` that takes it, as the API rules for a growth-prone type prescribe:

```scala
final case class ToolQuestionRequest private (
  ...,                                   // the seven fields of today, unchanged
  answerSchema: Option[ujson.Obj] = None // the asking tool's answer schema, rendered when it asked
) derives ReadWriter:
  def withAnswerSchema(schema: ujson.Obj): ToolQuestionRequest
  def withAnswerSchema(schema: Option[ujson.Obj]): ToolQuestionRequest
  // the seven existing setters (`withApproved`, `withPhase`, ...) call the eight-argument apply, passing answerSchema

object ToolQuestionRequest:
  def apply(                            // new: every default, so Scala generates no apply of its own
    assistantMessageId: String,
    call: ToolCall,
    question: ujson.Value,
    idempotencyKey: IdempotencyKey,
    approved: Boolean = false,
    answered: Vector[GivenAnswer] = Vector.empty, // bare, as in 1.1: see "Bare defaults" below
    phase: Option[IdempotencyKey] = None,
    answerSchema: Option[ujson.Obj] = None
  ): ToolQuestionRequest
  def apply(                            // today's seven-argument apply, kept without defaults; forwards with None
    assistantMessageId: String,
    call: ToolCall,
    question: ujson.Value,
    idempotencyKey: IdempotencyKey,
    approved: Boolean,
    answered: Vector[GivenAnswer],
    phase: Option[IdempotencyKey]
  ): ToolQuestionRequest
```

The defaults move to the new `apply`: two overloads with defaults do not compile, and with the constructor default
alone Scala 3 generates a private eight-argument `apply` with defaults beside today's, which fails the same way.
Calls that compile today still do (`ToolQuestionRequest(m, call, q, key)`, with `approved` positionally, or with
`phase = ...` named), and the JSON is byte-identical.

Two details keep it binary compatible and keep the schema through a copy:

- **Bare defaults.** Scala 3 types a companion `apply`'s default getter (`apply$default$N`) from the default
  expression. Today's `apply` has bare defaults, so the published jars have `public scala.None$ apply$default$7()`
  and `public Vector<scala.runtime.Nothing$> apply$default$6()` (`javap` of `llm4s-agent_3` 1.0.0; 0.5.1 to 0.7.0
  and the v1.1.0 source agree), and a caller compiled against them calls exactly those. The new `apply` keeps the
  defaults bare, so the getters keep those erased types. Ascribing them (`(None: Option[IdempotencyKey])`) would
  change the getter to return `Option` and break such a caller with `NoSuchMethodError`. The `Option`-typed getter
  in the jar is the constructor's (`<init>$default$7`), not `apply`'s.
- **The setters.** The seven `with*` setters (`ToolLoop.scala:181-194`) call the seven-argument `apply` today. With the
  new pair that resolves to the forwarder, which passes `None`, so `request.withAnswerSchema(s).withApproved(true)`
  would drop the schema. They move to the eight-argument call and pass `answerSchema` through.

When a tool asks, the loop renders `declared.answerSchema` with `toJsonSchema(strict = false)`, as
`AgentToolSpec.argumentSchema` renders a tool's arguments (only required properties are required), and stores it with
the question. Every `SchemaDefinition` case renders a JSON object today (`RawJsonSchema` holds a `ujson.Obj`);
should a render ever be another JSON value, the loop stores `None` rather than fail the call, and the AG-UI interrupt
sends no `responseSchema`, as for a tool that declares none.

Rendering when the tool asks, rather than looking the tool up when the interrupt is mapped, is what lets every reader
see it:

- `Agent.pending` and a reloaded client build the `Suspension` from the checkpoint, after the run that asked is gone.
- A tool set can change between the question and a reload; the stored schema is the one the tool asked with.
- A delegated question (`ChildInterrupt.Question`) was asked by a child agent's tool, which the parent never had.

### The AG-UI mapper

`AguiInterrupts` (private to `llm4s-agent-agui`) sets `responseSchema = r.answerSchema` for a tool question and for a
delegated tool question, and leaves the key out when it is `None`, as `AguiInterrupt.toJson` already does. No public
type of `llm4s-agent-agui` changes. The design's interrupts table (decision 4) is updated to say so.

### Tests the implementation adds, the wire-format pin first

- Against today's code, before any change: the JSON of a `ToolQuestionRequest` without a schema, as a golden string.
  It must stay byte-identical after the change.
- A question with a schema and one without, each round-tripped through `ToolQuestionRequest`'s codec; a checkpoint
  written before the change reads back with `answerSchema = None`.
- A suspended run whose tool declared a schema: the `Suspension`'s request carries it, from a run and from
  `Agent.pending`.
- AG-UI: the `input_required` interrupt carries `responseSchema` exactly when the tool declared one (also for a
  delegated question), and an existing tool's interrupt is unchanged.
- `AgentTool.Asking` subclassed as today compiles and declares no schema.
- Each of the seven existing `with*` setters keeps the schema (`withAnswerSchema(s).withApproved(true)` still has `s`).
- A call relying on `apply`'s defaults, compiled against 1.1, still links: `javap` of the new `apply$default$N`
  getters matches the v1.1.0 and 1.0.0 jars (`None$`, `Vector<Nothing$>`), compared on `apply`'s getters, not the
  constructor's `<init>$default$N`.

## Alternatives

- **A field with a default on the public constructor** (`answerSchema: Option[...] = None`, no private constructor).
  Fewer source breaks today (`new ToolQuestion` and `copy` keep working), but the next field (a schema of the question,
  say) breaks them again. The house rule for a type that may grow is the private constructor
  ([RFC 0002](https://github.com/llm4s/llm4s/blob/main/docs/rfcs/README.md#index)),
  and `ToolQuestion` has no public way in other than its companion: the only setters of `AgentToolSpec.question` are
  private.
- **Look the schema up when mapping**, from the agent's tools by `call.name`. No stored change, and reachable today:
  `Agent.loop` is public (`Agent.scala:73`) and `ToolLoop.toolOf` is `private[agent]` (`ToolLoop.scala:544`), so
  `org.llm4s.agent.agui` can call it. Rejected on other grounds: a delegated question's tool is the child agent's,
  which the parent's loop does not hold; a tool set changed between the question and a reload would describe an answer
  the tool no longer takes; and a `private[agent]` member is not guarded by MiMa, so the AG-UI module would break
  silently on an internal change.
- **An untyped `ujson.Obj` on `ToolQuestion`.** Simpler, but loses the tie to `Ans`: a schema for another type compiles.
- **An overridable `protected def answerSchema` on `Asking`.** No constructor change, but `spec` is a `final val` built
  in the constructor, so it would have to become a `lazy val`, and a subclass that overrides with a `val` is still
  `null` while `Asking` initialises: easy to get wrong silently.
- **Derive the schema from `Ans`.** `llm4s-agent` is Frozen and does not depend on the Experimental
  `llm4s-schema-derivation`; its users already have `SchemaOf[Ans].definition` to pass.
- **Check the answer against the schema on resume.** The answer's codec is already the check, and refuses an answer
  that does not decode with the thread unchanged. A second check could disagree with the codec; left out.
- **Do nothing.** AG-UI front ends keep a free-form answer box, against the interrupts page's "should".

## Compatibility impact

- **Modules and tiers:** `llm4s-agent` (Frozen module; every type touched is `@Experimental`: `ToolQuestion`,
  `ToolQuestionRequest`, `AgentTool.Asking`) and `llm4s-agent-agui` (Experimental; private code only). No tier moves.
- **Binary:** `mimaReportBinaryIssues` excludes `@Experimental` types (`mimaExcludeAnnotations`, `build.sbt:213`), so
  it flags nothing and needs no filter. Even so, a tool compiled against 1.1 still links: `Asking`'s auxiliary
  constructor has today's JVM signature, `(AgentToolSpec, ReadWriter, ReadWriter)`, and a call of
  `ToolQuestionRequest.apply` compiled against 1.1 still links: the seven-argument `apply` stays, and the defaults stay
  bare, so `apply$default$6` and `apply$default$7` keep 1.1's erased types (`Vector<Nothing$>`, `None$`).
  `ToolQuestion`'s public constructor and `copy` become private, a binary break of an `@Experimental` type.
- **Source:** `ToolQuestion(q, a)` and `extends AgentTool.Asking[A, Q, Ans](spec)` compile as today. `new
  ToolQuestion(q, a)`, `toolQuestion.copy(...)`, and a positional pattern on `ToolQuestion` (two binders) or on
  `ToolQuestionRequest` (seven) do not. Both types go into `PositionalPatternsGainFields`, in `current` with their
  new arities (3 and 8) and in `arity10` with their 1.0 ones (2 and 7), so `Llm4sMigrateFrom_1_0` adds the binder.
- **Behaviour:** none for a tool that declares no schema. One that does gets the schema in its pending question, and
  an AG-UI client sees `responseSchema`. The schema is part of the stored question, so of its digest
  (`CompiledGraph.questionDigest`, `CompiledGraph.scala:881` and `:1182-1185`), which keys an answered resume's phase:
  a question without a schema keeps today's digest, as its JSON is unchanged, and one with a schema gets a digest that
  includes it, taken once when the question is parked.
- **Wire formats:** the checkpoint's pending tool question gains an optional `answerSchema` key, written only for a
  tool that declares a schema. Checked with upickle 4.4.3 (the build's) in a scratch file: a `None` field is left out,
  so a question without a schema writes the same JSON as today; JSON without the key reads as `None`; and today's
  reader ignores the key, so a rollback still reads a newer checkpoint (it loses only the schema). No version bump.

## Migration

None for a tool that asks as today. To declare a schema, pass it to `Asking`:

```scala
// before
object Deploy extends AgentTool.Asking[DeployArgs, String, Pick](deploySpec)
// after
object Deploy extends AgentTool.Asking[DeployArgs, String, Pick](deploySpec, pickSchema)
```

Code that wrote `new ToolQuestion(q, a)` writes `ToolQuestion(q, a)`, `copy(answerCodec = c)` becomes
`ToolQuestion(q.questionCodec, c, q.answerSchema)`, and a positional pattern on `ToolQuestion` or
`ToolQuestionRequest` takes one more `_` (`Llm4sMigrateFrom_1_0` adds it). The CHANGELOG gets an **Added** line and a
*Breaking changes* line for the `@Experimental` source break, with this note in the migration guide.

## Open questions

- **Middleware questions.** `AgentMiddleware.Asking` questions map to `llm4s:middleware_question`, with no schema.
  The same field could be declared there through `MiddlewareQuestionRequest`; left for a later issue unless a reviewer
  wants it in this one.
- **Strict or non-strict rendering.** This RFC renders non-strict, as a tool's arguments are. A front end that wants
  every property listed could ask for strict; the maintainers decide if that is ever needed.
