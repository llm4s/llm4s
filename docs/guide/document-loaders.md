---
layout: page
title: Document Loaders
description: "Load documents into LLM4S RAG from text, files, directories, URLs, a web crawl or S3, combine loaders, and keep an index in step with ingest, sync and refresh."
search_title: "Document loaders for Scala RAG: files, URLs, web crawler, S3"
parent: RAG and Data
nav_order: 303
grand_parent: User Guide
type: guide
module: [llm4s-rag, llm4s-rag-documents, llm4s-rag-s3]
---

# Document Loaders
{: .no_toc }

Get documents from files, web pages and S3 into a RAG pipeline, and keep the index in step with them.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Overview

`llm4s-rag` reads documents through one trait, `DocumentLoader`, in `org.llm4s.rag.loader`. A
loader says where documents come from; `RAG` decides what to do with them: chunk, embed and store
them (`ingest`), update only what changed (`sync`), or rebuild the index (`refresh`).

| Loader | Reads | Package |
|--------|-------|---------|
| `TextLoader` | Strings or `Document`s you already hold | `org.llm4s.rag.loader` |
| `FileLoader` | One file: text, Markdown, HTML, JSON, XML, PDF and DOCX ([other formats](#file-formats)) | `org.llm4s.rag.loader` |
| `DirectoryLoader` | Every matching file under a directory | `org.llm4s.rag.loader` |
| `UrlLoader` | A list of HTTP(S) URLs | `org.llm4s.rag.loader` |
| `WebCrawlerLoader` | Pages reached by following links from seed URLs | `org.llm4s.rag.loader` |
| `S3Loader` | Objects in an S3 bucket (or LocalStack, MinIO) | `org.llm4s.rag.loader.s3` |

The samples in
[`modules/samples/src/main/scala/org/llm4s/samples/rag/`](https://github.com/llm4s/llm4s/tree/main/modules/samples/src/main/scala/org/llm4s/samples/rag)
show each of them running: `DocumentLoaderExample`, `WebCrawlerExample` and `S3LoaderExample`.

---

## The DocumentLoader contract

```scala
import org.llm4s.rag.loader.LoadResult

trait DocumentLoader {
  def load(): Iterator[LoadResult]
  def estimatedCount: Option[Int] = None
  def description: String
  def ++(other: DocumentLoader): DocumentLoader
}
```

`load()` returns an iterator, so a large source is streamed one document at a time, and it yields
one `LoadResult` per document rather than failing as a whole, so one unreadable file does not stop
the rest from loading.

### Document

A loaded document is a `Document`:

| Field | Meaning |
|-------|---------|
| `id` | Stable identifier. `sync` matches documents across runs by it: `FileLoader` uses the absolute path, `UrlLoader` the URL. |
| `content` | The extracted text |
| `metadata` | `Map[String, String]`: `source`, `path`, `url`, `content_type`, ... depending on the loader, plus your own |
| `hints` | Optional `DocumentHints`: a suggested chunking strategy and config, batch size, priority, a skip reason |
| `version` | Optional `DocumentVersion`: SHA-256 `contentHash`, plus a `timestamp` and an HTTP `etag` where the source has them |

`DocumentHints` has presets for common content: `DocumentHints.markdown`, `DocumentHints.prose`,
`DocumentHints.code`, `DocumentHints.rateLimited(batchSize)` and `DocumentHints.skip(reason)`.
`FileLoader` picks one from the file extension (Markdown, code, otherwise prose).

### LoadResult

| Result | Meaning |
|--------|---------|
| `LoadResult.Success(document)` | The document was loaded. |
| `LoadResult.Failure(source, error, recoverable, documentId)` | One document could not be read: a missing file, a failed extraction, an HTTP error. |
| `LoadResult.Skipped(source, reason)` | The loader chose not to load it: blocked by robots.txt, a content type the crawler does not accept, a page with no text. |
| `LoadResult.ListingFailure(source, error)` | The loader could not enumerate its documents, or all of them: a directory that does not exist or cannot be listed, an S3 listing with no credentials or a missing bucket. |
| `LoadResult.Unchanged(source, documentId)` | Only in a sync (`loadChanged`): the document is already indexed at the version the listing gives, so it was not read. `sync` counts it unchanged. |

**Why a failure names its document.** `source` is a path or a URL, not necessarily the `id` the
document is indexed under, so a `Failure` can also carry `documentId`. `sync` uses it to tell
"this document is still there but could not be read this time" from "this document is gone":

- A `Failure` with a `documentId` keeps that document's indexed version - it is not deleted and
  not counted as changed. The next sync that reads it picks up any change. `FileLoader` sets it
  when a file exists but cannot be extracted; `UrlLoader` sets it for every failed URL (the URL is
  the id); the S3 loader sets it when an object's read or extraction fails.
- A `Failure` without a `documentId` could be about any document, so `sync` cannot tell which
  unlisted documents are really gone: it skips its deletion pass for that run and logs a warning.
  Adds and updates still apply.
- A `ListingFailure` is not one failed document among successes: the set of documents is unknown.
  `ingest`, `sync` and `refresh` return its error as a `Left`, `sync` deletes nothing, and
  `refresh` leaves the index as it was.

---

## Loaders

### TextLoader

For content you already have in memory: database rows, API responses, test fixtures.

```scala
import org.llm4s.rag.loader.*

val fromPairs = TextLoader.fromPairs(
  "doc-1" -> "Scala is a programming language that combines OOP and FP.",
  "doc-2" -> "LLM4S is a framework for building LLM-powered applications in Scala."
)

val built = TextLoader
  .builder()
  .add("faq-1", "How do I install it? Add the sbt dependency.", Map("section" -> "faq"))
  .add(Document("faq-2", "Which JDK? 21."))
  .build()
```

`TextLoader("content", "id")`, `TextLoader.fromMap(...)` and `TextLoader.fromContents(...)` (random
ids) are also available. Every document gets a content-hash version, so `sync` works with it too.
Use stable ids if you intend to `sync`: a random id makes every run look like new documents.

### FileLoader

One file, extracted by `TikaDocumentExtractor`, so it reads plain text, Markdown, HTML, JSON, XML, PDF
and Word (`.docx`) documents. Other formats need a Tika parser module: see [File formats](#file-formats).

```scala
import org.llm4s.rag.loader.FileLoader

val readme = FileLoader("./README.md", Map("project" -> "llm4s"))
```

The document's id is the file's absolute, normalised path: `docs/a.md`, `./docs/a.md` and
`docs/../docs/a.md` are one document. A `..` after a symbolic link is resolved through the link, as the read
is: with `docs/link -> archive/sub`, `docs/link/../a.md` is `archive/a.md` and gets that file's id. Windows
collapses `..` before it follows a link, so there the same path reads, and is indexed as, `docs/a.md`. Its version is the content hash plus the file's
last-modified time, and its metadata holds `source` (the file name), `path`, `extension`,
`lastModified` and `size`, merged over yours. A missing path or a directory gives a `Failure` with
no `documentId`; a file that exists but cannot be extracted gives a `Failure` naming it.

### File formats

Every loader extracts a file's text with `TikaDocumentExtractor`, from `llm4s-rag-documents` (part of `llm4s-rag`;
on `llm4s-rag-core` alone the loaders read text, HTML, XML and JSON, and any other format is a failure that names the
module to add). It reads these formats with no
further dependency:

| Format | Read by |
|---|---|
| PDF | Apache PDFBox (a PDF with no text layer, such as a scan, is a failure: it needs OCR) |
| Word `.docx` | Apache POI, tables, headers and footers included |
| HTML | its text, keeping headings, paragraphs, list items, table rows and `<pre>` on their own lines; nested lists are indented, an `<ol>` keeps its numbers and a table its caption |
| Text, Markdown, JSON, XML, CSV | as written, in the charset its byte-order mark or Content-Type names, else UTF-8 |

`llm4s-rag` depends on `tika-core` alone, which detects formats but parses none. A file in any other
format, such as `.doc`, `.rtf`, `.pptx`, `.xlsx`, `.odt` or `.epub`, fails with a `ProcessingError`
whose `operation` is `unsupported-format`; its message names the format and the module to add. The
default extension lists leave these formats out.

To read them, add the Apache Tika parser module for the format to your own build, at the
`tika-core` version `llm4s-rag-documents` resolves, and add the extensions to the loader's `extensions`. Tika
finds a parser module on the classpath, so nothing else changes:

```sbt
// build.sbt: Tika's parser modules are large, so add only the ones you need
libraryDependencies ++= Seq(
  "org.apache.tika" % "tika-parser-microsoft-module"  % "3.3.1", // .doc, .rtf, .ppt(x), .xls(x)
  "org.apache.tika" % "tika-parser-miscoffice-module" % "3.3.1"  // .odt and the other OpenDocument formats, .epub
)
// or "org.apache.tika" % "tika-parsers-standard-package" % "3.3.1" for every format Tika reads
```

`TikaDocumentExtractor.canExtract(mimeType)` and `hasTikaParser(mimeType)` say whether a format is
read with the classpath you have. A document whose text runs past 50 million characters
(`TikaDocumentExtractor.MaxExtractedChars`) fails with `extracted-text-too-long` rather than being
cut short, a PDF's too: its text is checked as each page is written. A PDF page that draws more than
300,000 characters (`TikaDocumentExtractor.MaxPdfGlyphsPerPage`) fails with `pdf-page-too-dense`,
because PDFBox holds an object for every character of a page while reading it, so a few kilobytes of
file that draw a string again and again would take gigabytes of memory. So does a page with over
6 million characters of text, which only `/ActualText` can give so few drawn ones.

Most of a PDF is compressed, by up to about 1,000 to 1, and PDFBox keeps much of what it unpacks in
memory. What a PDF may unpack to therefore depends on the size of its file, and one that passes a
limit fails with `pdf-unpacks-too-large`:

| Limited | At most |
|---|---|
| Each part held in memory at once: the structure of the file, the fonts of one page, what one drawing instruction is given | 32 MiB plus 10 times the size of the file |
| The objects made from each of those parts, as a byte or two can make one of 90 bytes | 1 million plus 2 for each byte of the file |
| All that the pages unpack, counted each time they use it | 256 MiB plus 200 times the size of the file |

An ordinary PDF stays far below these. None of the limits can be raised.

### DirectoryLoader

Every file under a directory whose name ends in one of `extensions`, each loaded with `FileLoader`.

```scala
import org.llm4s.rag.loader.DirectoryLoader

val docs = DirectoryLoader("./docs")
  .withExtensions(Set("md", "pdf"))
  .withRecursive(true)
  .withMaxDepth(3)
  .withMetadata(Map("collection" -> "handbook"))

val markdownOnly = DirectoryLoader.markdown("./docs")
```

| Option | Default |
|--------|---------|
| `extensions` | `DirectoryLoader.defaultExtensions`: `txt`, `md`, `markdown`, `pdf`, `docx`, `json`, `xml`, `html`, `htm`, `rst` |
| `recursive` | `true` |
| `maxDepth` | `10` (`0` is the directory itself only) |
| `metadata` | empty; each document also gets `directory` (the directory's name) |
| `confineToRoot` | `true`: a symbolic link whose real path is outside the directory is skipped (`withConfineToRoot(false)` follows it) |
| `includeHidden` | `false`: a file or directory whose name starts with `.` (`.git`, `.env`, `.venv`) is skipped (`withHidden(true)` reads it) |
| `excludedDirectories` | `DirectoryLoader.defaultExcludedDirectories`: `node_modules`, `target`, `__pycache__`, `bower_components`, at any depth below the root (`withExcludedDirectories`, `withExcludedDirectory`) |
| `relativeIdPrefix` | `None`: ids are absolute paths. `withRelativeIds(prefix)` makes each id `prefix` plus the `/`-separated path below the root |

Extensions are matched ignoring case, with or without a leading dot: `withExtensions(Set("PDF"))` reads
`report.pdf`. A file is read by its exact name, so one ending in whitespace is read too. The root is always read,
whatever its name.

**Ids that survive a move.** An absolute-path id changes when the tree is synced from another checkout or machine,
and a sync then re-indexes every document under its new id and deletes the old ones. For a tree synced from more
than one place, use root-relative ids, with a prefix that keeps two trees in one index apart:

```scala
import org.llm4s.rag.loader.DirectoryLoader

val handbook = DirectoryLoader("./docs").withRelativeIds("handbook/") // handbook/guide/intro.md
```

`DirectoryLoader.markdown`, `.code`, `.text`, `.pdf` and `.docx` preset the extensions. A
directory that does not exist, or a path that is not a directory, is a `ListingFailure`. So is a directory under it
that cannot be listed (permissions, an I/O error), or an entry whose real path cannot be read; it comes after the
documents that were listed, and `sync` returns its error and deletes nothing. An entry that is gone by the time it is
resolved, such as a link to a missing file, is skipped. Only regular files are
read: a FIFO, device or socket is skipped, even when a link points at it. A link to a file or directory inside the
root is followed, and a directory reached twice through links is listed once.

### UrlLoader

Fetches each URL once, checked by its [`UrlPolicy`](#ssrf-protection) and connected to the address the policy
approved.

```scala
import org.llm4s.rag.loader.UrlLoader
import org.llm4s.security.Secret
import scala.concurrent.duration.*

val pages = UrlLoader(
  "https://example.com/guide.md",
  "https://example.com/faq.html"
).withTimeout(10.seconds)
  .withHeaders(Map("Accept-Language" -> "en"))

val privateDocs = UrlLoader.withAuth(Seq("https://docs.example.com/internal.md"), Secret("token"))
```

| Option | Default |
|--------|---------|
| `headers` | none; `User-Agent` is `LLM4S-RAG/1.0` unless you set it (`UrlLoader.withUserAgent`) |
| `timeout` | 30 seconds, for connecting and for reading |
| `metadata` | empty; each document also gets `source`, `url`, `content_type`, and `etag` / `lastModified` when the server sends them |
| `retryCount` | `2` (`withRetries`): a request whose connection or read failed, or that was answered 429, 500, 502, 503 or 504, is tried again up to this many more times, after 250 ms, 500 ms, ... up to 4 s. A refused URL, an unfollowable redirect or any other status is not retried |
| `urlPolicy` | `UrlPolicy.default`: public addresses only; see [SSRF protection](#ssrf-protection) (`withUrlPolicy`) |

The document's id is the URL. Its version is the content hash with the response's `ETag` and
`Last-Modified`, when present. Every load fetches each URL in full, a sync's included: no conditional request is
sent, so `sync` saves re-embedding an unchanged page, not downloading it. Up to 5 redirects are followed, each checked as described in
[SSRF protection](#ssrf-protection); any status other than 200 after redirects is a `Failure`.
`toString` masks credential-named headers such as `Authorization`, so a loader can be logged.

### WebCrawlerLoader

Starts from seed URLs and follows links breadth-first, converting each HTML page to text.

```scala
import org.llm4s.rag.loader.{ CrawlerConfig, WebCrawlerLoader }
import scala.concurrent.duration.*

val crawler = WebCrawlerLoader(
  Seq("https://docs.example.com/"),
  CrawlerConfig()
    .withMaxDepth(2)
    .withMaxPages(200)
    .withFollowPatterns("docs.example.com/**")
    .withExcludePatterns("**/archive/**")
    .withDelay(1.second)
)

val onePage = WebCrawlerLoader.singlePage("https://example.com/about")
```

A follow or exclude pattern without a scheme is matched against a URL's host and path (`docs.example.com/guide`); one
with a scheme (`https://docs.example.com/**`) against the whole URL. `*` matches within one path segment and `**`
across segments, so `docs.example.com/*` covers `docs.example.com/guide` but not `docs.example.com/guide/install`.
A redirect's target is the page: its links resolve against it, it is the document's id, and it must pass the same
domain, pattern and robots.txt checks as a link to it; a seed that redirects to another host moves the crawl there.

`CrawlerConfig` options:

| Option | Default | Meaning |
|--------|---------|---------|
| `maxDepth` | `3` | Link depth from the seeds; `0` fetches only the seeds |
| `maxPages` | `1000` | Pages to fetch in total |
| `followPatterns` / `excludePatterns` | `*` / none | Glob patterns (`*` wildcards) a URL must match / must not match |
| `respectRobotsTxt` | `true` | See [robots.txt](#robotstxt) |
| `delay` | `500.millis` | Pause between requests; a longer robots.txt `Crawl-delay` wins, up to `maxCrawlDelay` |
| `maxCrawlDelay` | `60.seconds` | The longest robots.txt `Crawl-delay` honoured; a longer one is capped |
| `timeout` | `30.seconds` | Connect and read timeout |
| `userAgent` | `LLM4S-Crawler/1.0` | Sent with every request, and used to pick robots.txt rules |
| `maxQueueSize` | `10000` | Cap on queued URLs |
| `includeQueryParams` | `false` | Whether URLs that differ only in their query string are different pages |
| `sameDomainOnly` | `true` | Only follow links to the seeds' domains (and their subdomains) |
| `acceptContentTypes` | `text/html`, `application/xhtml+xml` | Other content types are `Skipped` |
| `urlPolicy` | `UrlPolicy.default` | Checks every seed, link, redirect hop and robots.txt; see [SSRF protection](#ssrf-protection) |

Presets: `CrawlerConfig.default`, `CrawlerConfig.polite` (depth 2, 100 pages, 1 second delay),
`CrawlerConfig.fast` (depth 5, 5000 pages, 100 ms delay) and `CrawlerConfig.singlePage`.
`WebCrawlerLoader.forDocs(url)` uses `polite`. `estimatedCount` is `None`: the size of a crawl is
unknown until it ends. A crawled page that fails is a `Failure` without a `documentId`, because the
pages it links to were never seen, so a `sync` with a crawler skips its deletion pass for that run.

Each page's metadata holds `source`, `url`, `title` and `crawl_depth`. It also holds `description`, `etag` and
`lastModified` when the page has them; `lastModified` is in epoch milliseconds, as from the other loaders, and is
left out when the page's date cannot be read. Pages crawled with 1.1 or earlier hold the HTTP date as text, which
no range filter matches. `sync` leaves a page alone while its content is the same, so load those pages again with
`ingest`, or rebuild the index with `refresh`.

### S3Loader

Objects in a bucket, extracted like files. It is in `llm4s-rag-s3`, which
brings the AWS SDK; `llm4s-rag` already depends on it, and an application on `llm4s-rag-core` adds it.

```scala
import org.llm4s.rag.loader.s3.S3Loader
import org.llm4s.security.Secret

// The AWS default credential chain
val bucketDocs = S3Loader("my-bucket", prefix = "docs/", region = "eu-west-1")

// Explicit keys
val withKeys = S3Loader.withCredentials(
  bucket = "my-bucket",
  accessKeyId = Secret("AKIA..."),
  secretAccessKey = Secret("..."),
  region = "eu-west-1",
  prefix = "docs/"
)

// LocalStack on localhost:4566, credentials test/test
val local = S3Loader.forLocalStack("test-bucket")
```

`credentials` is an `Option[AwsCredentialsProvider]`. When it is not set, the client uses the AWS
SDK's `DefaultCredentialsProvider`: environment variables (`AWS_ACCESS_KEY_ID`,
`AWS_SECRET_ACCESS_KEY`), system properties, the `~/.aws/credentials` file, then an instance or
container role. If none of them yields credentials, or the bucket does not exist, listing fails and
the loader reports a `ListingFailure`, so `sync` deletes nothing.

`region` defaults to `us-east-1`. `extensions` defaults to `S3DocumentSource.defaultExtensions`
(`txt`, `md`, `markdown`, `pdf`, `docx`, `json`, `xml`, `html`, `htm`, `csv`, `rst`). For
another endpoint, such as MinIO, configure the source and wrap it:

```scala
import org.llm4s.rag.loader.SourceBackedLoader
import org.llm4s.rag.loader.s3.S3Loader

val minio = SourceBackedLoader(S3Loader.source("my-bucket", "docs/").withEndpoint("http://minio:9000"))
```

Each document's version is the object's ETag, from the listing. `extensions` are matched ignoring case, and an
empty set reads every object.

**Sync reads only what changed.** `rag.sync(loader)` asks the loader for each object's version before reading it
(`DocumentLoader.loadChanged`): an object listed with the ETag it was indexed at is reported `Unchanged` and never
downloaded, so a nightly sync of 50,000 objects of which three changed reads three. A source without ETags in its
listing that implements `SyncableSource.getVersionInfo` (an S3 `HEAD`) is checked the same way. `ingest` and
`refresh` read every object.

**Close the loader.** The S3 loader holds an `S3Client`, built on first use. Close the loader (or the
`S3DocumentSource`) when you are done with it; `RAG` never closes a loader it is given. `withPrefix`,
`withExtensions` and `withMetadata` copies of a source share its client.

```scala
import org.llm4s.rag.RAG
import org.llm4s.rag.loader.SyncStats
import org.llm4s.rag.loader.s3.S3Loader
import org.llm4s.types.Result
import scala.util.Using

def nightly(rag: RAG): Result[SyncStats] =
  Using.resource(S3Loader("my-bucket", prefix = "docs/"))(loader => rag.sync(loader, "s3://my-bucket/docs/"))
```

---

## Composing loaders

`++` concatenates two loaders; `DocumentLoaders` has the rest.

```scala
import org.llm4s.rag.loader.*

val handbook = DirectoryLoader.markdown("./handbook")
val faq      = TextLoader.fromPairs("faq-1" -> "Ask in #help.")
val all      = handbook ++ faq ++ UrlLoader("https://example.com/changelog.md")

val tagged  = DocumentLoaders.withMetadata(all, Map("tenant" -> "acme"))
val prose   = DocumentLoaders.withHints(tagged, DocumentHints.prose)
val small   = DocumentLoaders.filter(prose)(_.length < 100000)
val first   = DocumentLoaders.take(small, 50)
val trimmed = DocumentLoaders.map(first)(doc => doc.copy(content = doc.content.trim))
```

| Combinator | Does |
|------------|------|
| `combine(loaders)` | Loads from each loader in turn (what `++` uses) |
| `map(loader)(f)` / `filter(loader)(p)` | Transforms / keeps successfully loaded documents; failures pass through |
| `withMetadata(loader, map)` / `withHints(loader, hints)` | Adds metadata / merges hints into every document |
| `take(loader, n)` / `drop(loader, n)` | Limits / skips the first `n` results |
| `successesOnly(loader)` | Drops `Failure`s and `Skipped`s; keeps a `ListingFailure` |
| `fromDocuments(docs)` / `fromIterator(iter)` / `defer(loader)` / `empty` | Builds a loader from documents, a lazy iterator, or a by-name loader |

`successesOnly` also drops what `sync` needs to keep an unreadable document's indexed version, so
`sync` then deletes such a document as if it were gone from the source. Sync the unwrapped loader
to keep it.

---

## Feeding a loader to RAG

A loader can be passed at build time, with `RAG.builder().withDocuments(loader)`, or to a built
`RAG`:

```scala
import org.llm4s.rag.RAG
import org.llm4s.rag.loader.*
import org.llm4s.types.Result

def index(rag: RAG): Result[Unit] =
  for {
    loaded <- rag.ingest(DirectoryLoader("./docs"))
    _ = println(s"${loaded.successful}/${loaded.totalAttempted} loaded, ${loaded.failed} failed")
    _ = if (loaded.hasErrors) println(loaded.formattedErrors)
    synced <- rag.sync(DirectoryLoader("./docs"))
    _ = println(s"+${synced.added} ~${synced.updated} -${synced.deleted} =${synced.unchanged}")
  } yield ()
```

| Method | Returns | Does |
|--------|---------|------|
| `ingest(loader)` | `Result[LoadStats]` | Chunks, embeds and stores every loaded document |
| `sync(loader)` | `Result[SyncStats]` | Adds new documents, re-ingests changed ones, removes ones the source no longer lists, leaves the rest |
| `refresh(loader)` | `Result[SyncStats]` | Clears the index and re-ingests everything (all counted as `added`) |

Each has an `...Async` form (`ingestAsync`, `syncAsync`, `refreshAsync`) returning a
`Future[Result[...]]`.

**`LoadStats`** reports `totalAttempted`, `successful`, `failed`, `skipped` and `errors` (source and
error for each failure), with `successRate`, `hasErrors` and `formattedErrors`. A failed document is
counted, not returned as a `Left`, unless the RAG was configured with `failOnLoadError(true)`.

**`SyncStats`** reports `added`, `updated`, `deleted` and `unchanged`, with `total`, `changed` and
`hasChanges`.

**How `sync` skips unchanged documents.** `sync` keeps a registry of the version each document id
was indexed at. For each loaded document it takes the loader's `version` (or a content hash, if the
loader set none) and compares its `contentHash` with the registry's: an unknown id is added, a
different hash is re-ingested (its chunks replaced), the same hash is left alone. A timestamp or
ETag change with the same content does not count as a change. After the loader is exhausted, ids
in the registry that the loader did not produce are deleted - unless the run had a `Failure`
without a `documentId` (deletion is skipped) or a `ListingFailure` (sync stops and returns the
error). `sync` streams the loader, holding one document at a time; `refresh` holds every loaded
document in memory before clearing the index, so that a listing failure leaves the index untouched.
For a very large source prefer `sync`.

**Keeping the registry across restarts.** The registry is in memory unless the config names another,
so a new `RAG` remembers nothing: its first `sync` re-embeds every document, and a document deleted
while the process was down stays in the index. For an index that outlives the process, give the
pipeline a registry that does too - and keep both the vector store and the keyword index persistent.
A sync skips a document the registry knows as unchanged, so a store that starts empty (`withPgVector`
alone keeps its keyword index in memory) is never refilled for it:

```scala
import javax.sql.DataSource
import org.llm4s.rag.{ RAG, RAGConfig }
import org.llm4s.rag.loader.{ PgDocumentRegistry, SQLiteDocumentRegistry }
import org.llm4s.security.Secret
import org.llm4s.types.Result

// Over the pool the application already has (doobie's HikariTransactor.kernel, a Play or Slick pool, ...);
// the registry's table is llm4s_document_registry
def pgConfig(dataSource: DataSource, jdbcUrl: String, user: String, password: Secret): Result[RAGConfig] =
  PgDocumentRegistry.fromDataSource(dataSource).map { registry =>
    RAG.builder()
      .withPgHybrid(jdbcUrl, user, password, "vectors", "documents") // vectors and keywords both in Postgres
      .withDocumentRegistry(registry)
  }

// A single process: the registry in a SQLite file beside the SQLite stores
def sqliteConfig: Result[RAGConfig] =
  SQLiteDocumentRegistry("./rag-registry.db").map(RAG.builder().withSQLite("./rag.db").withDocumentRegistry(_))
```

**Several loaders in one `RAG`.** `sync(loader)` treats the loader as the whole source, so syncing a
second loader would delete the first one's documents. Give each loader a stable `sourceId`:
`rag.sync(s3Loader, "s3://bucket/docs")`, `rag.sync(wikiLoader, "wiki")`. A sync then deletes only the
documents its own source registered. `refresh` still clears every source.

---

## Safety

### SSRF protection

`UrlLoader` and `WebCrawlerLoader` ask a `UrlPolicy` before every request they make: each URL or seed, each crawled
link, every redirect hop and the crawler's `robots.txt`. The policy returns the addresses the host may be reached at,
and the loader connects to one of those addresses itself, sending the original `Host` header and, for `https`, the
original host name for SNI and the certificate check. The host is not resolved again at connect time, so a name
whose DNS answer changes after the check (DNS rebinding) cannot reach an address the policy refused. Redirects are
followed by the loader, at most five, each checked again: a refused hop fails with "Redirect blocked by SSRF
protection".

`UrlPolicy.default` is the check of `NetworkSecurity.validateUrl` (in `org.llm4s.security`): only `http` and
`https`, and a host that resolves to a non-public address is refused: loopback (`localhost`, `127.0.0.0/8`, `::1`),
private networks (`10/8`, `172.16/12`, `192.168/16`, `fc00::/7`), link-local addresses including the cloud metadata
endpoint `169.254.169.254`, and the other special-purpose ranges. Its setters build other rules:

```scala
import org.llm4s.rag.loader.{ CrawlerConfig, UrlLoader, UrlPolicy, WebCrawlerLoader }

// Only these hosts and their subdomains, on every page and redirect
val docsOnly = UrlPolicy.default.withAllowedHosts(Set("docs.example.com"))

// An intranet crawl: private addresses allowed, a few hosts still refused
val intranet = UrlPolicy.default
  .withAllowPrivateNetworks(true)
  .withBlockedHosts(Set("vault.corp.example"))

val loader  = UrlLoader("https://docs.example.com/guide").withUrlPolicy(docsOnly)
val crawler = WebCrawlerLoader("http://wiki.corp.example/").withUrlPolicy(intranet)
```

| Setter | Effect |
|--------|--------|
| `withAllowedHosts(hosts)` | Only these hosts and their subdomains; empty (the default) allows any public host |
| `withBlockedHosts(hosts)` | Refuse these hosts and their subdomains as well |
| `withAllowPrivateNetworks(true)` | Allow loopback, private and other non-public addresses. The cloud metadata endpoint (`169.254.169.254`, `fd00:ec2::254`, `metadata.google.internal`, `metadata.internal`) stays refused. |
| `withAllowedSchemes(schemes)` | Narrow the schemes, for example to `https` only |
| `withResolver(f)` | Resolve host names with `f` instead of `InetAddress.getAllByName` |

Any other rule is a `UrlPolicy` of your own: one method, `resolve(url: URI): Either[NetworkError, Seq[InetAddress]]`,
returning the addresses the loader may connect to.

The loaders speak HTTP/1.1 over their own socket, so they use no proxy (`http.proxyHost` is ignored) and read each
body as UTF-8. Request headers are sent on every redirect hop, including one to another host the policy allows.

### robots.txt

With `respectRobotsTxt = true` (the default), `WebCrawlerLoader` follows [RFC 9309](https://www.rfc-editor.org/rfc/rfc9309).
It fetches `/robots.txt` once per scheme, host and port, caches the parsed rules for an hour, and uses the groups for
its `userAgent`: every group naming the longest matching `User-agent`, merged, else the `*` groups. Blank and comment
lines never end a group; a `User-agent` line after a rule starts the next one. A disallowed page is `Skipped` with
"Blocked by robots.txt" and its links are not followed. Rules are matched against the URL's path and query
(`Disallow: /*?` blocks every URL with a query), with percent-encodings compared alike. The longest matching
`Allow`/`Disallow` rule wins, and `Allow` wins a tie; `*` and `$` patterns are supported. The robots.txt request and
its redirects are checked by the crawler's `UrlPolicy` like a page: a refused one is never requested. A robots.txt
that answers 4xx allows everything. One that answers 5xx, or cannot be fetched, allows nothing: each page is a
`Failure` without a `documentId`, so `sync` deletes nothing, and robots.txt is asked again for the next page. A
`Crawl-delay` longer than `CrawlerConfig.delay` replaces it, up to `maxCrawlDelay` (60 seconds by default).

`UrlLoader` does not read robots.txt: it fetches exactly the URLs you give it.

---

## See also

- [Writing a Connector](writing-a-connector) - list changes from a saved cursor and read documents by id, for large or permissioned sources
- [Vector Store](vector-store) - the stores and search behind `RAG`
- [Embeddings](embeddings) - choosing the embedding provider `RAG` uses
- [Permission-Based RAG](permission-based-rag) - ingesting with access control
- [Web crawler design note](https://github.com/llm4s/llm4s/blob/main/docs/design/web-crawler-loader.md) - how the crawler was designed
