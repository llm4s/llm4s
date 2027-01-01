import sbt._
import sbt.Keys._

import java.util.Locale

/**
 * `docs/_data/samples.yml`: every runnable sample of `modules/samples`, with its category, a one-line description, the
 * llm4s modules it uses, what it needs to run and its `sbt "samples/runMain ..."` command (#3778).
 * `docs/examples/index.md` renders it, through `docs/_includes/samples-catalogue.md`.
 *
 * Read from the sources and the loaded build, never typed by hand:
 *  - a sample is a top-level Scala `object` that extends `App`, `IOApp`, `IOApp.Simple` or `ZIOAppDefault`, defines a
 *    `def main(` or extends a samples class that defines one (`RecipeApp`), or a Java class with a
 *    `public static void main`, under `modules/samples/src/main/{scala,java}/org/llm4s/samples/`;
 *  - its category is its package folder under `org/llm4s/samples/` (the first one: `chat/tui` is `chat`);
 *  - its description is the first sentence of the Scaladoc (or Javadoc) directly above it: a sample without one fails
 *    the generator, so the description is written once, in the source;
 *  - its modules are the published llm4s modules its imports resolve to, by the packages and top-level types each
 *    module's main sources declare, through the sample's own file and the files of its package it uses; a module
 *    another listed module already depends on is left out, so the list is what to add to a build;
 *  - what it needs is `provider` when its file loads the configured provider (`Llm4sConfig.defaultProvider()` or
 *    `Llm4sConfig.provider(...)`), else `none`, unless its Scaladoc says otherwise with a `@needs <kind> <detail>`
 *    line, `<kind>` one of [[NeedsKinds]].
 *
 * Only what the sources cannot say is written here: each category's title, order and anchor ([[Categories]]), the
 * anchors other pages already link a sample by ([[Anchors]]), and the mains that are not samples ([[NotSamples]]). A
 * package folder with no category, an anchor for a sample that does not exist and two samples with one anchor all
 * fail the generator.
 *
 * `sbt generateSamplesCatalogue` writes the file. `dumpBuildModel` embeds the same text in the build model, and
 * `scripts/check-samples-catalogue.sh --model FILE` (Quick Checks, and `scripts/check-docs.sh --model FILE`) fails
 * when the committed file differs from it.
 */
object SamplesCatalogue {

  val OutputFile = "docs/_data/samples.yml"

  /** What a sample needs to run, besides sbt. */
  val NeedsKinds: Seq[String] = Seq("none", "provider", "api-key", "local-model", "service")

  /** A category: its title, the anchor the page gives its heading, and older anchors that must still lead to it. */
  final case class Category(folder: String, title: String, anchor: String, aliases: Seq[String] = Nil)

  /** The categories, in the order the page lists them. `""` is the samples' root package. */
  val Categories: Seq[Category] = Seq(
    Category("playground", "Playground", "playground"),
    Category("basic", "Basic calls, providers and tracing", "basic-examples"),
    Category("cookbook", "Cookbook recipes", "cookbook-recipes"),
    Category("tutorial", "Tutorial: a support assistant", "tutorial-samples"),
    Category("agent", "Agents", "agent-examples"),
    Category("graph", "Graphs", "graph-examples"),
    Category("toolapi", "Tools", "tool-examples"),
    Category("guardrails", "Guardrails", "guardrails-examples"),
    Category("handoff", "Handoffs", "handoff-examples"),
    Category("memory", "Memory", "memory-examples"),
    Category("streaming", "Streaming", "streaming-examples", Seq("agent-event-streams")),
    Category("reasoning", "Reasoning", "reasoning-examples"),
    Category("context", "Context management", "context-management"),
    Category("embeddingsupport", "Embeddings", "embeddings"),
    Category("rag", "RAG", "rag-examples"),
    Category("knowledge", "Knowledge graphs", "knowledge-graph-examples"),
    Category("mcp", "MCP", "mcp-examples"),
    Category("harness", "Agent harness: research and coding", "harness-examples"),
    Category("durable", "Durable runs", "durable-examples"),
    Category("eval", "Evaluation", "eval-examples"),
    Category("testkit", "Testing", "testkit-examples"),
    Category("model", "Model metadata", "model-examples"),
    Category("metrics", "Metrics and cost", "metrics-examples"),
    Category("reliability", "Reliability", "reliability-examples", Seq("reliability-and-caching")),
    Category("cache", "Caching", "cache-examples"),
    Category("prompt", "Typed prompts", "prompt-examples"),
    Category("capability", "Capability-typed clients", "capability-examples"),
    Category("json", "JSON libraries", "json-examples"),
    Category("direct", "Direct style (Ox)", "direct-style-examples"),
    Category("catseffect", "cats-effect", "cats-effect-examples", Seq("effect-systems")),
    Category("zio", "ZIO", "zio-examples"),
    Category("pekko", "Pekko Streams", "pekko-examples"),
    Category("kafka", "Kafka", "kafka-examples"),
    Category("tapir", "Tapir", "tapir-examples"),
    Category("caliban", "Caliban", "caliban-examples"),
    Category("springai", "Spring AI", "spring-ai-examples"),
    Category("java", "Java", "java-examples"),
    Category("sidecar", "Replacing a Python sidecar", "sidecar-examples"),
    Category("assistant", "Interactive assistant", "assistant-examples", Seq("interactive-assistant")),
    Category("actions", "Actions", "actions"),
    Category("", "Speech", "speech"),
    Category("speech", "Audio", "audio-examples"),
    Category("imagegeneration", "Image generation", "image-generation-examples"),
    Category("imageprocessing", "Image processing", "image-processing-examples"),
    Category("jev", "Jev", "jev-examples"),
    Category("chat", "Terminal chat", "chat-examples"),
    Category("dashboard", "Dashboards", "dashboard-examples")
  )

  /**
   * The anchors other pages link a sample by, from before the page was generated. A sample not listed here is anchored
   * by its name in lower case, the id the old page's heading had.
   */
  val Anchors: Map[String, String] = Map(
    "CliPlaygroundDemo"                        -> "cli-playground-demo",
    "BasicLLMCallingExample"                   -> "basic-llm-calling",
    "StreamingExample"                         -> "streaming",
    "OfflineAgentTracingExample"               -> "offline-agent-tracing",
    "OllamaExample"                            -> "ollama",
    "StructuredOutputExample"                  -> "structured-output",
    "RetryCompletionExample"                   -> "retry-completion",
    "DefaultNamedProviderExample"              -> "default-named-provider",
    "Llm4sConfigProviderExample"               -> "llm4s-config-provider",
    "ProviderKeyValidationMain"                -> "provider-key-validation",
    "ParallelNamedProvidersExample"            -> "parallel-named-providers",
    "SerialNamedProvidersExample"              -> "serial-named-providers",
    "NamedProviderModelListingExample"         -> "named-provider-model-listing",
    "ParallelNamedProviderModelListingExample" -> "parallel-model-listing",
    "SerialNamedProviderModelListingExample"   -> "serial-model-listing",
    "GeminiTestExample"                        -> "gemini-test",
    "DeepSeekTestExample"                      -> "deepseek-test",
    "VertexAIExample"                          -> "vertex-ai",
    "SingleStepAgentExample"                   -> "single-step",
    "MultiStepAgentExample"                    -> "multi-step",
    "OfflineGraphRuntimeExample"               -> "offline-graph-runtime",
    "MultiTurnConversationExample"             -> "multi-turn",
    "LongConversationExample"                  -> "long-conversation",
    "OfflineContextWindowExample"              -> "offline-context-window",
    "ConversationPersistenceExample"           -> "persistence",
    "OfflineSubagentExample"                   -> "offline-subagent",
    "ConversationPersistenceOfflineExample"    -> "offline-persistence",
    "DeepResearchExample"                      -> "deep-research",
    "CodingWorkspaceExample"                   -> "coding-workspace",
    "ParallelDeepResearchExample"              -> "parallel-deep-research",
    "AdaptiveWindowingExample"                 -> "adaptive-windowing",
    "ResearcherAgentExample"                   -> "researcher-agent",
    "SqliteRestartRecoveryExample"             -> "sqlite-restart-recovery",
    "OfflineRecoverExample"                    -> "offline-recover",
    "OfflineRunQueueExample"                   -> "offline-run-queue",
    "BreakpointOfflineExample"                 -> "offline-breakpoints",
    "WeatherToolExample"                       -> "weather",
    "MultiToolExample"                         -> "multi-tool",
    "TypedCalculatorExample"                   -> "typed-calculator",
    "BasicInputValidationExample"              -> "basic",
    "CustomGuardrailExample"                   -> "custom",
    "CompositeGuardrailExample"                -> "composite",
    "PromptInjectionExample"                   -> "prompt-injection",
    "OfflineLLMJudgeGuardrailExample"          -> "offline-llm-judge-guardrail",
    "OfflineToolGuardrailExample"              -> "offline-tool-guardrail",
    "SecretLeakGuardrailExample"               -> "secret-leak-guardrail",
    "GuardrailReviewExample"                   -> "guardrail-review",
    "TenantMemoryExample"                      -> "tenant-memory-example",
    "DocumentQAExample"                        -> "documentqaexample-rag",
    "MemoryConsolidationExample"               -> "memory-consolidation",
    "ContextPipelineExample"                   -> "context-pipeline",
    "OfflineContextPipelineExample"            -> "offline-context-pipeline",
    "DeterministicCompressionExample"          -> "deterministic-compression",
    "HistoryDigestExample"                     -> "history-digest",
    "LlmDigestSqueezeExample"                  -> "llm-digest-squeeze",
    "ToolExternalizationExample"               -> "tool-externalization",
    "TokenWindowExample"                       -> "token-window",
    "EmbeddingExample"                         -> "embedding-example",
    "OfflineEmbeddingExample"                  -> "offline-embedding-example",
    "OfflineRAGASExample"                      -> "offline-ragas",
    "HybridSearchExample"                      -> "hybrid-search",
    "S3LoaderExample"                          -> "s3-loader",
    "DocumentExtractionInspector"              -> "document-extraction-inspector",
    "OfflineMCPRoundTripExample"               -> "offline-mcp-round-trip",
    "MCPToolExample"                           -> "mcp-tool",
    "OfflineEventStreamExample"                -> "offline-event-stream",
    "CatsEffectAgentExample"                   -> "cats-effect-agent",
    "ZIOAgentExample"                          -> "zio-agent",
    "AgentStreamPekkoExample"                  -> "pekko-agent-stream",
    "ReliableClientExample"                    -> "reliable-client",
    "ErrorRecoveryExample"                     -> "error-recovery",
    "SemanticCachingSample"                    -> "semantic-caching",
    "EmbeddingCacheExample"                    -> "embedding-cache",
    "OfflineEvalExample"                       -> "offline-eval",
    "CassetteReplayExample"                    -> "cassette-replay",
    "TranslationExample"                       -> "translation",
    "PrometheusMetricsExample"                 -> "prometheus-metrics",
    "ImageGenerationExample"                   -> "image-generation",
    "LocalImageProcessingExample"              -> "local-image-processing",
    "JevTicketTriageExample"                   -> "jev-ticket-triage",
    "ChatTuiMain"                              -> "chat-tui",
    "JavaOfflineExample"                       -> "java-offline-example",
    "JavaAiServiceExample"                     -> "java-ai-service-example"
  )

  /** Mains under `org.llm4s.samples` that are tools, not samples, with the reason. */
  val NotSamples: Map[String, String] = Map(
    "CapabilityMatrixMain" -> "writes docs/_data/capabilities.yml for `sbt generateCompatibilityMatrix`"
  )

  /** One sample, as the page lists it. */
  final case class Sample(
    name: String,
    mainClass: String,
    category: String,
    source: String,
    description: String,
    needs: String,
    needsDetail: String,
    modules: Seq[String],
    anchor: String,
    run: String
  )

  // ---- Reading sources

  private val TopLevelType =
    """(?m)^(?:@[\w.]+(?:\([^)\n]*\))?\s+)*(?:(?:final|sealed|abstract|case|open|private(?:\[\w+\])?|implicit|inline|transparent|public|static)\s+)*(object|class|trait|enum|interface|@interface|record|opaque\s+type|type|def|val|given)\s+([A-Za-z_][\w]*)""".r

  /** The package a Scala or Java file declares, chained clauses joined (`package org.llm4s` then `package agent`). */
  def packageOf(text: String): String =
    """(?m)^package\s+([\w.]+)\s*;?\s*$""".r.findAllMatchIn(text).map(_.group(1)).mkString(".")

  /** The names a file declares at its top level: types, and in Scala the top-level defs, vals and givens too. */
  def topLevelNames(text: String): Seq[String] =
    TopLevelType.findAllMatchIn(text).map(_.group(2)).toSeq.distinct

  /** One import: the path before the selectors, and the selectors (`_` for a wildcard). */
  final case class Import(path: String, selectors: Seq[String])

  def importsOf(text: String): Seq[Import] = {
    val ImportLine = """(?m)^\s*import\s+(?:static\s+)?([\w.]+\.\{[^}]*\}|[^;\n]+)""".r
    ImportLine.findAllMatchIn(text).toSeq.flatMap { m =>
      // A Scala import may list several clauses: `import a.B, c.D`.
      splitTopLevelCommas(m.group(1).trim).map { clause =>
        val c      = clause.trim
        val braces = """(?s)^([\w.]+)\.\{(.*)\}$""".r
        c match {
          case braces(path, sels) =>
            Import(
              path,
              sels
                .split(",")
                .toSeq
                .map(_.replaceAll("\\s+", " ").trim)
                .filter(_.nonEmpty)
                .map(s => s.split("=>|\\bas\\b").head.trim)
            )
          case _ =>
            val i = c.lastIndexOf('.')
            if (i < 0) Import(c, Nil)
            else {
              val last = c.substring(i + 1).trim
              Import(
                c.substring(0, i),
                Seq(if (last == "*" || last == "_" || last == "given") "_" else last.split("\\s").head)
              )
            }
        }
      }
    }
  }

  private def splitTopLevelCommas(s: String): Seq[String] = {
    val out   = Seq.newBuilder[String]
    var depth = 0
    val cur   = new StringBuilder
    s.foreach {
      case '{'               => depth += 1; cur += '{'
      case '}'               => depth -= 1; cur += '}'
      case ',' if depth == 0 => out += cur.toString; cur.clear()
      case ch                => cur += ch
    }
    out += cur.toString
    out.result().filter(_.trim.nonEmpty)
  }

  /** The doc comment that ends directly above `decl` (only annotations and blank lines between), as raw text. */
  def docAbove(text: String, declStart: Int): Option[String] = {
    val before  = text.substring(0, declStart)
    val trimmed = before.replaceAll("""(?s)(\s*@[\w.]+(\([^)]*\))?)*\s*$""", "")
    if (!trimmed.endsWith("*/")) None
    else {
      val open = trimmed.lastIndexOf("/**")
      if (open < 0) None else Some(trimmed.substring(open + 3, trimmed.length - 2))
    }
  }

  /** The lines of a doc comment without their leading `*`. */
  def docLines(doc: String): Seq[String] =
    doc.split("\r?\n", -1).toSeq.map(_.replaceFirst("""^\s*\*\s?""", "").replaceAll("""\s+$""", ""))

  /** Scaladoc and Javadoc markup in a description, as Markdown. */
  def markdown(s: String): String =
    s.replaceAll("""\[\[([^\]\s]+)\s+([^\]]+)\]\]""", "$2")
      .replaceAll("""\[\[(?:[\w.]+\.)?([^\].]+)\]\]""", "`$1`")
      .replaceAll("""\{@(?:code|link|linkplain)\s+(?:[\w.]+[.#])?([^}]+)\}""", "`$1`")
      .replaceAll("'''", "**")
      .replaceAll("''", "*")
      .replaceAll("""</?(?:p|b|i|em|strong|code|br)\s*/?>""", "")
      .replaceAll("""\s+""", " ")
      .trim

  /**
   * The first sentence of a doc comment's first paragraph. A first paragraph that is only a title (one line of at
   * most six words with no closing punctuation, "Modular RAG Example") is skipped for the next one; a paragraph ends
   * at a blank line, a list, a tag, a `==` heading or a `<p>`, and a sentence that ends with `:` before a list ends
   * with `.` instead.
   */
  def description(doc: String): String = {
    def ends(l: String): Boolean = {
      val t = l.trim
      t.isEmpty || t.startsWith("@") || t.startsWith("==") || t.startsWith("<p>") || t.startsWith("{{{") ||
      t.matches("""^([-*+]|\d+[.)])\s.*""")
    }
    def paragraphs(lines: Seq[String]): List[Seq[String]] = {
      val rest = lines.dropWhile(l => l.trim.isEmpty)
      if (rest.isEmpty || rest.head.trim.startsWith("@")) Nil
      else {
        val (para, after) = rest.span(l => !ends(l))
        if (para.isEmpty) Nil else para :: paragraphs(after.dropWhile(l => !l.trim.isEmpty && !l.trim.startsWith("@")))
      }
    }
    val paras = paragraphs(docLines(doc))
    val titled = paras.headOption.exists { p =>
      p.size == 1 && !p.head.trim.matches(""".*[.:!?]$""") && p.head.trim.split("\\s+").length <= 6
    }
    val para = (if (titled && paras.size > 1) paras(1) else paras.headOption.getOrElse(Nil)).mkString(" ")
    val text = markdown(para).replaceAll(":$", ".")
    // The first `.`, `!` or `?` followed by a space, outside backticks and not ending `e.g.` or `i.e.`.
    var inCode = false
    var i      = 0
    var end    = text.length
    while (i < text.length && end == text.length) {
      val c = text.charAt(i)
      if (c == '`') inCode = !inCode
      else if (!inCode && (c == '.' || c == '!' || c == '?') && (i + 1 == text.length || text.charAt(i + 1) == ' ')) {
        val word = text.substring(0, i + 1).split(" ").last
        if (!Set("e.g.", "i.e.", "etc.", "vs.").contains(word.toLowerCase(Locale.ROOT))) end = i + 1
      }
      i += 1
    }
    text.substring(0, end).trim
  }

  /** A `@needs <kind> <detail>` line of a doc comment. */
  def needsTag(doc: String): Option[(String, String)] = {
    val lines = docLines(doc)
    val start = lines.indexWhere(_.trim.startsWith("@needs"))
    if (start < 0) None
    else {
      val rest = (lines(start).trim.stripPrefix("@needs").trim +: lines
        .drop(start + 1)
        .takeWhile(l => l.trim.nonEmpty && !l.trim.startsWith("@"))
        .map(_.trim)).mkString(" ").trim
      val kind = rest.takeWhile(c => !c.isWhitespace)
      Some(kind -> markdown(rest.drop(kind.length)))
    }
  }

  /**
   * A `@run <command>` line of a doc comment: the command that runs the sample, where it is not the plain
   * `sbt "samples/runMain <main>"` (arguments, written `<required>` and `[optional]`, or a command alias).
   */
  def runTag(doc: String): Option[String] = {
    val lines = docLines(doc)
    val start = lines.indexWhere(_.trim.startsWith("@run"))
    if (start < 0) None
    else
      Some(
        (lines(start).trim.stripPrefix("@run").trim +: lines
          .drop(start + 1)
          .takeWhile(l => l.trim.nonEmpty && !l.trim.startsWith("@"))
          .map(_.trim)).mkString(" ").trim.stripPrefix("`").stripSuffix("`")
      )
  }

  /**
   * Whether a sample's code reads its command-line arguments: a method of `args` that reads the array, `args` passed
   * on, or a Java `args[i]` or `args.length`. A tool's `args => args.url` reads no command line and is not counted.
   */
  def readsArgs(body: String): Boolean = {
    val code = body.replaceAll("""(?s)/\*.*?\*/""", "").replaceAll("""(?m)//.*$""", "")
    val arrayMethods =
      "headOption|lift|contains|toSeq|toVector|toList|nonEmpty|isEmpty|length|size|find|dropWhile|filterNot|filter|" +
        "head|tail|drop|take|indexOf|exists|mkString|apply|collectFirst|zipWithIndex|sliding|grouped"
    val atMain = """@main\s+def\s+\w+\s*\(\s*\w""".r.findFirstIn(code).nonEmpty
    atMain || s"""\\bargs\\s*\\.\\s*($arrayMethods)\\b|\\bargs\\s*\\[|\\bargs\\s*\\(\\s*\\d|\\bargs\\s+match\\b|\\(\\s*args\\s*(\\)|,[^)]*\\))(?!\\s*=>)""".r
      .findFirstIn(code)
      .nonEmpty
  }

  /** Lowercase, `-` for each run of other characters: the id kramdown gives a heading. */
  def kramdownId(heading: String): String =
    heading.toLowerCase(Locale.ROOT).replaceAll("""[^a-z0-9 _-]""", "").trim.replaceAll(" ", "-")

  // ---- The catalogue

  final case class SourceFile(rel: String, pkg: String, text: String, names: Seq[String], java: Boolean)

  def render(state: State): Either[Seq[String], String] = {
    val extracted = Project.extract(state)
    val structure = extracted.structure
    val root      = extracted.get(ThisBuild / baseDirectory)
    val problems  = Seq.newBuilder[String]

    def rel(f: File): String = IO.relativize(root, f).getOrElse(f.getPath).replace('\\', '/')

    // The published modules, their main source directories and their compile dependencies.
    final case class Mod(name: String, dirs: Seq[File], deps: Seq[String])
    val refs   = structure.allProjectRefs
    val nameOf = refs.map(r => r.project -> extracted.get(r / name)).toMap
    val mods = refs.flatMap { ref =>
      val n         = extracted.get(ref / name)
      val published = !scala.util.Try(extracted.runTask(ref / publish / skip, state)._2).getOrElse(false)
      if (!published || !n.startsWith("llm4s-")) None
      else {
        val dirs = extracted.getOpt(ref / Compile / unmanagedSourceDirectories).getOrElse(Nil)
        val deps = Project.getProject(ref, structure).toSeq.flatMap(_.dependencies).flatMap { d =>
          val conf = d.configuration.getOrElse("compile->compile")
          val compileScoped =
            conf.split(';').map(_.trim.split("->").head.trim).exists(c => Set("compile", "runtime")(c))
          if (compileScoped) nameOf.get(d.project.project) else None
        }
        Some(Mod(n, dirs, deps))
      }
    }
    val modByName = mods.map(m => m.name -> m).toMap

    // What each module declares: fully qualified top-level names and packages.
    val typeOwners   = scala.collection.mutable.Map.empty[String, Set[String]]
    val pkgOwners    = scala.collection.mutable.Map.empty[String, Set[String]]
    val memberOwners = scala.collection.mutable.Map.empty[String, Set[String]]
    mods.foreach { m =>
      m.dirs.filter(_.isDirectory).foreach { dir =>
        ((dir ** "*.scala").get() ++ (dir ** "*.java").get()).foreach { f =>
          val text = IO.read(f)
          val pkg  = packageOf(text)
          if (pkg.nonEmpty) {
            pkgOwners(pkg) = pkgOwners.getOrElse(pkg, Set.empty) + m.name
            topLevelNames(text).foreach { n =>
              val fq = s"$pkg.$n"
              typeOwners(fq) = typeOwners.getOrElse(fq, Set.empty) + m.name
            }
            // `package object x` declares members of package `pkg.x`: every definition in the file, at any depth.
            """(?m)^package\s+object\s+(\w+)""".r.findAllMatchIn(text).foreach { po =>
              val p = s"$pkg.${po.group(1)}"
              pkgOwners(p) = pkgOwners.getOrElse(p, Set.empty) + m.name
              """(?m)^\s*(?:[\w\[\]]+\s+)*(?:def|val|type|given|object|class|trait|enum)\s+([A-Za-z_]\w*)""".r
                .findAllMatchIn(text)
                .foreach { d =>
                  val fq = s"$p.${d.group(1)}"
                  memberOwners(fq) = memberOwners.getOrElse(fq, Set.empty) + m.name
                }
            }
          }
        }
      }
    }

    /** The modules one import of an `org.llm4s` name resolves to. */
    def resolve(imp: Import, text: String): Either[String, Set[String]] = {
      val names = imp.selectors.filterNot(_ == "_")
      val words = """[A-Za-z_]\w*""".r.findAllIn(text).toSet
      // A wildcard import of a package several modules share: the modules whose names in it the file uses.
      def asPackage(p: String): Option[Set[String]] = pkgOwners.get(p).map { owners =>
        if (owners.size == 1) owners
        else
          typeOwners.toSeq
            .collect {
              case (fq, os)
                  if fq.startsWith(p + ".") && !fq.substring(p.length + 1).contains('.') &&
                    words.contains(fq.substring(p.length + 1)) =>
                os.intersect(owners)
            }
            .flatten
            .toSet
      }
      def asType(fq: String): Option[Set[String]] = {
        // The longest prefix of `fq` that is a top-level name: `a.b.Type.member` is `a.b.Type`'s.
        val parts = fq.split('.').toSeq
        (parts.length to 1 by -1).iterator.map(n => parts.take(n).mkString(".")).collectFirst {
          case p if typeOwners.contains(p) => typeOwners(p)
        }
      }
      // A member of a package object (`org.llm4s.types.Result`): those of the package's modules that define the name.
      def asMember(p: String, n: String): Option[Set[String]] = pkgOwners.get(p).flatMap { owners =>
        val defining = owners.intersect(memberOwners.getOrElse(s"$p.$n", Set.empty))
        if (owners.size == 1) Some(owners) else Some(defining).filter(_.nonEmpty)
      }
      val perName =
        if (names.isEmpty) Seq(asType(imp.path).orElse(asPackage(imp.path)))
        else
          names.map(n =>
            asType(s"${imp.path}.$n")
              .orElse(asPackage(s"${imp.path}.$n"))
              .orElse(asType(imp.path))
              .orElse(asMember(imp.path, n))
          )
      if (perName.exists(_.isEmpty)) Left(s"import ${imp.path}.${imp.selectors.mkString("{", ", ", "}")}")
      else Right(perName.flatten.flatten.toSet)
    }

    // The samples' sources.
    val samplesBase = root / "modules" / "samples" / "src" / "main"
    val files = Seq("scala", "java")
      .flatMap { lang =>
        val base = samplesBase / lang / "org" / "llm4s" / "samples"
        (base ** (if (lang == "scala") "*.scala" else "*.java")).get().map { f =>
          val text = IO.read(f)
          SourceFile(rel(f), packageOf(text), text, topLevelNames(text), lang == "java")
        }
      }
      .sortBy(_.rel)

    // The top-level declarations of a file, each as (keyword, name, start, text up to the next one). Defs only when
    // they are `@main` ones.
    def declarations(sf: SourceFile): Seq[(String, String, Int, String)] = {
      val ms = TopLevelType
        .findAllMatchIn(sf.text)
        .toSeq
        .filter(m => !Set("def", "val", "given", "type")(m.group(1)) || m.matched.startsWith("@main"))
      ms.zipWithIndex.map { case (m, i) =>
        val end = if (i + 1 < ms.length) ms(i + 1).start else sf.text.length
        (m.group(1), m.group(2), m.start, sf.text.substring(m.start, end))
      }
    }
    val DefMain  = """def\s+main\s*\(""".r
    val JavaMain = """public\s+static\s+void\s+main\s*\(""".r
    def extendsOne(n: String, parents: String, body: String): Boolean =
      s"""object\\s+$n\\s+extends\\s+(?:$parents)\\b""".r.findFirstIn(body).nonEmpty
    // Samples classes that define a main, for the objects that inherit it (`RecipeApp`).
    val mainTypes = files
      .filterNot(_.java)
      .flatMap(sf =>
        declarations(sf).collect { case (k, n, _, body) if k != "object" && DefMain.findFirstIn(body).nonEmpty => n }
      )
      .toSet

    final case class Entry(sf: SourceFile, name: String, start: Int, body: String)
    val entries = files.flatMap { sf =>
      declarations(sf).collect {
        case (k, n, s, body)
            if !sf.java && k == "object" && (
              extendsOne(n, """App|IOApp(?:\.Simple)?|ZIOAppDefault""", body) ||
                DefMain.findFirstIn(body).nonEmpty ||
                (mainTypes.nonEmpty && extendsOne(n, mainTypes.mkString("|"), body))
            ) =>
          Entry(sf, n, s, body)
        case (k, n, s, body) if !sf.java && k == "def" && body.startsWith("@main")             => Entry(sf, n, s, body)
        case (k, n, s, body) if sf.java && k == "class" && JavaMain.findFirstIn(body).nonEmpty => Entry(sf, n, s, body)
      }
    }

    NotSamples.keys.toSeq.sorted.filterNot(n => entries.exists(_.name == n)).foreach { n =>
      problems += s"SamplesCatalogue.NotSamples names $n, which is not a main under org.llm4s.samples"
    }
    val samples0 = entries.filterNot(e => NotSamples.contains(e.name))

    // The files of a sample's package that it uses, transitively, for its imports.
    val byPkg      = files.groupBy(_.pkg)
    val entryFiles = entries.map(_.sf.rel).toSet
    def typeNames(sf: SourceFile): Seq[String] =
      TopLevelType
        .findAllMatchIn(sf.text)
        .collect {
          case m if !Set("def", "val", "given")(m.group(1)) => m.group(2)
        }
        .toSeq
    def closure(sf: SourceFile): Seq[SourceFile] = {
      val seen  = scala.collection.mutable.LinkedHashSet(sf)
      var queue = List(sf)
      while (queue.nonEmpty) {
        val f = queue.head
        queue = queue.tail
        val imported = importsOf(f.text).filter(_.path.startsWith("org.llm4s.samples")).flatMap { i =>
          files.filter(g => g.pkg == i.path || i.selectors.exists(s => g.pkg == i.path && g.names.contains(s)))
        }
        val candidates = byPkg.getOrElse(f.pkg, Nil) ++ imported
        // Another sample's file is its own entry, not part of this one (a registry such as `Cookbook` names them all).
        candidates.filterNot(g => seen.contains(g) || entryFiles(g.rel)).foreach { g =>
          if (typeNames(g).exists(n => s"\\b${java.util.regex.Pattern.quote(n)}\\b".r.findFirstIn(f.text).nonEmpty)) {
            seen += g
            queue = queue :+ g
          }
        }
      }
      seen.toSeq
    }

    def transitiveDeps(m: String): Set[String] = {
      val out  = scala.collection.mutable.Set.empty[String]
      var todo = modByName.get(m).toSeq.flatMap(_.deps)
      while (todo.nonEmpty) {
        val d = todo.head
        todo = todo.tail
        if (out.add(d)) todo = todo ++ modByName.get(d).toSeq.flatMap(_.deps)
      }
      out.toSet
    }

    // The command aliases of build.sbt that run a sample: `localJlamaDemo` forks the JVM with the flags Jlama needs.
    val aliasValues = """(?s)addCommandAlias\(\s*"(\w+)"\s*,\s*"([^"]*)"\s*\)""".r
      .findAllMatchIn(IO.read(root / "build.sbt"))
      .map(m => m.group(1) -> m.group(2))
      .toSeq
    def aliasesRunning(mainClass: String): Seq[String] =
      aliasValues.collect {
        case (a, v)
            if s"""samples/runMain ${java.util.regex.Pattern.quote(mainClass)}(\\s|;|$$)""".r.findFirstIn(v).nonEmpty =>
          a
      }

    val categoryOf = Categories.map(c => c.folder -> c).toMap
    val samples = samples0.flatMap { e =>
      val pkg    = e.sf.pkg
      val folder = pkg.stripPrefix("org.llm4s.samples").stripPrefix(".").split('.').head
      if (!categoryOf.contains(folder)) {
        problems += s"${e.sf.rel}: package folder '$folder' has no category in SamplesCatalogue.Categories"
        None
      } else {
        val doc  = docAbove(e.sf.text, e.start)
        val desc = doc.map(description).getOrElse("")
        if (desc.isEmpty)
          problems += s"${e.sf.rel}: ${e.name} has no Scaladoc (or Javadoc) directly above it to describe it"
        val needs = doc.flatMap(needsTag) match {
          case Some((kind, detail)) =>
            if (!NeedsKinds.contains(kind))
              problems += s"${e.sf.rel}: @needs '$kind' is not one of ${NeedsKinds.mkString(", ")}"
            if (detail.isEmpty && kind != "none" && kind != "provider")
              problems += s"${e.sf.rel}: @needs $kind needs a detail: what to set or start"
            (kind, detail)
          case None =>
            // The sample's code: its file without its comments and without the other samples in the same file.
            val code = samples0
              .filter(o => o.sf == e.sf && o != e)
              .foldLeft(e.sf.text)((t, o) => t.replace(o.body, ""))
              .replaceAll("""(?s)/\*.*?\*/""", "")
              .replaceAll("""(?m)^\s*//.*$""", "")
            // An embedding model is chosen by EMBEDDING_MODEL, which the default text does not say: the sample must.
            if ("""Llm4sConfig\s*\.\s*(embeddings|textEmbeddingModel)\s*\(""".r.findFirstIn(code).nonEmpty)
              problems += s"${e.sf.rel}: ${e.name} loads an embedding model; say what it needs with a @needs line"
            // The configured provider, loaded directly or by the effect wrappers' constructors that load it.
            val loads =
              """Llm4sConfig\s*\.\s*(defaultProvider|provider|providerConfigs)\s*\(|LLMClientIO\s*\.\s*resource|LLMClientZ\s*\.\s*layer""".r
                .findFirstIn(code)
                .nonEmpty
            (if (loads) "provider" else "none", "")
        }
        val mainClass = s"$pkg.${e.name}"
        val default   = s"""sbt "samples/runMain $mainClass""""
        val aliases   = aliasesRunning(mainClass)
        val run = doc.flatMap(runTag) match {
          case Some(cmd) =>
            val viaRunMain = s"""samples/runMain ${java.util.regex.Pattern.quote(mainClass)}(\\s|")""".r
            val viaAlias   = aliases.exists(a => cmd == s"sbt $a")
            if (!cmd.startsWith("sbt "))
              problems += s"${e.sf.rel}: @run of ${e.name} is not an sbt command: $cmd"
            else if (!viaAlias && viaRunMain.findFirstIn(cmd).isEmpty)
              problems += s"${e.sf.rel}: @run of ${e.name} runs neither `samples/runMain $mainClass` nor an alias for it"
            else if (cmd == default)
              problems += s"${e.sf.rel}: @run of ${e.name} repeats the default command; drop it"
            cmd
          case None =>
            if (aliases.nonEmpty)
              problems += s"${e.sf.rel}: ${e.name} has the command alias `sbt ${aliases.head}`; give it with @run"
            if (readsArgs(e.body))
              problems += s"${e.sf.rel}: ${e.name} reads its command-line arguments; give the command with @run " +
                "(`[optional]` and `<required>` arguments)"
            default
        }
        val modules = closure(e.sf).flatMap { f =>
          importsOf(f.text)
            .filter(i => i.path.startsWith("org.llm4s") && !i.path.startsWith("org.llm4s.samples"))
            .flatMap { i =>
              resolve(i, f.text) match {
                case Right(ms) => ms
                case Left(what) =>
                  problems += s"${f.rel}: $what resolves to no published module"
                  Set.empty[String]
              }
            }
        }.toSet
        val direct  = if (modules.isEmpty) Set("llm4s-core") else modules
        val minimal = direct.filterNot(m => direct.exists(o => o != m && transitiveDeps(o).contains(m))).toSeq.sorted
        Some(
          Sample(
            e.name,
            mainClass,
            folder,
            e.sf.rel,
            desc,
            needs._1,
            needs._2,
            minimal,
            Anchors.getOrElse(e.name, e.name.toLowerCase(Locale.ROOT)),
            run
          )
        )
      }
    }

    // Anchors: one per sample and category, none shared with each other or with the page's own headings.
    val page  = IO.read(root / "docs" / "examples" / "index.md")
    val prose = page.replaceAll("(?ms)^```.*?^```[ \t]*$", "")
    val headings = """(?m)^#{1,6}\s+(.*?)\s*(?:\{#([\w-]+)\})?\s*$""".r
      .findAllMatchIn(prose)
      .map(m => Option(m.group(2)).getOrElse(kramdownId(m.group(1))))
      .toSeq
    val all = samples.map(s => s.anchor -> s"sample ${s.name}") ++
      Categories.flatMap(c => (c.anchor +: c.aliases).map(_ -> s"category ${c.title}")) ++
      headings.map(_ -> "a heading of docs/examples/index.md")
    all.groupBy(_._1).toSeq.sortBy(_._1).foreach { case (a, owners) =>
      if (owners.size > 1) problems += s"anchor #$a is used by ${owners.map(_._2).mkString(", ")}"
    }
    Anchors.keys.toSeq.sorted.filterNot(n => samples.exists(_.name == n)).foreach { n =>
      problems += s"SamplesCatalogue.Anchors names $n, which is not a sample"
    }
    samples.groupBy(_.name).foreach { case (n, ss) =>
      if (ss.size > 1) problems += s"two samples are named $n: ${ss.map(_.mainClass).mkString(", ")}"
    }
    Categories.filterNot(c => samples.exists(_.category == c.folder)).foreach { c =>
      problems += s"SamplesCatalogue.Categories has '${c.folder}' (${c.title}), which has no sample"
    }
    val include = "{% include samples-catalogue.md %}"
    if (!page.contains(include)) problems += s"docs/examples/index.md does not render the catalogue with `$include`"

    val errors = problems.result()
    if (errors.nonEmpty) Left(errors.distinct) else Right(yaml(samples))
  }

  private def q(s: String): String =
    "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
  private def list(xs: Seq[String]): String = xs.map(q).mkString("[", ", ", "]")

  def yaml(samples: Seq[Sample]): String = {
    val b = new StringBuilder
    b ++= "# Generated by `sbt generateSamplesCatalogue` (project/SamplesCatalogue.scala) from the samples' sources and the\n"
    b ++= "# loaded build. Do not edit: Quick Checks fails when it differs. Describe a sample in its own Scaladoc.\n"
    b ++= "# Rendered by docs/examples/index.md, through docs/_includes/samples-catalogue.md.\n"
    // No counts: every PR adding a sample would edit the same line, and two of them merge to a wrong total.
    b ++= "categories:\n"
    Categories.foreach { c =>
      val in = samples.filter(_.category == c.folder).sortBy(_.name.toLowerCase(Locale.ROOT))
      if (in.nonEmpty) {
        b ++= s"  - name: ${q(c.title)}\n"
        b ++= s"    folder: ${q(c.folder)}\n"
        b ++= s"    anchor: ${q(c.anchor)}\n"
        b ++= s"    aliases: ${list(c.aliases)}\n"
        b ++= "    samples:\n"
        in.foreach { s =>
          b ++= s"      - name: ${q(s.name)}\n"
          b ++= s"        anchor: ${q(s.anchor)}\n"
          b ++= s"        main: ${q(s.mainClass)}\n"
          b ++= s"        source: ${q(s.source)}\n"
          b ++= s"        description: ${q(s.description)}\n"
          b ++= s"        needs: ${q(s.needs)}\n"
          b ++= s"        needs_detail: ${q(s.needsDetail)}\n"
          b ++= s"        modules: ${list(s.modules)}\n"
          b ++= s"        run: ${q(s.run)}\n"
        }
      }
    }
    b.toString
  }

  /** `generateSamplesCatalogue`: writes docs/_data/samples.yml. */
  val command: Command = Command.command("generateSamplesCatalogue") { state =>
    render(state) match {
      case Right(text) =>
        val out = Project.extract(state).get(ThisBuild / baseDirectory) / OutputFile
        IO.write(out, text)
        state.log.info(s"Wrote $out")
        state
      case Left(errors) =>
        errors.foreach(e => state.log.error(e))
        state.fail
    }
  }
}
