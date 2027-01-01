---
layout: page
title: IBM watsonx.ai
description: "Configure the IBM watsonx.ai provider in LLM4S: project or space id, IAM tokens, API version, what is sent and what is not."
search_title: "IBM watsonx.ai provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 7
type: reference
module: llm4s-watsonx
---

# IBM watsonx.ai
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

> **Beta, never run against the live service.** `llm4s-watsonx` calls the watsonx.ai chat API
> (`/ml/v1/text/chat` and `/ml/v1/text/chat_stream`), which replaces the "Infer text" endpoints IBM
> [deprecated in February 2026](https://www.ibm.com/docs/en/software-hub/5.3.x?topic=new-watsonxai).
> There is no watsonx account to test with, so nothing here has been checked against the real service. The
> request and response shapes are the ones IBM's public pages report, cross-checked against IBM's own
> open-source clients (the Node.js SDK and IBM's LangChain integration; the pinned sources are listed in
> `WatsonXClient`'s Scaladoc): the token-limit field, the encoding of tool-call arguments, the finish reasons
> and the stream's usage chunk are all shown there. IBM's
> [tool-calling guide](https://www.ibm.com/docs/SSYOK8/wsj/analyze-data/fm-api-chat-tools.html) shows the
> same tool request (`tool_choice_option: "auto"`) and tool-call reply, and a test pins its example. `WatsonXChatOverHttpSpec` runs the client through the real HTTP stack against
> a local server: tool calls whole and streamed, structured messages with no role-marker prompt, and the error
> mapping and redaction for a wrong key. That proves IBM's clients send these shapes, not that the
> service accepts them today. The module is Beta and its API is not frozen. The `@Cloud` suite
> `WatsonXAssumptionProbeSpec` (modules/it) checks each of those details against a real account and prints
> which held; it had not been run as of 2026-11-24, so `llm4s-watsonx` ships unverified against the live service.
> Until it has been run, treat tool calling and streaming as unconfirmed.

IBM's enterprise AI platform, serving Granite, Llama and Mistral models. It lives in its own module,
`llm4s-watsonx`; adding the dependency registers the `watsonx` provider.

```scala
libraryDependencies += "org.llm4s" %% "llm4s-watsonx" % llm4sVersion
```

```hocon
llm4s.providers.watsonx-main {
  provider  = "watsonx"
  model     = "ibm/granite-4-h-small"          # any chat model your watsonx.ai region serves
  projectId = ${?WATSONX_PROJECT_ID}          # or spaceId for a deployment space
  # baseUrl = "https://eu-de.ml.cloud.ibm.com" # default https://us-south.ml.cloud.ibm.com
  # apiVersion = "2026-09-25"                  # the `version` query parameter; default as shown
}
```

`WATSONX_API_KEY` supplies the IBM Cloud API key, which the client exchanges for an IAM bearer token
and refreshes before it expires. The conversation goes as structured `messages` with roles
(`system`, `user`, `assistant`, `tool`), so user content is data and cannot forge a turn.

| Key | Required | Meaning |
|---|---|---|
| `model` | yes | A watsonx.ai model id, `<vendor>/<model>`, such as `ibm/granite-4-h-small` or `openai/gpt-oss-120b`. Which models a region serves, and which of them call tools, is in IBM's watsonx.ai documentation and changes over time; the module checks no list |
| `apiKey` | no | An IBM Cloud API key; default `llm4s.credentials.watsonx.apiKey`, which `WATSONX_API_KEY` binds. A section with neither fails to load, naming both |
| `projectId` | one of the two | The watsonx.ai project inference runs in, and is billed to |
| `spaceId` | one of the two | A deployment space, used instead of a project. Setting both, or neither, fails the config |
| `baseUrl` | no | The region's endpoint; default `https://us-south.ml.cloud.ibm.com` (Dallas). Another region is another host, such as `https://eu-de.ml.cloud.ibm.com`; the project or space must be in that region |
| `apiVersion` | no | The `version` query parameter every request carries; default `2026-09-25` |
| `iamUrl` | no | The IAM token endpoint; default `https://iam.cloud.ibm.com/identity/token` |
| `timeouts` | no | `timeouts { request = 2m, stream = 10m }`, the defaults when the block is absent ([Timeouts](../../getting-started/configuration#timeouts)) |

**Not supported:**

- **Embeddings.** `llm4s-watsonx` registers a chat provider only.
- **Images by URL and documents.** A user message may carry text and inline images (sent as `data:` URLs); a
  `MediaSource.Url` image or any document part is refused before the IAM exchange, so nothing is sent.
- **Service tiers** have no counterpart and are reported as dropped on `Completion.adjustments`, as are the
  reasoning and thinking settings the list below says are not sent.
- **Prompt caching** has no request parameter in this client and is reported as dropped on
  `Completion.adjustments`, like service tiers.

Behaviour to know about:

- **Tools.** `CompletionOptions.tools` are sent as `tools` with `tool_choice_option: "auto"`, a reply's
  `tool_calls` (whole, or streamed as `delta` pieces) become `ToolCall`s, and a tool result goes back as a
  `tool` message with its `tool_call_id`. Streamed calls are reported once, whole, after the last delta.
  Whether a model supports tools depends on the model; a model that does not is answered by the service,
  and that error is returned as the HTTP status maps it. A call the service sends without an `id` is
  given a generated one.
- **Sampling options.** `temperature`, `maxTokens` (as `max_tokens`), `topP` (as `top_p`), `presencePenalty`
  and `frequencyPenalty` (as `presence_penalty` and `frequency_penalty`) are sent only when set; unset, the
  model's own defaults apply. The service checks their range.
- **Structured output.** `responseFormat` goes as `response_format`: `ResponseFormat.Json` as
  `{"type": "json_object"}`, and `ResponseFormat.JsonSchema(schema, name, strict)` as
  `{"type": "json_schema", "json_schema": {"name": ..., "schema": ..., "strict": ...}}`, the shapes IBM's
  Python SDK and LangChain integration send (IBM's Node.js SDK names only `json_object`). JSON mode needs
  the prompt to ask for JSON too; the client adds no instruction. Whether a model honours either format
  depends on the model. Like the rest of this page, both are unconfirmed until the probe suite runs.
- **Reasoning.** `CompletionOptions.reasoning` goes as `reasoning_effort` (`Low`, `Medium` and `High` as
  `low`, `medium` and `high`) to OpenAI's gpt-oss models (`openai/gpt-oss-120b`, `openai/gpt-oss-20b` and
  their variants), the models IBM's own clients send it to; `Minimal` goes as `low`, and `XHigh` and `Max` as `high`.
  The chat API has no value that turns reasoning off, so `Thinking.Off` goes as `low`. Any other model
  is sent nothing for `reasoning`: IBM's Model Gateway rejects the field for models without it, and whether the chat
  API does is unconfirmed. Each of these, and a thinking setting the chat API has no counterpart for, is reported on
  `Completion.adjustments` (`Adjusted`, `NotNeeded` or `Dropped`) and logged once per model and option.
  `include_reasoning` is not sent; the service defaults it to true.
- **Thinking.** A reply's `reasoning_content` (or `reasoning`) is read as thinking from any model:
  `Completion.thinking` on `complete`, and `StreamedChunk.thinkingDelta` on a stream, with the whole
  text on the final completion. It is not sent back on later turns. The chat API reports no reasoning
  token count, so `TokenUsage.thinkingTokens` stays empty (IBM's recorded replies suggest the
  reasoning is counted in `completion_tokens`). `Thinking.Adaptive` is reported on `Completion.adjustments` as
  `NotNeeded` for models that take `reasoning_effort` (and `Dropped` for others), and `Thinking.Budget` is
  reported as `Dropped`. Granite models that put their
  reasoning inside the content between tags (`<think>...</think>`) are not split: that text stays in
  `content`. The field names come from IBM's SDKs and from replies IBM's Java SDK recorded from
  `openai/gpt-oss-120b`; like the rest of this page, they are unconfirmed until the probe suite runs.
- **Abnormal endings.** A stream that ends without a `finish_reason`, or whose `finish_reason` is
  `error`, `cancelled` or `time_limit`, returns `Left(ServiceError)` naming the reason, not the
  partial text (chunks already passed to `onChunk` were delivered). `stop`, `length`, `tool_calls`
  and unknown reasons are normal stops. `complete` applies the same rule to `choices[0].finish_reason`.
- **Stream error events.** An `event: error` frame ends the stream with the error IBM sends in its `data:`
  line: its `status_code` picks the error as an HTTP status would (`AuthenticationError` for 401 and 403,
  `RateLimitError` for 429, `ValidationError` for 400, `ServiceError` otherwise, and `ServiceError(502)`
  without one), and the message is IBM's error `code` and `message`, with the API key and bearer token removed.
- **API version.** Every request carries `version=<apiVersion>`. The default, `2026-09-25`, is the date
  IBM's Python SDK (`ibm-watsonx-ai` 1.8.0) sends; set `apiVersion` in the section to pin another.
- **URLs and ids.** `baseUrl` and `iamUrl` must be `https` (plain `http` only for `localhost`,
  `127.0.0.1` and `::1`), because the IAM request carries the API key. The API key is trimmed. Set
  `projectId` or `spaceId`, not both.
- **Environment variables.** Only `WATSONX_API_KEY` is bound automatically. `WATSONX_PROJECT_ID` and
  the other variables in the example are just `${?VAR}` substitutions you write in your own config.
