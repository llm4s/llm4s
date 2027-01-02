import sbt._
import sbt.Keys._

/**
 * The tests CI's Windows job runs: `sbt testPlatform`.
 *
 * Windows runs the same JVM as Linux, so a test of pure JVM logic - parsing, a state machine, a provider's JSON -
 * tells nothing new there, and the whole suite took 16-18 minutes on `windows-latest`. Windows runs only the tests
 * that exercise what differs between platforms: file paths, separators, permissions and links; deleting or moving a
 * file that is still open (Windows refuses); spawning a process and how its arguments are parsed; SQLite files and
 * their locks; line endings written to a file; temporary files; the user's home and the environment. Ubuntu's `Test`
 * job still runs everything (`sbt test`).
 *
 * Two lists say which tests those are:
 *
 *  - [[wholeModules]]: modules whose job is platform-facing (the workspace runner, the filesystem and shell tools,
 *    the SQLite stores, speech's external processes, rag's and image's file handling); every suite in them runs,
 *    so a new suite there is covered without anyone deciding it.
 *  - [[suites]]: the platform-facing suites of modules that are otherwise pure logic. A name may be a glob
 *    (`org.llm4s.assistant.*`), as `testOnly` takes it. `testPlatform` fails when a name matches no suite of its
 *    module, so a renamed or deleted suite cannot drop out of the Windows run silently.
 *
 * `scripts/check-platform-tests.sh` (Quick Checks) keeps the lists honest from the other side: every main source
 * file that touches one of those platform APIs must be listed in `scripts/platform-sensitive-sources.txt` with the
 * module or suite here that tests it on Windows. It reads these lists from the build model (`dumpBuildModel`).
 *
 * `sbt testPlatform` runs both lists in full. `sbt "testPlatform rag core"` runs only the named projects' entries (a
 * whole module's suites, a module's named suites) and their checks: CI's Windows job passes the listed projects that a
 * pull request's platform-sensitive change reaches (`windows_modules` from scripts/ci-changes.sh, #3187), and no name,
 * so everything, on the nightly run. A name in neither list fails, rather than running nothing.
 */
object PlatformTests {

  val testPlatform =
    inputKey[Unit](
      "Runs only the tests that exercise platform-specific behaviour, as CI's Windows job does; given project names, " +
        "only those projects' entries"
    )

  val wholeModules: Seq[String] = Seq(
    "workspaceShared",
    "workspaceRunner",
    "workspaceClient",
    "agentTools",
    "agentCheckpointSqlite",
    "memory",
    "memoryTestkit",
    "speech",
    "image",
    "ragCore"
  )

  val suites: Seq[(String, Seq[String])] = Seq(
    "core" -> Seq(
      "org.llm4s.util.process.ProgramResolverSpec",
      "org.llm4s.config.ProgramSearchLoaderSpec",
      "org.llm4s.util.process.CommandTokenizerSpec",
      "org.llm4s.llmconnect.ProviderExchangeSinkSpec",
      "org.llm4s.llmconnect.provider.ProviderExchangeRecorderSpec",
      "org.llm4s.config.ProviderExchangeLoggingGuideCoreSpec",
      "org.llm4s.config.ProviderExchangeLoggingConfigLoaderSpec",
      "org.llm4s.config.ProviderAuthConfigSpec",
      "org.llm4s.llmconnect.auth.IdentityTokenProviderSpec",
      "org.llm4s.llmconnect.auth.ApiKeyProviderSpec",
      "org.llm4s.config.ApiKeyFileConfigSpec",
      "org.llm4s.config.SharedApiKeyFileSpec",
      "org.llm4s.model.ModelRegistryServiceSpec",
      "org.llm4s.http.Llm4sHttpClientSpec",
      // a connection a full queue has no room for: Windows refuses it, Linux drops it (#4319)
      "org.llm4s.http.HttpTimeoutSemanticsSpec",
      "org.llm4s.util.PrivateSqliteFileSpec"
    ),
    "agent" -> Seq(
      "org.llm4s.assistant.*",
      "org.llm4s.agent.harness.HostFileBackendSpec",
      "org.llm4s.agent.harness.StandingFilesGuardSpec"
    ),
    "agentTestkit" -> Seq(
      "org.llm4s.agent.testkit.HostFileBackendContractSpec",
      "org.llm4s.agent.testkit.HostFileBackendReplaySpec"
    ),
    // a golden set's JSONL file, written with \n line endings and read back with CRLF ones, and a run record written
    // into directories it creates, beside the target and moved onto it; output and judge cache entries written the same
    // way, a cassette recorded and replayed under a full run, and a baseline, record and JUnit report written by
    // EvalSuite into directories it creates (#3431)
    "llm4sEval" -> Seq(
      "org.llm4s.eval.DatasetFileSpec",
      "org.llm4s.eval.EvalRunGoldenSpec",
      "org.llm4s.eval.EvalCacheSpec",
      "org.llm4s.eval.CassetteReplaySpec",
      "org.llm4s.eval.JUnitReportSpec",
      "org.llm4s.eval.EvalSuiteSpec"
    ),
    // the cassette file CassetteHttpClient writes and rewrites after each recorded exchange (#459)
    "testkit" -> Seq("org.llm4s.testkit.CassetteHttpClientSpec"),
    // SQLite files: the file-backed stores' contract suites (#3000)
    "ragTestkit" -> Seq(
      "org.llm4s.vectorstore.testkit.FileSQLiteVectorStoreContractSpec",
      "org.llm4s.vectorstore.testkit.FileSQLiteKeywordIndexContractSpec",
      "org.llm4s.vectorstore.testkit.FileTrigramSQLiteKeywordIndexContractSpec"
    ),
    "knowledgegraph" -> Seq(
      "org.llm4s.knowledgegraph.storage.JsonGraphStoreSpec",
      "org.llm4s.knowledgegraph.storage.JsonGraphStoreTest",
      "org.llm4s.knowledgegraph.storage.JsonGraphStoreContractSpec",
      "org.llm4s.knowledgegraph.EdgeIdentitySpec"
    ),
    "mcp" -> Seq(
      "org.llm4s.mcp.StdioTransportConcurrencySpec",
      "org.llm4s.mcp.MCPCancellationSpec",
      "org.llm4s.mcp.MCPErrorPathsSpec",
      "org.llm4s.mcp.PayloadLogSpec",
      "org.llm4s.mcp.StdioStderrDrainSpec",
      "org.llm4s.mcp.MCPClientImplSpec",
      "org.llm4s.mcp.MCPSessionRecoverySpec",
      "org.llm4s.mcp.MCPClosedTransportSpec",
      "org.llm4s.mcp.StdioEnvironmentSpec",
      "org.llm4s.mcp.StdioProcessLifecycleSpec",
      "org.llm4s.mcp.MCPStdioServerSpec",
      "org.llm4s.mcp.MCPStdioServerProcessSpec",
      "org.llm4s.mcp.MCPClientCancelNotificationSpec"
    ),
    // a real SQLite file, opened again as a restarted process does (#4499)
    "javaApi" -> Seq("org.llm4s.javaapi.JCheckpointersSpec"),
    "anthropic" -> Seq(
      "org.llm4s.llmconnect.provider.AnthropicWorkloadIdentitySpec",
      "org.llm4s.llmconnect.provider.AnthropicApiKeyFileSpec"
    ),
    "openai" -> Seq(
      "org.llm4s.llmconnect.provider.OpenAIWorkloadIdentitySpec",
      "org.llm4s.llmconnect.provider.OpenAIApiKeyFileSpec"
    ),
    "openaiCompatible" -> Seq(
      "org.llm4s.llmconnect.provider.OpenAICompatibleApiKeyFileSpec",
      "org.llm4s.llmconnect.provider.OpenAICompatibleWorkloadIdentitySpec",
      "org.llm4s.config.OpenAICompatibleListModelsWorkloadIdentitySpec",
      "org.llm4s.llmconnect.provider.ProviderExchangeLoggingGuideSpec"
    ),
    "gemini" -> Seq(
      "org.llm4s.llmconnect.provider.VertexAIAuthProviderSpec",
      "org.llm4s.llmconnect.provider.GcloudAdcLocationSpec",
      "org.llm4s.llmconnect.provider.GeminiApiKeyFileSpec"
    ),
    "watsonx" -> Seq("org.llm4s.llmconnect.provider.WatsonXApiKeyFileSpec"),
    "jev"     -> Seq("org.llm4s.config.JevApiKeyFileSpec"),
    // the SQLite file the example creates, fills, reopens, clears and deletes
    "samples" -> Seq("org.llm4s.samples.memory.SQLiteMemoryExampleSpec"),
    // The default model directory under the user's home, and a `~` in a section's modelDir (#2284).
    "jlama" -> Seq(
      "org.llm4s.llmconnect.provider.JlamaConfigSpec",
      "org.llm4s.llmconnect.provider.Llm4sJlamaModuleSpec"
    ),
    "configPolicy" -> Seq("org.llm4s.configpolicy.CheckPoliciesSourceSpec"),
    // The file tracing mode creates its directory and appends trace files under a file lock (#2948).
    "traceOpentelemetry" -> Seq("org.llm4s.trace.FileTracingSpec"),
    "doctor" -> Seq(
      "org.llm4s.doctor.DoctorSpec",
      "org.llm4s.doctor.DoctorClassLoaderSpec"
    ),
    // The offline example's own Windows code: `/` in the paths it lists, and deleting classes it has loaded (#4524).
    "workspaceSamples" -> Seq("org.llm4s.samples.workspace.ScalaFixerOfflineExampleSpec"),
    // `it` holds integration suites by tier. Only `@Local` ones (no Docker, model server or API key) belong here, as
    // in `sbt test`; of those, the vision clients' file-encoding paths create, write, read and delete temp files.
    // The other Local suites (OpenTelemetry, MCP, smoke contract, OkHttp classpath, tier helpers) are pure logic or
    // loopback HTTP and stay on ubuntu.
    "it" -> Seq(
      "org.llm4s.imageprocessing.provider.OpenAIVisionClientTest",
      "org.llm4s.imageprocessing.provider.AnthropicVisionClientTest"
    )
  )

  /** The tier filter `sbt test` applies to `it` (`it / Test / test / testOptions`), which `testOnly` does not apply. */
  private val itLocalTag = "org.llm4s.it.tags.Local"

  /**
   * `testPlatform`, defined on the root project. Every selected module's tests are started together, as `sbt test`
   * starts them, rather than one command after another. `excludeTag` is left out of the named suites as `sbt test`
   * leaves it out of every module (`testOnly` does not apply `Test / test / testOptions`).
   */
  def settings(excludeTag: String): Seq[Def.Setting[?]] = Seq(
    testPlatform / aggregate := false,
    testPlatform := Def.inputTaskDyn {
      val only    = Def.spaceDelimited("<project>").parsed.distinct
      val unknown = only.filterNot((wholeModules ++ suites.map(_._1)).toSet)
      if (unknown.nonEmpty)
        throw new MessageOnlyException(
          s"testPlatform: ${unknown.mkString(", ")} is in neither list of project/PlatformTests.scala (wholeModules, " +
            "suites), so it would run nothing"
        )
      val selected: String => Boolean = if (only.isEmpty) _ => true else only.toSet
      val chosen                      = suites.filter { case (m, _) => selected(m) }
      val checks = unmatchedSuitesCheck(chosen) +: (if (chosen.exists(_._1 == "it")) Seq(itTierCheck) else Nil)
      Def
        .task(())
        .dependsOn(
          (checks ++ (wholeModules
            .filter(selected)
            .map(m => (LocalProject(m) / Test / testFull).map(_ => ()): Def.Initialize[Task[Unit]]) ++
            chosen.map { case (m, names) =>
              // `it` is also restricted to its Local tier, so a suite retagged to Docker/Cloud drops out, not runs.
              val tier = if (m == "it") s" -n $itLocalTag" else ""
              (LocalProject(m) / Test / testOnly).toTask(names.mkString(" ", " ", s" -- -l $excludeTag$tier"))
            }))*
        )
    }.evaluated
  )

  /**
   * Fails when a listed `it` suite does not carry the `@Local` annotation. `-n Local` keeps non-Local suites off
   * Windows, but a suite retagged to Docker/Cloud would then run nothing while `testPlatform` stayed green, so the
   * retag must be answered here: move the suite out of the list, or restore its tier.
   */
  private def itTierCheck: Def.Initialize[Task[Unit]] = Def.task {
    val names   = suites.filter(_._1 == "it").flatMap(_._2)
    val defined = (LocalProject("it") / Test / definedTestNames).value
    val conv    = fileConverter.value
    val urls    = (LocalProject("it") / Test / fullClasspath).value.map(a => conv.toPath(a.data).toUri.toURL).toArray
    val loader  = new java.net.URLClassLoader(urls, null)
    val listed  = defined.filter(d => names.exists(n => GlobFilter(n).accept(d)))
    try {
      val notLocal = listed.filterNot { d =>
        loader.loadClass(d).getAnnotations.exists(_.annotationType.getName == itLocalTag)
      }
      if (notLocal.nonEmpty)
        throw new MessageOnlyException(
          s"testPlatform: these `it` suites in project/PlatformTests.scala are not @Local, so `-n Local` would " +
            s"run nothing for them on Windows: ${notLocal.mkString(", ")}. Remove them from the list or restore @Local."
        )
    } finally loader.close()
  }

  /** Fails when a name in [[suites]] matches none of its module's suites, which `testOnly` would run as nothing. */
  private def unmatchedSuitesCheck(chosen: Seq[(String, Seq[String])]): Def.Initialize[Task[Unit]] = {
    val unmatched: Def.Initialize[Task[Seq[Seq[String]]]] = chosen.map { case (m, names) =>
      Def.task {
        val defined = (LocalProject(m) / Test / definedTestNames).value
        names.filterNot(n => defined.exists(GlobFilter(n).accept)).map(n => s"$m: $n")
      }
    }.join
    Def.task {
      val missing = unmatched.value.flatten
      if (missing.nonEmpty)
        throw new MessageOnlyException(
          s"testPlatform: these names in project/PlatformTests.scala match no suite of their module, so Windows " +
            s"would not run them (renamed or deleted?): ${missing.mkString(", ")}"
        )
    }
  }
}
