---
layout: page
title: Thinking in conversation history
description: "How LLM4S keeps a model's thinking on the message and sends it back per provider: signatures, sealed thinking and the limits that remain."
search_title: "LLM thinking in conversation history (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 20
type: reference
module: llm4s-core
---

# Thinking in conversation history
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

1. TOC
{:toc}

A model's reasoning is returned on the message it produced, as `AssistantMessage.thinking` - a
sequence of `ThinkingBlock`s - and `Completion.thinking` is that message's thinking text. Because it
lives on the message, it stays in the conversation (and in an agent's thread) like the content and
tool calls do, and each client sends it back where its provider takes it:

| Provider | Read from | Sent back as |
|---|---|---|
| Anthropic | `thinking` blocks (each with its `signature`) and `redacted_thinking` | the same blocks, unchanged and first in the assistant turn |
| Bedrock (Converse) | `reasoningContent` (text with `signature`, or `redactedContent`) | the same blocks, unchanged and first in the assistant turn |
| Ollama | `message.thinking` | `thinking` on the assistant message |
| DeepSeek, Z.ai | `reasoning_content` | `reasoning_content` |
| OpenRouter | `reasoning` / `thinking`, and `reasoning_details` | `reasoning`, and `reasoning_details` unchanged (same items, order and fields) |
| Mistral (Magistral) | thinking chunks in `content` | a thinking chunk before the text chunk |
| Gemini API, Vertex AI | a `thoughtSignature` on a part: the `functionCall` part, or the last text part (and thought summaries, `thought: true`, as text) | the signature, on the same part ([below](#gemini-and-vertex-ai-thought-signatures)) |
| OpenAI, Azure, Cohere, generic `openai-compatible` | - | not sent: the API has no field for it |
| IBM watsonx.ai | `reasoning_content` (or `reasoning`) | not sent: the chat API's assistant message has no field for it |

Anthropic and Bedrock require the signed blocks back when a thinking model's turn ends in tool
calls, and reject a thinking block without a signature, so unsigned thinking - from another
provider earlier in the conversation, or set by hand with `withThinking(text)` - is left out of
their requests. The Anthropic client sends tool calls and their results as `tool_use` and
`tool_result` blocks for the same reason: the thinking has to sit in the turn that made the calls.
Both clients send a call only when its result is in the run of tool messages straight after it, as
those APIs require; a result anywhere else (after a user message, say) goes as
`[Tool result for <id>]: ...` text, and its call is left out.

OpenRouter returns `reasoning_details` when the underlying model's reasoning is signed, summarised
or encrypted (Claude, Gemini, OpenAI reasoning models), and
[requires the whole sequence back unchanged](https://openrouter.ai/docs/guides/best-practices/reasoning-tokens#preserving-reasoning)
when a conversation continues after tool calls. Each item is kept, with every field, as a
`ThinkingBlock.Opaque("openrouter", json)` block after the reasoning text - streamed items are
joined by `index` first - and only the OpenRouter client sends them back; every other client ignores
opaque blocks that are not its own.

## Gemini and Vertex AI thought signatures

A thinking Gemini model attaches an opaque, base64 `thoughtSignature` to a part of its turn and expects it
back on the same part. Google's
[Vertex AI guide](https://cloud.google.com/vertex-ai/generative-ai/docs/thought-signatures) states the rules
these clients follow:

- A response with `functionCall` parts needs its signature back: Gemini 3 models answer HTTP 400 when a
  required signature is missing. With parallel calls only the first `functionCall` part carries one; across
  sequential steps each step's first call does. The part goes back "exactly as it was returned".
- A response without function calls may carry a signature on its last part (streaming can deliver it on a part
  with empty text). Sending it back is recommended, and leaving it out is not an error.
- A part with a signature is never merged with one without.

Each signature is kept as a sealed `ThinkingBlock.Opaque` block of the client's provider id (`gemini` or
`vertexai`) and goes back only to the provider and model that produced it. Unlike Anthropic's prefix rule,
the binding is to that origin alone: Google asks for signatures to be preserved when history is modified or
trimmed, and Gemini 3 answers HTTP 400 when the current turn's function-call signature is missing, so
pruning or compressing earlier turns leaves them in place. What unseals one is a change of provider or
model, or an edit to the message that carries it. A function call's signature is stored against the tool
call's id with the `functionCall` payload exactly as Gemini returned it, and the part is replayed verbatim
(its optional `id` kept, `args` present or absent as received); a populated `functionCall.id` becomes the
tool call's own id and the matching `functionResponse` echoes it. A text part's signature records its
character offset in the message content, and the content is split there when the turn is sent, so a signed
part is never merged with an unsigned one (if the content no longer fits, the text signature is left out).
Parts are rebuilt as text first, then function calls, as these clients have always sent them.

Google's documentation does not say whether a signature from the Gemini API validates on Vertex AI, so the two
clients are separate signing authorities: a conversation moved from one to the other keeps its text and
drops the signatures, never sending a foreign one. A signature on an image part, or on a thought-summary
part, is not kept, since these clients neither request nor send those parts.

Signed, redacted and opaque thinking is *sealed*: it is valid only in the conversation it was produced in.
[Anthropic](https://platform.claude.com/docs/en/build-with-claude/preserved-thinking) validates a
thinking block against everything sent before it - the top-level system prompt, the tools and every
earlier message - and rejects it (400) once any of those changes; a block must also come back
unchanged, beside the content and tool calls it came with. Bedrock documents its reasoning signature
as a hash of all the messages in the conversation. llm4s enforces both halves with two rules
(`hasSealedThinking` reports which state a message is in):

- **The message itself.** `withContent` and `withToolCalls`, given a changed value, *unseal* the
  thinking: they drop redacted and opaque blocks and signatures and keep the reasoning text. An agent's
  `afterAgent` answer rewrite and a tool-call edit go through those setters, and so do the
  Anthropic and Bedrock clients when they leave out an unpaired call.
- **Everything before it.** When Anthropic, Bedrock or OpenRouter returns sealed thinking, the client records a
  fingerprint of the request on the message (`AssistantMessage.thinkingBinding`): every system
  message, the tools, the response format and every earlier message in order, system messages in
  their positions (OpenRouter sends them inline, so moving one changes what came before), as sent.
  When the message is
  sent again, the client replays its sealed thinking only if the conversation before it still has
  that fingerprint, and sends it unsealed otherwise. The check runs at the point of sending, so it
  covers every rewrite of the history - `ContextPruning` and the agent's context-window middleware,
  `TokenWindow` trimming, the context compressors (`DeterministicCompressor`, `LLMCompressor`,
  `HistoryCompressor`, `ToolOutputCompressor`, `ContextManager`), a handoff's view of the thread,
  memory or RAG context inserted before existing turns, a changed system prompt or tool set, or a
  hand edit - without any of them having to know about thinking.
- **Who produced it.** The fingerprint also covers the provider id and model that produced the
  thinking, and the client checks it against the provider and model it is about to call. A
  signature or reasoning item belongs to its producer, so a conversation produced by one client
  and continued with another - Bedrock then Anthropic, or one OpenRouter model then another - is
  sent unsealed, never with a foreign signature. Every client binds to the provider and model it is
  configured with, never the model a response reports: Anthropic and Bedrock may report an alias's
  resolved snapshot, and a router such as `openrouter/auto` (or OpenRouter's model fallbacks)
  reports the model it chose for that request. The provider that resolved the alias or chose the
  route is the one the thinking goes back to, and OpenRouter
  [requires](https://openrouter.ai/docs/guides/best-practices/reasoning-tokens#preserving-reasoning-blocks)
  the complete `reasoning_details` sequence on a tool-call continuation, so routed turns keep it.
  Changing the configured model unseals every earlier turn. The endpoint is not part of it: a proxy or regional endpoint in
  front of the same provider changes nothing the provider checks.

## Moving between Anthropic and Bedrock

A conversation that moves between the Anthropic API and Bedrock (a failover, say) has its signed thinking
unsealed: the text is kept, the signatures and redacted blocks are dropped, and nothing is rejected. Anthropic
[documents](https://platform.claude.com/docs/en/build-with-claude/thinking#thinking-encryption) that signature
values are compatible across platforms (the Claude API, Amazon Bedrock and Google Cloud), but that is only one
of the conditions for a replayed block to be accepted. The API also checks the model that produced it
(each model reads its own thinking blocks and those of a fixed set of other models) and that everything sent
before it is unchanged, and rejects the request with a 400 or drops the block when either fails. The two
clients name the same model differently (`claude-sonnet-4-5-20250929` against
`anthropic.claude-sonnet-4-5-20250929-v1:0`) and serialise the system prompt and tools through different
APIs, so this library cannot show that the prefix a block was signed over is the prefix the other platform
sees. Losing the reasoning context on a failover is safe; a rejected request is not, so each remains its own
signing authority. Treating them as one would need a mapping between the two model ids and a live check that
a signature survives the move.

## Limits that remain

- **OpenRouter routers and fallbacks.** OpenRouter's documentation says dynamic routers (`openrouter/auto`,
  `openrouter/free`) omit the reasoning field, so there is nothing to replay for them, and that the
  `reasoning_details` sequence must match the original output with nothing rearranged or modified. It does
  not say what happens to the details when a fallback sends the request to a different model, so they are
  sent back unchanged, as its documentation asks.
- **Editing a tool call on a turn that is still in progress** (a human-in-the-loop edit) unseals that turn's
  thinking, because the signature covers the tool call. Anthropic's manual extended thinking requires the
  final assistant turn of a thinking-enabled request to begin with a thinking block, so such a request can be
  rejected; adaptive thinking drops that requirement. Gemini 3 answers 400 for a missing function-call
  signature in the current turn.

Earlier turns whose history is unchanged keep their sealed thinking: Anthropic recommends passing
all thinking blocks back, keeps them in context on newer models, and accepts any unbroken run of the
original blocks. A change unseals every turn after it and none before it, so the replayed blocks never
have a gap. Unsealed thinking keeps its text, which Anthropic and Bedrock leave out and other
providers still receive. Sealed thinking with no binding - built by hand with `withThinking` - is
not replayed. To keep signed thinking, append to the conversation and leave what is already there as
it is. Thinking also counts toward token estimates (`ConversationTokenCounter`), since most providers
resend it.

```scala
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ Completion, CompletionOptions, Conversation, ToolCall, ToolMessage }
import org.llm4s.types.Result

def toolTurn(
  client: LLMClient,
  conversation: Conversation,
  options: CompletionOptions,
  runTools: Seq[ToolCall] => Seq[ToolMessage]          // your tool execution
): Result[Completion] =
  for {
    first <- client.complete(conversation, options)   // a tool-call turn, with thinking
    results = runTools(first.message.toolCalls)
    next    = conversation.addMessage(first.message).addMessages(results) // keeps the thinking
    answer <- client.complete(next, options)           // the provider gets it back
  } yield answer
```
