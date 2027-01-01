---
layout: page
title: Google Vertex AI
description: "Configure the Vertex AI provider in LLM4S: Gemini models in your own GCP project, OAuth2 and Application Default Credentials, project and location."
search_title: "Google Vertex AI provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 4
type: reference
module: llm4s-gemini
---

# Google Vertex AI
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

1. TOC
{:toc}

Vertex AI serves the same Gemini models from a GCP project, authenticated with OAuth2 rather
than an API key. It ships in `llm4s-gemini` beside the Gemini API provider, so its
dependency ([Gemini](gemini)) registers both.

## Setup

1. **Pick a GCP project** with the Vertex AI API enabled, and a region that serves your model.
2. **Authenticate** with Application Default Credentials (`gcloud auth application-default login`),
   or point `apiKey` at a service-account or `authorized_user` JSON file. A configured `apiKey` file is
   always used, whatever the environment holds. Without one, credentials come from an access token in
   `GOOGLE_ACCESS_TOKEN` (read again every five minutes; for CI and tests), then
   `GOOGLE_APPLICATION_CREDENTIALS`, then gcloud's `application_default_credentials.json`, then the
   GCE metadata server. The file is located as Google's client libraries do: in `$CLOUDSDK_CONFIG`
   when that is set (any OS), else `%APPDATA%\gcloud` on Windows, else `~/.config/gcloud`. An
   `authorized_user` file's `quota_project_id` is sent as `x-goog-user-project`. A token Vertex AI refuses
   with a 401 is dropped and the call retried once with a fresh one.

## Configuration

```hocon
llm4s {
  defaultProvider = "vertex-main"
  providers {
    vertex-main {
      provider = "vertexai"          # "vertex" is accepted as an alias
      model    = "gemini-3.8-flash"
      project  = ${?VERTEXAI_PROJECT}
      location = "europe-west4"      # optional
      apiKey   = ${?GOOGLE_APPLICATION_CREDENTIALS}  # optional: path to a credential file
    }
  }
}
```

| Key | Required | Meaning |
|-----|----------|---------|
| `project` | yes | The GCP project ID that owns your Vertex AI resources |
| `location` | no | The GCP region; requests go to `https://<location>-aiplatform.googleapis.com/v1`, or `https://aiplatform.googleapis.com/v1` for `global`. Default `us-central1` |
| `apiKey` | no | A path to a service-account credential file - not an API key |
| `baseUrl` | no | Replaces the regional endpoint, for a Private Service Connect endpoint, a proxy or a test server: everything before `/projects/...`, such as `https://vertex.example.internal/v1`. It receives the OAuth2 token, so it must be `https` (plain `http` only to a loopback host) |

Because Vertex AI has no API key, it has no shared `llm4s.credentials` key: nothing is bound for
it, and `GOOGLE_API_KEY` / `GEMINI_API_KEY` apply to the Gemini API provider only.

`project` and `location` are Vertex AI's own keys ([provider-specific keys](../../guide/providers#provider-specific-keys)).
Before [#1215](https://github.com/llm4s/llm4s/issues/1215) Vertex read the project from `endpoint`
and the region from `organization`. Those names are no longer read: `endpoint` is an unknown key,
logged with a warning and ignored, so a section that still sets it instead of `project` fails to
load, and a section that sets `organization` and no `location` fails, naming the fix. See the [migration note](https://github.com/llm4s/llm4s/blob/v1.1.0/docs/reference/migration.md#vertex-ai-no-longer-reads-endpoint-and-organization).

## Vertex AI with Application Default Credentials

A `vertexai` section with no `apiKey` uses `GOOGLE_ACCESS_TOKEN` when it is set, else Application Default
Credentials: `GOOGLE_APPLICATION_CREDENTIALS`, then gcloud's `application_default_credentials.json`, then the
metadata server of the GCE, GKE or Cloud Run workload. See [Setup](#setup).

## Embeddings

`llm4s-gemini` registers Vertex AI text embeddings under the same provider id (`vertexai`, alias `vertex`),
using the same OAuth2 / ADC authentication flow as chat. Configure `llm4s.embeddings.model` as
`vertexai/<model>` (default `gemini-embedding-001`; also known: `text-embedding-005`,
`text-multilingual-embedding-002`) and set `project` under `llm4s.embeddings.vertexai`:

```hocon
llm4s.embeddings {
  model = "vertexai/text-embedding-005"
  vertexai {
    project  = ${?VERTEXAI_PROJECT}
    location = "europe-west4"         # optional; default us-central1
    # outputDimensionality = 512      # optional positive integer
    # apiKey = ${?GOOGLE_APPLICATION_CREDENTIALS}  # optional: path to a credential file
  }
}
```

See [Google Gemini — Vertex AI Embeddings](gemini#vertex-ai-embeddings) for the full key table,
`outputDimensionality` note, `VertexAITaskType` values, batch limits (`1` for `gemini-embedding-*`,
`250` for multi-instance models, and 20,000 estimated tokens per request), truncation warnings,
and usage reporting from `statistics.token_count`.
