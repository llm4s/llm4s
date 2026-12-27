# llm4s-rag-s3

Documents from Amazon S3 (or LocalStack, MinIO) for the llm4s RAG pipeline: `S3Loader` for `RAG.sync`, and
`S3DocumentSource`, a [`SourceConnector`](../../docs/guide/writing-a-connector.md). Beta. See the
[document loaders guide](../../docs/guide/document-loaders.md#s3loader).

`llm4s-rag` already depends on this module. An application on `llm4s-rag-core` adds it:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-rag-s3" % "<version>"
```

It brings the AWS SDK's S3 and STS clients.
