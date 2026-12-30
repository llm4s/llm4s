# llm4s-jev

TypeSafe Jev decision-model client for llm4s (`org.llm4s:llm4s-jev_3`). Jev evaluates a state against named, typed
questions and returns structured answers your code can act on. It is a decision client, not an `LLMClient` or a chat
provider.

## Configuration

| Environment variable | Binds to | Default |
|---|---|---|
| `TYPESAFE_API_KEY` | `llm4s.credentials.typesafe.apiKey` | none (required) |
| `TYPESAFE_BASE_URL` | `llm4s.jev.baseUrl` | `https://api.typesafe.ai` |
| `TYPESAFE_DEFAULT_MODEL` | `llm4s.jev.model` | `jev-latest` |

`llm4s.jev.apiKey` can override the shared TypeSafe key. The default timeout is 30 seconds per request and the default
retry policy allows two retries.

## Evaluate a question

Load the configured client, send a state and a yes-or-no question, then use the returned probability in your code:

```scala
import org.llm4s.config.JevConfigLoader
import org.llm4s.jev.{ JevClient, JevQuestion, JevRequest }

val decision = for {
  client <- JevConfigLoader.default().flatMap(JevClient(_))
  response <- client.evaluate(
    JevRequest(
      "Help! My payouts have been failing for 3 days.",
      Map("urgent" -> JevQuestion.noul("Does this need immediate human attention?"))
    )
  )
  urgent <- response.noul("urgent")
} yield urgent.probability
```

## Tests

```bash
sbt "jev/test"
```

For other question types, configuration options, errors and retries, see the [Jev guide](../../../docs/guide/jev.md).
