# llm4s-testkit

A scriptable fake `LLMClient` for the tests of code that uses llm4s: canned replies, scripted tool calls, injected
errors and recorded requests, with no network and no API key.

It is for people who **use** llm4s. The checks for people who write a provider module are in
`llm4s-provider-testkit`.

## Install

```scala
// same version as llm4s-core; test scope only
libraryDependencies += "org.llm4s" %% "llm4s-testkit" % llm4sVersion % Test
```

It depends on `llm4s-core` only, registers no provider, and has no test framework in its API.

## What it provides

| Type | What it is |
|---|---|
| `ScriptedLLMClient` | The fake `LLMClient`. `sequence(replies*)` answers call N with reply N, `respondingTo { case conversation => reply }` chooses from the conversation, `always(reply)` repeats one. |
| `Reply` | What one call returns: `Reply.text`, `Reply.toolCall(name, argumentsJson)`, `Reply.toolCalls` or `Reply.failure(error)`, adjusted with `withModel`, `withUsage`, `withContent`, `withToolCall`. |
| `EndsWithUser`, `LastUser`, `AfterToolResult`, `AfterToolResults`, `AfterCorrection` | Extractors for `respondingTo` rules: the call that starts a turn, any call of it, the call after a tool ran, and the retry of a structured answer. `conversation.lastUserText` is the text `LastUser` extracts. |
| `RecordedCall` | One request received: the `conversation`, the `options`, and whether it was `streamed`. |
| `CassetteHttpClient`, `CassetteMode`, `CassetteMismatchError` | Record a real provider client's HTTP exchanges to a JSON cassette, credentials redacted, and replay them with no network; a request that no longer matches fails with the field that changed (`@Experimental`, [#459](https://github.com/llm4s/llm4s/issues/459)). |
| `UnscriptedCallError` | The `LLMError` of a call the script has no reply for: the `callNumber`, the `reason` and the `lastMessage`. |

```scala
val client = ScriptedLLMClient.sequence(
  Reply.toolCall("get_temperature", """{"city": "Oslo"}"""),
  Reply.text("It is 21 degrees in Oslo.")
)
// run the code under test with `client`, then:
client.callCount        // 2
client.calls.head.lastUserText
```

A call the script has no reply for returns a `Left(UnscriptedCallError)` that names the call and the last message. The
client is thread-safe. It drives `Agent`, `AgentIO` (`llm4s-effect`) and `AgentZ` (`llm4s-zio`) alike.

## Not included

A fake embedding client and a fake tracer. Recording and replaying through the vendor-SDK chat clients (`openai`, `anthropic`, `bedrock`), which do not send through `Llm4sHttpClient`. A Java-friendly fake is
tracked in [#1497](https://github.com/llm4s/llm4s/issues/1497).

## More

The full guide, with an `Agent` and a tool tested end to end, is `docs/guide/testing-with-the-testkit.md` (its code is
compiled and run by `TestingWithTestkitGuideSpec` in `modules/samples`, and by `ScriptedAgentIOSpec` and
`ScriptedAgentZSpec` in `modules/llm4s-effect` and `modules/llm4s-zio`). The module's own tests are in
`modules/testkit/src/test`.
