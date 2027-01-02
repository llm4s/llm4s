import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest

import sbt._

/**
 * Turns the Scala code blocks of the documentation into test sources, so that `sbt samples/Test/compile` (and so every
 * `sbt test`) fails when a documented snippet no longer compiles against the code (issue #1477).
 *
 * Each fenced `scala` block of an in-scope page becomes an object in package `org.llm4s.docsnippets`, whose body is the
 * block as written, in a method of a class that extends `org.llm4s.samples.docs.SnippetEnv` (a few stand-in values such
 * as `client`, for the fragments that assume one). The generated file is padded so that its line numbers are the page's
 * line numbers: a compiler error at `Snippet_first_example_L49.scala:63` is `first-example.md` line 63.
 *
 * Two kinds of block are listed in `modules/samples/src/test/docs-snippets/skip.txt`, as `page | block hash | action |
 * detail`, because they cannot compile as written. `skip | reason` leaves the block out (an sbt build definition, a
 * few lines of a for-comprehension shown on their own). `with | preamble` compiles it after those statements, for a
 * fragment that relies on an import shown in a block before it, or on a value an earlier block defines, declared as a
 * typed stand-in that is never evaluated (`val store: InMemoryTraceStore = ???`); separate statements with `;`. The
 * hash is of the block's text with whitespace collapsed, so editing a listed block makes its entry stale and the build
 * fails until someone decides again.
 *
 * Everything here fails loudly: an unreadable page, a page with no Scala blocks, a skip entry that matches nothing or
 * has no reason, and a malformed manifest line are build errors, never a silent no-op.
 */
object DocSnippets {

  /** The pages whose snippets are compiled. Paths are relative to `docs/`. */
  val pages: Seq[String] = Seq(
    "ai-assistants.md",
    "getting-started/configuration-in-code.md",
    "getting-started/configuration.md",
    "getting-started/configure-a-provider.md",
    "getting-started/first-example.md",
    "getting-started/installation.md",
    "getting-started/local-jlama.md",
    "getting-started/ollama-quickstart.md",
    "getting-started/repl.md",
    "guide/agents/a2a.md",
    "guide/agents/agent-tools.md",
    "guide/agents/checkpoint-encryption.md",
    "guide/agents/checkpoint-history.md",
    "guide/agents/checkpointer-claims.md",
    "guide/agents/coding-agent.md",
    "guide/agents/context-and-history.md",
    "guide/agents/contract-suites.md",
    "guide/agents/delegation.md",
    "guide/agents/durable-checkpointers.md",
    "guide/agents/graphs.md",
    "guide/agents/guardrails.md",
    "guide/agents/handoffs.md",
    "guide/agents/harness.md",
    "guide/agents/human-review.md",
    "guide/agents/index.md",
    "guide/agents/memory.md",
    "guide/agents/middleware.md",
    "guide/agents/multiple-machines.md",
    "guide/agents/postgres-checkpointer.md",
    "guide/agents/runs-and-results.md",
    "guide/agents/sqlite-checkpointer.md",
    "guide/agents/streaming.md",
    "guide/agents/writing-a-checkpointer.md",
    "guide/basic-usage.md",
    "guide/builtin-tools.md",
    "guide/caching.md",
    "guide/cats-effect.md",
    "guide/concepts.md",
    "guide/context-management.md",
    "guide/context-window-pruning.md",
    "guide/cost-controls.md",
    "guide/custom-tools.md",
    "guide/data-protection.md",
    "guide/direct-style.md",
    "guide/document-chunking.md",
    "guide/document-loaders.md",
    "guide/embeddings.md",
    "guide/error-handling.md",
    "guide/evaluation.md",
    "guide/for-python-developers.md",
    "guide/http-transport.md",
    "guide/hybrid-search.md",
    "guide/image-generation.md",
    "guide/image-processing.md",
    "guide/jev.md",
    "guide/kafka.md",
    "guide/knowledge-graph.md",
    "guide/mcp.md",
    "guide/media-types.md",
    "guide/modular-rag-example.md",
    "guide/multimodal.md",
    "guide/observability/agents.md",
    "guide/observability/enhanced-tracing-use-cases.md",
    "guide/observability/health-and-cost.md",
    "guide/observability/metrics.md",
    "guide/observability/provider-exchange-logging.md",
    "guide/observability/trace-collection.md",
    "guide/observability/tracing.md",
    "guide/patterns/error-recovery.md",
    "guide/patterns/multi-agent-orchestration.md",
    "guide/patterns/rag-enterprise.md",
    "guide/patterns/scaling-strategies.md",
    "guide/permission-based-rag.md",
    "guide/production-deployment.md",
    "guide/prompts.md",
    "guide/providers.md",
    "guide/rag-evaluation.md",
    "guide/rag-query-transformers.md",
    "guide/reference-architecture.md",
    "guide/reliability.md",
    "guide/replacing-a-python-sidecar.md",
    "guide/reranking.md",
    "guide/secrets.md",
    "guide/speech.md",
    "guide/stt-domain-model.md",
    "guide/caliban-tools.md",
    "guide/tapir-tools.md",
    "guide/vector-store-chroma.md",
    "guide/vector-store-elasticsearch.md",
    "guide/vector-store-opensearch.md",
    "guide/vector-store-pgvector.md",
    "guide/vector-store-practices.md",
    "guide/vector-store-qdrant.md",
    "guide/vector-store-rag.md",
    "guide/vector-store-redis.md",
    "guide/vector-store.md",
    "guide/writing-a-connector.md",
    "guide/zio-http-routes.md",
    "guide/zio.md",
    "index.md",
    "reference/doctor.md",
    "reference/model-metadata.md",
    "reference/providers/anthropic.md",
    "reference/providers/azure.md",
    "reference/providers/citations.md",
    "reference/providers/cohere.md",
    "reference/providers/deepseek.md",
    "reference/providers/gemini.md",
    "reference/providers/mistral.md",
    "reference/providers/ollama.md",
    "reference/providers/openai.md",
    "reference/providers/openai-compatible.md",
    "reference/providers/perplexity.md",
    "reference/providers/thinking-history.md",
    "reference/providers/watsonx.md",
    "reference/providers/xai.md",
    "scala-ai/agents.md",
    "scala-ai/llm-framework.md",
    "scala-ai/providers.md",
    "scala-ai/rag.md",
    "tutorials/support-assistant/part-1-first-call.md",
    "tutorials/support-assistant/part-2-typed-answers.md",
    "tutorials/support-assistant/part-3-tools.md",
    "tutorials/support-assistant/part-4-help-centre.md",
    "tutorials/support-assistant/part-5-safety-memory.md",
    "tutorials/support-assistant/part-6-testing.md",
    "tutorials/support-assistant/part-7-serving.md"
  )

  val packageName = "org.llm4s.docsnippets"

  final case class Block(page: String, firstLine: Int, text: String) {

    /** First 10 hex digits of the SHA-1 of the block with all whitespace runs collapsed. */
    def hash: String = {
      val normalised = text.replaceAll("\\s+", " ").trim
      val digest     = MessageDigest.getInstance("SHA-1").digest(normalised.getBytes(StandardCharsets.UTF_8))
      digest.map(b => f"${b & 0xff}%02x").mkString.take(10)
    }

    def objectName: String = {
      val stem = page.stripSuffix(".md").replaceAll("[^A-Za-z0-9]+", "_")
      s"Snippet_${stem}_L$firstLine"
    }
  }

  final case class Entry(page: String, hash: String, action: String, detail: String)

  val Actions: Set[String] = Set("skip", "with")

  // An opening fence: three backticks, then an optional info string whose first word is the language.
  private val Opening = "^```(\\S*).*$".r
  private val Closing = "^```\\s*$"

  /** The fenced `scala` blocks of a page, with the 1-based line of each block's first code line. */
  def extract(page: String, content: String): Seq[Block] = {
    val lines = content.split("\r?\n", -1).toVector
    val out   = Vector.newBuilder[Block]
    var i     = 0
    while (i < lines.length)
      lines(i) match {
        case Opening(lang) =>
          val start = i + 1
          var end   = start
          while (end < lines.length && !lines(end).matches(Closing)) end += 1
          if (end >= lines.length)
            throw new MessageOnlyException(s"$page: the code fence opened at line ${i + 1} is never closed")
          if (lang == "scala") out += Block(page, start + 1, lines.slice(start, end).mkString("\n"))
          i = end + 1
        case _ => i += 1
      }
    out.result()
  }

  /** Lines of the form `page | hash | action | detail`; blank lines and `#` comments are ignored. */
  def parseManifest(lines: Seq[String], source: String): Seq[Entry] =
    lines.zipWithIndex.flatMap { case (raw, idx) =>
      val line = raw.trim
      if (line.isEmpty || line.startsWith("#")) None
      else {
        val parts = line.split("\\|", 4).map(_.trim)
        if (parts.length != 4 || parts.exists(_.isEmpty))
          throw new MessageOnlyException(
            s"$source:${idx + 1}: expected `page | block hash | action | detail` with all four parts, got: $line"
          )
        if (!Actions.contains(parts(2)))
          throw new MessageOnlyException(
            s"$source:${idx + 1}: the action must be one of ${Actions.toSeq.sorted.mkString(", ")}, got: ${parts(2)}"
          )
        Some(Entry(parts(0), parts(1), parts(2), parts(3)))
      }
    }

  /** The source of one block: header on line 1, padding, the block verbatim from its page line. */
  def render(block: Block, imports: Seq[String] = Nil): String = {
    val preamble = imports.map(i => s" $i;").mkString
    val header = s"package $packageName; object ${block.objectName} extends org.llm4s.samples.docs.SnippetEnv " +
      s"{ def snippet(): Unit = {$preamble"
    val padding = "\n" * (block.firstLine - 1)
    s"$header$padding${block.text}\n}}\n"
  }

  /** Reads every in-scope page, checks the manifest, writes one file per compiled block and returns the files. */
  def generate(docsDir: File, manifest: File, outDir: File, log: Logger): Seq[File] = {
    val entries = readManifest(manifest)
    val all     = pages.map(page => page -> read(docsDir, page))

    entries.groupBy(s => (s.page, s.hash)).foreach { case ((page, hash), dup) =>
      if (dup.length > 1)
        throw new MessageOnlyException(s"${manifest.getName}: $page $hash is listed ${dup.length} times")
    }
    entries.foreach { s =>
      if (!pages.contains(s.page))
        throw new MessageOnlyException(s"${manifest.getName}: ${s.page} is not one of the pages in DocSnippets.pages")
    }

    IO.delete(outDir)
    IO.createDirectory(outDir)

    val compiled = Seq.newBuilder[File]
    all.foreach { case (page, content) =>
      val blocks = extract(page, content)
      if (blocks.isEmpty)
        throw new MessageOnlyException(
          s"docs/$page has no ```scala blocks: either it changed beyond recognition or the extractor is broken"
        )
      val pageEntries = entries.filter(_.page == page)
      val hashes      = blocks.map(_.hash).toSet
      pageEntries.filterNot(s => hashes.contains(s.hash)).foreach { s =>
        throw new MessageOnlyException(
          s"${manifest.getName}: the ${s.action} entry ${s.hash} of $page no longer matches a block (the block was edited " +
            "or removed). Run `sbt samples/docSnippetsReport` for the current hashes, then compile the block or list it again."
        )
      }
      val byHash  = pageEntries.map(e => e.hash -> e).toMap
      val skipped = pageEntries.filter(_.action == "skip").map(_.hash).toSet
      blocks.filterNot(b => skipped.contains(b.hash)).foreach { b =>
        val imports = byHash
          .get(b.hash)
          .filter(_.action == "with")
          .toSeq
          .flatMap(_.detail.split(";").map(_.trim).filter(_.nonEmpty))
        val file = outDir / s"${b.objectName}.scala"
        IO.write(file, render(b, imports), StandardCharsets.UTF_8)
        compiled += file
      }
      log.debug(s"docs/$page: ${blocks.length} Scala blocks, ${skipped.size} skipped")
    }
    compiled.result()
  }

  /** A table of every block: page, line, hash, status and its first line. Run as `sbt docSnippetsReport`. */
  def report(docsDir: File, manifest: File): String = {
    val entries = readManifest(manifest).map(e => (e.page, e.hash) -> e).toMap
    val rows = pages.flatMap { page =>
      extract(page, read(docsDir, page)).map { b =>
        val status = entries.get((page, b.hash)).map(e => s"${e.action}: ${e.detail}").getOrElse("compiled")
        val first  = b.text.split("\n", -1).headOption.getOrElse("").trim
        f"${page.stripPrefix("getting-started/")}%-26s L${b.firstLine}%-5d ${b.hash}%-11s $status%-48s $first"
      }
    }
    rows.mkString("\n")
  }

  private def read(docsDir: File, page: String): String = {
    val file = docsDir / page
    if (!file.isFile) throw new MessageOnlyException(s"docs page not found: $file")
    new String(Files.readAllBytes(file.toPath), StandardCharsets.UTF_8)
  }

  private def readManifest(manifest: File): Seq[Entry] = {
    if (!manifest.isFile) throw new MessageOnlyException(s"documentation snippet manifest not found: $manifest")
    parseManifest(IO.readLines(manifest, StandardCharsets.UTF_8), manifest.getName)
  }
}
