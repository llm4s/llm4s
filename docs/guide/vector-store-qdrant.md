---
layout: page
title: Qdrant
description: "Use Qdrant as an LLM4S vector store over its REST API, local or in Qdrant Cloud, and configure the collection it uses."
search_title: "Qdrant vector store for Scala RAG"
nav_order: 2
parent: Vector Store
grand_parent: RAG and Data
type: guide
module: llm4s-rag
---

# Qdrant
{: .no_toc }

Qdrant, the vector database, through its REST API.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

```scala
import org.llm4s.security.Secret
import org.llm4s.vectorstore._

// Local Qdrant (docker run -p 6333:6333 qdrant/qdrant)
val store = VectorStoreFactory.qdrant().fold(
  e => throw new RuntimeException(s"Failed: ${e.formatted}"),
  identity
)

// Or Qdrant Cloud
val cloudStore = VectorStoreFactory.qdrantCloud(
  cloudUrl = "https://your-cluster.qdrant.io",
  apiKey = Secret("your-api-key"),
  collectionName = "my_vectors"
)

store.close()
```

Metadata is one payload field per key (`meta_<key>`), and filters quote the key, so a key holding `.` is one key, not
a nested path. Qdrant's path syntax cannot quote a key holding `"` or `\`: a filter on such a key is refused with a
`ValidationError`. `list` scrolls by a write sequence (`llm4s_seq`) that a collection the store creates indexes; a
collection created before that index existed is listed in point-id order.
