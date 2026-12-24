# llm4s-rag-documents

Text from PDF and Word files for the llm4s RAG pipeline, with Apache PDFBox and POI, and from any other format whose
Apache Tika parser module the application adds. Beta. See the
[document loaders guide](../../docs/guide/document-loaders.md).

`llm4s-rag` already depends on this module. An application on `llm4s-rag-core`, which reads text, HTML, XML and JSON on
its own, adds it:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-rag-documents" % "<version>"
```

There is nothing to configure: the loaders and `RAG.ingestBytes` find it on the classpath
(`DocumentExtractor.default`).
