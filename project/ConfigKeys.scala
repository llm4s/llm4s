import sbt._
import com.typesafe.config.{
  ConfigFactory,
  ConfigObject,
  ConfigParseOptions,
  ConfigRenderOptions,
  ConfigResolveOptions,
  ConfigUtil,
  ConfigValue,
  ConfigValueType
}

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import scala.jdk.CollectionConverters._

/**
 * `docs/reference/configuration-keys.md`: every `llm4s.*` key a module's `src/main/resources/reference.conf` defines
 * (#3774), with its type, default, the environment variables bound to it with `${?VAR}`, the module and artifact that
 * ship it, and a one-line meaning taken from the comment above it. `sbt generateConfigKeys` writes it; nobody edits it.
 *
 * Each file is parsed with Typesafe Config; only the names of the variables it binds are found in its text:
 *
 *  - the default is the file resolved with no environment (`ConfigResolveOptions.noSystem`), so a key bound only to a
 *    variable has none;
 *  - a key's variables are found by resolving the file once per `${?VAR}` it names, with only that variable set to a
 *    marker: every key whose value then holds the marker reads it. A key bound twice lists both, the later winning;
 *  - the meaning is the first sentence of the comment above the key (`ConfigValue.origin.comments`). A key with no
 *    comment of its own takes its block's (`lease { ttl, renewEvery }` is described once), else that of the nearest
 *    block above holding no other key of that file, so `credentials { anthropic { apiKey = ... } }` is described once.
 *    A key with none fails the task: the comment in reference.conf is the documentation.
 *
 * A key named like a credential (ending in `apiKey`, `secretKey`, `privateKey`, `accessKey`, `password`, `passphrase`,
 * `secret`, `token` or `credentials`, in any case) never shows a value, only its variables.
 *
 * Every key belongs to one of `Groups`, matched by path prefix; a key in none fails the task, so a new area gets a
 * fixed heading (the site's link checker reads headings, never generated anchors).
 *
 * The page records the SHA-256 of every reference.conf it was generated from and of its own text, so
 * scripts/check-config-keys.sh can tell without sbt that a file changed, appeared or went away since, or that the page
 * was edited by hand. Quick Checks also runs this task again and fails when the committed page differs.
 */
object ConfigKeys {

  val OutputFile = "docs/reference/configuration-keys.md"

  /** The marker lines around the record of what the page was generated from; scripts/check-config-keys.sh reads them. */
  val RecordStart = "<!-- config-keys-record"
  val RecordEnd   = "-->"

  /** A heading of the page: the keys under any of `prefixes` (each a path below `llm4s`). */
  final case class Group(heading: String, intro: String, prefixes: Seq[String])

  val Groups: Seq[Group] = Seq(
    Group(
      "Credentials",
      "Each vendor's shared API key, keyed by provider id. A chat section, embeddings block or reranker that sets no " +
        "`apiKey` of its own uses its vendor's key here.",
      Seq("credentials")
    ),
    Group(
      "Process",
      "Where the shell tool and the workspace runner look a program up.",
      Seq("process")
    ),
    Group(
      "HTTP proxy and TLS",
      "Proxy and TLS settings for every provider client. A provider section's own `http` block overrides them.",
      Seq("http")
    ),
    Group(
      "Exchange logging",
      "Raw provider request and response logging, for local debugging.",
      Seq("exchangeLogging")
    ),
    Group("Model registry", "Where the model registry's metadata comes from.", Seq("modelRegistry")),
    Group(
      "Provider sections",
      "Keys shipped under `llm4s.providers`. Chat providers are named sections the application declares; their keys " +
        "are in the [configuration guide](../getting-started/configuration).",
      Seq("providers")
    ),
    Group("Vertex AI", "Where Vertex AI finds Application Default Credentials.", Seq("vertexai")),
    Group(
      "Embeddings",
      "The embedding model and each embedding provider's block, keyed by provider id.",
      Seq("embeddings")
    ),
    Group("Reranker", "The Cohere reranker that `llm4s-rag` builds.", Seq("rerank")),
    Group("RAG", "Retrieval-augmented generation settings read by `llm4s-rag`.", Seq("rag")),
    Group("Vector stores", "The Elasticsearch, OpenSearch and Redis vector stores.", Seq("vectorstore")),
    Group("Speech", "Speech-to-text and text-to-speech.", Seq("speech")),
    Group("Tracing", "The tracing mode and each tracing backend's block.", Seq("tracing")),
    Group("Metrics", "The Prometheus metrics endpoint.", Seq("metrics")),
    Group("Agent runtime", "The agent runtime: checkpoint stores, the run queue, workers and webhooks.", Seq("agent")),
    Group("Agent tools", "The built-in search tools.", Seq("tools")),
    Group("MCP", "Model Context Protocol servers.", Seq("mcp")),
    Group("Jev", "The Jev decision client.", Seq("jev")),
    Group("Workspace", "The containerized workspace the workspace client talks to.", Seq("workspace")),
    Group(
      "Deploy service",
      "The example agent service in `modules/deploy-service` (not published).",
      Seq("deploy-service")
    )
  )

  /** Where a reference.conf is, and the artifact its module publishes (None: not published). */
  final case class Source(file: String, module: String, artifact: Option[String])

  final case class Key(
    path: String,
    tpe: String,
    default: Option[String],
    env: Seq[String],
    meaning: String,
    sources: Seq[Source]
  )

  /** A key named like a credential: its value is never printed, only its variables. */
  private val SecretName =
    "(?i).*(apikey|secretkey|privatekey|accesskey|password|passphrase|passwd|secret|token|credentials?)$".r

  def isSecret(name: String): Boolean = SecretName.pattern.matcher(name).matches
  private val Duration =
    """^\d+(\.\d+)?\s*(ns|nanos?|nanoseconds?|us|micros?|microseconds?|ms|millis|milliseconds?|s|seconds?|m|minutes?|h|hours?|d|days?)$""".r
  private val Size =
    """^\d+\s*(B|b|bytes?|[KMGT]i?B?|[kmgt]i?|kilobytes?|kibibytes?|megabytes?|mebibytes?|gigabytes?|gibibytes?)$""".r
  private val EnvRef = """\$\{\?([A-Za-z_][A-Za-z0-9_]*)\}""".r

  /** Every `src/main/resources/reference.conf` under `modules/`, relative to `base`, sorted. */
  def referenceFiles(base: File): Seq[String] =
    (base / "modules")
      .**("reference.conf")
      .get()
      .map(f => base.toPath.relativize(f.toPath).toString.replace('\\', '/'))
      .filter(p => p.endsWith("/src/main/resources/reference.conf") && !p.split('/').contains("target"))
      .sorted

  def sha256(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map("%02x".format(_)).mkString

  /**
   * The keys below `obj`: every value that is not an object, and every object the file itself declares empty
   * (`servers {}`), never one that is empty only because its keys are bound to unset variables.
   */
  private def leaves(
    obj: ConfigObject,
    prefix: List[String],
    declared: ConfigObject
  ): Seq[(List[String], ConfigValue)] =
    obj.asScala.toSeq.flatMap {
      case (k, o: ConfigObject) if !o.isEmpty => leaves(o, prefix :+ k, declared)
      case (k, o: ConfigObject) =>
        at(declared, prefix :+ k) match {
          case Some(d: ConfigObject) if d.isEmpty => Seq((prefix :+ k) -> o)
          case _                                  => Nil
        }
      case (k, v) => Seq((prefix :+ k) -> v)
    }

  /** The value at `path` in an unresolved tree, if every step is an object. */
  private def at(root: ConfigObject, path: List[String]): Option[ConfigValue] =
    path match {
      case Nil => Some(root)
      case k :: rest =>
        Option(root.get(k)).flatMap {
          case o: ConfigObject   => at(o, rest)
          case v if rest.isEmpty => Some(v)
          case _                 => None
        }
    }

  /** The first sentence of a comment's first paragraph, on one line, capitalised. */
  def firstSentence(comment: Seq[String]): String = {
    val paragraph = comment.map(_.trim).dropWhile(_.isEmpty).takeWhile(_.nonEmpty).mkString(" ")
    val end = """(?<!\be\.g\.)(?<!\bi\.e\.)(?<=[.!?])\s+""".r
      .findFirstMatchIn(paragraph)
      .map(_.start)
      .getOrElse(paragraph.length)
    paragraph.take(end).trim.capitalize
  }

  /**
   * The keys `rel` declares. It is resolved over `deps`, the reference.conf files of the modules its module depends on,
   * as HOCON merges them on the classpath, so a `${llm4s....}` naming another module's key resolves; their keys are
   * theirs, never listed as this file's.
   */
  private def keysOf(base: File, rel: String, artifact: Option[String], deps: Seq[String]): Seq[Key] = {
    val module           = rel.stripSuffix("/src/main/resources/reference.conf")
    val source           = Source(rel, module, artifact)
    def parse(r: String) = ConfigFactory.parseFile(base / r, ConfigParseOptions.defaults().setAllowMissing(false))
    val declared         = parse(rel)
    val parsed           = deps.foldLeft(declared)((acc, d) => acc.withFallback(parse(d)))
    val opts             = ConfigResolveOptions.noSystem().setAllowUnresolved(true)
    // `${?VAR}` on lines that are not comments, in the order they appear: commented-out examples bind nothing
    val vars = (rel +: deps)
      .flatMap(r => IO.read(base / r).linesIterator)
      .filterNot(l => l.trim.startsWith("#") || l.trim.startsWith("//"))
      .flatMap(l => EnvRef.findAllMatchIn(l).map(_.group(1)))
      .distinct
    def marker(v: String) = s"@@llm4s-env:$v@@"
    val defaults          = parsed.resolve(opts)
    val withVar = vars.map { v =>
      v -> parsed.withFallback(ConfigFactory.parseMap(Map(v -> marker(v)).asJava)).resolve(opts)
    }
    // the file's own `llm4s` block: a file with none (only third-party settings) declares no key, whatever the
    // dependencies it is resolved over hold
    val llm4sRoot: Option[ConfigObject] = Option(declared.root().get("llm4s")).collect { case o: ConfigObject => o }
    // only the keys this file declares
    def llm4s(c: com.typesafe.config.Config): Seq[(List[String], ConfigValue)] =
      llm4sRoot match {
        case Some(root) if c.hasPath("llm4s") =>
          leaves(c.getObject("llm4s"), Nil, root).filter { case (p, _) => at(root, p).nonEmpty }
        case _ => Nil
      }
    val defaultLeaves = llm4s(defaults).toMap
    // which variables each key reads, in no order yet
    val readers: Map[List[String], Set[String]] = withVar
      .flatMap { case (v, c) =>
        llm4s(c).collect { case (p, value) if String.valueOf(value.unwrapped).contains(marker(v)) => p -> v }
      }
      .groupBy(_._1)
      .map { case (p, vs) => p -> vs.map(_._2).toSet }
    // the key's value with every one of `set` set, resolved as HOCON does
    def valueWith(p: List[String], set: Set[String]): String = {
      val env = ConfigFactory.parseMap(set.map(v => v -> marker(v)).toMap.asJava)
      val c   = parsed.withFallback(env).resolve(opts)
      val at  = ConfigUtil.joinPath(("llm4s" :: p).asJava)
      if (c.hasPath(at)) String.valueOf(c.getValue(at).unwrapped) else ""
    }
    // a key's variables in HOCON's precedence, the last winning: with all of them set, the one whose value the key
    // takes wins; it is taken away and the rest are asked again. Order of first appearance in the file is not it: a
    // variable an earlier key binds may be this key's last binding.
    def precedence(p: List[String], vs: Set[String]): Seq[String] =
      if (vs.isEmpty) Nil
      else {
        val value  = valueWith(p, vs)
        val winner = vs.toSeq.sorted.find(v => value.contains(marker(v))).getOrElse(vs.toSeq.sorted.last)
        precedence(p, vs - winner) :+ winner
      }
    val envOf: Map[List[String], Seq[String]] = readers.map { case (p, vs) => p -> precedence(p, vs) }
    val paths                                 = (defaultLeaves.keySet ++ envOf.keySet).toSeq
    // how many keys of this file each block holds, for a key that takes its block's comment
    val counts = paths.flatMap(p => (1 until p.length).map(p.take)).groupBy(identity).map { case (k, v) => k -> v.size }
    // the comment above `p`, blank lines kept: they end its first paragraph
    def own(p: List[String]): Seq[String] =
      llm4sRoot.flatMap(at(_, p)).map(_.origin().comments().asScala.toSeq).getOrElse(Nil)
    def written(c: Seq[String]): Boolean = c.exists(_.trim.nonEmpty)
    // its own comment, else its block's (`lease { ttl, renewEvery }` is described once), else that of the nearest
    // block above that holds no other key of this file
    def comment(p: List[String]): Seq[String] = {
      val mine = own(p)
      if (written(mine)) mine
      else
        (p.length - 1 to 1 by -1).iterator
          .map(p.take)
          .takeWhile(b => b.length == p.length - 1 || counts.getOrElse(b, 0) == 1)
          .map(own)
          .find(written)
          .getOrElse(Nil)
    }
    paths.map { p =>
      val full    = ConfigUtil.joinPath(("llm4s" :: p).asJava)
      val secret  = isSecret(p.last)
      val default = defaultLeaves.get(p)
      val tpe = default match {
        // bound to a variable only: reference.conf gives it no value to take a type from
        case None => "-"
        case Some(v) if v.valueType == ConfigValueType.STRING =>
          val s = v.unwrapped.toString
          if (Duration.pattern.matcher(s).matches) "duration"
          else if (Size.pattern.matcher(s).matches) "size"
          else "string"
        case Some(v) if v.valueType == ConfigValueType.NUMBER =>
          if (v.unwrapped.isInstanceOf[java.lang.Integer] || v.unwrapped.isInstanceOf[java.lang.Long]) "int"
          else "number"
        case Some(v) if v.valueType == ConfigValueType.BOOLEAN => "boolean"
        case Some(v) if v.valueType == ConfigValueType.LIST    => "list"
        case Some(v) if v.valueType == ConfigValueType.OBJECT  => "object"
        case Some(_)                                           => "null"
      }
      val shown = default.filterNot(_ => secret).map { v =>
        if (v.valueType != ConfigValueType.STRING) v.render(ConfigRenderOptions.concise())
        else if (tpe == "string") "\"" + v.unwrapped + "\""
        else v.unwrapped.toString
      }
      Key(full, tpe, shown, envOf.getOrElse(p, Nil), firstSentence(comment(p)), Seq(source))
    }
  }

  private def groupOf(path: String): Option[Group] = {
    val below = path.stripPrefix("llm4s.")
    Groups.find(_.prefixes.exists(p => below == p || below.startsWith(p + ".")))
  }

  /** Every key, one per path: a key two modules ship lists both. */
  def keys(
    base: File,
    artifacts: Map[String, Option[String]],
    dependsOn: Map[String, Seq[String]] = Map.empty
  ): Either[Seq[String], Seq[Key]] = {
    val files                  = referenceFiles(base)
    def fileOf(module: String) = files.find(_ == s"$module/src/main/resources/reference.conf")
    val all = referenceFiles(base).flatMap { rel =>
      val module = rel.stripSuffix("/src/main/resources/reference.conf")
      keysOf(base, rel, artifacts.getOrElse(module, None), dependsOn.getOrElse(module, Nil).flatMap(fileOf))
    }
    val merged = all.groupBy(_.path).toSeq.sortBy(_._1).map { case (_, ks) =>
      // the first file (by path) with a comment describes it; every file that ships it is listed
      ks.head.copy(
        meaning = ks.map(_.meaning).find(_.nonEmpty).getOrElse(""),
        default = ks.flatMap(_.default).headOption,
        tpe = ks.find(_.default.nonEmpty).map(_.tpe).getOrElse(ks.head.tpe),
        env = ks.flatMap(_.env).distinct,
        sources = ks.flatMap(_.sources).sortBy(_.module)
      )
    }
    val conflicts = all.groupBy(_.path).toSeq.sortBy(_._1).collect {
      case (p, ks) if ks.flatMap(_.default).distinct.size > 1 =>
        s"$p has different defaults in ${ks.map(_.sources.head.file).mkString(", ")}"
    }
    def where(k: Key) = k.sources.map(_.file).mkString(", ")
    val ungrouped = merged.filter(k => groupOf(k.path).isEmpty).map { k =>
      s"${k.path} (${where(k)}) is in no group: add one to ConfigKeys.Groups"
    }
    val uncommented = merged.filter(_.meaning.isEmpty).map { k =>
      s"${k.path} (${where(k)}) has no comment, and neither has its block: add one in reference.conf"
    }
    val errors = conflicts ++ ungrouped ++ uncommented
    if (errors.nonEmpty) Left(errors) else Right(merged)
  }

  /** Text inside a code span in a table cell: only `|`, which would end the cell, is escaped. */
  private def cell(s: String): String = s.replace("|", "\\|")

  /**
   * Prose copied into a table cell: outside its code spans `&`, `<` and `>` become entities, so `<name>` reads as text
   * and not as an HTML tag; `|` is escaped everywhere, as it would end the cell.
   */
  def prose(s: String): String =
    "`[^`]*`|[^`]+|`".r
      .findAllIn(s)
      .map { part =>
        if (part.length > 1 && part.startsWith("`") && part.endsWith("`")) cell(part)
        else cell(part.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
      }
      .mkString

  /** The page, without its record. */
  def body(keys: Seq[Key]): String = {
    val b = new StringBuilder
    b ++= """---
            |layout: page
            |title: Configuration Keys
            |description: "Every llm4s.* configuration key the modules' reference.conf files define: type, default, environment variable, artifact and meaning."
            |search_title: "LLM4S configuration keys reference"
            |parent: Reference
            |nav_order: 20
            |type: reference
            |---
            |""".stripMargin
    b ++= s"""
             |# Configuration Keys
             |{: .no_toc }
             |
             |Every `llm4s.*` key that a module's `reference.conf` defines, with its type, its default, the environment
             |variable bound to it with `$${?VAR}`, the artifact that ships it, and what it means. This page is generated
             |from the `reference.conf` files themselves (`sbt generateConfigKeys`, `project/ConfigKeys.scala`), and the
             |meaning is the comment above each key, so the two cannot drift: Quick Checks fails when the page is stale.
             |
             |A key exists only when its artifact is on the classpath: HOCON merges every jar's `reference.conf`. Your
             |`application.conf` overrides any of them, and a `-D` system property overrides both. A variable takes effect
             |only when it is set; where a key lists two, the later one wins. A secret's value is never shown, only its
             |variable. A key that `reference.conf` binds to a variable and nothing else has no type or default here
             |(`-`): the code that reads it applies its default, which its meaning gives where there is one.
             |
             |Not listed here, because no `reference.conf` defines them: `llm4s.defaultProvider` and the named chat
             |sections under `llm4s.providers`, which the application declares. Their keys are in the
             |[configuration guide](../getting-started/configuration), and the same guide lists
             |[every environment variable llm4s reads](../getting-started/configuration#environment-variables-llm4s-reads).
             |
             |${keys.size} keys from ${keys.flatMap(_.sources.map(_.file)).distinct.size} `reference.conf` files.
             |
             |1. TOC
             |{:toc}
             |""".stripMargin
    Groups.foreach { g =>
      val inGroup = keys.filter(k => groupOf(k.path).contains(g))
      if (inGroup.nonEmpty) {
        b ++= s"\n## ${g.heading}\n\n${g.intro}\n\n"
        b ++= "| Key | Type | Default | Environment variable | Artifact | Meaning |\n"
        b ++= "|---|---|---|---|---|---|\n"
        inGroup.foreach { k =>
          val default = k.default.map(d => s"`${cell(d)}`").getOrElse("-")
          val env     = if (k.env.isEmpty) "-" else k.env.map(v => s"`$v`").mkString(", ")
          val shipped = k.sources
            .map(s => s.artifact.map(a => s"`$a`").getOrElse(s"`${s.module}` (unpublished)"))
            .distinct
            .mkString(", ")
          b ++= s"| `${cell(k.path)}` | ${k.tpe} | $default | $env | $shipped | ${prose(k.meaning)} |\n"
        }
      }
    }
    b.toString
  }

  /** `body` with the record of its sources and its own hash after the front matter. */
  def page(base: File, keys: Seq[Key]): String = {
    val text      = body(keys)
    val split     = text.indexOf("\n---\n") + 5
    val files     = referenceFiles(base)
    val sourceLns = files.map(f => s"source $f ${sha256(IO.readBytes(base / f))}")
    val record = (Seq(RecordStart, "Generated by `sbt generateConfigKeys` (project/ConfigKeys.scala): do not edit.") ++
      sourceLns ++ Seq(s"page ${sha256(text.getBytes(StandardCharsets.UTF_8))}", RecordEnd)).mkString("", "\n", "\n")
    text.take(split) + record + text.drop(split)
  }

  /** Writes the page; `modules` maps each module directory (relative to `base`) to its artifact, None if unpublished. */
  def write(
    base: File,
    modules: Map[String, Option[String]],
    dependsOn: Map[String, Seq[String]],
    log: Logger
  ): Unit =
    keys(base, modules, dependsOn) match {
      case Left(errors) => sys.error((s"Cannot generate $OutputFile:" +: errors.map("  " + _)).mkString("\n"))
      case Right(ks) =>
        IO.write(base / OutputFile, page(base, ks), StandardCharsets.UTF_8)
        log.info(s"Wrote $OutputFile: ${ks.size} keys")
    }
}
