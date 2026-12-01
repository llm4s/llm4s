import sbt._

import java.net.URLClassLoader

/**
 * Test tiers for `modules/it`.
 *
 * Each tier names the external thing a suite needs - nothing, a containerised service, a
 * locally built image, a local model server, or a paid API key - and therefore which command
 * and which CI job runs it. Membership is declared by annotating the suite class with the
 * matching tag in `org.llm4s.it.tags`, never by a name pattern in a `testOnly` argument: a
 * suite that matches no pattern is run by nothing and says nothing about it, which is how 11
 * of 18 suites here came to be dead weight (issue #1143).
 *
 * `check` turns that silence into a build failure, in the same spirit as `coveragePolicyCheck`.
 */
object ItTiers {

  val Local        = "org.llm4s.it.tags.Local"
  val Docker       = "org.llm4s.it.tags.Docker"
  val Workspace    = "org.llm4s.it.tags.Workspace"
  val McpReference = "org.llm4s.it.tags.McpReference"
  val Ollama       = "org.llm4s.it.tags.Ollama"
  val Cloud        = "org.llm4s.it.tags.Cloud"

  val all: Seq[String] = Seq(Local, Docker, Workspace, McpReference, Ollama, Cloud)

  /**
   * The `sbt` command that runs one tier: select it by tag in place of the Local-tier default.
   *
   * Only the it project's `-n Local` is removed; every other option stays, among them `-oD` (per-test durations)
   * and the `PerformanceTest` exclusion from `commonSettings` (#3206).
   */
  def alias(tag: String): String =
    s""";set it / Test / test / testOptions := (it / Test / test / testOptions).value.filterNot(_ == Tests.Argument(TestFrameworks.ScalaTest, "-n", "$Local")) :+ Tests.Argument(TestFrameworks.ScalaTest, "-n", "$tag"); it/test"""

  private def simpleName(tag: String): String = tag.split('.').last

  /**
   * Fails unless every discovered suite declares exactly one tier.
   *
   * Reads the tags off the compiled classes rather than the sources, so the check sees what
   * ScalaTest's own tag filtering will see.
   */
  def check(suites: Seq[String], classpath: Seq[File], log: Logger): Unit = {
    // Platform loader as parent: the test classpath supplies ScalaTest and the tag
    // annotations, and sbt's own loader must not shadow either of them.
    val loader = new URLClassLoader(classpath.map(_.toURI.toURL).toArray, ClassLoader.getPlatformClassLoader)
    val rows =
      try
        suites.sorted.map { suite =>
          val tiers = loader
            .loadClass(suite)
            .getAnnotations
            .map(_.annotationType.getName)
            .filter(all.contains)
            .toSeq
          suite -> tiers
        }
      finally loader.close()

    if (rows.isEmpty)
      throw new MessageOnlyException("No integration suites were discovered in modules/it - is the module compiling?")

    val width = rows.map(_._1.length).max
    log.info("Integration test tier per suite:")
    rows.foreach { case (suite, tiers) =>
      val declared = if (tiers.isEmpty) "NO TIER DECLARED" else tiers.map(simpleName).mkString(" + ")
      log.info(s"  ${suite.padTo(width, ' ')}  $declared")
    }

    val untagged = rows.collect { case (suite, Nil) => suite }
    val multiple = rows.collect { case (suite, tiers) if tiers.size > 1 => suite }

    if (untagged.nonEmpty || multiple.nonEmpty) {
      val problems =
        (if (untagged.nonEmpty) Seq(s"No tier declared for: ${untagged.mkString(", ")}") else Nil) ++
          (if (multiple.nonEmpty) Seq(s"More than one tier declared for: ${multiple.mkString(", ")}") else Nil)
      throw new MessageOnlyException(
        s"""${problems.mkString("\n")}
           |Every suite in modules/it must be annotated with exactly one tier tag, or nothing
           |runs it. Add ONE of the following above the class declaration:
           |  @Local      // needs nothing external; runs in the default `sbt test`
           |  @Docker     // needs Postgres/pgvector, Qdrant or Neo4j; `sbt testIntegration`
           |  @Workspace  // needs a built workspace-runner image; `sbt testWorkspace`
           |  @McpReference // needs the MCP reference server at MCP_SERVER_URL; `sbt testMcpReference`
           |  @Ollama     // needs a local Ollama server;  `sbt testOllama`
           |  @Cloud      // needs live provider API keys;  `sbt testSmoke`
           |The tags live in modules/it/src/test/java/org/llm4s/it/tags/ and the tiers are
           |documented in docs/reference/testing-guide.md.""".stripMargin
      )
    }
  }

  private val SearchEnv = """ELASTICSEARCH_TEST_URL|OPENSEARCH_TEST_URL""".r
  // A top-level class declaration, with the annotation lines above it: one chunk of a source file per class.
  private val ClassStart = """(?m)^(?:@\w+[^\n]*\n)*(?:final |abstract |sealed )*class (\w+)""".r

  /**
   * Fails unless the `@SearchEngines` tag is complete: every `@Docker` suite class that reads `ELASTICSEARCH_TEST_URL`
   * or `OPENSEARCH_TEST_URL` carries it, and only `@Docker` suites do. CI skips Elasticsearch and OpenSearch, and runs
   * Integration Tests with `-l` this tag, when a change reaches neither store (#3188), so an untagged suite needing them
   * would fail there for want of its service.
   *
   * Read off the sources, one chunk per top-level class (its annotations and body up to the next class): the service a
   * suite uses is in its text, not its bytecode's annotations. A suite that reads the variable only through a helper
   * defined elsewhere is not seen; read it in the suite.
   */
  def checkSearchTag(sources: Seq[File], log: Logger): Unit = {
    val problems = sources.filter(_.getName.endsWith(".scala")).sortBy(_.getPath).flatMap { f =>
      val text   = IO.read(f)
      val starts = ClassStart.findAllMatchIn(text).toList
      starts.zipWithIndex.flatMap { case (m, i) =>
        // Comments dropped: the next class's Scaladoc (an `export ELASTICSEARCH_TEST_URL=...` line) ends this chunk.
        val chunk = text
          .substring(m.start, if (i + 1 < starts.size) starts(i + 1).start else text.length)
          .replaceAll("(?s)/\\*.*?\\*/", "")
          .replaceAll("(?m)^\\s*//.*$", "")
        val header = chunk.substring(0, chunk.indexOf("class " + m.group(1)))
        val docker = header.linesIterator.exists(_.trim == "@Docker")
        val tagged = header.linesIterator.exists(_.trim == "@SearchEngines")
        val needs  = SearchEnv.findFirstIn(chunk).isDefined
        val name   = m.group(1)
        if (docker && needs && !tagged)
          Some(s"$name (${f.getName}) reads ${SearchEnv.findFirstIn(chunk).get} but is not tagged @SearchEngines")
        else if (tagged && !docker) Some(s"$name (${f.getName}) is tagged @SearchEngines but is not a @Docker suite")
        else None
      }
    }
    if (problems.nonEmpty)
      throw new MessageOnlyException(
        s"""${problems.mkString("\n")}
           |A @Docker suite that needs Elasticsearch or OpenSearch must carry @SearchEngines (org.llm4s.it.tags), and
           |only such a suite may: CI skips those services, and the tagged suites, when a change reaches neither store.""".stripMargin
      )
    log.info("Every @Docker suite that needs Elasticsearch or OpenSearch is tagged @SearchEngines.")
  }
}
