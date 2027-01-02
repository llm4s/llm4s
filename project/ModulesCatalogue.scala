import sbt._
import sbt.Keys._

import com.typesafe.tools.mima.plugin.MimaPlugin.autoImport.mimaExcludeAnnotations

/**
 * `docs/_data/modules.yml`: every published artifact, with its tier, what it is for, the llm4s modules it depends on
 * and its guide page (#3773). `docs/reference/modules.md` renders it.
 *
 * Read from the loaded build, never typed by hand:
 *  - the artifacts are the projects the release publishes (`publish / skip` off, named `llm4s-*`), and the
 *    [[PublishedArtifacts.Gradle]] ones; the Maven artifactId follows [[PublishedArtifacts]] (`_3`, none, `_2.13`);
 *  - the purpose is the project's `description`, its POM description (project/PomDescriptions.scala);
 *  - the dependencies are the project's in-build dependencies on other published modules (`dependsOn`), except
 *    test-only ones; a `provided` or `optional` one is listed as optional;
 *  - the tier is Frozen for a module that calls `mimaFrozen` in build.sbt, and otherwise the most mature tier the
 *    Package Map of docs/reference/v1-scope.md gives the module's rows (`scripts/check-tier-drift.sh` keeps the two
 *    in step); the other tiers its rows give (a module may host Frozen and Experimental packages) are listed too.
 *
 * Only what the build cannot know is written here, in [[Metas]]: the area a module is listed under, its guide page,
 * the first release that published it, and how it is added (a library, a test dependency, a build-tool plugin, a
 * BOM). `released` is that release compared with `latest_release` in docs/_data/project.yml, so the page marks a
 * module the current release does not have yet, and a release bump makes the committed file stale until the generator
 * runs again. A published artifact with no entry, an
 * entry for an artifact that is not published, a guide page that does not exist and an area docs/reference/modules.md
 * has no heading for all fail the generator, so a new module cannot ship without a row.
 *
 * `sbt generateModulesCatalogue` writes the file. `dumpBuildModel` embeds the same text in the build model, and
 * `scripts/check-modules-catalogue.sh --model FILE` (Quick Checks, and `scripts/check-docs.sh --model FILE`) fails
 * when the committed file differs from it.
 */
object ModulesCatalogue {

  val OutputFile = "docs/_data/modules.yml"

  /** How an artifact is added to a build. */
  sealed abstract class Usage(val label: String)
  object Usage {
    case object Library   extends Usage("library")
    case object Test      extends Usage("test")
    case object BuildTool extends Usage("build-tool")
    case object Bom       extends Usage("bom")
  }

  /**
   * What the build cannot say about an artifact: its area, its guide page (a docs path, no `.md`), the first release
   * that published it, and how it is added.
   *
   * `since` is the first version in the artifact's `maven-metadata.xml` on Maven Central
   * (`https://repo1.maven.org/maven2/org/llm4s/<artifactId>/maven-metadata.xml`); a module in a build of a release
   * tag is not enough, since `llm4s-reactor` was in 0.6.0's build but first reached Central in 0.7.0. A module not on
   * Central yet names the next minor release ([[NextRelease]]), the first that may add a module.
   */
  final case class Meta(area: String, guide: String, since: String, usage: Usage = Usage.Library)

  /** The `since` of a module no release has published yet: the next minor release. */
  val NextRelease = "1.2.0"

  /** Compares two `X.Y.Z` versions numerically. */
  def versionLessOrEqual(a: String, b: String): Boolean = {
    def parts(v: String) = v.split('.').toSeq.map(p => scala.util.Try(p.takeWhile(_.isDigit).toInt).getOrElse(0))
    val (pa, pb)         = (parts(a).padTo(3, 0), parts(b).padTo(3, 0))
    pa.zip(pb).find { case (x, y) => x != y }.forall { case (x, y) => x < y }
  }

  /** The areas, in the order the page lists them. */
  val Areas: Seq[String] = Seq(
    "Core",
    "Providers",
    "Credentials and HTTP transport",
    "Agents and tools",
    "RAG, memory and knowledge graphs",
    "Typed APIs",
    "Images and speech",
    "Observability",
    "Effect systems and streaming",
    "Java, Kotlin and Spring",
    "Testing",
    "Tooling and build"
  )

  /**
   * Artifacts built by Gradle, which no sbt project describes: (description, the Gradle build file). Their llm4s
   * dependencies are read from that file: `api` and `implementation` ones, and `compileOnly` ones as optional.
   */
  val GradleFacts: Map[String, (String, String)] = Map(
    "llm4s-kotlin-api" -> (
      "Kotlin coroutine API for LLM4S: suspend functions and Flows over the Java facade, with a Kotlin DSL.",
      "modules/kotlin-api/build.gradle.kts"
    ),
    "llm4s-ktor" -> (
      "Ktor server plugin for LLM4S Kotlin API: install(Llm4s) lifecycle management and SSE agent streaming.",
      "modules/kotlin-api/ktor/build.gradle.kts"
    )
  )

  /** The llm4s modules a Gradle build file depends on, as (required, optional). */
  def gradleDependencies(text: String): (Seq[String], Seq[String]) = {
    val dep   = "\"org\\.llm4s:(llm4s-[A-Za-z0-9-]+?)(?:_[0-9.]+)?:"
    val lines = text.linesIterator.map(_.trim).filterNot(_.startsWith("//")).toSeq
    def in(configs: String) =
      lines.flatMap(l => s"^(?:$configs)\\($dep".r.findFirstMatchIn(l).map(_.group(1))).distinct.sorted
    (in("api|implementation"), in("compileOnly"))
  }

  val Metas: Map[String, Meta] = {
    import Usage._
    Map(
      "llm4s-core"                      -> Meta("Core", "guide/core", "0.4.0"),
      "llm4s-media"                     -> Meta("Core", "guide/media-types", "0.5.0"),
      "llm4s-openai"                    -> Meta("Providers", "guide/providers", "0.5.0"),
      "llm4s-anthropic"                 -> Meta("Providers", "guide/providers", "0.5.0"),
      "llm4s-gemini"                    -> Meta("Providers", "guide/providers", "0.5.0"),
      "llm4s-ollama"                    -> Meta("Providers", "guide/providers", "0.5.0"),
      "llm4s-openai-compatible"         -> Meta("Providers", "guide/providers", "0.5.0"),
      "llm4s-bedrock"                   -> Meta("Providers", "guide/providers", "0.5.0"),
      "llm4s-watsonx"                   -> Meta("Providers", "guide/providers", "0.5.0"),
      "llm4s-perplexity"                -> Meta("Providers", "guide/providers", "0.6.0"),
      "llm4s-jlama"                     -> Meta("Providers", "getting-started/local-jlama", "0.6.0"),
      "llm4s-voyage"                    -> Meta("Providers", "guide/embeddings", "0.5.0"),
      "llm4s-jina"                      -> Meta("Providers", "guide/embeddings", "0.5.0"),
      "llm4s-cohere"                    -> Meta("Providers", "guide/embeddings", "0.5.0"),
      "llm4s-jev"                       -> Meta("Providers", "guide/jev", "0.5.0"),
      "llm4s-azure-identity"            -> Meta("Credentials and HTTP transport", "guide/providers", "0.6.0"),
      "llm4s-spiffe"                    -> Meta("Credentials and HTTP transport", "guide/providers", NextRelease),
      "llm4s-vectorstore-skunk"         -> Meta("RAG, memory and knowledge graphs", "guide/vector-store", NextRelease),
      "llm4s-secrets-vault"             -> Meta("Credentials and HTTP transport", "guide/secrets", "0.6.0"),
      "llm4s-secrets-aws"               -> Meta("Credentials and HTTP transport", "guide/secrets", "0.6.0"),
      "llm4s-sttp"                      -> Meta("Credentials and HTTP transport", "guide/http-transport", "0.6.0"),
      "llm4s-agent"                     -> Meta("Agents and tools", "guide/agents/", "0.5.0"),
      "llm4s-agent-tools"               -> Meta("Agents and tools", "guide/builtin-tools", "0.5.0"),
      "llm4s-agent-memory"              -> Meta("Agents and tools", "guide/agents/memory", "0.5.0"),
      "llm4s-agent-checkpoint-sqlite"   -> Meta("Agents and tools", "guide/agents/durable-checkpointers", "0.5.0"),
      "llm4s-agent-checkpoint-postgres" -> Meta("Agents and tools", "guide/agents/durable-checkpointers", "0.6.0"),
      "llm4s-agent-agui"                -> Meta("Agents and tools", "rfcs/0012-agui-protocol", "1.1.0"),
      "llm4s-agent-a2a"                 -> Meta("Agents and tools", "guide/agents/a2a", NextRelease),
      "llm4s-tapir"                     -> Meta("Agents and tools", "guide/tapir-tools", "0.6.0"),
      "llm4s-zio-http"                  -> Meta("Agents and tools", "guide/zio-http-routes", NextRelease),
      "llm4s-mcp"                       -> Meta("Agents and tools", "guide/mcp", "0.5.0"),
      "llm4s-workspace-client"          -> Meta("Agents and tools", "reference/workspace-sandbox", "0.4.0"),
      "llm4s-workspace-shared"          -> Meta("Agents and tools", "reference/workspace-sandbox", "0.4.0"),
      "llm4s-rag"                       -> Meta("RAG, memory and knowledge graphs", "guide/rag", "0.5.0"),
      "llm4s-rag-core"                  -> Meta("RAG, memory and knowledge graphs", "guide/rag", NextRelease),
      "llm4s-rag-documents"      -> Meta("RAG, memory and knowledge graphs", "guide/document-loaders", NextRelease),
      "llm4s-rag-s3"             -> Meta("RAG, memory and knowledge graphs", "guide/document-loaders", NextRelease),
      "llm4s-rag-loader-api"     -> Meta("RAG, memory and knowledge graphs", "guide/writing-a-connector", NextRelease),
      "llm4s-vectorstore-chroma" -> Meta("RAG, memory and knowledge graphs", "guide/vector-store", NextRelease),
      "llm4s-vectorstore-elasticsearch" -> Meta("RAG, memory and knowledge graphs", "guide/vector-store", "0.6.0"),
      "llm4s-vectorstore-redis"         -> Meta("RAG, memory and knowledge graphs", "guide/vector-store", "0.6.0"),
      "llm4s-memory"                    -> Meta("RAG, memory and knowledge graphs", "guide/agents/memory", "0.5.0"),
      "llm4s-memory-postgres" -> Meta("RAG, memory and knowledge graphs", "reference/postgres-memory-store", "0.5.0"),
      "llm4s-knowledgegraph"  -> Meta("RAG, memory and knowledge graphs", "guide/knowledge-graph", "0.5.0"),
      "llm4s-knowledgegraph-neo4j"     -> Meta("RAG, memory and knowledge graphs", "guide/knowledge-graph", "0.4.0"),
      "llm4s-knowledgegraph-postgres"  -> Meta("RAG, memory and knowledge graphs", "guide/knowledge-graph", "1.1.0"),
      "llm4s-eval"                     -> Meta("RAG, memory and knowledge graphs", "guide/evaluation", "1.1.0"),
      "llm4s-schema-derivation"        -> Meta("Typed APIs", "guide/derived-schemas", "0.5.0"),
      "llm4s-schema-iron"              -> Meta("Typed APIs", "guide/derived-schemas", "0.6.0"),
      "llm4s-prompt"                   -> Meta("Typed APIs", "guide/prompts", "0.6.0"),
      "llm4s-capabilities"             -> Meta("Typed APIs", "guide/capabilities", "0.6.0"),
      "llm4s-image"                    -> Meta("Images and speech", "guide/image-generation", "0.5.0"),
      "llm4s-speech"                   -> Meta("Images and speech", "guide/speech", "0.5.0"),
      "llm4s-observability"            -> Meta("Observability", "guide/observability/", "0.5.0"),
      "llm4s-observability-otel"       -> Meta("Observability", "guide/observability/", "0.4.0"),
      "llm4s-observability-prometheus" -> Meta("Observability", "guide/observability/", "0.5.0"),
      "llm4s-observability-micrometer" -> Meta("Observability", "guide/observability/micrometer", "0.5.0"),
      "llm4s-effect"                   -> Meta("Effect systems and streaming", "guide/cats-effect", "0.5.0"),
      "llm4s-zio"                      -> Meta("Effect systems and streaming", "guide/zio", "0.5.0"),
      "llm4s-pekko"                    -> Meta("Effect systems and streaming", "guide/pekko", "0.5.0"),
      "llm4s-ox"                       -> Meta("Effect systems and streaming", "guide/direct-style", "0.6.0"),
      "llm4s-java-api"                 -> Meta("Java, Kotlin and Spring", "guide/java", "0.5.0"),
      "llm4s-java-rag"                 -> Meta("Java, Kotlin and Spring", "guide/java-rag", "0.6.0"),
      "llm4s-reactor"                  -> Meta("Java, Kotlin and Spring", "guide/java-reactor", "0.7.0"),
      "llm4s-kotlin-api"               -> Meta("Java, Kotlin and Spring", "guide/kotlin", "0.6.0"),
      "llm4s-ktor"                     -> Meta("Java, Kotlin and Spring", "guide/kotlin", NextRelease),
      "llm4s-spring-boot-starter"      -> Meta("Java, Kotlin and Spring", "guide/spring-boot", "0.5.0"),
      "llm4s-spring-ai"                -> Meta("Java, Kotlin and Spring", "guide/spring-ai", "0.6.0"),
      "llm4s-testkit"                  -> Meta("Testing", "guide/testing-with-the-testkit", "0.5.0", Test),
      "llm4s-provider-testkit"         -> Meta("Testing", "guide/writing-a-provider", "0.5.0", Test),
      "llm4s-rag-testkit"              -> Meta("Testing", "guide/vector-store", "1.1.0", Test),
      "llm4s-rag-loader-testkit"       -> Meta("Testing", "guide/writing-a-connector", NextRelease, Test),
      "llm4s-memory-testkit"           -> Meta("Testing", "guide/agents/memory", "1.1.0", Test),
      "llm4s-agent-testkit"            -> Meta("Testing", "guide/agents/contract-suites", "0.5.0", Test),
      "llm4s-doctor"                   -> Meta("Tooling and build", "reference/doctor", "0.6.0", Test),
      "llm4s-repl"                     -> Meta("Tooling and build", "getting-started/repl", "0.6.0"),
      "llm4s-scalafix"                 -> Meta("Tooling and build", "reference/scalafix", "1.0.0", BuildTool),
      "llm4s-bom"                      -> Meta("Tooling and build", "getting-started/installation", "0.5.0", Bom)
    )
  }

  /** One published artifact, as the page lists it. */
  final case class Module(
    artifact: String,
    mavenId: String,
    tier: String,
    otherTiers: Seq[String],
    purpose: String,
    dependsOn: Seq[String],
    optional: Seq[String],
    released: Boolean,
    meta: Meta
  )

  private val TierOrder = Seq("Frozen", "Beta", "Experimental")

  /**
   * The tiers the Package Map of v1-scope.md gives each module. A row's modules are the `llm4s-*` names its target
   * cell gives before any `(` or `;`, so "`llm4s-repl` (...); depends on `llm4s-testkit`" is a row of `llm4s-repl` only.
   */
  def scopeTiers(scope: String): Map[String, Set[String]] = {
    val lines = scope.linesIterator.toVector
    val start = lines.indexWhere(_.matches("""^##\s+Package Map\s*$"""))
    if (start < 0) sys.error("docs/reference/v1-scope.md has no `## Package Map` heading")
    val rows = lines.drop(start + 1).takeWhile(l => !l.startsWith("## ")).filter(_.trim.startsWith("|"))
    val pairs = rows.flatMap { l =>
      val cells = l.trim.stripPrefix("|").stripSuffix("|").split('|').map(_.trim).toSeq
      if (cells.size < 3) Nil
      else {
        val tier = """^\W*(Frozen at 1\.0|Beta|Experimental)\b""".r.findFirstMatchIn(cells(2)).map(_.group(1))
        val head = cells(1).takeWhile(c => c != '(' && c != ';')
        val mods = """`(llm4s-[A-Za-z0-9-]+)`""".r.findAllMatchIn(head).map(_.group(1)).toSeq
        tier.toSeq.flatMap(t => mods.map(_ -> (if (t.startsWith("Frozen")) "Frozen" else t)))
      }
    }
    pairs.groupMap(_._1)(_._2).map { case (m, ts) => m -> ts.toSet }
  }

  /** The catalogue as YAML, or every reason it cannot be written. */
  def render(state: State): Either[Seq[String], String] = {
    val extracted = Project.extract(state)
    val structure = extracted.structure
    val root      = extracted.get(ThisBuild / baseDirectory)

    final case class Proj(
      name: String,
      published: Boolean,
      description: String,
      frozen: Boolean,
      deps: Seq[(String, String)]
    )
    val byRef = structure.allProjectRefs.map { ref =>
      val resolved = Project.getProject(ref, structure).get
      ref.project -> Proj(
        extracted.get(ref / name),
        !scala.util.Try(extracted.runTask(ref / publish / skip, state)._2).getOrElse(false),
        extracted.getOpt(ref / description).getOrElse(""),
        extracted.getOpt(ref / mimaExcludeAnnotations).exists(_.contains("org.llm4s.annotation.Experimental")),
        resolved.dependencies.map(d => (d.project.project, d.configuration.getOrElse("compile->compile")))
      )
    }.toMap
    val sbtPublished = byRef.values.filter(p => p.published && p.name.startsWith("llm4s-")).map(p => p.name -> p).toMap
    val published    = (sbtPublished.keySet ++ PublishedArtifacts.Gradle).toSeq.sorted
    val binary       = extracted.get(ThisBuild / scalaBinaryVersion)

    val scope = scopeTiers(IO.read(root / "docs" / "reference" / "v1-scope.md"))
    val latestRelease = """(?m)^latest_release:\s*"?([0-9][0-9A-Za-z.+-]*)"?\s*$""".r
      .findFirstMatchIn(IO.read(root / "docs" / "_data" / "project.yml"))
      .map(_.group(1))
      .getOrElse(sys.error("docs/_data/project.yml has no `latest_release`"))

    val problems = Seq.newBuilder[String]
    published.filterNot(Metas.contains).foreach { a =>
      problems += s"$a is published but has no entry in ModulesCatalogue.Metas (project/ModulesCatalogue.scala)"
    }
    Metas.keys.toSeq.sorted.filterNot(published.contains).foreach { a =>
      problems += s"ModulesCatalogue.Metas has an entry for $a, which is not published"
    }
    Metas.toSeq.sortBy(_._1).foreach { case (a, m) =>
      if (!m.since.matches("[0-9]+\\.[0-9]+\\.[0-9]+"))
        problems += s"$a: since '${m.since}' is not a release version X.Y.Z (the first on Maven Central)"
      if (!Areas.contains(m.area)) problems += s"$a: area '${m.area}' is not one of ModulesCatalogue.Areas"
      val page = m.guide.stripSuffix("/")
      val docs = root / "docs"
      if (!(docs / s"$page.md").isFile && !(docs / page / "index.md").isFile)
        problems += s"$a: guide page docs/$page(.md|/index.md) does not exist"
    }

    // The page lists each area under a heading of its own, so that other pages can link to it.
    val page = IO.read(root / "docs" / "reference" / "modules.md")
    Areas.foreach { area =>
      val include = "{% include modules-table.md area=\"" + area + "\" %}"
      if (!page.contains(s"## $area\n\n$include"))
        problems += s"docs/reference/modules.md has no `## $area` heading followed by `$include`"
    }

    def compileScoped(conf: String): Option[Boolean] = {
      val mappings = conf.split(';').map(_.trim).filter(_.nonEmpty).map(_.split("->").head.trim)
      if (mappings.exists(c => c == "compile" || c == "runtime")) Some(false)
      else if (mappings.exists(c => c == "provided" || c == "optional")) Some(true)
      else None // test-only
    }

    val modules = published.flatMap { a =>
      Metas.get(a).map { meta =>
        val (purpose, deps, optional) = sbtPublished.get(a) match {
          case Some(p) =>
            val ds = p.deps.flatMap { case (ref, conf) =>
              byRef
                .get(ref)
                .filter(d => sbtPublished.contains(d.name))
                .flatMap(d => compileScoped(conf).map(d.name -> _))
            }.distinct
            (p.description, ds.collect { case (n, false) => n }.sorted, ds.collect { case (n, true) => n }.sorted)
          case None =>
            GradleFacts.get(a) match {
              case Some((d, buildFile)) if (root / buildFile).isFile =>
                val (req, opt) = gradleDependencies(IO.read(root / buildFile))
                (d, req, opt)
              case Some((_, buildFile)) =>
                problems += s"$a: its Gradle build file $buildFile does not exist"
                ("", Nil, Nil)
              case None => ("", Nil, Nil)
            }
        }
        if (purpose.trim.isEmpty || purpose.trim == a) problems += s"$a has no description of its own"
        val frozen = sbtPublished.get(a).exists(_.frozen)
        val tiers  = scope.getOrElse(a, Set.empty) ++ (if (frozen) Set("Frozen") else Set.empty)
        val headline =
          if (frozen) Some("Frozen")
          else TierOrder.filterNot(_ == "Frozen").find(tiers.contains)
        if (headline.isEmpty) problems += s"$a has no tier: no Package Map row of docs/reference/v1-scope.md names it"
        if (!frozen && tiers.contains("Frozen"))
          problems += s"$a: v1-scope.md marks it Frozen but build.sbt has no mimaFrozen call for it"
        val mavenId =
          if (PublishedArtifacts.Unsuffixed(a) || PublishedArtifacts.Gradle.contains(a)) a
          else s"${a}_${PublishedArtifacts.BuildTools.getOrElse(a, binary)}"
        Module(
          a,
          mavenId,
          headline.getOrElse(""),
          TierOrder.filter(t => tiers(t) && !headline.contains(t)),
          purpose.trim,
          deps,
          optional,
          versionLessOrEqual(meta.since, latestRelease),
          meta
        )
      }
    }

    val errors = problems.result()
    if (errors.nonEmpty) Left(errors) else Right(yaml(modules))
  }

  private def q(s: String): String =
    "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
  private def list(xs: Seq[String]): String = xs.map(q).mkString("[", ", ", "]")

  def yaml(modules: Seq[Module]): String = {
    val b = new StringBuilder
    b ++= "# Generated by `sbt generateModulesCatalogue` (project/ModulesCatalogue.scala) from the loaded build and the\n"
    b ++= "# Package Map of docs/reference/v1-scope.md. Do not edit: Quick Checks fails when it differs from the build.\n"
    b ++= "# Rendered by docs/reference/modules.md.\n"
    b ++= s"count: ${modules.size}\n"
    b ++= "areas:\n"
    Areas.foreach { area =>
      val in = modules.filter(_.meta.area == area)
      if (in.nonEmpty) {
        b ++= s"  - name: ${q(area)}\n"
        b ++= s"    modules:\n"
        in.foreach { m =>
          b ++= s"      - artifact: ${q(m.artifact)}\n"
          b ++= s"        maven: ${q(m.mavenId)}\n"
          b ++= s"        tier: ${q(m.tier)}\n"
          b ++= s"        other_tiers: ${list(m.otherTiers)}\n"
          b ++= s"        usage: ${q(m.meta.usage.label)}\n"
          b ++= s"        purpose: ${q(m.purpose)}\n"
          b ++= s"        depends_on: ${list(m.dependsOn)}\n"
          b ++= s"        optional: ${list(m.optional)}\n"
          b ++= s"        since: ${q(m.meta.since)}\n"
          b ++= s"        released: ${m.released}\n"
          b ++= s"        guide: ${q("/" + m.meta.guide)}\n"
        }
      }
    }
    b.toString
  }

  /** `generateModulesCatalogue`: writes docs/_data/modules.yml. */
  val command: Command = Command.command("generateModulesCatalogue") { state =>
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
