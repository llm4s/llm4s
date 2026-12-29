---
layout: page
title: Amazon Bedrock
description: "Configure the Amazon Bedrock provider in LLM4S: the Converse API, Titan and Cohere embeddings, region and AWS credentials chain, IAM roles, thinking and model rules."
search_title: "Amazon Bedrock provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 6
type: reference
module: llm4s-bedrock
---

# Amazon Bedrock
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

> **Beta** ([1.0 scope](../../reference/v1-scope)).

Models hosted on AWS (Anthropic Claude, Meta Llama, Mistral, Amazon Nova and Titan, and others), through
Bedrock's Converse and ConverseStream APIs. It lives in its own module, `llm4s-bedrock`, built on the AWS SDK for
Java v2 `bedrockruntime` artifact; adding the dependency registers the `bedrock` provider, for chat and for
[embeddings](#embeddings).

```sbt
libraryDependencies += "org.llm4s" %% "llm4s-bedrock" % llm4sVersion
```

```hocon
llm4s.providers.claude-bedrock {
  provider = "bedrock"
  model    = "us.anthropic.claude-sonnet-5-5"   # an inference profile; or a bare model id, anthropic....
  region   = ${?AWS_REGION}                     # required, never defaulted
}
```

**Credentials.** Bedrock has no API key: it authenticates with AWS credentials, so there is no
`llm4s.credentials.bedrock` block and no `apiKey`. The section's explicit `accessKeyId` and `secretAccessKey` are
used when it sets them; otherwise its `profile`; otherwise the AWS SDK's default credential chain. These sources
work, in the chain's order: the `aws.accessKeyId` system properties and the `AWS_ACCESS_KEY_ID` /
`AWS_SECRET_ACCESS_KEY` / `AWS_SESSION_TOKEN` variables; web identity (EKS IRSA: `AWS_WEB_IDENTITY_TOKEN_FILE` and
`AWS_ROLE_ARN`); a profile in `~/.aws/config` and `~/.aws/credentials`, including `role_arn` (assume-role),
`credential_process` and SSO (`sso_session`, `sso_start_url`) profiles; an ECS task role; an EC2 instance profile.
`llm4s-bedrock` brings the SDK's `sts`, `sso` and `ssooidc` modules for web identity, assume-role and SSO; without
them the SDK skips those sources silently.

| Key | Required | Meaning |
|---|---|---|
| `model` | yes | A Bedrock model id, or a regional inference profile id (`us.`, `eu.`, `apac.` or `global.` before the model id) |
| `region` | yes | The AWS region that hosts the model, e.g. `us-east-1`. Bind it with `${?AWS_REGION}`; a section without it is refused |
| `profile` | no | A shared-config profile to authenticate with (`${?AWS_PROFILE}`) |
| `accessKeyId`, `secretAccessKey` | no | Explicit static credentials (`${?AWS_ACCESS_KEY_ID}`, `${?AWS_SECRET_ACCESS_KEY}`). Set both or neither, and not together with `profile` |
| `sessionToken` | no | The session token of temporary credentials (`${?AWS_SESSION_TOKEN}`); needs the two keys above |
| `baseUrl` | no | An endpoint override: a VPC endpoint, or a test server |
| `timeouts` | no | `timeouts { request = 3m, stream = 15m }`. `request` is the SDK's API-call timeout for `Converse`; `stream` is a deadline on the whole `ConverseStream` call. Without the block the SDK keeps its default for requests and a stream has no limit. Either expiry is a `TimeoutError` ([Timeouts](../../getting-started/configuration#timeouts)) |

For chat, no environment variable is read by the module itself: the `AWS_*` names above are the conventional ones,
bound in the section with `${?...}`, or found by the AWS SDK's default chain.

**Model ids** are Bedrock's, not the vendor's: `anthropic.claude-sonnet-5-5`, or its US inference profile
`us.anthropic.claude-sonnet-5-5`, not the Anthropic API's `claude-sonnet-5-5`. Which Regions serve a model, and
whether it takes the bare model id or only an inference profile (Claude Sonnet 5.5 takes only a profile), is on the
model's page in the [Bedrock model cards](https://docs.aws.amazon.com/bedrock/latest/userguide/model-cards.html);
a model's Legacy and end-of-life dates are in the
[model lifecycle](https://docs.aws.amazon.com/bedrock/latest/userguide/model-lifecycle.html) pages. (Model ids
checked 2026-11-24.)
The context window and the completion reserve come from the [model registry](../../reference/model-metadata), for a
bare id and for an inference profile alike.

Behaviour to know about:

- **Penalties are not sent.** Converse's `inferenceConfig` has no penalty parameter, so a `presencePenalty` or
  `frequencyPenalty` you set is reported `Dropped` on `Completion.adjustments`.
- **Streaming and tools.** `complete` uses Converse and `streamComplete` ConverseStream, both with tool calling.
  `onChunk` runs on the calling thread, in order; interrupting that thread cancels the request and returns
  `Left(CancelledError)`.
- **Structured output is not enforced.** `CompletionOptions.responseFormat` goes as an instruction at the end of
  the system prompt, reported `Adjusted` on `Completion.adjustments`
  ([Structured Output](../../guide/structured-output#8-what-each-provider-does-with-the-schema)).
- **Sampling on Claude.** A `topP` set beside a `temperature` is not sent to a Claude model, which refuses the
  pair, and is reported `Dropped`, as `llm4s-anthropic` does.
- **Tool history without tools.** A call that sends no tools over a conversation with tool calls (a summary, a
  judge) sends those calls and their results as text: Converse refuses tool blocks without a `toolConfig`.
- **Reasoning.** On a Claude model that thinks (Claude 3.7 Sonnet and later), `thinking` and `reasoning` are sent
  in `additionalModelRequestFields` by `llm4s-anthropic`'s rules: a budget fitted below `maxTokens` (set for you
  when you set none), or adaptive thinking with `output_config.effort` on the models that take only that, and no
  `temperature` or `topP` in a request that thinks. On any other model they are not sent and are reported
  dropped ([Cost Controls](../../guide/cost-controls)). Reasoning blocks a model returns are kept, and signed and
  redacted ones go back unchanged on the next turn ([Thinking in conversation history](thinking-history)).
- **Prompt caching and service tiers** are sent, as `cachePoint` blocks and `serviceTier`
  ([Cost Controls](../../guide/cost-controls)).
- **Images and documents** go inline or as an `s3://` URL ([Multimodal content](../../guide/multimodal)).
- **Errors.** `ThrottlingException` becomes a `RateLimitError`, `ServiceQuotaExceededException` a `ServiceError`
  that is not retried, `ResourceNotFoundException` and an invalid model id a `ModelNotFoundError`,
  `ValidationException` a `ValidationError`, `AccessDeniedException` (and any 401 or 403) an
  `AuthenticationError`, a timeout (`ModelTimeoutException` included) a `TimeoutError`. Each carries the request id.
- **Tests.** `sbt bedrock/test` runs the unit tests with no AWS account. The `@Cloud` suites `BedrockSmokeSpec` and
  `BedrockEmbeddingsSmokeSpec` run against the service and need AWS credentials.

## Embeddings

The same module embeds text with Amazon Titan Text Embeddings V2 and Cohere Embed, through Bedrock's `InvokeModel`.
An application that already calls Bedrock for chat needs no other vendor's key for RAG:

```hocon
llm4s.embeddings {
  model = "bedrock/amazon.titan-embed-text-v2:0"   # or EMBEDDING_MODEL
  bedrock {
    region     = "eu-west-1"                       # or AWS_REGION
    dimensions = 512                               # optional
  }
}
```

| Model | Vector size | Texts per call |
|---|---|---|
| `amazon.titan-embed-text-v2:0` | 1024, or 256 or 512 | 1 |
| `cohere.embed-english-v3`, `cohere.embed-multilingual-v3` | 1024 | 96 |
| `cohere.embed-v4:0` | 1536, or 256, 512 or 1024 | 96 |

An inference profile of one of them (`eu.cohere.embed-v4:0`) works too. Another model is refused when the
configuration is loaded. So is the ARN of an application inference profile or of provisioned throughput, because it does
not name the model.

The block takes the keys of a chat section with the same meaning: `region`, `profile`, `accessKeyId`,
`secretAccessKey`, `sessionToken`, `baseUrl` and `timeouts.request` (2 minutes without it). It has two more:

| Key | Models | Meaning |
|---|---|---|
| `dimensions` | Titan V2, Cohere v4 | The size of the vectors, one of those in the table above. Without it the model uses its own size |
| `normalize` | Titan V2 | Whether the vectors have length 1. Without it the model does so |

- **A size of your own.** `ModelDimensionRegistry` and `Llm4sConfig.textEmbeddingModel()` answer the model's own size,
  whatever `dimensions` says. When you set `dimensions`, give your vector store the same number, and `RAG` too, with
  `RAGConfig.withEmbeddingDimensions`.
- **Many texts.** Titan takes one text per call, so a request of 100 texts is 100 calls, one after the other. Cohere
  takes 96 texts per call. The first call that fails fails the request.
- **Long texts.** Cohere v3 reads the first 512 tokens of a text, and Bedrock cuts off the rest without an error. Keep
  your chunks below that size.
- **Queries.** Cohere embeds a query and a document differently, and the request's `purpose` decides which
  ([Queries and documents](../../getting-started/configuration#queries-and-documents)). Titan embeds both alike.
- **Usage.** Titan reports its tokens in the answer. For Cohere they come from a response header of Bedrock; without
  it `usage` is `None`.
- **Errors** are those of the chat client, above. A call is sent once: the AWS SDK's own retries are off.

## AWS Bedrock with IAM roles

A `bedrock` section that sets no `accessKeyId` uses the AWS SDK's default credentials chain: the
`AWS_*` environment variables, a `profile` in `~/.aws`, and the role of the EC2 instance, ECS task
or EKS service account (IRSA) the application runs as. See the
[installation guide](../../getting-started/installation#for-aws-bedrock).
