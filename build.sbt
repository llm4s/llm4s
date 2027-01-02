import sbt.Keys._
import scoverage.ScoverageKeys._
import Common._
import Coverage.{ coverageDisabled, coverageFloor, coveragePolicy }

// sbt 2: sbt-ci-release no longer brings sbt-git (and its JGit worktree problem), so sbt 1's
// `useReadableConsoleGit` workaround is gone; sbt-dynver uses the git CLI.

inThisBuild(
  List(
    scalaVersion     := scala3,
    organization     := "org.llm4s",
    organizationName := "llm4s",
    versionScheme    := Some("early-semver"),
    // The documentation site. The organization keeps the GitHub organization page, which the POM's
    // `<organization><url>` shows; both used to be the organization page.
    homepage             := Some(uri("https://llm4s.org")),
    organizationHomepage := Some(uri("https://github.com/llm4s/")),
    licenses             := List("MIT" -> uri("https://mit-license.org/")),
    developers := List(
      Developer(
        "rorygraves",
        "Rory Graves",
        "rory.graves@fieldmark.co.uk",
        uri("https://github.com/rorygraves")
      )
    ),
    // Publish to Sonatype Central Portal via staging
    ThisBuild / publishTo := {
      val centralSnapshots = "https://central.sonatype.com/repository/maven-snapshots/"
      if (isSnapshot.value) Some("central-snapshots".at(centralSnapshots))
      else localStaging.value
    },
    pgpPublicRing := file("/tmp/public.asc"),
    pgpSecretRing := file("/tmp/secret.asc"),
    pgpPassphrase := sys.env.get("PGP_PASSPHRASE").map(_.toArray),
    // Scaladex associates an artifact with a repository by the POM's `scm` element and supports only public
    // GitHub repositories (https://github.com/scalacenter/scaladex#how-it-works): a plain `https` repository URL
    // without a trailing slash is the form it parses most simply.
    scmInfo := Some(
      ScmInfo(
        uri("https://github.com/llm4s/llm4s"),
        "scm:git:https://github.com/llm4s/llm4s.git"
      )
    ),
    version := {
      dynverGitDescribeOutput.value match {
        case Some(out) if !out.isSnapshot() =>
          out.ref.value.stripPrefix("v")
        case Some(out) =>
          val baseVersion = out.ref.value.stripPrefix("v")
          s"$baseVersion+${out.commitSuffix.mkString("", "", "")}-SNAPSHOT"
        case None =>
          "0.0.0-UNKNOWN"
      }
    },
    // Coverage floors are per-module, never inherited: every project must declare either
    // `coverageFloor(n)` or `coverageDisabled` (see project/Dependencies.scala -> Coverage).
    // This build-level default is the "no decision made" marker that `coveragePolicyCheck`
    // fails on, so a newly carved module cannot silently inherit somebody else's threshold.
    ThisBuild / coveragePolicy       := Coverage.Policy.Undeclared,
    ThisBuild / coverageHighlighting := true,
    ThisBuild / coverageExcludedPackages := Seq(
      "org\\.llm4s\\.runner\\..*",
      // The deploy service's entry point starts a server and exits; the routes, the check and the
      // configuration behind it are measured, and the image smoke test in deploy-staged.yml runs it.
      "org\\.llm4s\\.deploy\\.DeployServiceMain",
      // The reference apps' entry points read the command line, load the provider and serve until stopped; the
      // routes and servers behind them are measured on ephemeral ports.
      "org\\.llm4s\\.examples\\.http\\..*Main",
      "org\\.llm4s\\.samples\\..*",
      "org\\.llm4s\\.workspace\\..*"
    ).mkString(";"),
    ThisBuild / (coverageReport / aggregate) := false,
    // --- scalafix ---
    ThisBuild / scalafixDependencies += "ch.epfl.scala" %% "scalafix-rules" % "0.12.1",
    // Never on compile, locally or in CI (#3207): Quick Checks runs `scalafixAll --check` once, and scalafix inside
    // every CI job's compile only put a scalafix pass on each job's critical path. Locally the pre-commit hook and
    // `sbt scalafixAll` check it. `semanticdbEnabled` (commonSettings) does not depend on this setting.
    ThisBuild / scalafixOnCompile := false
  )
)

// ---- Handy aliases ----
addCommandAlias("cov", ";clean;coverage;test;coverageAggregate;coverageReport;coverageOff")
addCommandAlias("covReport", ";clean;coverage;test;coverageReport;coverageOff")
addCommandAlias("buildAll", ";clean;compile;test")
addCommandAlias("publishAll", ";clean;publish")
addCommandAlias("testAll", ";test")
addCommandAlias(
  "cleanTestAll",
  ";clean;testAll"
)
addCommandAlias(
  "cleanTestAllAndFormat",
  ";scalafmtAll;cleanTestAll"
)
addCommandAlias("compileAll", ";compile")
// The layered redaction's differential corpus (#1965): leaks per layer, A and B1 must be zero. On demand, not a CI gate.
addCommandAlias("redactionCorpus", "core/Test/runMain org.llm4s.util.RedactionCorpus")
addCommandAlias("chatTuiDemo", "samples/runMain org.llm4s.samples.chat.tui.ChatTuiMain")
// The local Jlama sample (#2284) in a forked JVM, which `samples / run / javaOptions` gives the flags Jlama's Vector API
// needs. The other samples run in sbt's own JVM, so the fork is set for this run only.
addCommandAlias(
  "localJlamaDemo",
  "; set samples / run / fork := true; samples/runMain org.llm4s.samples.basic.LocalJlamaExample"
)
addCommandAlias(
  "testFast",
  """;set core / Test / testOptions += Tests.Argument(TestFrameworks.ScalaTest, "-l", "org.llm4s.tags.SlowTest"); test"""
)
// ---- Performance tier ----
// Tests tagged `org.llm4s.testutil.PerformanceTest` check that an operation's cost grows linearly with its input
// (`LinearTime.assertLinear`). `sbt test` excludes the tag (see `commonSettings`); this runs only the tagged tests, in
// the modules that have them: a `testOnly` across the whole build compiled every module's tests to run tests in two.
// scripts/check-performance-tests.sh (Quick Checks) fails when a test elsewhere uses the tag, so a module whose tests
// start using it is added here. CI runs it in the ubuntu-only `Performance tests` job (pull requests whose change
// reaches core's, agent's or rag-core's tests, and nightly). `sbt "testPerformanceOnly agent"` runs only the named
// projects of this list, as CI does for the ones a pull request reaches (#3187); a name not listed fails.
lazy val PerformanceTestTag      = "org.llm4s.tags.PerformanceTest"
lazy val performanceTestProjects = Seq("core", "agent", "ragCore")
addCommandAlias(
  "testPerformance",
  performanceTestProjects.map(p => s"$p/testOnly -- -n $PerformanceTestTag").mkString(";", ";", "")
)
Global / commands += Command.args("testPerformanceOnly", "<project>+") { (state, args) =>
  val unknown = args.filterNot(performanceTestProjects.contains)
  if (args.isEmpty || unknown.nonEmpty) {
    state.log.error(
      s"testPerformanceOnly: name projects of performanceTestProjects (build.sbt): ${unknown.mkString(", ")}"
    )
    state.fail
  } else args.distinct.toList.map(p => s"$p/testOnly -- -n $PerformanceTestTag") ::: state
}

// ---- Docs tier ----
// Suites annotated `@org.llm4s.tags.DocsSpec` (core's src/test/java) read docs/: a guide's code blocks, links or tables
// tested against the code. A pull request that changes docs and no code skips CI's test jobs and runs only these, with
// `sbt testDocs`, in the modules that have them. scripts/check-docs-tests.sh (Quick Checks) fails when a suite reads
// docs/ without the tag, or a module with tagged suites is missing here. `sbt test` runs them as before.
lazy val DocsSpecTag = "org.llm4s.tags.DocsSpec"
lazy val docsTestProjects = Seq(
  "agentTools",
  "capabilities",
  "core",
  "examplesHttp",
  "javaApi",
  "javaRag",
  "jev",
  "llm4sPekko",
  "llm4sSttp",
  "mcp",
  "memory",
  "observabilityMicrometer",
  "openaiCompatible",
  "ragCore",
  "reactor",
  "samples",
  "schemaDerivation",
  "schemaIron",
  "springBootStarter"
)
addCommandAlias("testDocs", docsTestProjects.map(p => s"$p/testOnly -- -n $DocsSpecTag").mkString(";", ";", ""))

// ---- Tiered test aliases ----
// Every suite in `modules/it` declares its tier by class annotation (see project/ItTiers.scala);
// `it/itTierCheck` fails the build if one declares none. Each alias selects a tier by tag, so a
// new suite lands in a tier that actually runs instead of matching no `testOnly` pattern.
//
//   sbt test             Tier 1 - unit tests plus the `@Local` suites in modules/it
//   sbt testIntegration  Tier 2 - `@Docker`: needs Postgres/pgvector, Qdrant, Neo4j
//   sbt testWorkspace    Tier 2 - `@Workspace`: needs a built workspace-runner image + Docker
//   sbt testMcpReference Tier 2 - `@McpReference`: needs the MCP reference server at MCP_SERVER_URL
//   sbt testOllama       Tier 3 - `@Ollama`: needs a local Ollama with `qwen2.5:0.5b` pulled
//   sbt testSmoke        Tier 4 - `@Cloud`: real provider APIs, real money
//
// The aliases swap the it project's `-n Local` for their own tag in `it / Test / test / testOptions` (a second `-n`
// would intersect to nothing) and keep every other option: `-oD` and the `PerformanceTest` exclusion (#3206).
addCommandAlias("testIntegration", ItTiers.alias(ItTiers.Docker))
addCommandAlias("testWorkspace", ItTiers.alias(ItTiers.Workspace))
addCommandAlias("testMcpReference", ItTiers.alias(ItTiers.McpReference))
addCommandAlias("testOllama", ItTiers.alias(ItTiers.Ollama))
addCommandAlias("testSmoke", ItTiers.alias(ItTiers.Cloud))

// ---- binary compatibility (MiMa) ----
// MiMa compares a module with the artifact of the same name in a previous release. The baseline is 1.0.0 (#1281),
// for the frozen modules (`llm4s-agent` included) only: `mimaPreviousArtifacts` names each one's 1.0.0 artifact and
// `sbt mimaReportBinaryIssues` fails on a binary-incompatible change to it. It was 0.7.0, the first baseline, until
// 1.0.0 was on Maven Central; 1.0.0 needed no filter against it. No earlier release is a baseline:
// 0.4.1 is a single `llm4s-core` of the pre-modularisation code (#1126 moved every package this check would
// cover), and 0.5.0, 0.5.1 and 0.6.0 were published while the designs were still changing. See
// docs/reference/api-stability.md.
val mimaBaselineVersion: Option[String] = Some("1.0.0")

// The baseline is per module (#2355): a frozen module listed here is compared with its own release instead of
// `mimaBaselineVersion`. `Some("X.Y.Z")` gives it a different baseline, for example a later one for `llm4s-agent`
// once its runtime is final (docs/rfcs/0001-agent-baseline.md); `None` holds it back with no baseline while the
// others have one. The key is the artifact name passed to `mimaFrozen`. Empty for now: every frozen module shares
// `mimaBaselineVersion`. scripts/mima-dry-run.sh reads and rewrites these entries, so keep each one a literal
// `"llm4s-<name>" -> None` or `"llm4s-<name>" -> Some("X.Y.Z")`.
val mimaBaselineOverrides: Map[String, Option[String]] = Map.empty

// The release `module` (an artifact name) is compared with, if any.
def mimaBaselineOf(module: String): Option[String] = mimaBaselineOverrides.getOrElse(module, mimaBaselineVersion)

// `module` is the artifact name (the project's `name`). Apply this to frozen modules only.
// A type annotated `@Experimental` (org.llm4s.annotation, a runtime-retained Java annotation) is outside the
// freeze, so MiMa skips it: no hand-written `ProblemFilters.exclude` per type. scripts/mima-dry-run.sh checks
// that this works, and that a `@Stable` type is still reported.
def mimaFrozen(module: String) = Seq(
  mimaPreviousArtifacts := mimaBaselineOf(module).map(v => "org.llm4s" %% module % v).toSet,
  mimaFailOnNoPrevious  := false,
  mimaExcludeAnnotations += "org.llm4s.annotation.Experimental"
)

// ---- shared settings ----
lazy val commonSettings = Seq(
  // The one-sentence POM description of each published module (project/PomDescriptions.scala).
  description := PomDescriptions.of(name.value),
  // Modules outside the frozen set have no baseline; keep MiMa quiet for them.
  mimaFailOnNoPrevious    := false,
  Compile / scalacOptions := scalacOptionsForVersion(scalaVersion.value),
  Test / scalacOptions    := scalacOptionsForVersion(scalaVersion.value),
  // The Java sources (core's annotations, java-api's value types and enums) at the same JDK 21 bytecode level as the
  // Scala ones (`Common.javaRelease`, #1493), whichever JDK runs the build.
  javacOptions ++= Seq("--release", javaRelease),
  // sbt 1's default: a forked JVM runs its suites one after another. sbt 2 runs them in parallel by default
  // (`testForkedParallel` true), which put the LinearTime hang guards beside other suites and failed one (#3191);
  // CI's parallelism is whole forked groups (TestConcurrency), as before.
  Test / testForkedParallel := false,
  // sbt 2 runs a forked test JVM as a worker (#3191): its `java.class.path` is the worker's own three jars, and the test
  // classpath is a class loader's. A test that starts another JVM on the test classpath (a cross-process or stdio
  // spec) reads it from this file, named by `llm4s.test.classpathFile`; a file, not a property holding the classpath,
  // so the forked JVM's command line stays under Windows' limit. The option only names the file, so reading
  // `Test / javaOptions` (generateCiGraph, dumpBuildModel) compiles nothing; the file is written when the test loader
  // is built, which every test task (test, testFull, testOnly) does and which needs the classpath anyway.
  Test / javaOptions += s"-Dllm4s.test.classpathFile=${(crossTarget.value / "test-classpath.txt").getAbsolutePath}",
  Test / testLoader := Def.uncached {
    val conv = fileConverter.value
    IO.write(
      crossTarget.value / "test-classpath.txt",
      (Test / fullClasspath).value
        .map(a => conv.toPath(a.data).toAbsolutePath.toString)
        .mkString(java.io.File.pathSeparator)
    )
    (Test / testLoader).value
  },
  // No `-Wconf` for `doc`: Scala 3's Scaladoc skips `-Wconf` and `-Werror` ("Skipping unused scalacOptions"), so
  // they can neither silence nor fail a Scaladoc warning. CI's ScalaDoc job fails on a warning in an llm4s source
  // with scripts/check-scaladoc-warnings.sh instead (#1967).
  semanticdbEnabled                  := true,
  Test / scalafix / unmanagedSources := Seq.empty,
  // The -javadoc.jar is a pointer to the site's unified Scaladoc (https://llm4s.org/scaladoc/), not this module's own
  // Scaladoc, which repeated ~6 MB of Scaladoc's static assets in every jar: the 0.6.0 javadoc jars were 165 MB of a
  // 193 MB upload, over Sonatype's monthly release-size limit. Maven Central requires the jar, not its content. Setting
  // the mappings means packaging (and so `publish` and `ci-release`) never runs `Compile / doc`; `sbt doc` and
  // `sbt docs/doc` still build the Scaladoc. `javadocJarCheck` fails CI when a published module's javadoc jar is
  // missing or is not the pointer. See project/JavadocPointer.scala.
  Compile / packageDoc / publishArtifact := true,
  Compile / packageDoc / mappings := {
    val conv = fileConverter.value
    JavadocPointer
      .mappings(
        target.value / "javadoc-pointer",
        if (crossPaths.value) s"${moduleName.value}_${scalaBinaryVersion.value}" else moduleName.value,
        version.value
      )
      .map { case (f, n) => (conv.toVirtualFile(f.toPath): xsbti.HashedVirtualFileRef) -> n }
  },
  // Disable test Scaladoc generation during publish (not needed, saves memory in CI)
  Test / packageDoc / publishArtifact := false,
  Test / doc / sources                := Seq.empty,
  // `-oD`: print each test's duration, so a slow test (or a platform that is slow at one thing,
  // such as Windows refusing a loopback connection) shows up in the log, locally and in CI.
  Test / testOptions += Tests.Argument(TestFrameworks.ScalaTest, "-oD"),
  // The performance tier (`sbt testPerformance`): tests tagged `PerformanceTest` measure how an operation's cost
  // grows with its input, which is the same on every platform, so `test` - CI's ubuntu and Windows jobs and the
  // coverage run - leaves them out (#1932). Scoped to `test`, as `it`'s tier filter is, so that `testOnly` of a named
  // suite still runs all of it, and so that `testPerformance` can select the tag with `testOnly -- -n`.
  Test / test / testOptions += Tests.Argument(TestFrameworks.ScalaTest, "-l", PerformanceTestTag),
  // The DocsSpec tag annotation (see `docsTestProjects`) is compiled into the tests of every module that uses it, so
  // tagging a suite needs no dependency on core's tests. Core has it in its own test sources.
  Test / unmanagedSources ++= {
    val id = thisProject.value.id
    if (docsTestProjects.contains(id) && id != "core")
      Seq((LocalRootProject / baseDirectory).value / "modules/core/src/test/java/org/llm4s/tags/DocsSpec.java")
    else Nil
  },
  // Published modules log through `slf4j-api` only. Choosing a logging backend is the
  // application's decision: `logback-classic` and the `log4j-to-slf4j` bridge used to be compile
  // dependencies here, so every llm4s artifact put them on its users' classpath - a second
  // backend for an application on log4j2, and a conflict with `log4j-core` (#1133). They are
  // test-scoped here, for test output and the specs that attach a logback appender, and
  // `appLogging` adds them to the unpublished applications. `monocle` (imported nowhere) and
  // `fansi` (only `assistant` used it; since dropped in #3928) were dropped from this list at the same time.
  libraryDependencies ++= Seq(
    Deps.upickle,
    Deps.slf4jApi,
    Deps.scalatest               % Test,
    Deps.scalamock               % Test,
    Deps.scalatestplusScalacheck % Test,
    Deps.logback                 % Test,
    Deps.log4jToSlf4j            % Test,
    Deps.config,
    Deps.pureConfig
  )
)

// The logging backend for the projects that are applications rather than libraries - samples,
// the workspace runner, the config-policy CLI and the benchmarks. None of them is published.
lazy val appLogging = libraryDependencies ++= Seq(Deps.logback, Deps.log4jToSlf4j)

// `Deps.postgres`, `Deps.sqlite` and `Deps.hikariCP` used to live in `commonSettings`, which
// put a JDBC driver and a connection pool on every module's classpath - including modules
// with no database code at all. Slice 2 (#1129) needs core to shed HikariCP and Postgres, and
// a shared default is not something core can shed on its own. They are now declared by the
// projects that actually open a connection: `rag`, `memory`, `memoryPostgres`, and the
// workspace projects that already declared them explicitly.

// `coveragePolicy` is read reflectively by `coveragePolicyCheck` (via Project.extract),
// so sbt's unused-setting lint cannot see the use.
Global / excludeLintKeys += coveragePolicy

// How many forked test JVMs run at once (#3208): `-Dllm4s.testForks=N` or `LLM4S_TEST_FORKS`, else one, sbt's default.
// The coverage legs set three; `core`, `agent` and `agentCheckpointSqlite`, most of their legs' test time, split their
// suites into that many JVMs (`TestConcurrency.split`).
Global / concurrentRestrictions := TestConcurrency.restrictions

// sbt 2's disk cache (#3191): CI restores and saves it per job kind (.github/actions/compiled-output), which points it
// at a directory of its own with LLM4S_SBT_CACHE. Elsewhere it is sbt's default, the user's cache directory.
Global / localCacheDirectory := sys.env
  .get("LLM4S_SBT_CACHE")
  .filter(_.nonEmpty)
  .map(file)
  .getOrElse((Global / localCacheDirectory).value)

// ---- published artifact check ----
// A module can ship without a stability tier or an install line, because nothing connects what the
// build publishes to the docs that name it. See project/PublishedArtifacts.scala.
@transient lazy val publishedArtifactsCheck = taskKey[Unit](
  "Fail the build if a published llm4s-* artifact is not named in v1-scope.md and the module catalogue (docs/_data/modules.yml), or has no POM description of its own"
)
// The `docs` project's `docs/doc` is the site's one Scaladoc tree, from the sources it borrows (see `docs` below). A
// published module missing from that list vanishes from the site silently; this fails instead. CI's ScalaDoc job used to
// catch it by running `doc` on every module besides `docs/doc`.
@transient lazy val docsSourcesCheck = taskKey[Unit](
  "Fail the build if a published module's sources are not in the docs project's aggregate Scaladoc"
)
// What a release must put on Maven Central, one `artifact <id>`, `gradle <id>`, `bom <id>` or `stub <id>` per line,
// for scripts/verify-release.sh. Run it with `sbt -error listPublishedArtifacts`. `gradle` lines are the artifacts
// release.yml publishes from a Gradle build (llm4s-kotlin-api), see PublishedArtifacts.Gradle.
@transient lazy val listPublishedArtifacts = taskKey[Unit](
  "Print the Maven coordinates a release must publish: artifact lines, then Gradle-built artifacts, the BOM and relocation stub lines"
)
// The BOM (`org.llm4s:llm4s-bom`) lists every published artifact. It is generated from the same project list
// as `listPublishedArtifacts`; this check fails when the generated POM disagrees. See project/Bom.scala.
// docs/_data/capabilities.yml and docs/_data/tested-versions.yml, rendered by docs/reference/compatibility-matrix.md
// (#2290): the first from the provider descriptors discovery finds (org.llm4s.samples.docs.CapabilityMatrix), the
// second from `Versions`, `Common` and the CI workflow (project/CompatibilityMatrix.scala). CI runs it and fails when the
// committed files differ.
@transient lazy val generateCompatibilityMatrix = taskKey[Unit](
  "Write docs/_data/capabilities.yml (from the discovered provider descriptors) and docs/_data/tested-versions.yml (from the build)"
)
// docs/reference/configuration-keys.md (#3774): every llm4s.* key a module's reference.conf defines, with its type,
// default, variables, artifact and comment. Quick Checks runs it and fails when the committed page differs; see
// project/ConfigKeys.scala and scripts/check-config-keys.sh.
@transient lazy val generateConfigKeys = taskKey[Unit](
  "Write docs/reference/configuration-keys.md from every module's reference.conf"
)
// Every published module's -javadoc.jar is the pointer to https://llm4s.org/scaladoc/. See project/JavadocPointer.scala.
@transient lazy val javadocJarCheck = taskKey[Unit](
  "Fail the build if a published module ships no -javadoc.jar, or one that is not the small pointer to the site's Scaladoc"
)
@transient lazy val bomCheck = taskKey[Unit](
  "Fail the build if the generated llm4s-bom does not list exactly the artifacts the build publishes"
)
// Every published POM carries what Maven Central requires (name, description, URL, licence, developer, SCM) and the
// `<scm>` URL Scaladex associates artifacts with (#1455). It reads the generated POMs. See project/PomMetadata.scala.
@transient lazy val pomMetadataCheck = taskKey[Unit](
  "Fail the build if a published POM lacks a description, https URL, licence, developer or the llm4s/llm4s GitHub scm"
)
// The same check on POM files given by path, for example a released POM downloaded from Maven Central:
// `sbt "pomMetadataCheckFiles llm4s-core_3-0.5.0.pom"`.
lazy val pomMetadataCheckFiles = inputKey[Unit]("Run pomMetadataCheck's rules on the POM files given as arguments")

// ---- software bill of materials ----
// One CycloneDX SBOM per published `llm4s-*` module that ships a jar (samples, `it`, benchmarks, the
// relocation stubs and any POM-only artifact have none), collected into `target/sboms` of the root
// project. The release workflow attaches them to the GitHub release and CI builds them on every pull
// request, so generation cannot silently break. See docs/reference/sbom.md.
@transient lazy val publishedSboms = taskKey[Seq[File]](
  "Write a CycloneDX SBOM for every published llm4s-* module into target/sboms and return the files"
)

// ---- licence report and policy (#2308) ----
// One CSV per published `llm4s-*` module that ships a jar (the same set as the SBOMs) listing every runtime
// dependency, transitive ones included, with its licence as an SPDX id, collected into `target/licences`. The
// release workflow attaches them next to the SBOMs. `licenseCheck` fails when one of those licences is denied or
// unknown, naming the module and the path that pulled it in. See project/LicencePolicy.scala and
// docs/reference/licences.md.
@transient lazy val licenceRows = taskKey[Seq[(String, String, Seq[LicencePolicy.Row])]](
  "The licence report rows of every published llm4s-* module: (name, version, rows)"
)
@transient lazy val licenseReport = taskKey[Seq[File]](
  "Write a licence report (CSV) for every published llm4s-* module into target/licences and return the files"
)
@transient lazy val licenseCheck = taskKey[Unit](
  "Fail the build if a published module's runtime dependency has a denied or unknown licence"
)

// ---- coverage policy check ----
// Fails the build when a module has neither a coverage floor nor an explicit opt-out.
// The absence of a decision must be an error, not a silent default.
@transient lazy val coveragePolicyCheck = taskKey[Unit](
  "Fail the build if any module has not explicitly declared a coverage floor or opt-out"
)

// ---- dependency cache ----
// Resolves every artifact CI downloads lazily, in every project, including those outside the root aggregate (`it`,
// `docs`, the scalafix projects, the benchmarks). .github/workflows/dependency-cache.yml runs it on main and saves the
// result as the one sbt dependency cache every other job restores: on 2026-11-20 each job resolved what a partial
// cache lacked, in parallel, and Maven Central answered 429 (pekko-stream_3, llm4s-rag_3 0.5.1, scala2-sbt-bridge).
// `update` resolves all of a project's configurations at once (Compile, Test, Jmh, scala-tool, scala-doc-tool), so
// `Test / update` is the same report. The compiler bridge and MiMa's previous artifacts are resolved separately, on
// first use, so they are named here too.
@transient lazy val resolveAll = taskKey[Unit](
  "Resolve every dependency, compiler bridge and MiMa baseline of every project, for the CI dependency cache"
)

// ---- frozen dependency check ----
// A frozen module must not resolve a document-parsing, speech, cloud-storage, database,
// observability-backend or foreign vendor-SDK dependency, directly or transitively: freezing it
// would freeze that stack too. See project/FrozenDependencies.scala. The modules are the ones that
// call `mimaFrozen`.
@transient lazy val frozenDependencyCheck = taskKey[Unit](
  "Fail the build if a frozen module resolves a dependency the modularisation moved out of it"
)

// ---- integration tier check ----
// Same principle one level down: an integration suite that declares no tier is run by no
// command and no CI job, and says nothing about it. See project/ItTiers.scala.
@transient lazy val itTierCheck = taskKey[Unit](
  "Fail the build if any suite in modules/it has not declared exactly one test tier"
)

// ---- stability tier check ----
// The tier of a frozen module's public types lives in the code (`@Stable` / `@Experimental`,
// `org.llm4s.annotation`), not only in docs/reference/v1-scope.md where it drifts. See
// project/StabilityTiers.scala. The modules are the ones that call `mimaFrozen`; `llm4s-agent` joined
// them in #2778.
@transient lazy val stabilityTierCheck = taskKey[Unit](
  "Fail the build if a top-level public type of a frozen module is not marked @Stable or @Experimental, or a " +
    "@Stable signature names an @Experimental or deny-listed third-party type, or a @Stable case class has a " +
    "public constructor or copy"
)
val stabilityTierModules = Seq("core", "openai", "openai-compatible", "anthropic", "gemini", "ollama", "agent")
// The Beta parts that live inside frozen modules (#2835): every top-level public type in a matching file must be
// `@Experimental`, so `mimaExcludeAnnotations` (in `mimaFrozen`) leaves it out of the baseline, nested types
// and companions included. The Mistral, Cohere and xAI dialects of `llm4s-openai-compatible` and
// `org.llm4s.assistant` (`llm4s-agent`). An entry that matches no file fails `stabilityTierCheck`.
val stabilityExperimentalFiles = Seq(
  """/(Mistral|Cohere|Xai)[A-Za-z]*\.scala$""".r,
  """/org/llm4s/assistant/[^/]+\.scala$""".r
)

// ---- projects ----
lazy val llm4s = (project in file("."))
  .aggregate(
    media,
    core,
    llm4sEval,
    ragLoaderApi,
    ragLoaderTestkit,
    ragCore,
    ragDocuments,
    ragS3,
    rag,
    ragTestkit,
    vectorstoreChroma,
    vectorstoreElasticsearch,
    vectorstoreRedis,
    knowledgegraph,
    memory,
    memoryPostgres,
    memoryTestkit,
    mcp,
    image,
    speech,
    ollama,
    gemini,
    anthropic,
    openai,
    azureIdentity,
    spiffe,
    vectorstoreSkunk,
    secretsVault,
    secretsAws,
    openaiCompatible,
    voyage,
    bedrock,
    jina,
    jev,
    cohere,
    watsonx,
    perplexity,
    jlama,
    providerTestkit,
    schemaDerivation,
    schemaIron,
    prompt,
    testkit,
    testcontainers,
    capabilities,
    agentTestkit,
    agentCheckpointSqlite,
    agentCheckpointPostgres,
    agentMemory,
    agentA2a,
    agentAgui,
    llm4sEffect,
    llm4sZio,
    zioHttp,
    llm4sPekko,
    llm4sOx,
    javaApi,
    javaRag,
    reactor,
    springBootStarter,
    springBootStarterBoot4,
    springAi,
    samples,
    doctor,
    repl,
    configPolicy,
    workspaceShared,
    workspaceRunner,
    workspaceClient,
    workspaceSamples,
    observability,
    observabilityPrometheus,
    observabilityMicrometer,
    traceOpentelemetry,
    agent,
    agentTools,
    llm4sTapir,
    llm4sSttp,
    knowledgegraphNeo4j,
    knowledgegraphPostgres,
    gradleDemo,
    benchmarks,
    // Scala 2.13 Scalafix rules and their testkit projects (#2330); see `scalafixRules` below.
    scalafixRules,
    scalafixInput,
    scalafixOutput,
    scalafixTests,
    scalafixInput05,
    scalafixTests05,
    scalafixInput06,
    scalafixTests06,
    scalafixInput07,
    scalafixTests07,
    scalafixInput10,
    scalafixTests10,
    deployService,
    examplesHttp,
    // Aggregated so `it` is compiled, formatted and linted with everything else - it was
    // outside the aggregate entirely, so its suites could stop compiling unnoticed. Only the
    // `@Local` tier actually runs under `sbt test`; see `it / Test / testOptions` below.
    it,
    // The BOM must be aggregated here for the same reason as the stubs below: `sbt ci-release`
    // publishes the root aggregate, so a BOM outside it would simply never be published.
    bom,
    // Relocation stubs must be aggregated here: `sbt ci-release` publishes the root
    // aggregate, so a stub outside it would simply never be published.
    relocationCore,
    relocationWorkspaceClient,
    relocationWorkspaceShared,
    relocationTraceOpentelemetry,
    relocationKnowledgegraphNeo4j
  )
  .settings(
    // `sbt "dumpBuildModel <file>"`: the build's projects, keys, commands and aliases as JSON, read by
    // scripts/check-doc-support.sh. See project/BuildModel.scala.
    commands += BuildModel.dumpCommand,
    // `generateCiGraph` writes .github/ci-graph.json, the project graph CI selects tests from (#3184).
    commands += CiGraph.command,
    // `generateModulesCatalogue` writes docs/_data/modules.yml, the published modules docs/reference/modules.md lists
    // (#3773); `dumpBuildModel` embeds the same text, and scripts/check-modules-catalogue.sh fails when they differ.
    commands += ModulesCatalogue.command,
    // `generateSamplesCatalogue` writes docs/_data/samples.yml, every runnable sample docs/examples/index.md lists
    // (#3778); `dumpBuildModel` embeds the same text, and scripts/check-samples-catalogue.sh fails when they differ.
    commands += SamplesCatalogue.command,
    // `sbt testPlatform`: only the tests that exercise platform-specific behaviour, for CI's Windows job.
    // See project/PlatformTests.scala.
    PlatformTests.settings(PerformanceTestTag),
    publish / skip                      := true,
    mimaFailOnNoPrevious                := false,
    publishedArtifactsCheck / aggregate := false,
    publishedArtifactsCheck := {
      val projects = Def.task((name.value, (publish / skip).value)).all(ScopeFilter(inAnyProject)).value
      val described =
        Def.task((name.value, (publish / skip).value, description.value)).all(ScopeFilter(inAnyProject)).value
      // `ci-release` publishes the root's aggregate only: a published module outside it is listed in the BOM but never
      // reaches Central, as llm4s-reactor did in 0.6.0.
      val aggregated =
        Def.task(name.value).all(ScopeFilter(inAggregates(LocalRootProject, includeRoot = false))).value.toSet
      val unaggregated = projects.collect { case (n, false) if !aggregated(n) => n }
      if (unaggregated.nonEmpty)
        sys.error(s"Published but not in the root aggregate, so never released: ${unaggregated.sorted.mkString(", ")}")
      val suffixes = PublishedArtifacts.suffixProblems(
        Def
          .task((name.value, (publish / skip).value, crossPaths.value, scalaBinaryVersion.value))
          .all(ScopeFilter(inAnyProject))
          .value,
        (ThisBuild / scalaBinaryVersion).value
      )
      if (suffixes.nonEmpty) sys.error(suffixes.mkString("\n"))
      PublishedArtifacts.check(projects, (ThisBuild / baseDirectory).value, streams.value.log)
      PomDescriptions.check(described, streams.value.log)
    },
    docsSourcesCheck / aggregate := false,
    docsSourcesCheck := {
      val inDocs = (docs / Compile / sources).value.toSet
      val modules = Def
        .task((name.value, (publish / skip).value, (Compile / sources).value))
        // `scalafixRules` is Scala 2.13 (Scalafix rules must be), so the Scala 3 Scaladoc cannot take its sources.
        .all(ScopeFilter(inAnyProject -- inProjects(docs, scalafixRules)))
        .value
      val published = modules.collect { case (n, false, srcs) if srcs.nonEmpty => (n, srcs) }
      val missing   = published.collect { case (n, srcs) if srcs.exists(f => !inDocs(f)) => n }.sorted
      if (missing.nonEmpty)
        throw new MessageOnlyException(
          s"Published, but not (or not wholly) in the docs project's Scaladoc: ${missing.mkString(", ")}. Add each to " +
            "the `docs` project's dependsOn and Compile / sources in build.sbt, or its API is missing from the site."
        )
      streams.value.log.info(s"All ${published.size} published modules with sources are in the aggregate Scaladoc")
    },
    listPublishedArtifacts / aggregate := false,
    listPublishedArtifacts := {
      val projects      = Def.task((name.value, (publish / skip).value)).all(ScopeFilter(inAnyProject)).value
      val (real, stubs) = PublishedArtifacts.coordinates(projects, (ThisBuild / scalaBinaryVersion).value)
      real.foreach(a => println(s"artifact $a"))
      PublishedArtifacts.Gradle.foreach(a => println(s"gradle $a"))
      PublishedArtifacts.boms(projects).foreach(a => println(s"bom $a"))
      stubs.foreach(a => println(s"stub $a"))
    },
    publishedSboms / aggregate := false,
    publishedSboms := Def.taskDyn {
      // A module that publishes a jar gets an SBOM. A POM-only artifact (a relocation stub, or a bill of
      // materials such as llm4s-bom) has no code and no dependencies of its own to describe.
      val modules = Def
        .task(
          (thisProjectRef.value, name.value, (publish / skip).value, (Compile / packageBin / publishArtifact).value)
        )
        .all(ScopeFilter(inAnyProject))
        .value
      val refs = modules.collect { case (ref, name, false, true) if name.startsWith("llm4s-") => ref }
      // The repository's target/, not the root project's (sbt 2 moved that under target/out, #3191): release.yml reads it
      val outDir = (ThisBuild / baseDirectory).value / "target" / "sboms"
      Def.task {
        val log  = streams.value.log
        val boms = makeBom.all(ScopeFilter(inProjects(refs*))).value
        IO.delete(outDir)
        IO.createDirectory(outDir)
        // sbt-sbom lists a project that is a `% Test` dependency as a required component; SbomPrune drops those.
        val written = boms.map { bom =>
          val (text, dropped) = SbomPrune.prune(IO.read(bom))
          val copy            = outDir / bom.getName
          IO.write(copy, text)
          (copy, dropped)
        }
        log.info(
          s"Wrote ${written.size} SBOMs to $outDir; dropped ${written.map(_._2).sum} test-only components"
        )
        written.map(_._1).sortBy(_.getName)
      }
    }.value,
    licenceRows / aggregate := false,
    licenceRows := Def.taskDyn {
      val modules = Def
        .task(
          (thisProjectRef.value, name.value, (publish / skip).value, (Compile / packageBin / publishArtifact).value)
        )
        .all(ScopeFilter(inAnyProject))
        .value
      val refs = modules.collect { case (ref, name, false, true) if name.startsWith("llm4s-") => ref }
      val file = (ThisBuild / baseDirectory).value / "project" / "licence-exceptions.txt"
      Def.task {
        val exceptions = LicencePolicy.parseExceptions(IO.readLines(file)) match {
          case Right(es) => es
          case Left(bad) => throw new MessageOnlyException(s"Malformed $file:\n${bad.mkString("\n")}")
        }
        // `updateFull`, not `update`: only the full report records each module's callers, which give the path.
        val reports = Def
          .task(
            (
              name.value,
              version.value,
              CrossVersion(scalaVersion.value, scalaBinaryVersion.value)(projectID.value),
              updateFull.value
            )
          )
          .all(ScopeFilter(inProjects(refs*)))
          .value
        def key(m: ModuleID) = s"${m.organization}:${m.name}"
        val modules = reports.sortBy(_._1).map { case (name, version, self, report) =>
          val resolved = report
            .configuration(ConfigRef("runtime"))
            .map(_.modules)
            .getOrElse(Vector.empty)
            .filterNot(_.evicted)
          val callers = resolved.map(m => key(m.module) -> m.callers.map(c => key(c.caller)).toSeq).toMap
          // The module itself and other llm4s modules show as their names; a library as group:artifact.
          val labels = resolved.collect {
            case m if m.module.organization == "org.llm4s" => key(m.module) -> m.module.name
          }.toMap + (key(self) -> name)
          val deps = resolved
            .filterNot(_.module.organization == "org.llm4s")
            .map { m =>
              val path = LicencePolicy.pathTo(key(m.module), callers, key(self)).map(k => labels.getOrElse(k, k))
              LicencePolicy.Dependency(
                m.module.organization,
                m.module.name,
                m.module.revision,
                m.licenses.toSeq,
                path
              )
            }
          (name, version, deps)
        }
        val unused = LicencePolicy.unused(exceptions, modules.flatMap(_._3))
        if (unused.nonEmpty)
          throw new MessageOnlyException(
            s"""${unused.size} entry(ies) in $file match no runtime dependency of a published module:
               |${unused.map(e => s"  ${e.key}").mkString("\n")}
               |Remove them, so a dependency added later is reviewed afresh.""".stripMargin
          )
        modules.map { case (name, version, deps) =>
          (name, version, deps.map(LicencePolicy.classify(_, exceptions)))
        }
      }
    }.value,
    licenseReport / aggregate := false,
    licenseReport := {
      val outDir = (ThisBuild / baseDirectory).value / "target" / "licences"
      IO.delete(outDir)
      IO.createDirectory(outDir)
      val files = licenceRows.value.map { case (name, version, rows) =>
        val f = outDir / s"$name-$version.licences.csv"
        IO.write(f, LicencePolicy.csv(rows))
        f
      }
      streams.value.log.info(s"Wrote ${files.size} licence reports to $outDir")
      files.sortBy(_.getName)
    },
    licenseCheck / aggregate := false,
    licenseCheck := {
      val log     = streams.value.log
      val modules = licenceRows.value
      if (modules.isEmpty || modules.exists(_._3.isEmpty))
        throw new MessageOnlyException(
          s"No runtime dependencies resolved for: ${modules.filter(_._3.isEmpty).map(_._1).mkString(", ")}. " +
            "The check read an empty update report."
        )
      val width = modules.map(_._1.length).max
      log.info("Runtime dependency licences per published module:")
      modules.foreach { case (name, _, rows) =>
        val counts = rows.groupBy(_.licence).toSeq.sortBy(-_._2.size).map { case (l, rs) => s"$l ${rs.size}" }
        log.info(s"  ${name.padTo(width, ' ')}  ${counts.mkString(", ")}")
      }
      val bad = LicencePolicy.failures(modules.map(m => (m._1, m._3)))
      if (bad.nonEmpty)
        throw new MessageOnlyException(
          s"""${bad.size} runtime dependency(ies) with a licence the policy does not allow:
             |${bad.mkString("\n")}
             |A published module may bring only the licences in LicencePolicy.allowed onto its users' classpath
             |(#2308, docs/reference/licences.md). Replace the dependency; or, if its POM is wrong or silent and a
             |review establishes an allowed licence, add 'group:artifact | SPDX id | justification' to
             |project/licence-exceptions.txt in the same commit. To see the full report: sbt licenseReport.""".stripMargin
        )
      log.info(s"All ${modules.map(_._3.size).sum} runtime dependency licences of ${modules.size} modules are allowed")
    },
    pomMetadataCheck / aggregate := false,
    pomMetadataCheck := Def.taskDyn {
      val projects = Def.task((thisProjectRef.value, (publish / skip).value)).all(ScopeFilter(inAnyProject)).value
      val refs     = projects.collect { case (ref, false) => ref }
      Def.task {
        val conv = fileConverter.value
        PomMetadata
          .check(
            makePom.all(ScopeFilter(inProjects(refs*))).value.map(p => conv.toPath(p).toFile),
            streams.value.log
          )
      }
    }.value,
    pomMetadataCheckFiles / aggregate := false,
    pomMetadataCheckFiles := {
      val paths = Def.spaceDelimited("<pom files>").parsed
      if (paths.isEmpty) sys.error("pomMetadataCheckFiles needs at least one POM file")
      PomMetadata.check(paths.map(file), streams.value.log)
    },
    generateConfigKeys / aggregate := false,
    generateConfigKeys := {
      val root = (ThisBuild / baseDirectory).value.getCanonicalFile
      // each module directory, relative to the root, with its artifact (None when it is not published)
      val projects = Def
        .task((thisProjectRef.value, baseDirectory.value, moduleName.value, (publish / skip).value))
        .all(ScopeFilter(inAnyProject))
        .value
      val dirOf = projects.map { case (ref, dir, _, _) =>
        ref -> IO.relativize(root, dir.getCanonicalFile).getOrElse("").replace('\\', '/')
      }.toMap
      val modules = projects.map { case (ref, _, artifact, skipped) =>
        dirOf(ref) -> Option(artifact).filterNot(_ => skipped)
      }.toMap
      // each module's in-build dependencies, transitively: their reference.conf files are on its classpath too
      val deps = buildDependencies.value
      val dependsOn = projects.map { case (ref, _, _, _) =>
        dirOf(ref) -> deps.classpathTransitiveRefs(ref).flatMap(dirOf.get).distinct
      }.toMap
      ConfigKeys.write(root, modules, dependsOn, streams.value.log)
    },
    generateCompatibilityMatrix / aggregate := false,
    generateCompatibilityMatrix := {
      CompatibilityMatrix.write((ThisBuild / baseDirectory).value, streams.value.log)
      (samples / Compile / runMain).toTask(" org.llm4s.samples.docs.CapabilityMatrixMain").value
    },
    // The bundle `sonaRelease` (the last step of `sbt ci-release`) uploads: the staging directory `publishSigned` wrote,
    // without the checksums of the `.asc` signatures, checked file by file and capped at half of Sonatype's monthly limit
    // (project/CentralBundle.scala). Replaces sbt's own `sonaBundle`, which zipped the directory as it was.
    ThisBuild / sonaBundle := CentralBundle.make(
      (ThisBuild / Keys.stagingDirectory).value,
      (ThisBuild / baseDirectory).value / "target" / "sona-bundle" / "bundle.zip",
      streams.value.log
    ),
    // Every published module that ships a jar ships a javadoc jar, and it is the small pointer to the site's Scaladoc,
    // not the module's own Scaladoc (project/JavadocPointer.scala).
    javadocJarCheck / aggregate := false,
    javadocJarCheck := Def.taskDyn {
      val modules = Def
        .task(
          (thisProjectRef.value, name.value, (publish / skip).value, (Compile / packageBin / publishArtifact).value)
        )
        .all(ScopeFilter(inAnyProject))
        .value
      val refs = modules.collect { case (ref, name, false, true) if name.startsWith("llm4s-") => ref }
      Def.task {
        val jars = Def
          .task(
            (
              if (crossPaths.value) s"${moduleName.value}_${scalaBinaryVersion.value}" else moduleName.value,
              (Compile / packageDoc / publishArtifact).value,
              (Compile / packageDoc).value
            )
          )
          .all(ScopeFilter(inProjects(refs*)))
          .value
        val conv = fileConverter.value
        JavadocPointer.check(jars.map { case (a, p, j) => (a, p, conv.toPath(j).toFile) }, streams.value.log)
      }
    }.value,
    bomCheck / aggregate := false,
    bomCheck := {
      val projects = Def
        .task(
          (name.value, (publish / skip).value, (Compile / packageBin / publishArtifact).value, crossPaths.value)
        )
        .all(ScopeFilter(inAnyProject))
        .value
      val pom = fileConverter.value.toPath((bom / makePom).value).toFile
      PublishedArtifacts.checkBom(
        projects,
        (ThisBuild / scalaBinaryVersion).value,
        pom,
        (bom / version).value,
        streams.value.log
      )
    },
    // Root is an aggregator with no sources of its own. `coverageAggregate` runs here, and
    // the per-module floors are enforced by each module's own `coverageReport`, so the
    // aggregate number is reported but not gated (a build-wide average is exactly the kind
    // of misleading single threshold this change removes).
    coverageDisabled,
    stabilityTierCheck / aggregate := false,
    stabilityTierCheck := StabilityTiers.check(
      (ThisBuild / baseDirectory).value,
      stabilityTierModules,
      stabilityExperimentalFiles,
      streams.value.log
    ),
    coveragePolicyCheck / aggregate := false,
    coveragePolicyCheck := {
      val log       = streams.value.log
      val extracted = Project.extract(state.value)
      val rows = extracted.structure.allProjectRefs
        .map(ref => ref.project -> extracted.getOpt(ref / coveragePolicy).getOrElse(Coverage.Policy.Undeclared))
        .sortBy(_._1)
      val width = rows.map(_._1.length).max
      log.info("Coverage policy per module:")
      rows.foreach { case (id, policy) =>
        log.info(s"  ${id.padTo(width, ' ')}  ${Coverage.describe(policy)}")
      }
      val undeclared = rows.collect { case (id, Coverage.Policy.Undeclared) => id }
      if (undeclared.nonEmpty)
        throw new MessageOnlyException(
          s"""No coverage policy declared for: ${undeclared.mkString(", ")}
             |Every module must make an explicit decision in build.sbt - coverage floors are
             |never inherited. Add ONE of the following to the project's .settings(...):
             |  coverageFloor(<pct>)  // measured statement coverage rounded DOWN to nearest 5
             |  coverageDisabled      // with a comment saying why it is not measured
             |Also add a codecov flag for the module in codecov.yml in the same commit.""".stripMargin
        )
    },
    resolveAll / aggregate := false,
    resolveAll := {
      // The filter is written out each time: a val shared between `.all` calls breaks the task macro.
      val reports   = update.all(ScopeFilter(inAnyProject)).value
      val bridges   = scalaCompilerBridgeBin.all(ScopeFilter(inAnyProject)).value
      val baselines = mimaPreviousClassfiles.all(ScopeFilter(inAnyProject)).value
      streams.value.log.info(
        s"Resolved ${reports.size} projects, ${bridges.flatten.distinct.size} compiler bridge(s) and " +
          s"${baselines.map(_.size).sum} MiMa baseline(s)"
      )
    },
    frozenDependencyCheck / aggregate := false,
    frozenDependencyCheck := {
      def resolved(report: UpdateReport, declared: Seq[ModuleID]) =
        report
          .configuration(ConfigRef("runtime"))
          .map(_.modules)
          .getOrElse(Vector.empty)
          .map(m => FrozenDependencies.Resolved(m.module, declared.exists(_.organization == m.module.organization)))
      FrozenDependencies.check(
        Seq(
          "llm4s-core"   -> resolved((core / update).value, (core / libraryDependencies).value),
          "llm4s-agent"  -> resolved((agent / update).value, (agent / libraryDependencies).value),
          "llm4s-openai" -> resolved((openai / update).value, (openai / libraryDependencies).value),
          "llm4s-openai-compatible" -> resolved(
            (openaiCompatible / update).value,
            (openaiCompatible / libraryDependencies).value
          ),
          "llm4s-anthropic" -> resolved((anthropic / update).value, (anthropic / libraryDependencies).value),
          "llm4s-gemini"    -> resolved((gemini / update).value, (gemini / libraryDependencies).value),
          "llm4s-ollama"    -> resolved((ollama / update).value, (ollama / libraryDependencies).value)
        ),
        streams.value.log
      )
    }
  )

// ---- shared multimodal vocabulary (#1130) ----
// A media type - MIME string, canonical extension, category - is the one thing the image,
// speech and extraction subsystems all had to name, so each grew its own copy: core carried
// three overlapping image-format enumerations and RAG matched on raw MIME prefixes. They are
// consolidated here, ahead of `image` and `speech` carving out, so those carves are pure file
// moves rather than moves plus a vocabulary change.
//
// Vocabulary only: no I/O, no content sniffing, no dependencies. Sniffing a file's real type
// needs Tika and stays in `llm4s-rag`, which resolves the MIME string it gets back through
// `MediaType.fromMimeType`. That is what keeps this module something every consumer can
// depend on without inheriting anything.

lazy val media = (project in file("modules/media"))
  .settings(
    name := "llm4s-media",
    commonSettings,
    // Measured 100.00% statement coverage (`sbt "coverage; media/test; media/coverageReport"`).
    // A dependency-free vocabulary with no I/O has no excuse for less. Never lower it.
    coverageFloor(100),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.scalatest % Test
    )
  )

lazy val llm4sEffect = (project in file("modules/llm4s-effect"))
  // `testkit % Test`: `ScriptedAgentIOSpec` drives an `AgentIO` end to end from a `ScriptedLLMClient`, the way a
  // user's tests would; the testing guide shows that code.
  .dependsOn(core, agent, agent % "test->test", testkit % Test)
  .settings(
    name := "llm4s-effect",
    commonSettings,
    // Measured 65.22% statement coverage (`sbt "coverage; llm4sEffect/test; llm4sEffect/coverageReport"`).
    // The uncovered rest is `LLMClientIO.resource`, which loads provider config from the environment.
    // Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(65),
    libraryDependencies ++= Seq(
      Deps.cats,
      Deps.catsEffect,
      Deps.fs2,
      Deps.scalatest % Test
    ),
    // The effect bridges' shared conformance contract (#2334), `StreamingBridgeContract`: llm4s-zio and llm4s-pekko
    // compile the same directory into their tests, so every bridge runs one suite.
    Test / unmanagedSourceDirectories += (Test / sourceDirectory).value / "contract"
  )

lazy val llm4sZio = (project in file("modules/llm4s-zio"))
  // `testkit % Test`: `ScriptedAgentZSpec` drives an `AgentZ` end to end from a `ScriptedLLMClient`, the way a
  // user's tests would; the testing guide shows that code.
  .dependsOn(core, agent, agent % "test->test", testkit % Test)
  .settings(
    name := "llm4s-zio",
    commonSettings,
    // Measured 65.91% statement coverage (`sbt "coverage; llm4sZio/test; llm4sZio/coverageReport"`).
    // The uncovered rest is `LLMClientZ.layer`, which loads provider config from the environment.
    // Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(65),
    libraryDependencies ++= Seq(
      Deps.zio,
      Deps.zioStreams,
      Deps.zioTest    % Test,
      Deps.zioTestSbt % Test,
      Deps.scalatest  % Test
    ),
    testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework"),
    // The effect bridges' shared conformance contract (#2334), kept in llm4s-effect's tests.
    Test / unmanagedSourceDirectories += (llm4sEffect / Test / sourceDirectory).value / "contract"
  )

// `llm4s-zio-http` (#4518): the ZIO HTTP routes the reference app carried, published, the ZIO sibling of
// `llm4s-http4s`. It depends on the ZIO bridge and on ZIO HTTP, and serves nothing by itself: a caller mounts the
// routes on the server it already runs.
lazy val zioHttp = (project in file("modules/zio-http"))
  // `testkit % Test`: the specs serve a real `AgentZ` over a scripted client, with no model and no key.
  .dependsOn(core, agent, llm4sZio, testkit % Test)
  .settings(
    name := "llm4s-zio-http",
    commonSettings,
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.zio,
      Deps.zioStreams,
      Deps.zioHttp,
      Deps.zioTest    % Test,
      Deps.zioTestSbt % Test
    ),
    testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework"),
    // The dependency scan's three HIGH advisories against the Netty zio-http brings; see Versions.nettyForZioHttp.
    // Declared, not overridden, so the published POM carries the fixed version too: an override would only change this
    // build, and the module's users would still resolve the vulnerable one through zio-http.
    libraryDependencies ++= Deps.nettyForZioHttp,
    // Measured by the routes in memory, with `Routes.runZIO`: no server and no network.
    // Measured 96.73% statement and 96.00% branch coverage
    // (`sbt "zioHttp/coverageEnabled := true; zioHttp/test; zioHttp/coverageReport"`). Floor is the measured value
    // rounded down to the nearest 5. Never lower it.
    coverageFloor(95)
  )

// `llm4s-pekko` (#1457) is the third streaming bridge, after `llm4s-effect` (fs2) and `llm4s-zio` (ZStream): the
// same `Agent` events and `LLMClient.streamComplete` chunks as an Apache Pekko Streams `Source`. It depends on core,
// the agent runtime and `pekko-stream` only. Pekko stays out of every frozen module (`FrozenDependencies` bans
// `org.apache.pekko` and Akka there).
lazy val llm4sPekko = (project in file("modules/llm4s-pekko"))
  // `testkit % Test`: the bridges' shared conformance contract (#2334) drives every case from a `ScriptedLLMClient`.
  .dependsOn(core, agent, testkit % Test)
  .settings(
    name := "llm4s-pekko",
    commonSettings,
    // Measured 97.54% statement and 88.24% branch coverage (`sbt "coverage; llm4sPekko/test; llm4sPekko/coverageReport"`).
    // Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(95),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.pekkoStream,
      Deps.scalatest          % Test,
      Deps.pekkoStreamTestkit % Test,
      Deps.pekkoTestkit       % Test
    ),
    // The effect bridges' shared conformance contract (#2334), kept in llm4s-effect's tests.
    Test / unmanagedSourceDirectories += (llm4sEffect / Test / sourceDirectory).value / "contract"
  )

// `llm4s-ox` (#2332): direct style on JDK 21 virtual threads with SoftwareMill's Ox (Apache-2.0, Scala 3 only, JDK 21
// bytecode; already `llm4s-agent`'s runtime dependency). A streamed completion as an Ox `Flow`, `parComplete`,
// `raceProviders` and `RetrySchedule`, all over `LLMClient`: it depends on core and Ox only. `agent` and `testkit` are
// test scope, for the bridges' shared conformance contract (#2334), whose agent cases need an `Agent`.
lazy val llm4sOx = (project in file("modules/llm4s-ox"))
  .dependsOn(core, agent % Test, testkit % Test)
  .settings(
    name := "llm4s-ox",
    commonSettings,
    // Measured 96.39% statement coverage (CI's agent coverage leg).
    // Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(95),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ox,
      Deps.scalatest % Test
    ),
    // The effect bridges' shared conformance contract (#2334), kept in llm4s-effect's tests.
    Test / unmanagedSourceDirectories += (llm4sEffect / Test / sourceDirectory).value / "contract"
  )

lazy val core = (project in file("modules/core"))
  // `media` for the content parts of a message (#1913): an image or document part names its
  // `MediaSource` and `ImageMediaType` / `DocumentMediaType`. `llm4s-media` has no dependency.
  .dependsOn(media)
  .settings(
    name := "llm4s-core",
    commonSettings,
    mimaFrozen("llm4s-core"),
    // `org.llm4s.util.Redaction` is `private[llm4s]`; #1965 deleted the `private` classes nested in it. They were
    // never API (Scala emits them as public bytecode). This covers only that object's nested classes, never a
    // `@Stable` type; approved by the maintainer on #1965.
    mimaBinaryIssueFilters += com.typesafe.tools.mima.core.ProblemFilters
      .exclude[com.typesafe.tools.mima.core.MissingClassProblem]("org.llm4s.util.Redaction$*"),
    // Measured 73.67% statement coverage after the `agent` carve took the agent runtime (80.80%
    // covered) out (#1242); 75.90% after the `agent-tools` carve took the built-in tools
    // (66.18% covered) out; 74.09% after the `observability-prometheus` carve took
    // `PrometheusMetrics`, `PrometheusEndpoint` and `MetricsConfigLoader` (70.56% covered) out
    // (#1133); 73.59% after the `observability` carve took Langfuse, the trace
    // collector and `CostTracker` (94.52% covered) out; 74.65% with every provider client
    // gone - Mistral, Cohere and Voyage were the last (`sbt "coverage; core/test; core/coverageReport"`); it was 75.32% after
    // `openai-compatible`, 75.57% after `openai`, 75.15% after `anthropic`, 75.27% after `gemini`, 75.86%
    // after `ollama`, 74.33% with slice 3 complete, 74.89% after `image`, 74.05% after `mcp`,
    // 73.85% after slice 2 and 72.42% on main @ 5a62e2ac before any of them. A carve moves the
    // number in whichever direction the departing code sat - `speech` (80.68%), `gemini`
    // (87.53%), `anthropic` (81.32%) and `openai-compatible` pulled it down, the slice-4 SPI work and the `ollama`
    // and `openai` (62.34%) carves pushed it up. Floor is the measured value rounded down to
    // the nearest 5; ratchet it up, never down.
    //
    // It was held at 70 while carves were in flight, since each moved this number in whichever
    // direction the departing code sat. With `agent` gone, the last carve has landed, and 73.67%
    // rounds down to 70 anyway: from here the rule above applies as written.
    coverageFloor(70),
    Test / fork         := true,
    Test / testGrouping := TestConcurrency.split(TestConcurrency.forks).value,
    Test / javaOptions ++= Seq(
      "-Xmx2g",
      "-Xms512m",
      // No `-XX:TieredStopAtLevel=1`: C1-only start-up tuning from when this module's tests took a minute (#825).
      // It made the long CPU-bound runs here - the Redaction suites' megabyte inputs - about 40% slower (#1932).
      "-XX:+UseG1GC"
    ),
    // Pass API key entries from .env into forked test JVM (for smoke/integration tests).
    // Only forwards *_API_KEY variables to avoid polluting test configuration
    // (e.g. TRACING_MODE would break Llm4sConfigTracingSpec defaults).
    Test / envVars ++= {
      val envFile = (ThisBuild / baseDirectory).value / ".env"
      if (envFile.exists()) {
        IO.readLines(envFile)
          .filterNot(l => l.trim.isEmpty || l.trim.startsWith("#"))
          .flatMap { line =>
            line.split("=", 2) match {
              case Array(k, v) if k.trim.endsWith("_API_KEY") => Some(k.trim -> v.trim)
              case _                                          => None
            }
          }
          .toMap
      } else Map.empty
    },
    Test / testOptions += Tests.Argument(
      TestFrameworks.ScalaTest,
      "-l",
      "org.llm4s.tags.OllamaRequired",
      "-l",
      "org.llm4s.tags.CloudSmoke"
    ),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.jtokkit,
      Deps.scalatest % Test,
      Deps.scalamock % Test,
      Deps.ujson,
      Deps.config
    )
  )

// ---- slice 1 of the modularisation programme (#1128) ----
// `knowledgegraph` carves first because `rag` depends on it; the reverse edge that used to
// make them inseparable (knowledgegraph/graphrag -> vectorstore) is gone, because GraphRAG
// itself now lives in `rag`. Package names are unchanged on both sides: users of 0.4.x add a
// dependency, they do not rewrite imports.

// `prompt` fences the document and user text the extraction and query prompts carry (#2982).
lazy val knowledgegraph = (project in file("modules/knowledgegraph"))
  .dependsOn(core % "compile->compile;test->test", prompt)
  .settings(
    name := "llm4s-knowledgegraph",
    commonSettings,
    // Measured 89.49% statement coverage (`sbt "coverage; knowledgegraph/test;
    // knowledgegraph/coverageReport"`) on the code as carved out of core.
    // Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(85),
    Test / fork := true
  )

// `llm4s-eval` (#3431, design docs/design/llm4s-eval.md, RFC 0013): evaluation of prompts, agents and RAG pipelines
// over a dataset. Experimental, except `org.llm4s.eval.dataset`, which moved here from `llm4s-rag` with its specs,
// package unchanged, and keeps its Beta tier. Depends on core only; `rag` depends on it, never the reverse, so it
// never pulls RAG's dependencies onto a prompt or agent user. ScalaTest is optional, for `EvalSuite` only (slice d): a
// user who extends it has ScalaTest already, and no one else gets it. `llm4s-agent` is optional too, for
// `org.llm4s.eval.agent` only (`AgentTarget`, `Trajectory`, slice e), as `capabilities` takes `schemaDerivation`: an
// agent user has it already, and a prompt or RAG user never gets it (nor a Frozen module an Experimental one).
// `llm4s-testkit` is test-only: the runner's specs script their model with `ScriptedLLMClient`; no eval type needs a
// testkit type. `openaiCompatible` is test-only too: `CassetteReplaySpec`
// replays a full run, target and judge, through a real SDK-free provider client over `CassetteHttpClient` (#459).
lazy val llm4sEval = (project in file("modules/eval"))
  .dependsOn(core, agent % "optional", testkit % Test, openaiCompatible % Test)
  .settings(
    name := "llm4s-eval",
    commonSettings,
    coverageFloor(90),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.cats,
      Deps.ujson,
      Deps.scalatest % "optional"
    )
  )

// `llm4s-rag-loader-api` (#4290) is what a connector depends on: `SourceConnector` (paged changes from a cursor, reading
// by id, readers) and the source types it shares with `DocumentSource`. Core only, so that a connector brings neither
// Tika, the AWS SDK nor a database driver; `rag` depends on it, never the reverse. Experimental.
lazy val ragLoaderApi = (project in file("modules/rag-loader-api"))
  .dependsOn(core)
  .settings(
    name := "llm4s-rag-loader-api",
    commonSettings,
    // Measured 90.00% statement coverage on its first version, too close to 90 for a floor. Never lower it.
    coverageFloor(85),
    Test / fork                          := true,
    libraryDependencies += Deps.scalatest % Test
  )

// `llm4s-rag-loader-testkit` (#4290): `SourceConnectorContract`, the suite a connector proves itself with, as
// `llm4s-rag-testkit` is for stores. Apart from that module, which brings all of `llm4s-rag`. A test library, so
// ScalaTest is a compile dependency.
lazy val ragLoaderTestkit = (project in file("modules/rag-loader-testkit"))
  .dependsOn(ragLoaderApi)
  .settings(
    name := "llm4s-rag-loader-testkit",
    commonSettings,
    // Measured 96.94% statement coverage on its first version, over an in-memory source. Never lower it.
    coverageFloor(95),
    Test / fork := true,
    libraryDependencies += Deps.scalatest
  )

// `llm4s-rag-core` (#4300): the RAG code itself. `llm4s-rag` depends on it and on every module split out of it, so that a
// build that names `llm4s-rag` keeps all of it, and one that wants less names this module and the ones it needs.
lazy val ragCore = (project in file("modules/rag-core"))
  // `media` is declared explicitly, not inherited through core: `MediaExtractor` uses it
  // directly, whatever core's content parts need.
  // `openai` is test-only: `RAGConfig.default` names the `openai` embedding provider, which
  // left core with `llm4s-openai` (#1132), and the mocked RAG suites build from that default.
  // `llm4s-rag` itself does not depend on it - a user names whichever provider they ship.
  // `observability` is for `RAGASLangfuseObserver`, which sends through Langfuse's batch sender;
  // it carries no third-party dependency, so it costs a RAG user nothing (#1133).
  // `llm4sEval` ships `org.llm4s.eval.dataset`, which lived here until #3431; depending on it keeps that package on
  // a RAG user's classpath, and the RAG scorer and target of the later slices implement its SPI.
  .dependsOn(
    media,
    core % "compile->compile;test->test",
    ragLoaderApi,
    llm4sEval,
    knowledgegraph,
    prompt, // GraphRAG fences questions and graph text in its prompts (#2982)
    observability,
    openai          % "test->compile",
    providerTestkit % Test
  )
  .settings(
    name := "llm4s-rag-core",
    commonSettings,
    // Measured 65.62% statement coverage (`sbt "coverage; rag/test; rag/coverageReport"`) on the
    // code as carved out of core. Floor is the measured value rounded down to the nearest 5.
    // Never lower it. The number is lower than core's because the mocked `vectorstore` and
    // `rag` suites that came with this code test less of it than their count suggests - see
    // the three real bugs #1149 found in exactly this code.
    coverageFloor(65),
    Test / fork := true,
    Test / javaOptions ++= Seq(
      "-Xmx2g",
      "-Xms512m",
      // No `-XX:TieredStopAtLevel=1` (copied from core's in the carve): C1 only made these tests slower, a run of
      // 9.2 s against 6.4 s with the default tiered JIT.
      "-XX:+UseG1GC"
    ),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      // The heavy dependencies this carve takes off `llm4s-core`.
      Deps.jsoup,
      Deps.ujson,
      // No longer inherited from `commonSettings` (see the note there). `vectorstore` and
      // `rag.permissions.pg` open both SQLite and Postgres connections, pooled by Hikari.
      Deps.postgres,
      Deps.sqlite,
      Deps.hikariCP,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

// `llm4s-rag-documents` (#4300): PDF, Word and the formats Tika parses, registered as `DocumentExtractor.default`
// through `META-INF/services`, and the only RAG module with Tika, POI and PDFBox.
lazy val ragDocuments = (project in file("modules/rag-documents"))
  .dependsOn(ragCore)
  .settings(
    name := "llm4s-rag-documents",
    commonSettings,
    // Measured 80.56% statement coverage (`sbt "coverage; ragDocuments/test; ragDocuments/coverageReport"`) as carved
    // out of `llm4s-rag-core`. Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(80),
    libraryDependencies ++= Seq(
      Deps.tika,
      Deps.poi,
      Deps.pdfbox,
      Deps.scalatest % Test,
      Deps.tikaMiscOfficeTest
    )
  )

// `llm4s-rag-s3` (#4300): the S3 loader and connector, and the only RAG module with the AWS SDK.
lazy val ragS3 = (project in file("modules/rag-s3"))
  // `openai` is test-only: the specs build from `RAGConfig.default`, which names it
  .dependsOn(ragCore, core % "test->test", ragLoaderTestkit % Test, openai % "test->compile")
  .settings(
    name := "llm4s-rag-s3",
    commonSettings,
    // Measured 75.84% statement coverage (`sbt "coverage; ragS3/test; ragS3/coverageReport"`) as carved out of
    // `llm4s-rag-core`. Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(75),
    libraryDependencies ++= Seq(
      Deps.awsS3,
      Deps.awsSts,
      Deps.scalatest % Test
    )
  )

// `llm4s-rag` (#4300): no code of its own, only the dependency on all of RAG.
lazy val rag = (project in file("modules/rag"))
  .dependsOn(ragCore, ragDocuments, ragS3)
  .settings(
    name := "llm4s-rag",
    commonSettings,
    // Not measured: it has no sources.
    coverageDisabled
  )

// `llm4s-rag-testkit` (#3000) is what a `VectorStore`'s or `KeywordIndex`'s spec is written with: `VectorStoreContract`
// and `KeywordIndexContract`, the behaviour both traits promise as ScalaTest suites, and `MetadataFilterMatrix`, the
// filters every backend answers alike. Published so that a store outside this repository proves itself the way the
// in-repo ones do, as `llm4s-agent-testkit` is for checkpointers. A test library, so ScalaTest is a compile
// dependency. `llm4s-rag`'s own tests cannot use it - that would be a project cycle - so the SQLite stores pass it
// here, in the testkit's own tests; the Postgres, Qdrant, Elasticsearch, OpenSearch, Redis and Valkey stores pass it
// in `modules/it` (@Docker).
lazy val ragTestkit = (project in file("modules/rag-testkit"))
  .dependsOn(ragCore)
  .settings(
    name := "llm4s-rag-testkit",
    commonSettings,
    // Measured 94.47% statement coverage (`sbt "coverage; ragTestkit/test; ragTestkit/coverageReport"`) on its first
    // version: the suites run themselves against the SQLite stores. Floor is the measured value rounded down to the
    // nearest 5. Never lower it.
    coverageFloor(90),
    Test / fork                     := true,
    Test / testGrouping             := TestConcurrency.split(TestConcurrency.forks).value,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.scalatest
    )
  )

// `llm4s-vectorstore-chroma` (#4496): `ChromaVectorStore`, a `VectorStore` over the Chroma REST API v2 through core's
// `Llm4sHttpClient` - no Chroma client library. Its own module so that `llm4s-rag` does not grow a backend list; it
// depends on `llm4s-rag-core` for the trait. Experimental, like any new module until it has users. Its contract suite
// against a real server is `ChromaVectorStoreContractSpec` in `modules/it` (@Docker tier).
lazy val vectorstoreChroma = (project in file("modules/vectorstore-chroma"))
  // core's test classes: `EchoedCredentials`, for the redaction of an error body that echoes a credential
  .dependsOn(ragCore, core % "test->test")
  .settings(
    name := "llm4s-vectorstore-chroma",
    commonSettings,
    // Measured 92.70% statement coverage
    // (`sbt "coverage; vectorstoreChroma/test; vectorstoreChroma/coverageReport"`) on its first version.
    // Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(90),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test
    )
  )

// `llm4s-vectorstore-elasticsearch` (#1469): `ElasticsearchVectorStore`, a `VectorStore` over the Elasticsearch REST
// API through core's `Llm4sHttpClient` - no Elasticsearch client library. Its own module so that `llm4s-rag` does not
// grow a backend list; it depends on `llm4s-rag` for the trait. Experimental, like any new module until it has users.
// Its suite against a real cluster is `ElasticsearchVectorStoreSpec` in `modules/it` (@Docker tier).
lazy val vectorstoreElasticsearch = (project in file("modules/vectorstore-elasticsearch"))
  // core's test classes: `EchoedCredentials`, for the redaction of an error body that echoes a credential
  .dependsOn(ragCore, core % "test->test")
  .settings(
    name := "llm4s-vectorstore-elasticsearch",
    commonSettings,
    // Measured 99.40% statement coverage
    // (`sbt "coverage; vectorstoreElasticsearch/test; vectorstoreElasticsearch/coverageReport"`) on its first version.
    // Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(95),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test
    )
  )

// `llm4s-vectorstore-redis` (#1470): `RedisVectorStore`, a `VectorStore` over Redis Query Engine (Redis Stack, Redis 8)
// or Valkey Search: an `FT.CREATE` index over hashes with a `VECTOR` field, KNN `FT.SEARCH` with the metadata filter as
// TAG clauses. Redis speaks RESP, so this module brings a client library, Jedis, which no other module resolves; it
// stays out of the public API (the store talks to it through an internal command interface, faked in the unit tests).
// Experimental, like any new module until it has users. Its suite against a real server is `RedisVectorStoreSpec` in
// `modules/it` (@Docker tier).
lazy val vectorstoreRedis = (project in file("modules/vectorstore-redis"))
  .dependsOn(ragCore, core % "test->test")
  .settings(
    name := "llm4s-vectorstore-redis",
    commonSettings,
    // Measured 97.38% statement coverage
    // (`sbt "coverage; vectorstoreRedis/test; vectorstoreRedis/coverageReport"`) on its first version.
    // Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(95),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.jedis,
      Deps.ujson,
      Deps.scalatest % Test
    )
  )

// ---- slice 2 of the modularisation programme (#1129) ----
// `agent/memory` leaves core. The stores split across two artifacts because
// `PostgresMemoryStore` was the package's only heavyweight: keeping it with the rest would
// mean anyone using agent memory at all inherits HikariCP and a JDBC driver.
//
// Nothing outside `org.llm4s.agent.memory` referenced it, so the whole package moves with no
// facade left behind, and the package name is unchanged: users of 0.4.x add a dependency
// rather than rewriting imports.

lazy val memory = (project in file("modules/memory"))
  .dependsOn(core % "compile->compile;test->test")
  .settings(
    name := "llm4s-memory",
    commonSettings,
    // Measured 81.10% statement coverage (`sbt "coverage; memory/test; memory/coverageReport"`)
    // on the code as carved out of core; 91.76% with `TransactionalMemoryStore` (#1911), when the
    // floor was raised. Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(90),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      // `SQLiteMemoryStore` and `VectorMemoryStore` are file-backed; no pool, no Postgres.
      Deps.sqlite,
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

lazy val memoryPostgres = (project in file("modules/memory-postgres"))
  .dependsOn(memory)
  .settings(
    name := "llm4s-memory-postgres",
    commonSettings,
    // Measured 60.33% statement coverage (`sbt "coverage; memoryPostgres/test;
    // memoryPostgres/coverageReport"`) on the code as carved out of core; 71.01% with the
    // `TransactionalMemoryStore` unit suite (#1911), when the floor was raised. Floor is the measured
    // value rounded down to the nearest 5. Never lower it. The in-module suite is mock-backed;
    // the real signal is `modules/it`'s `PostgresMemoryStoreSpec`, which runs on every PR
    // against a pgvector service container (#1149) and is not counted here. 94.70% with the
    // recording-data-source `PostgresMemoryStoreQueryPlanSpec` (#3030, #3031), when the floor was raised.
    coverageFloor(90),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      // The two dependencies this split keeps off `llm4s-memory` - and, with it, off core.
      Deps.postgres,
      Deps.hikariCP,
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

// `llm4s-memory-testkit` (#3329) is what a `MemoryStore`'s spec is written with: `MemoryStoreContract` and
// `TransactionalMemoryStoreContract`, the behaviour both traits promise as ScalaTest suites, and `MemoryFilterMatrix`,
// the filters every store answers alike. Published so that a store outside this repository proves itself the way the
// in-repo ones do, as `llm4s-rag-testkit` is for vector stores. A test library, so ScalaTest is a compile dependency.
// `llm4s-memory`'s own tests cannot use it - that would be a project cycle - so the in-memory, SQLite and vector
// stores pass it here, in the testkit's own tests; `PostgresMemoryStore` passes it in `modules/it` (@Docker).
lazy val memoryTestkit = (project in file("modules/memory-testkit"))
  .dependsOn(memory)
  .settings(
    name := "llm4s-memory-testkit",
    commonSettings,
    // Measured 98.97% statement coverage (`sbt "coverage; memoryTestkit/test; memoryTestkit/coverageReport"`) on its
    // first version: the suites run themselves against the in-memory, SQLite and vector stores. Floor is the measured
    // value rounded down to the nearest 5. Never lower it.
    coverageFloor(95),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.scalatest
    )
  )

// ---- slice 3 of the modularisation programme (#1130) ----
// `mcp`, `image` and `speech` are three self-contained subsystems with no inbound edge from
// the rest of core and no edge to each other, so they carve independently.

lazy val mcp = (project in file("modules/mcp"))
  // `providerTestkit % Test` is for the interruption checks, run against a server that never answers.
  .dependsOn(core % "compile->compile;test->test", providerTestkit % Test)
  .settings(
    name := "llm4s-mcp",
    commonSettings,
    // Measured 70.79% statement coverage (`sbt "coverage; mcp/test; mcp/coverageReport"`) on the
    // code as carved out of core. Floor is the measured value rounded down to the nearest 5.
    // Never lower it.
    coverageFloor(75),
    Test / fork := true,
    // StdioEnvironmentSpec: a variable a stdio MCP server must not inherit from the JVM (#3070).
    Test / envVars += "LLM4S_MCP_TEST_SECRET" -> "inherited-secret",
    Compile / mainClass                       := None,
    Compile / discoveredMainClasses           := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.cats,
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test,
      // MCPServerReferenceClientSpec: the official MCP Java SDK's client against MCPServer (#3200)
      Deps.mcpJavaSdk % Test
    )
  )

// `imagegeneration` and `imageprocessing` move together: they are two halves of one subsystem
// (generate an image, then analyse or convert it) and both are built on the same media
// vocabulary. Splitting them would leave two artifacts nobody uses apart.
//
// Both packages moved whole - nothing in core referenced them, and the one core test that did
// (`org.llm4s.async.AsyncErrorHandlingSpec`, which tests image clients exclusively despite its
// package) came with them rather than being left behind to fail.

// `speech` is the last package out of core, and the only one in slice 3 that takes a
// third-party dependency with it: Vosk, imported by exactly one file, `stt/VoskSpeechToText`.
//
// `Deps.jna` travels with it but is not a second dependency - Vosk's own POM already depends
// on `net.java.dev.jna:jna:5.7.0`, and this declaration exists to win that version conflict
// and pull 5.19.1 instead (5.7.0 predates Apple Silicon support). Keep them declared together:
// dropping the JNA line does not remove JNA, it silently downgrades it.
//
// What does NOT travel is the "Vosk Repository" resolver at alphacephei.com, which this
// removes outright. Vosk 0.3.45 publishes to Maven Central - the local Coursier cache has the
// jar under repo1.maven.org and not one artifact under alphacephei.com, whose only cache
// entries are failed `org/llm4s` lookups from sbt querying every resolver for every artifact.
// It was the build's only third-party resolver and it resolved nothing.

lazy val speech = (project in file("modules/speech"))
  // `providerTestkit % Test` is for `CloudSpeechCancellationSpec`: the testkit's interruption check, run
  // against a server that never answers. Test scope only.
  .dependsOn(core, providerTestkit % Test)
  .settings(
    name := "llm4s-speech",
    commonSettings,
    // Measured 80.68% statement coverage (`sbt "coverage; speech/test; speech/coverageReport"`) on
    // the code as carved out of core; 86.28% with the cloud providers (#1010) and their stubbed-HTTP
    // specs. Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(85),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.cats,
      // Declared together on purpose - see the note above: JNA is a version pin, not an
      // addition, and removing it downgrades rather than removes.
      Deps.vosk,
      Deps.jna,
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

lazy val image = (project in file("modules/image"))
  // `observabilityPrometheus % Test` is for `ImageGenerationCostTrackingSpec`, which reads the
  // image metrics back out of a real `PrometheusMetrics` registry, and with `observabilityMicrometer % Test`
  // for `ImageMetricsSeriesSpec`, which pins the series both backends export for `ImageMetrics` (#2801).
  // Test scope only: the published `llm4s-image` depends on the `MetricsCollector` contract, not on a backend.
  .dependsOn(
    media,
    core                    % "compile->compile;test->test",
    observabilityPrometheus % Test,
    observabilityMicrometer % Test,
    providerTestkit         % Test
  )
  .settings(
    name := "llm4s-image",
    commonSettings,
    // Measured 75.60% statement coverage (`sbt "coverage; image/test; image/coverageReport"`) with
    // the Gemini vision client and its stub-server spec (66.82% as carved out of core). Floor is
    // the measured value rounded down to the nearest 5. Never lower it. The two `@Local`
    // vision suites in `modules/it` are not counted here.
    coverageFloor(75),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.cats,
      Deps.ujson,
      Deps.scalatest            % Test,
      Deps.scalamock            % Test,
      Deps.micrometerPrometheus % Test
    )
  )

// ---- slice 5 of the modularisation programme (#1132) ----
// Provider clients leave core one module each, registered through the provider SPI that
// slice 4 built (#1131): a module lists its descriptors in an `Llm4sProviderModule` and
// declares it in META-INF/services, so depending on the artifact is what registers it.
//
// Ollama carves first - the smallest client, no vendor SDK, and a live `@Ollama` tier in
// `modules/it`, so the carve is checked against a real server rather than mocks (#1143).
// It takes its `llm4s.embeddings.ollama` reference.conf block with it; that block is keyed
// by provider id, which is what let it travel (slice 4 PR 5).
//
// Test depends on core's tests for `ModelRegistryTestSupport` and `MockMetricsCollector`,
// as `rag` does.

lazy val ollama = (project in file("modules/ollama"))
  .dependsOn(core % "compile->compile;test->test", providerTestkit % Test)
  .settings(
    name := "llm4s-ollama",
    commonSettings,
    mimaFrozen("llm4s-ollama"),
    // Measured 97.22% statement coverage (`sbt "coverage; ollama/test; ollama/coverageReport"`) after
    // the `format` (structured output) wiring; 77.44% when carved out of core. Floor is the measured value rounded down to the nearest
    // 5. Never lower it. The `@Ollama` suite in `modules/it` is not counted here.
    coverageFloor(95),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

// Gemini carves second, and takes Vertex AI with it. `VertexAIClient` only calls Google's
// `publishers/google` (Gemini) models, in the same JSON format as `GeminiClient`; the two
// differ in endpoint (region/project-scoped aiplatform.googleapis.com) and auth (OAuth in
// `VertexAIAuthProvider`, hand-rolled, no Google SDK), not in dependencies. So bundling
// costs a Gemini-API user nothing, whereas splitting Vertex out later would be a breaking
// move for its users - bundling now is the safe direction. Deduplicating the two clients'
// shared JSON handling is a separate follow-up, not part of the carve.

lazy val gemini = (project in file("modules/gemini"))
  .dependsOn(core % "compile->compile;test->test", providerTestkit % Test)
  .settings(
    name := "llm4s-gemini",
    commonSettings,
    mimaFrozen("llm4s-gemini"),
    // Measured 87.53% statement coverage (`sbt "coverage; gemini/test; gemini/coverageReport"`) on
    // the code as carved out of core. Floor is the measured value rounded down to the nearest
    // 5. Never lower it. The `@Cloud` Gemini smoke suite in `modules/it` is not counted here.
    coverageFloor(85),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

// Anthropic carves third, and takes the Anthropic Java SDK out of core with it: after this,
// nothing in `llm4s-core` imports `com.anthropic`. `AnthropicStreamingHandler` stays in core -
// it is an SDK-free SSE parser behind `StreamingResponseHandler.forProvider`, which
// `AnthropicClient` does not use (it streams through the SDK).

lazy val anthropic = (project in file("modules/anthropic"))
  .dependsOn(core % "compile->compile;test->test", providerTestkit % Test)
  .settings(
    name := "llm4s-anthropic",
    commonSettings,
    mimaFrozen("llm4s-anthropic"),
    // Measured 81.32% statement coverage (`sbt "coverage; anthropic/test; anthropic/coverageReport"`)
    // on the code as carved out of core. Floor is the measured value rounded down to the nearest
    // 5. Never lower it. The `@Cloud` Anthropic smoke suite in `modules/it` is not counted here.
    coverageFloor(80),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.anthropic,
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

// `llm4s-openai-compatible` is a consolidation, not a pure move (#1132): DeepSeek, Z.ai and
// OpenRouter each had their own ~400-line copy of the same SDK-free chat-completions client, so
// they leave core as dialects over one `OpenAICompatibleClient`, which also serves the generic
// `openai-compatible` provider for any compatible endpoint. No dependency beyond core - keep it
// that way, so any user of an OpenAI-compatible endpoint can take it without an SDK.

lazy val openaiCompatible = (project in file("modules/openai-compatible"))
  .dependsOn(core % "compile->compile;test->test", providerTestkit % Test)
  .settings(
    name := "llm4s-openai-compatible",
    commonSettings,
    mimaFrozen("llm4s-openai-compatible"),
    // Measured 92.92% statement coverage (`sbt "coverage; openaiCompatible/test;
    // openaiCompatible/coverageReport"`) with Mistral and Cohere added as dialects; it was 92.68%
    // with the first three clients consolidated onto `OpenAICompatibleClient`, their suites moved
    // from core, and the generic provider's and dialects' own specs. Floor is the measured value
    // rounded down to the nearest 5. Never lower it. The `@Cloud` DeepSeek, OpenRouter and Cohere
    // smoke suites in `modules/it` are not counted here.
    coverageFloor(90),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

// Community providers that are not OpenAI-compatible live under `modules/providers/<name>`, one
// published `llm4s-<name>` artifact each, on the same release train (#1132). Voyage is the first:
// an embedding provider only, carved as-is from core with its config keys, `reference.conf`
// block and model dimensions. No dependency beyond core.

lazy val voyage = (project in file("modules/providers/voyage"))
  .dependsOn(core % "compile->compile;test->test", providerTestkit % Test)
  .settings(
    name := "llm4s-voyage",
    commonSettings,
    // Measured 89.69% statement coverage (`sbt "coverage; voyage/test; voyage/coverageReport"`)
    // on the code as carved out of core. Floor is the measured value rounded down to the nearest
    // 5. Never lower it.
    coverageFloor(85),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

// AWS Bedrock chat (#1008): rebuilt from #1029 as a `ProviderDescriptor` over the Bedrock Converse
// and ConverseStream APIs. It takes the AWS SDK v2 `bedrockruntime` artifact (Apache-2.0, the same
// SDK release train as `llm4s-rag`'s S3 client); core gains no dependency. `sts`, `sso` and `ssooidc`
// are there because the SDK loads web-identity (IRSA), `role_arn` and SSO credentials through them
// reflectively and silently skips those sources without them (#3127).

lazy val bedrock = (project in file("modules/providers/bedrock"))
  .dependsOn(core % "compile->compile;test->test", providerTestkit % Test)
  .settings(
    name := "llm4s-bedrock",
    commonSettings,
    // Measured 96.39% statement coverage (`sbt "coverage; bedrock/test; bedrock/coverageReport"`).
    // Floor is the measured value rounded down to the nearest 5. Never lower it. The `@Cloud`
    // Bedrock smoke suite in `modules/it` is not counted here.
    coverageFloor(95),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.awsBedrockRuntime,
      Deps.awsSts,
      Deps.awsSso,
      Deps.awsSsoOidc,
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

// Jina AI embeddings (#1028): an embedding provider only, rebuilt from #1060 as an
// `EmbeddingProviderDescriptor` with a typed `JinaTask` setting. No dependency beyond core.

lazy val jina = (project in file("modules/providers/jina"))
  .dependsOn(core % "compile->compile;test->test", providerTestkit % Test)
  .settings(
    name := "llm4s-jina",
    commonSettings,
    // Measured 100.00% statement coverage (`sbt "coverage; jina/test; jina/coverageReport"`). Floor is
    // the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(100),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

// Jev (TypeSafe's System One decision model, #1265): a typed decision client, not a chat or embedding
// provider. It has no `ProviderDescriptor`, implements neither `LLMClient` nor `EmbeddingProvider`, and
// returns no `Completion`: Jev takes a state and typed questions (Noul, Choice, Score) and answers each
// with a probability, a selection or a score. Beta, like the other community modules. No dependency
// beyond core.

lazy val jev = (project in file("modules/providers/jev"))
  .dependsOn(core % "compile->compile;test->test", providerTestkit % Test)
  .settings(
    name := "llm4s-jev",
    commonSettings,
    // Measured 98.72% statement coverage (`sbt "coverage; jev/test; jev/coverageReport"`). Floor is the
    // measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(95),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

// Cohere embeddings: an embedding provider only, as an `EmbeddingProviderDescriptor` with a typed
// `CohereInputType` setting. Cohere's native `/v2/embed` is not OpenAI-compatible (`texts`,
// `input_type`, `embedding_types`, vectors keyed by type), so it is a module of its own and not a
// dialect in `llm4s-openai-compatible`, where Cohere chat lives. No dependency beyond core.

lazy val cohere = (project in file("modules/providers/cohere"))
  .dependsOn(core % "compile->compile;test->test", providerTestkit % Test)
  .settings(
    name := "llm4s-cohere",
    commonSettings,
    // Measured 100.00% statement coverage (`sbt "coverage; cohere/test; cohere/coverageReport"`). Floor is
    // the measured value rounded down to the nearest 5. Never lower it. The `@Cloud`
    // `CohereEmbeddingsSmokeSpec` in `modules/it` is not counted here.
    coverageFloor(100),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

// `llm4s-watsonx` (#1019): IBM watsonx.ai. Not OpenAI-compatible - it authenticates by
// exchanging an IBM Cloud API key for an IAM bearer token and has its own chat request and
// response shapes - so it is a provider module of its own rather than a dialect in
// `openai-compatible`. No dependency beyond core.

lazy val watsonx = (project in file("modules/providers/watsonx"))
  .dependsOn(core % "compile->compile;test->test", providerTestkit % Test)
  .settings(
    name := "llm4s-watsonx",
    commonSettings,
    // Measured 99.24% statement coverage (`sbt "coverage; watsonx/test; watsonx/coverageReport"`).
    // Floor is the measured value rounded down to the nearest 5. Never lower it. The live check is
    // the `@Cloud` probe suite `WatsonXAssumptionProbeSpec` in `modules/it`, which needs an IBM Cloud
    // account and has not been run yet (#1314).
    coverageFloor(95),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

// `llm4s-perplexity` (#1026): Perplexity's Agent API (`/v1/agent`), which replaced Sonar Chat Completions. It
// speaks the OpenAI Responses format, not `/chat/completions`, so it is a provider module of its own rather than a
// dialect in `openai-compatible`. No dependency beyond core.

lazy val perplexity = (project in file("modules/providers/perplexity"))
  .dependsOn(core % "compile->compile;test->test", providerTestkit % Test)
  .settings(
    name := "llm4s-perplexity",
    commonSettings,
    // Measured 99.37% statement coverage (`sbt "coverage; perplexity/test; perplexity/coverageReport"`). Floor is
    // the measured value rounded down to the nearest 5. Never lower it. The `@Cloud` `PerplexitySmokeSpec` in
    // `modules/it` is not counted here.
    coverageFloor(95),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

// `llm4s-jlama` (#2284): a local model run inside the JVM by Jlama, a pure-Java inference engine, so a first answer
// needs no API key and no model server. Jlama's only llm4s dependency is core. Its unit tests stub the engine and
// never download a model; the nightly `jlama-nightly.yml` workflow runs `LocalJlamaExample` against a real 1B model.

lazy val jlama = (project in file("modules/providers/jlama"))
  .dependsOn(core % "compile->compile;test->test", providerTestkit % Test)
  .settings(
    name := "llm4s-jlama",
    commonSettings,
    // Measured 87.34% statement coverage (`sbt "coverage; jlama/test; jlama/coverageReport"`). Floor is the measured
    // value rounded down to the nearest 5. Never lower it. The engine over a real model (`JlamaEngine.Loaded`) is
    // run only by the nightly sample, not counted here.
    coverageFloor(85),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      // findbugs annotations (LGPL-2.1, via jinjava) are compile-time only: no class of them is loaded at runtime.
      Deps.jlamaCore.excludeAll(ExclusionRule("com.google.code.findbugs", "annotations")),
      Deps.jlamaJinjava.excludeAll(ExclusionRule("com.google.code.findbugs", "annotations")),
      Deps.jlamaGuava,
      Deps.scalatest % Test
    )
  )

// `llm4s-provider-testkit` (#1133) is what a provider module's `Llm4s<Name>ModuleSpec` is written
// with: discovery, sole ownership, explicit registration, the config-to-client round trip and
// the `reference.conf` credential binding, as assertions, plus config loading from a HOCON
// string and an injected environment and a local stub HTTP server. It is published so that a
// provider module outside this repository can prove itself the way the in-repo ones do; those
// helpers used to live in core's test sources, which are not published. A test library, so
// ScalaTest is a compile dependency. Every in-repo provider module dogfoods it (`% Test`).
//
// It needs JDK 21: the interruption checks run on `Thread.ofVirtual` and the local server on
// `Executors.newVirtualThreadPerTaskExecutor` (#1582), as every llm4s artifact does: the whole build
// emits JDK 21 bytecode (`Common.javaRelease`, #1493).
//
// Core's own tests cannot use it - that would be a project cycle - so anything core's tests
// share with it lives in core's main sources, `private[llm4s]` (`config.ReferenceConfig`).
lazy val providerTestkit = (project in file("modules/provider-testkit"))
  .dependsOn(core)
  .settings(
    name := "llm4s-provider-testkit",
    commonSettings,
    // Measured 92.10% statement coverage (`sbt "coverage; providerTestkit/test;
    // providerTestkit/coverageReport"`). Floor is the measured value rounded down to the nearest
    // 5. Never lower it.
    coverageFloor(90),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.scalatest,
      Deps.ujson
    )
  )

// `llm4s-schema-derivation` (#1472): a JSON schema derived from a case class with Scala 3 `Mirror`, so
// `completeStructured` needs no hand-written `ObjectSchema` that repeats the type. It layers on core's
// public API (it builds an `ObjectSchema` and calls `completeStructured`) and adds no dependency.
// `llm4s-agent` is test-only (#1912): `DerivedAgentOutputSpec` and the guide check that a derived schema is an
// agent's response format (`withOutput(SchemaOf[A].definition)`). The module itself never depends on the agent.
// `llm4s-agent-tools` is test-only too (#1473): `TypedToolSpec` compares a typed tool's schema and argument errors
// with the hand-built calculator's. `llm4s-testkit` is test-only too (#2329): `StreamStructuredSpec` streams a reply
// in chunks of every size with its `ScriptedLLMClient`.
lazy val schemaDerivation = (project in file("modules/schema-derivation"))
  .dependsOn(core % "compile->compile;test->test", agent % Test, agentTools % Test, testkit % Test)
  .settings(
    name := "llm4s-schema-derivation",
    commonSettings,
    // Measured 98.94% statement and 95.24% branch coverage (`sbt "coverage; schemaDerivation/test;
    // schemaDerivation/coverageReport"`), up from 88.63% when the recursion check and the external-package and
    // tool specs were added, and from 98.62% / 93.33% when the case keys and the given-aware check were; 99.38% / 96.00% with the run-time recursion guard; 96.24% / 93.13% with sum types (#2327), whose new code is mostly compile-time checks scoverage cannot see; 96.91% / 91.79% with constant annotation arguments (#2951), read inside the compiler too. Floor is the measured value rounded down to the nearest 5. Never lower it. Macro
    // code runs inside the compiler, where scoverage cannot see all of it; `CompileErrorsSpec` and the golden
    // specs exercise it when they compile.
    coverageFloor(95),
    // `DerivedToolsSpec` (#2326) reads the Scaladoc of a core method from its TASTy, which the compiler only does
    // when asked; the guide tells users of `Tools.derive` to add the same flag.
    Test / scalacOptions += "-Xread-docs",
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty
  )

// `llm4s-schema-iron` (#2294): `SchemaOf` and a uPickle `ReadWriter` for Iron refinement types (`Int :| Positive`),
// so a derived schema carries the refinement's bounds and a reply that breaks them fails to decode. A module of its
// own so that Iron (Apache-2.0) is not forced on every user of llm4s-schema-derivation; core gains no dependency.
// `llm4s-testkit` is test-only: the structured-output specs script their model with `ScriptedLLMClient`.
lazy val schemaIron = (project in file("modules/schema-iron"))
  .dependsOn(schemaDerivation, core % "test->test", testkit % Test)
  .settings(
    name := "llm4s-schema-iron",
    commonSettings,
    // Measured 96.00% statement and 89.04% branch coverage (`sbt "coverage; schemaIron/test; schemaIron/coverageReport"`).
    // Floor is the measured value rounded down to the nearest 5. Never lower it. The constraint walk is a macro,
    // which runs inside the compiler where scoverage cannot see it; `IronCompileErrorsSpec` exercises it.
    coverageFloor(95),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies += Deps.iron
  )

// `llm4s-prompt` (#2325): the `prompt"..."` and `system"..."` interpolators, which render each value through a
// `Promptable` found at compile time (derived with `Mirror` for case classes and enums) and fence `Untrusted` values.
// It layers on core's public API (it builds `Message`s and a `Conversation`) and adds no dependency.
lazy val prompt = (project in file("modules/prompt"))
  .dependsOn(core)
  .settings(
    name := "llm4s-prompt",
    commonSettings,
    // Measured 98.06% statement and 95.08% branch coverage (`sbt "coverage; prompt/test; prompt/coverageReport"`).
    // Floor is the measured value rounded down to the nearest 5. Never lower it. The interpolator's macro runs inside
    // the compiler, where scoverage cannot see it; `PromptCompileErrorsSpec` and the golden specs exercise it.
    coverageFloor(95),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty
  )

// `llm4s-testkit` (#1475) is for the people who USE llm4s: a scriptable fake `LLMClient` they can put
// in their own tests (`% Test`) instead of copying the mocks out of this repository, whose test sources
// are not published. It is a different audience from `llm4s-provider-testkit` above, which is for the
// authors of provider modules. Depends on core only, registers no provider, and has no test framework
// in its API, so it works with ScalaTest, MUnit and the rest. `openaiCompatible % Test`: the cassette specs (#459)
// record and replay a real provider client's HTTP through `CassetteHttpClient`.
lazy val testkit = (project in file("modules/testkit"))
  .dependsOn(core, openaiCompatible % Test)
  .settings(
    name := "llm4s-testkit",
    commonSettings,
    // Measured 100.00% statement and 100.00% branch coverage (`sbt "coverage; testkit/test;
    // testkit/coverageReport"`). Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(100),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test
    )
  )

// `llm4s-testcontainers` (#4495): ready-to-use Testcontainers for Ollama and the vector stores that need a server
// (pgvector, Qdrant, Redis Stack / Valkey, Elasticsearch, OpenSearch), test-scope for users. Docker lifecycle suites
// live in `modules/it` under `@Docker`.
lazy val testcontainers = (project in file("modules/testcontainers"))
  .dependsOn(core, ollama, ragCore, vectorstoreRedis, vectorstoreElasticsearch)
  .settings(
    name := "llm4s-testcontainers",
    commonSettings,
    // Measured 48.85% statement and 48.33% branch coverage without Docker
    // (`sbt "set testcontainers / coverageEnabled := true; testcontainers/testFull; testcontainers/coverageReport"`).
    // Floor is the measured value rounded down to the nearest 5. Docker lifecycle methods live in modules/it @Docker.
    coverageFloor(45),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.testcontainersCore,
      Deps.testcontainersOllama,
      Deps.testcontainersPostgresql,
      Deps.testcontainersQdrant,
      Deps.testcontainersElasticsearch,
      Deps.ujson,
      Deps.scalatest % Test
    )
  )

// `llm4s-capabilities` (#2331, experimental): capability-typed clients. `client.requireCapabilities[Vision & Tools](provider,
// model)` checks the model's `ModelMetadata` once, at the application's edge, and returns a `Capable[Vision & Tools]`;
// operations that need a capability take a `Capable[...]` of it, so passing a client not checked for it is a compile
// error. `model"openai/gpt-4o"` is typed at compile time from core's bundled model data. Depends on core, and on
// `llm4s-schema-derivation` as an optional dependency, needed only by `completeStructuredOf`; `llm4s-testkit` scripts
// the client in its specs.
lazy val capabilities = (project in file("modules/capabilities"))
  .dependsOn(core, schemaDerivation % "optional", testkit % Test)
  .settings(
    name := "llm4s-capabilities",
    commonSettings,
    // Measured 100.00% statement and 100.00% branch coverage (`sbt "coverage; capabilities/test;
    // capabilities/coverageReport"`). Floor is the measured value rounded down to the nearest 5. Never lower it. The
    // `CapabilityCheck` macro runs inside the compiler, where scoverage cannot see it; `CapabilityCompileErrorsSpec`
    // exercises it when it compiles.
    coverageFloor(100),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.scalatest % Test
    )
  )

// The OpenAI family carves fourth, split by shared client: OpenAI, Azure and Requesty all run
// on `OpenAIClient`, so they move together and took the SDK out of core - after this core has
// no vendor SDK at all. That SDK was Microsoft's `azure-ai-openai`, since deprecated; the
// client now runs on OpenAI's `openai-java`, which covers Azure too (#1132). OpenRouter,
// DeepSeek and Z.ai speak the same wire format without an SDK, so they are
// `llm4s-openai-compatible` above, which also holds `OpenAIConfig` (OpenRouter builds one).
// `openai` depends on that module for the config; it adds no SDK. The reverse edge must never
// exist - it would put `openai-java` (with OkHttp, Jackson and kotlin-stdlib) on the classpath
// of every OpenAI-compatible user.

lazy val openai = (project in file("modules/openai"))
  .dependsOn(core % "compile->compile;test->test", openaiCompatible, providerTestkit % Test)
  .settings(
    name := "llm4s-openai",
    commonSettings,
    mimaFrozen("llm4s-openai"),
    // Measured 80.42% statement coverage (`sbt "coverage; openai/test; openai/coverageReport"`)
    // after the move to `openai-java` (#1132), up from 62.34% at the carve and 73.72% at the
    // switch: `OpenAIClient` is at 85% with the streamed tool-call specs and
    // `OpenAIClientWireSpec`, which drives the real SDK transport against a local server. Floor is
    // 75, not 80, because 80.42% leaves under half a point of headroom. Never lower it.
    // `OpenAIEmbeddingProvider`'s anonymous HTTP client (12%) is still the thin spot. The `@Cloud`
    // OpenAI smoke suite in `modules/it` is not counted here.
    coverageFloor(75),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.openaiJava,
      Deps.ujson,
      Deps.scalatest % Test,
      Deps.scalamock % Test
    )
  )

// Microsoft Entra ID for Azure OpenAI (#2274): `DefaultAzureCredential` - managed identity, workload identity, the
// Azure CLI's login - as an `AccessTokenProvider`, for a section with `authentication = "entra-id"` and for code.
// `azure-identity` brings azure-core, MSAL4J, Netty and Reactor, so it is a module of its own rather than a
// dependency of the frozen `llm4s-openai`, which `frozenDependencyCheck` keeps off `com.azure`; `llm4s-openai`
// finds it through `META-INF/services`. It depends on `openai` for that SPI and for the client its specs drive.
lazy val azureIdentity = (project in file("modules/providers/azure-identity"))
  .dependsOn(core % "compile->compile;test->test", openai, providerTestkit % Test)
  .settings(
    name := "llm4s-azure-identity",
    commonSettings,
    // Measured 95.16% statement coverage (`sbt "coverage; azureIdentity/test; azureIdentity/coverageReport"`). Floor is
    // the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(95),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.azureIdentity,
      Deps.scalatest % Test
    )
  )

// A non-blocking pgvector store over Skunk (#4520), on the tables of PgVectorStore.
lazy val vectorstoreSkunk = (project in file("modules/vectorstore-skunk"))
  .dependsOn(ragCore)
  .settings(
    name := "llm4s-vectorstore-skunk",
    commonSettings,
    // Database suites are in modules/it (@Docker); unit tests cover placeholder rewriting and error handling.
    coverageDisabled,
    libraryDependencies ++= Seq(
      // Twiddles 1.0.0 declares MUnit on its compile classpath, but Skunk and Twiddles do not use it.
      Deps.skunk.exclude("org.scalameta" %% "munit"),
      Deps.catsEffect,
      Deps.scalatest % Test
    )
  )

// JWT-SVIDs from the SPIFFE Workload API (#4294). java-spiffe brings gRPC, so it is a module of its own.
lazy val spiffe = (project in file("modules/spiffe"))
  .dependsOn(core % "compile->compile;test->test", providerTestkit % Test, openaiCompatible % Test)
  .settings(
    name := "llm4s-spiffe",
    commonSettings,
    coverageFloor(70),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.spiffeCore,
      Deps.spiffeNettyLinux % Runtime,
      Deps.grpcApi,
      Deps.grpcStub     % Test,
      Deps.grpcProtobuf % Test,
      Deps.scalatest    % Test
    )
  )

// HashiCorp Vault (#2479): an `ApiKeyProvider` reading a provider's API key from Vault's KV secrets engine, cached
// and read again every refresh interval. One `GET` over llm4s's own HTTP client, so no Vault SDK and no dependency
// beyond core; `VaultApiKeyProviderSpec` in modules/it runs it against Vault in a container (@Docker).
lazy val secretsVault = (project in file("modules/secrets-vault"))
  .dependsOn(core % "compile->compile;test->test")
  .settings(
    name := "llm4s-secrets-vault",
    commonSettings,
    // Measured 100.00% statement coverage (`sbt "coverage; secretsVault/test; secretsVault/coverageReport"`). Floor is the
    // measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(100),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test
    )
  )

// AWS Secrets Manager (#2479): an `ApiKeyProvider` reading a provider's API key with `GetSecretValue`, cached and read
// again every refresh interval. One `POST` over llm4s's own HTTP client, signed with Signature Version 4 written out in
// the module, so no AWS SDK and no dependency beyond core; `AwsSecretsManagerApiKeyProviderIntegrationSpec` in
// modules/it runs it against moto's Secrets Manager in a container (@Docker).
lazy val secretsAws = (project in file("modules/secrets-aws"))
  .dependsOn(core % "compile->compile;test->test")
  .settings(
    name := "llm4s-secrets-aws",
    commonSettings,
    // Measured 100.00% statement coverage (`sbt "coverage; secretsAws/test; secretsAws/coverageReport"`). Floor is the
    // measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(100),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test
    )
  )

lazy val workspaceShared = (project in file("modules/workspace/workspaceShared"))
  .settings(
    name := "llm4s-workspace-shared",
    commonSettings,
    Compile / discoveredMainClasses := Seq.empty,
    // Not measured: excluded via ThisBuild / coverageExcludedPackages (org.llm4s.workspace.*)
    // and exercised only by containerised integration tests.
    coverageDisabled
  )

lazy val workspaceClient = (project in file("modules/workspace/workspaceClient"))
  // `agent` is for `codegen.CodeWorker` and `CodeGenExample`, which drive an `Agent` (#1242).
  // agentTestkit (tests): the workspace backends pass FileBackendContract and ReplayContract (design 4.33).
  .dependsOn(workspaceShared, core, agent, agentTestkit % Test)
  .settings(
    name := "llm4s-workspace-client",
    commonSettings,
    Compile / discoveredMainClasses := Seq.empty,
    // Not measured: excluded via ThisBuild / coverageExcludedPackages (org.llm4s.workspace.*)
    // and exercised only by containerised integration tests.
    coverageDisabled,
    // The Anthropic and Azure OpenAI SDKs used to be declared here too - a stale copy of
    // core's list. Nothing in this module imports com.anthropic or com.azure; they were
    // removed with the `anthropic` carve (#1132) so the Anthropic SDK leaves this module's
    // published POM as well as core's. Since the `openai` carve, Azure no longer reaches it
    // transitively through core either. jtokkit went the same way in the slice 5 hygiene
    // follow-up: nothing here imports com.knuddels.jtokkit (token counting is core's
    // `org.llm4s.context.tokens`, which brings jtokkit with it through `dependsOn(core)`).
    libraryDependencies ++= Seq(
      Deps.websocket,
      Deps.scalatest % Test,
      Deps.scalamock % Test,
      Deps.ujson,
      // Kept deliberately: pureconfig (from commonSettings) is a facade over Typesafe Config
      // and needs it at runtime, but no source file here imports com.typesafe.config, so an
      // import-based audit reads it as dead. Tika/POI/PDFBox/jsoup/Postgres/HikariCP/commons-io
      // were removed alongside this line - none of them was on any code path in this module.
      Deps.config
    )
  )

lazy val workspaceRunner = (project in file("modules/workspace/workspaceRunner"))
  // core: the program resolver and command tokenizer it shares with llm4s-agent-tools' shell tool (#3062)
  .dependsOn(workspaceShared, core)
  .enablePlugins(JavaAppPackaging, DockerPlugin)
  .settings(
    name := "llm4s-workspace-runner",
    commonSettings,
    Compile / mainClass := Some("org.llm4s.runner.RunnerMain"),
    // The Postgres driver and HikariCP used to be declared here as well. The runner has no
    // database code - nothing imports java.sql, org.postgresql or com.zaxxer - so they only
    // added a JDBC driver and a connection pool to the workspace-runner Docker image. Removed
    // in the slice 5 hygiene follow-up (#1132).
    libraryDependencies ++= Seq(
      Deps.cask,
      Deps.config
    ),
    appLogging,
    publish / skip := true,
    // llm4s-confine (design §4.39), compiled for this machine so the runner's tests confine commands as the image does.
    // Linux only: elsewhere commands run unconfined and the helper is never used. A Linux machine without `cc` fails
    // here, by design: on Linux an unconfined command is refused, so the tests could not run.
    Test / resourceGenerators += Def.task {
      val log = streams.value.log
      if (!sys.props.getOrElse("os.name", "").startsWith("Linux")) Seq.empty[File]
      else {
        val src = (Compile / sourceDirectory).value / "c" / "llm4s-confine.c"
        val out = target.value / "llm4s-confine"
        if (!out.exists || src.lastModified > out.lastModified) {
          val cmd = Seq("cc", "-O2", "-Wall", "-Wextra", "-Werror", "-o", out.getAbsolutePath, src.getAbsolutePath)
          log.info(s"Compiling ${src.getName}")
          if (scala.sys.process.Process(cmd).! != 0) sys.error(s"Could not compile ${src}: ${cmd.mkString(" ")}")
        }
        sys.props("llm4s.workspace.confine") = out.getAbsolutePath
        Seq.empty[File]
      }
    }.taskValue,
    // Not measured: Docker entry point, excluded via ThisBuild / coverageExcludedPackages
    // (org.llm4s.runner.*) and exercised only by containerised integration tests.
    coverageDisabled
  )
  .settings(WorkspaceRunnerDocker.settings)

// A small HTTP service - GET /health and GET /llm-check - for the staged-deployment workflow template
// (.github/workflows/deploy-staged.yml) and the Kustomize manifests in deploy/ (#846), grown into an example
// agent service (design 4.60): runs submitted to the store's run queue, an AgentWorker in the same process,
// events over SSE, readiness from the worker and SIGTERM draining. It is its own
// module, not part of `samples`, so cask and a pinned main class do not land on the examples' classpath.
// Unpublished: it is what a downstream project copies, so it depends on the library as a user's service
// would, and builds its image with the Docker plugin like `workspaceRunner` does.
lazy val deployService = (project in file("modules/deploy-service"))
  .dependsOn(
    core % "compile->compile;test->test",
    ollama,
    gemini,
    anthropic,
    openai,
    openaiCompatible,
    // the example agent service (design 4.60): the runtime, its run queue and worker, every store kind
    // `llm4s.agent.checkpointer.kind` can name, and the Prometheus backend behind GET /metrics
    agent,
    agentCheckpointSqlite,
    agentCheckpointPostgres,
    observabilityPrometheus,
    // POST /agui/threads/{threadId} and GET /agui/runs/{entryId}: the AG-UI example routes (#2451, slice U4)
    agentAgui,
    // GET /.well-known/agent-card.json and POST /a2a: the A2A example routes (#2450, slice A4)
    agentA2a,
    providerTestkit % Test
  )
  .enablePlugins(JavaAppPackaging, DockerPlugin)
  .settings(
    name := "llm4s-deploy-service",
    commonSettings,
    Compile / mainClass := Some("org.llm4s.deploy.DeployServiceMain"),
    // `cask.Main.main` starts the server on a background thread and returns, so an unforked `run`
    // finishes at once and sbt exits (in batch mode) with the server still starting. Forked, sbt waits
    // for the service's own JVM, which the server threads keep alive.
    run / fork := true,
    libraryDependencies ++= Seq(
      Deps.cask,
      Deps.ujson,
      Deps.scalatest % Test
    ),
    appLogging,
    publish / skip := true,
    // Measured 94.33% statement coverage (`sbt "coverage; deployService/test; deployService/coverageReport"`),
    // by unit tests plus the real routes on a real server on an ephemeral port, with the example agent service
    // (design 4.60) over the in-memory store. The entry point
    // (`DeployServiceMain`) is excluded via ThisBuild / coverageExcludedPackages. Floor is the measured
    // value rounded down to the nearest 5. Never lower it.
    coverageFloor(90)
  )
  .settings(DeployServiceDocker.settings)

// Reference apps that serve an llm4s agent over HTTP, `POST /chat` and `POST /chat/stream` (#1459): http4s over
// `llm4s-effect`, ZIO HTTP over `llm4s-zio`, Tapir endpoints served by tapir-http4s-server on the http4s app's
// Ember server, and Play 3 over `llm4s-pekko` (#2339). One module for all four: they share the protocol, the error
// mapping and the settings, and their dependencies do not conflict (ZIO HTTP's Netty is on no other classpath here,
// its zio is `llm4s-zio`'s, Tapir 1.11.20 is built on cats-effect 3.5 and fs2 3.11 and runs on the upgraded
// runtime, and Play runs on `llm4s-pekko`'s Pekko, pinned below). Its own module, not part of `samples`, so the HTTP
// stacks stay off the examples' classpath. Unpublished: it is what a user copies, so it depends on the library as a user's
// service would, and it is in neither the published artifacts nor the `docs` Scaladoc aggregate.
lazy val examplesHttp = (project in file("modules/examples-http"))
  .dependsOn(
    core,
    agent,
    llm4sEffect,
    llm4sZio,
    // The ZIO app mounts the published routes, so it carries no copy of them (#4518).
    zioHttp,
    llm4sPekko,
    // `--fake` serves a scripted client, so the app runs with no model and no key.
    testkit,
    ollama,
    gemini,
    anthropic,
    openai,
    openaiCompatible
  )
  .settings(
    name := "llm4s-examples-http",
    commonSettings,
    Compile / mainClass := Some("org.llm4s.examples.http.http4s.Http4sChatServerMain"),
    // Forked, so `sbt examplesHttp/run` serves until stopped instead of sharing sbt's JVM.
    run / fork         := true,
    run / connectInput := true,
    libraryDependencies ++= Seq(
      Deps.cats,
      Deps.catsEffect,
      Deps.fs2,
      Deps.http4sEmberServer,
      Deps.http4sDsl,
      Deps.tapirHttp4sServer,
      Deps.tapirSwaggerUiBundle,
      Deps.zioHttp,
      Deps.playGuice,
      Deps.playPekkoHttpServer,
      Deps.http4sEmberClient % Test,
      Deps.playTest          % Test,
      Deps.scalatest         % Test
    ),
    // Play 3.0 is built on Pekko 1.0; `llm4s-pekko` brings 1.7. Pekko refuses to start with mixed versions, so every
    // Pekko artifact Play brings is pinned to `llm4s-pekko`'s.
    dependencyOverrides ++= Deps.pekkoAlignedWithPlay,
    appLogging,
    publish / skip := true,
    // The Tapir app's documentation types: `derives Schema` expands there to Tapir's derivation code, hundreds of
    // synthetic statements that the OpenAPI tests exercise but statement coverage cannot attribute.
    coverageExcludedFiles := ".*examples/http/tapir/ChatSchemas\\.scala",
    // Measured 98.77% statement coverage (`sbt "coverage; examplesHttp/test; examplesHttp/coverageReport"`), by the
    // routes in memory and the servers on ephemeral ports. The entry points are excluded via
    // ThisBuild / coverageExcludedPackages. Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(95)
  )

@transient lazy val docSnippetsReport = taskKey[Unit](
  "List every Scala block of the documentation pages that are compile-checked, with its hash and whether it is skipped"
)

lazy val samples = (project in file("modules//samples"))
  .dependsOn(
    core,
    schemaDerivation,
    // `org.llm4s.samples.prompt.TypedPromptExample` (#2325), and docs/guide/prompts.md's snippets
    prompt,
    // `org.llm4s.samples.capability.CapabilityTypedClientExample` (#2331)
    capabilities,
    rag,
    knowledgegraph,
    memory,
    memoryPostgres,
    mcp,
    image,
    speech,
    ollama,
    gemini,
    anthropic,
    openai,
    azureIdentity,
    spiffe,
    vectorstoreSkunk % Test,
    openaiCompatible,
    voyage,
    bedrock,
    jina,
    jev,
    cohere,
    watsonx,
    perplexity,
    jlama,
    knowledgegraphNeo4j,
    observability,
    observabilityPrometheus,
    agent,
    agentTools,
    // The tapir sample (#2299) and docs/guide/tapir-tools.md's compiled snippets.
    llm4sTapir,
    // docs/guide/http-transport.md's compiled snippets (#2341).
    llm4sSttp,
    agentCheckpointSqlite,
    // The exit examples (design 4.38): semantic memory, and the coding agent's workspace backends. Test scope:
    // the workspace client's `FakeWorkspace`, and agent-testkit's `ManualClock` for the claims a stopped run leaves.
    agentMemory,
    workspaceClient % "compile->compile;test->test",
    llm4sEffect,
    llm4sZio,
    llm4sPekko,
    llm4sOx,
    // The Java RAG sample (#1491), `org.llm4s.samples.rag.JavaRagExample`.
    javaRag,
    // The Spring AI interop sample (#2278), `org.llm4s.samples.springai.SpringAiInteropExample`.
    springAi,
    // The guide `docs/guide/testing-with-the-testkit` is run by a spec in this module, and the exit examples'
    // acceptance suites script their model with it. Compile scope since #2295: the runnable
    // `org.llm4s.samples.json.JsoniterStructuredOutputExample` and (#2325)
    // `org.llm4s.samples.prompt.TypedPromptExample` script their model with it, so they need no API key.
    testkit,
    agentTestkit % Test,
    // Test scope: docs/guide/vector-store.md's Chroma, Elasticsearch, OpenSearch and Redis snippets are compiled (#2359).
    vectorstoreChroma        % Test,
    vectorstoreElasticsearch % Test,
    vectorstoreRedis         % Test,
    // Test scope: docs/guide/secrets.md's Vault and AWS Secrets Manager snippets are compiled.
    secretsVault % Test,
    secretsAws   % Test,
    // Test scope: docs/reference/doctor.md's `Doctor.run` snippet is compiled (#2283).
    doctor % Test,
    // Test scope: docs/guide/agents/ag-ui.md's snippets are compiled (#2451).
    agentAgui % Test,
    // Test scope: docs/guide/agents/a2a.md's snippet is compiled (#2450).
    agentA2a % Test,
    // Test scope: docs/guide/reference-architecture.md's gateway policy is compiled and checked against the
    // enterprise overlay's application.conf (#2315), whose gateway section is driven against provider-testkit's
    // local server.
    configPolicy    % Test,
    providerTestkit % Test,
    // Test scope: docs/getting-started/repl.md's snippets are compiled (#2342).
    repl % Test,
    // Test scope: docs/guide/agents/durable-checkpointers.md's and multiple-machines.md's Postgres snippets are
    // compiled (#2833).
    agentCheckpointPostgres % Test,
    // Test scope: docs/guide/knowledge-graph.md's PostgresGraphStore snippets are compiled (#2985).
    knowledgegraphPostgres % Test,
    // Test scope: docs/guide/zio-http-routes.md's snippets are compiled (#4518).
    zioHttp % Test
  )
  .settings(
    name := "llm4s-samples",
    commonSettings,
    // This module's test classpath pins zio-json 1.0.0 for guide/json-libraries.md; zio-http brings zio-schema-json,
    // which asks for 0.7.39. The guide's ZIO HTTP snippets are compiled, not run, so 1.0.0 serves both.
    dependencyOverrides += Deps.zioJson,
    publish / skip := true,
    // The flags Jlama needs (#2284). They apply only to a forked run: `sbt localJlamaDemo` forks for LocalJlamaExample.
    run / javaOptions ++= Seq("--add-modules=jdk.incubator.vector", "--enable-preview"),
    // Not measured: unpublished example code, excluded via ThisBuild / coverageExcludedPackages
    // (org.llm4s.samples.*). Samples are compile-checked, not covered.
    coverageDisabled,
    libraryDependencies += Deps.termflow,
    // Test scope unless noted: `JsonLibrariesGuideSpec` runs the recipes of docs/guide/json-libraries.md against the
    // real libraries. Samples are unpublished, so none of these reaches a user's classpath or a frozen module.
    libraryDependencies ++= Seq(
      Deps.cats,
      Deps.circeCore  % Test,
      Deps.ujsonCirce % Test,
      Deps.playJson   % Test,
      Deps.zioJson    % Test,
      // docs/guide/json-libraries.md's jsoniter-scala section (#2295). Compile scope: the runnable
      // `org.llm4s.samples.json.JsoniterStructuredOutputExample` uses the same bridge.
      Deps.jsoniterScalaCore,
      Deps.jsoniterScalaMacros,
      // docs/guide/kafka.md (#2297). Compile scope: the runnable pipeline `org.llm4s.samples.kafka` is built on it,
      // and modules/it runs that pipeline against a broker.
      Deps.fs2Kafka,
      Deps.kafkaClients,
      // The Spring AI interop sample (#2278): llm4s-spring-ai has Spring AI as a provided dependency, so the sample
      // brings it, as an application does. Compile scope: the sample runs with no API key.
      Deps.springAiModel,
      Deps.springAiClientChat,
      // docs/guide/vector-store.md's "Sharing your application's connection pool" doobie snippet (#2300)
      Deps.doobieHikari % Test,
      // docs/guide/testing-with-the-testkit.md's MUnit, munit-cats-effect, weaver and ZIO Test examples (#2335), each
      // a suite in src/test/scala/org/llm4s/samples/guides, so the fixtures the page shows compile and run.
      Deps.munit             % Test,
      Deps.munitCatsEffect   % Test,
      Deps.weaverCats        % Test,
      Deps.zioTestSamples    % Test,
      Deps.zioTestSbtSamples % Test,
      // docs/getting-started/configuration-in-code.md's ciris and zio-config examples (#2340), compiled by DocSnippets
      // and run by ConfigurationInCodeGuideSpec. Never a dependency of a published module.
      Deps.ciris     % Test,
      Deps.zioConfig % Test,
      // The tapir sample (#2299), `org.llm4s.samples.tapir.TapirEndpointToolsExample`: its endpoints run on tapir's
      // in-process stub server, so it needs no network. Compile scope, like the sample.
      Deps.tapirSttpStubServer
    ),
    testFrameworks ++= Seq(
      new TestFramework("munit.Framework"),
      new TestFramework("weaver.framework.CatsEffect"),
      new TestFramework("zio.test.sbt.ZTestFramework")
    ),
    appLogging,
    // The Scala blocks of the getting-started pages are compiled as test sources, so a snippet that no longer
    // compiles fails `sbt test` (#1477). The generator and its rules are in project/DocSnippets.scala; the blocks
    // that are deliberately not compiled are listed in src/test/docs-snippets/skip.txt.
    Test / sourceGenerators += Def.task {
      DocSnippets.generate(
        (ThisBuild / baseDirectory).value / "docs",
        baseDirectory.value / "src" / "test" / "docs-snippets" / "skip.txt",
        (Test / sourceManaged).value / "docsnippets",
        streams.value.log
      )
    }.taskValue,
    // Warnings (unused imports and values, in a snippet written to be read) are not errors in generated sources.
    Test / scalacOptions += "-Wconf:src=.*docsnippets.*:s",
    // BuiltinToolsGuideAgentSpec checks its copy of docs/guide/builtin-tools.md against the page with core's
    // GuideMirror (#2833). samples does not depend on core's tests (their fixture providers would join its
    // classpath), so it compiles that one helper file itself.
    Test / unmanagedSources += (ThisBuild / baseDirectory).value / "modules/core/src/test/scala/org/llm4s/testutil/GuideMirror.scala",
    docSnippetsReport := println(
      DocSnippets.report(
        (ThisBuild / baseDirectory).value / "docs",
        baseDirectory.value / "src" / "test" / "docs-snippets" / "skip.txt"
      )
    )
  )

lazy val configPolicy = (project in file("modules/config-policy"))
  // Every carved provider module, at runtime: `CheckPolicies` loads real provider config
  // through the registry, so a config naming a provider whose module is absent fails as "not
  // registered" before any policy runs. It must accept whatever a user's config names, not
  // just what CI's smoke config (ollama) happens to exercise. A provider carve adds itself
  // here; `CheckPoliciesProvidersSpec` checks each one resolves.
  // `doctor`: `org.llm4s.configpolicy.DoctorCli` forwards to the published doctor, so the in-repository command runs
  // it with every built-in provider module on the classpath.
  .dependsOn(
    core,
    doctor,
    ollama,
    gemini,
    anthropic,
    openai,
    azureIdentity,
    spiffe,
    openaiCompatible,
    bedrock,
    watsonx,
    perplexity,
    jlama
  )
  .settings(
    name := "llm4s-config-policy",
    commonSettings,
    publish / skip := true,
    // Not measured: unpublished CLI tooling, verified end-to-end by ConfigPolicyCiSmokeSpec (the CLIs against the
    // committed smoke config and each preset) rather than by unit-test coverage.
    coverageDisabled,
    // Env-var-based engine CLI (EnvCheckPolicies) calls sys.exit, so its runMain
    // is forked. Keep the forked working directory at the repo root so the
    // catalog engine's relative --config paths (CheckPolicies) still resolve.
    run / fork          := true,
    Test / fork         := true,
    run / baseDirectory := (LocalRootProject / baseDirectory).value,
    // Both engines compile here; Deps.config is also available transitively via core.
    libraryDependencies += Deps.config,
    appLogging,
    Compile / mainClass := Some("org.llm4s.configpolicy.CheckPolicies")
  )

// `llm4s-doctor` (#2283): the setup checker (#1481), published so an application runs it on its own classpath, with
// its own `application.conf` and only the provider modules it depends on: `sbt "Test/runMain
// org.llm4s.doctor.DoctorCli"` with the module as a test dependency, `cs launch` with no project, `exec:java` or a
// `JavaExec` task from Maven or Gradle (docs/reference/doctor.md). It depends on core only and discovers provider
// modules through `ProviderRegistry`; the provider modules are test-only, for the specs that check real providers'
// keys and model listers. `DoctorCli` is the manifest's main class, so `cs launch` finds it.
lazy val doctor = (project in file("modules/doctor"))
  .dependsOn(core % "compile->compile;test->test", ollama % Test, openai % Test)
  .settings(
    name := "llm4s-doctor",
    commonSettings,
    // Measured 92.85% statement and 80.80% branch coverage (`sbt "coverage; doctor/test; doctor/coverageReport"`).
    // Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(90),
    Compile / mainClass := Some("org.llm4s.doctor.DoctorCli"),
    // DoctorCli.main calls sys.exit with the report's exit code.
    run / fork  := true,
    Test / fork := true
  )

// `llm4s-repl` (#2342): one-import helpers for the Scala CLI REPL, Metals worksheets and scripts (`ask`, `extract`,
// `chat()`, `history`, `lastUsage`) over a `Session` context parameter. Experimental, and never a dependency of another
// module: it prints to the console and keeps the conversation in memory, so it is not for production code. It depends
// on core, `schemaDerivation` (`extract` is `completeStructuredOf`) and `testkit` (`Session.offline` is a
// `ScriptedLLMClient`, so a worksheet runs with no key or network). `scripts/check-repl-scripts.sh` runs
// `examples/repl/` against it with Scala CLI in CI.
lazy val repl = (project in file("modules/repl"))
  // llm4s-ollama is test-only: `Session.ollama` builds its section from config and needs the module only at run time.
  .dependsOn(core, schemaDerivation, testkit, ollama % Test)
  .settings(
    name := "llm4s-repl",
    commonSettings,
    // Measured 96.06% statement and 93.33% branch coverage (`sbt "coverage; repl/test; repl/coverageReport"`). Floor is the
    // measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(95),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.scalatest % Test
    )
  )

lazy val workspaceSamples = (project in file("modules/workspace/workspaceSamples"))
  .dependsOn(workspaceShared, workspaceRunner, workspaceClient, samples)
  .settings(
    name := "llm4s-workspace-samples",
    commonSettings,
    publish / skip := true,
    // `org.llm4s.samples.workspace.ScalaFixerOfflineExample` (#4524) compiles a small project with the real compiler and
    // runs its MUnit suite in process, so it needs no Scala CLI and no network.
    libraryDependencies ++= Seq(
      Deps.munit,
      "org.scala-lang" %% "scala3-compiler" % scalaVersion.value
    ),
    // Not measured: unpublished example code for the workspace modules.
    coverageDisabled
  )

// ---- slice 6 of the modularisation programme (#1133) ----
// `llm4s-observability` carries the tracing integrations that need nothing beyond core:
// Langfuse (registered as a `TracingBackend` through its own services entry), the trace
// collector with its model and store, and `CostTracker`. No third-party dependency, which is
// what lets `rag` depend on it for `RAGASLangfuseObserver` without passing anything on.
//
// What stays in core is the contract (D1 to D5): `Tracing`, `TraceEvent`, `TracingComposer`,
// `TracingMode` (`Console`, `NoOp`, `Named`), the `TracingBackend` SPI, `NoOpTracing`,
// `ConsoleTracing`, `TracingSettings`, and `MetricsCollector`. The `llm4s.tracing.langfuse`
// block moved with its reader into this module's `reference.conf`; core reads only
// `llm4s.tracing.mode` and hands the selected mode's block to its backend as `extras`.
//
// Test depends on core's tests for `MockHttpClient`/`FailingHttpClient` and `ReferenceConfig`.

lazy val observability = (project in file("modules/observability"))
  // `agent % Test` is for the Langfuse specs that trace a real `Agent` run. Test scope only:
  // `CostTracker` builds a `UsageSummary`, which stayed in core for this reason (D1, #1242).
  .dependsOn(core % "compile->compile;test->test", agent % Test)
  .settings(
    name := "llm4s-observability",
    commonSettings,
    libraryDependencies += Deps.cats,
    // Measured 94.52% statement coverage (`sbt "coverage; observability/test;
    // observability/coverageReport"`) on the code as carved out of core. Floor is the measured
    // value rounded down to the nearest 5. Never lower it.
    coverageFloor(90),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty
  )

// `llm4s-observability-prometheus` is the one integration that brings a third-party dependency
// of its own - the Prometheus client and its HTTP server - which is why it is not part of
// `llm4s-observability` (D4): `rag` depends on that module, and would otherwise pass Prometheus
// on to every RAG user. It holds `PrometheusMetrics`, `PrometheusEndpoint` and
// `MetricsConfigLoader`, which replaces `Llm4sConfig.metrics()` (D3), and the `llm4s.metrics`
// block whose defaults used to be hard-coded in that loader. With it gone, core declares no
// observability dependency; `MetricsCollector` stays there as the contract.
//
// Test depends on core's tests for `ReferenceConfig`, which proves the `llm4s.metrics` block.
lazy val observabilityPrometheus = (project in file("modules/observability-prometheus"))
  .dependsOn(core % "compile->compile;test->test")
  .settings(
    name := "llm4s-observability-prometheus",
    commonSettings,
    // Measured 70.56% statement coverage (`sbt "coverage; observabilityPrometheus/test;
    // observabilityPrometheus/coverageReport"`) on the code as carved out of core. Floor is the
    // measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(70),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.prometheusCore,
      Deps.prometheusHttp
    )
  )

// `llm4s-observability-micrometer` (#1466) is the Micrometer counterpart of `llm4s-observability-prometheus`: a
// `MetricsCollector` that writes into a `MeterRegistry` the application already has, so a Spring Boot or
// Quarkus service sees llm4s request, token, cost and error metrics next to its own with no second metrics
// stack. It depends on core and `micrometer-core` only. Micrometer stays out of every frozen module
// (`FrozenDependencies` bans `io.micrometer` there), and it is separate from the Prometheus module so
// that neither client reaches users who do not use it. The series names match `llm4s-observability-prometheus`
// (see docs/guide/observability/micrometer), so dashboards carry over.
lazy val observabilityMicrometer = (project in file("modules/observability-micrometer"))
  // `observabilityPrometheus % Test` is for `MicrometerPrometheusSeriesSpec`, which feeds the same calls to both
  // collectors and compares the series they expose. It is not a dependency users get.
  .dependsOn(core, observabilityPrometheus % Test)
  .settings(
    name := "llm4s-observability-micrometer",
    commonSettings,
    // Measured 99.49% statement and 97.83% branch coverage (`sbt "coverage; observabilityMicrometer/test;
    // observabilityMicrometer/coverageReport"`). Floor is the measured value rounded down to the nearest 5.
    // Never lower it.
    coverageFloor(95),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.micrometerCore,
      Deps.scalatest            % Test,
      Deps.micrometerPrometheus % Test
    )
  )

lazy val traceOpentelemetry = (project in file("modules/trace-opentelemetry"))
  // Test depends on core's tests for `ReferenceConfig`, which proves this module's
  // `reference.conf` binds `OTEL_*` under `llm4s.tracing.opentelemetry` (#1133).
  .dependsOn(core % "compile->compile;test->test")
  .settings(
    name := "llm4s-observability-otel",
    commonSettings,
    // Measured 34.15% statement coverage (`sbt "coverage; traceOpentelemetry/test;
    // traceOpentelemetry/coverageReport"`) from its in-module suites: OpenTelemetryTracingBackendSpec
    // (#1133), which covers the backend's registration and startup, and
    // OpenTelemetryTracingConfigSpec, which came with `OpenTelemetryConfig` and the
    // `llm4s.tracing.opentelemetry` block in the `observability` carve (29.20% before it). Span
    // export is exercised by modules/it/.../OpenTelemetryTracingSpec, which this number does not
    // include. Floor is the measured value rounded down to the nearest 5.
    coverageFloor(30),
    libraryDependencies ++= Seq(
      Deps.opentelemetryApi,
      Deps.opentelemetrySdk,
      Deps.opentelemetryExporterOtlp,
      Deps.opentelemetryExporterOtlpCommon,
      Deps.opentelemetryJacksonCore
    )
  )

// ---- slice 7 of the modularisation programme (#1242) ----
// `llm4s-agent` is the agent runtime: `org.llm4s.agent` (the `Agent`, guardrails, handoffs, the
// typed graph runtime and streaming events) and `org.llm4s.assistant` (the console
// assistant, tiered Beta). `agent.memory` was already carved into
// `llm4s-memory`, which does not depend on this module. Package names are unchanged.
//
// Nothing in core imports either package, and neither reads config, so the carve is a move.
// `UsageSummary` and `ModelUsage` went down to `llmconnect.model` first (D1, #1243) so that
// `llm4s-observability` need not depend on the agent runtime. Core keeps the contracts the
// agent is built on: `LLMClient`, `ToolRegistry`, `Tracing` and `TraceEvent`.
//
// Test depends on core's tests for `MockLLMClient`, `StubLLMClient` and the shared fixtures.
// Test scope only, `openai`, `anthropic` and `providerTestkit`: `AgentToolResultContractSpec` runs the
// tool loop through the real OpenAI and Anthropic clients against a local server and checks every
// request with the testkit's tool-result contract (#1703). Never make either provider a compile
// dependency: it would put a vendor SDK on every agent user's classpath.
lazy val agent = (project in file("modules/agent"))
  .dependsOn(core % "compile->compile;test->test", openai % Test, anthropic % Test, providerTestkit % Test)
  .settings(
    name := "llm4s-agent",
    commonSettings,
    mimaFrozen("llm4s-agent"),
    // Measured 80.80% statement coverage (`sbt "coverage; agent/test; agent/coverageReport"`) on the
    // code as carved out of core; 92.81% with run-claim leases and fencing (#1700), when the floor
    // was raised. Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(90),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.cats,
      Deps.ujson,
      Deps.ox,
      Deps.scalamock % Test
    )
  )

// `llm4s-agent-testkit` (#1700) is what a `Checkpointer`'s spec is written with: `CheckpointerContract`,
// the store contract as a ScalaTest suite - atomic commits, conflicts, event numbering, compaction,
// `deleteThread`, run-claim leases and fencing, and two `GraphRuntime`s contending over one store -
// plus the `ManualClock` it drives claim expiry with. It is published so that a store outside this
// repository proves itself the way the in-repo ones do, as `llm4s-provider-testkit` is for providers.
// It also has `FileBackendContract` (#1904), whose agent runs are driven by `llm4s-testkit`'s `ScriptedLLMClient`,
// and `LongTermStoreContract` (#2453), the suite every `LongTermStore` passes.
// A test library, so ScalaTest is a compile dependency. `llm4s-agent`'s own tests cannot use it - that
// would be a project cycle - so `InMemoryCheckpointer` passes it here, in the testkit's own tests.
lazy val agentTestkit = (project in file("modules/agent-testkit"))
  .dependsOn(agent, testkit)
  .settings(
    name := "llm4s-agent-testkit",
    commonSettings,
    // Measured 98.26% statement coverage (`sbt "coverage; agentTestkit/test; agentTestkit/coverageReport"`)
    // on its first version: the suite runs itself against `InMemoryCheckpointer`. Floor is the
    // measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(95),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.scalatest,
      Deps.ujson
    )
  )

// `llm4s-agent-checkpoint-sqlite` (#1701) is the first durable `Checkpointer`: `SqliteCheckpointer`, one SQLite file
// that survives a restart and that runtimes in several processes can share, fenced by run claims. Its own module,
// as the design (section 3.1) asks of every checkpoint adapter, because `llm4s-agent` is frozen and
// `frozenDependencyCheck` bans a JDBC driver there; the driver is declared here, never in `commonSettings`, at the
// version `llm4s-memory` already uses. It needs no service, so no suite needs a `modules/it` tier: its tests,
// including the one that kills a forked JVM mid-run and recovers in this one, run with `sbt test`.
lazy val agentCheckpointSqlite = (project in file("modules/agent-checkpoint-sqlite"))
  // test->test: the ReplayContract reference subjects live in agent-testkit's tests, and the child-supervision
  // behaviours (design 4.42), which run on every store, in agent's
  .dependsOn(agent % "compile->compile;test->test", agentTestkit % "test->compile;test->test")
  .settings(
    name := "llm4s-agent-checkpoint-sqlite",
    commonSettings,
    // Measured 97.96% statement coverage
    // (`sbt "coverage; agentCheckpointSqlite/test; agentCheckpointSqlite/coverageReport"`) on its first version.
    // Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(95),
    Test / fork                     := true,
    Test / testGrouping             := TestConcurrency.split(TestConcurrency.forks).value,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.sqlite,
      Deps.ujson,
      Deps.scalatest % Test
    )
  )

// `llm4s-agent-checkpoint-postgres` (#2130, design 4.50) is the networked `Checkpointer`: `PostgresCheckpointer`,
// shared by runtimes on several machines, claims and retention judged by the database's clock. Its own module, as
// every checkpoint adapter is, so `llm4s-agent` stays free of a JDBC driver; the driver and HikariCP are declared
// here at the versions `llm4s-memory-postgres` uses. The suites that need a server - the `CheckpointerContract`, the
// concurrency and cross-process cases - are in `modules/it` (`@Docker`); this module's own tests are the pure ones
// (configuration, schema steps, statements, bounds). `PostgresCheckpointer.longTermStore` (#2453) is the harness's
// `LongTermStore` in the same schema: it lives here because it needs this module's bounded calls and migrations.
lazy val agentCheckpointPostgres = (project in file("modules/agent-checkpoint-postgres"))
  // Test scope: `LiveRelayContract` over a fake server (#3458)
  .dependsOn(agent, agentTestkit % Test)
  .settings(
    name := "llm4s-agent-checkpoint-postgres",
    commonSettings,
    // Measured 32.11% statement coverage (`sbt "coverage; agentCheckpointPostgres/test;
    // agentCheckpointPostgres/coverageReport"`) on its first version: the in-module suite is the server-free part. The
    // real signal is `modules/it`'s contract, concurrency, clock, schema and cross-process suites, which run on every
    // PR against the pgvector service container and are not counted here. Floor is the measured value rounded down
    // to the nearest 5. Raised to 40 with S2's change notification (#2131, measured 42.94%). Never lower it.
    coverageFloor(40),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.postgres,
      Deps.hikariCP,
      Deps.ujson,
      Deps.scalatest % Test
    )
  )

// `llm4s-agent-memory` (#1911, design 4.31) is semantic memory for agents: `SemanticMemoryMiddleware` recalls a
// tenant's memories before a turn and records the turn after it, each write one replayable effect (C4) on a
// `TransactionalMemoryStore`. Its own module because `llm4s-memory` depends on core only and `llm4s-agent` must not
// depend on `llm4s-memory`. Test scope: the agent's test fixtures (`ScriptedLLMClient`), the SQLite checkpointer
// (a thread restored after the middleware is added, C5) and the testkit's `ReplayContract`. SQLite needs no
// service, so every suite runs here under `sbt test`. `llm4s-prompt` fences what it recalls as untrusted data (#3033).
lazy val agentMemory = (project in file("modules/agent-memory"))
  .dependsOn(
    agent % "compile->compile;test->test",
    memory,
    prompt,
    agentTestkit          % Test,
    agentCheckpointSqlite % "test->test"
  )
  .settings(
    name := "llm4s-agent-memory",
    commonSettings,
    // Measured 99.51% statement coverage (`sbt "coverage; agentMemory/test; agentMemory/coverageReport"`) on its first
    // version. Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(95),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test
    )
  )

// `llm4s-agent-a2a` (#2450, design docs/superpowers/specs/2026-12-05-a2a-protocol-design.md, RFC 0014): an agent as an
// A2A (Agent2Agent) 1.0 agent over the JSON-RPC binding - the agent card, tasks mapped onto threads, runs and
// `StreamEvent`s, input-required onto suspensions. Transport-free, like AG-UI's adapter: a server passes request
// bodies in and writes the replies out. Experimental, its own module so the frozen `llm4s-agent` does not move with
// the protocol. Test scope: the agent's scripted clients and tools.
lazy val agentA2a = (project in file("modules/agent-a2a"))
  .dependsOn(agent % "compile->compile;test->test")
  .settings(
    name := "llm4s-agent-a2a",
    commonSettings,
    // Measured 94.40% statement coverage (`sbt "coverage; agentA2a/test; agentA2a/coverageReport"`) on its first
    // version. Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(90),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest % Test
    )
  )

// `llm4s-agent-agui` (#2451, design docs/superpowers/specs/2026-12-01-agui-protocol-design.md, RFC 0012): AG-UI
// protocol support, so a front end that speaks AG-UI drives an llm4s agent. Experimental, as it follows the protocol
// in minor releases. Depends on `llm4s-agent` only (ujson comes through it): no HTTP library and no AG-UI SDK, so
// every server can use it; the route lives in the server (`modules/deploy-service` has the example routes). Test scope:
// the agent's test fixtures, and a JSON Schema validator that checks the events against AG-UI's published 1.0 schema.
lazy val agentAgui = (project in file("modules/agent-agui"))
  .dependsOn(agent % "compile->compile;test->test")
  .settings(
    name := "llm4s-agent-agui",
    commonSettings,
    // Measured 96.83% statement coverage (`set agentAgui/coverageEnabled := true; agentAgui/test; agentAgui/coverageReport`)
    // on its first version. Floor is the measured value rounded down to the nearest 5. Never lower it.
    coverageFloor(95),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalatest               % Test,
      Deps.scalatestplusScalacheck % Test,
      Deps.jsonSchemaValidator     % Test
    )
  )

// `llm4s-agent-tools` carries the ready-made tools: `org.llm4s.toolapi.builtin` (core utilities,
// filesystem, HTTP, shell, and the Brave, DuckDuckGo and Exa search clients) and the demo
// `toolapi.tools.WeatherTool`. They are integrations with third-party APIs, so they leave the
// frozen spine and version on their own train; core keeps the tool API they implement
// (`ToolFunction`, `ToolRegistry`, schemas, execution). Package names are unchanged.
//
// It depends on core only, not on the agent runtime (D2): the tools import nothing from
// `org.llm4s.agent`, and they serve plain tool calling through `ToolRegistry` as well. The search
// tools' config left core with them (D3): `ToolsConfigLoader` (now public; its no-argument loaders
// replace the removed `Llm4sConfig.load*SearchTool()` methods), the three `*SearchToolConfig`
// types, `ToolsConfigKeys`, and the `llm4s.tools` block of `reference.conf`.
//
// Test depends on core's tests for `ReferenceConfig`, which proves the `llm4s.tools` block.
lazy val agentTools = (project in file("modules/agent-tools"))
  .dependsOn(core % "compile->compile;test->test")
  .settings(
    name := "llm4s-agent-tools",
    commonSettings,
    // Measured 66.18% statement coverage (`sbt "coverage; agentTools/test; agentTools/coverageReport"`)
    // on the code as carved out of core. Floor is the measured value rounded down to the nearest 5.
    // Never lower it.
    coverageFloor(65),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.ujson,
      Deps.scalamock % Test
    )
  )

// `llm4s-tapir` (#2299) turns tapir endpoints into tools: each tool's parameter schema is derived from its endpoint's
// inputs, and a call decodes the model's arguments with the endpoint's codecs and sends them with sttp client 3. Like
// `llm4s-agent-tools` it depends on core's tool API only, not on the agent runtime; its end-to-end spec runs an agent,
// so the agent and the testkit are test dependencies. tapir-core and sttp's model and shared libraries reach no
// other published module. Experimental.
lazy val llm4sTapir = (project in file("modules/tapir"))
  .dependsOn(core, agent % Test, testkit % Test)
  .settings(
    name := "llm4s-tapir",
    commonSettings,
    coverageFloor(90), // measured 90.97% statements (84.62% branches), 2026-11-06
    Test / fork                     := true,
    Test / parallelExecution        := false,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.tapirCore,
      Deps.sttpClient3,
      Deps.ujson,
      Deps.tapirSttpStubServer % Test,
      Deps.scalatest           % Test
    )
  )

// `llm4s-sttp` (#2341): `SttpLlm4sHttpClient`, the provider clients' `Llm4sHttpClient` over a caller's sttp 4
// synchronous backend, so a service hands llm4s the backend (pool, proxy, logging, tracing, stub) it already has. It
// depends on core and sttp client 4's core only. The transport contract runs against it and the default JDK client;
// the guide spec drives the generic openai-compatible provider through a stub backend, so that is a test dependency.
// Experimental.
lazy val llm4sSttp = (project in file("modules/sttp"))
  .dependsOn(core % "compile->compile;test->test", openaiCompatible % Test)
  .settings(
    name := "llm4s-sttp",
    commonSettings,
    coverageFloor(95), // measured 100% statements (100% branches), 2026-11-11
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.sttpClient4,
      Deps.scalatest % Test
    )
  )

lazy val knowledgegraphNeo4j = (project in file("modules/knowledgegraph-neo4j"))
  .dependsOn(core, knowledgegraph)
  .settings(
    name := "llm4s-knowledgegraph-neo4j",
    commonSettings,
    Test / fork := true,
    libraryDependencies ++= Seq(
      Deps.neo4jDriver,
      Deps.scalatest % Test
    ),
    // Enforce >=80% statement coverage when running with `sbt "coverage; test"`
    // for the unit-test suite that ships with this module. Pre-existing gate, unchanged.
    coverageFloor(80)
  )

// `llm4s-knowledgegraph-postgres` (#2985) is a durable `GraphStore` on plain PostgreSQL, in the database pgvector RAG,
// agent memory and checkpoints already use. Its own module, as every Postgres adapter is, so `llm4s-knowledgegraph`
// stays free of a JDBC driver; the driver and HikariCP are declared here at the versions the other Postgres modules
// use. The suites that need a server - the shared `GraphStoreContract` and the schema, atomicity and timeout cases -
// are in `modules/it` (`@Docker`, against the pgvector service container); this module's own tests are the pure ones
// (configuration, statements, the transaction wrapper over a scripted connection).
lazy val knowledgegraphPostgres = (project in file("modules/knowledgegraph-postgres"))
  .dependsOn(core, knowledgegraph)
  .settings(
    name := "llm4s-knowledgegraph-postgres",
    commonSettings,
    // Measured 97.67% statement coverage (`sbt "coverage; knowledgegraphPostgres/test;
    // knowledgegraphPostgres/coverageReport"`) on its first version, over scripted connections; the server-side
    // behaviour is `modules/it`'s, which this does not count. Floor is the measured value rounded down to the nearest
    // 5. Never lower it.
    coverageFloor(95),
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.postgres,
      Deps.hikariCP,
      Deps.ujson,
      Deps.scalatest % Test
    )
  )

// Two OkHttp majors share this classpath, and it is left that way on purpose (#1132).
// `anthropic-java` and `openai-java` bring `com.squareup.okhttp3:okhttp:4.12.0`; OpenTelemetry's
// exporter brings `com.squareup.okhttp3:okhttp-jvm:5.x`. The artifact names differ, so nothing
// evicts either, but both jars hold package `okhttp3` (253 identical class names): the first
// jar on the classpath - 4.12.0 today - supplies the shared classes, and 5.x supplies only the
// classes 4.x lacks. The Anthropic and OpenAI clients (complete and stream) and the OTLP gRPC
// and HTTP exporters were all checked against local servers in this JVM, on this mixed
// classpath and with 4.x excluded; both work. Excluding 4.x here would test the SDKs against
// an OkHttp that `llm4s-anthropic` / `llm4s-openai` users do not get, and would hide the mix
// that users combining a provider module with `llm4s-observability-otel` do get. Note that
// the plain `okhttp:5.x` artifact is an empty stub for Maven/sbt consumers (the classes are in
// `okhttp-jvm`), so a dependencyOverrides bump of `okhttp` to 5.x would drop the classes.
// `MixedOkHttpClasspathSpec` (Local tier, so every `sbt test`) re-runs those checks here.
lazy val it = (project in file("modules/it"))
  .dependsOn(
    core,
    rag,
    // ChromaVectorStoreContractSpec (#4496), a @Docker suite against Chroma REST API v2
    vectorstoreChroma,
    // ElasticsearchVectorStoreSpec (#1469), a @Docker suite against a real cluster
    vectorstoreElasticsearch,
    // RedisVectorStoreSpec (#1470), a @Docker suite against Redis Stack
    vectorstoreRedis,
    // the VectorStoreContract and KeywordIndexContract suites of the Postgres, Qdrant, search-engine and Redis stores (#3000)
    ragTestkit % Test,
    // JRagPostgresIntegrationSpec (#4501), a @Docker suite: the Java RAG pipeline on the pgvector service
    javaRag % Test,
    knowledgegraph,
    memory,
    memoryPostgres,
    // the MemoryStoreContract and TransactionalMemoryStoreContract suites of PostgresMemoryStore (#3329)
    memoryTestkit % Test,
    // PostgresSemanticMemoryAgentSpec (#1002): SemanticMemoryMiddleware over PostgresMemoryStore in a full Agent run
    agentMemory % Test,
    mcp,
    image,
    speech,
    ollama,
    gemini,
    anthropic,
    openai,
    azureIdentity,
    spiffe,
    vectorstoreSkunk,
    openaiCompatible,
    voyage,
    bedrock,
    jina,
    jev,
    cohere,
    watsonx,
    perplexity,
    jlama,
    knowledgegraphNeo4j,
    // PostgresGraphStoreContractSpec and PostgresGraphStoreSpec (#2985), @Docker suites against the pgvector service
    knowledgegraphPostgres,
    workspaceClient,
    observability,
    observabilityPrometheus,
    traceOpentelemetry,
    agent,
    agentTestkit % Test,
    // ProviderSwitchingFailoverSpec (#380): mock provider servers and application-style config loading
    providerTestkit % Test,
    // CodingWorkspaceIntegrationSpec (design 4.38): a scripted model, and a run suspended and resumed over SQLite
    testkit               % Test,
    agentCheckpointSqlite % Test,
    // the PostgreSQL checkpointer's contract, concurrency and cross-process suites (design 4.50)
    agentCheckpointPostgres % Test,
    // DeployServiceSmokeSpec (design 4.60): the example agent service, started as a JVM process on Postgres
    deployService % Test,
    // OpenAIStructuredOutputSmokeSpec and GeminiStructuredOutputSmokeSpec (#2327): a derived sum-type schema against OpenAI and Gemini
    schemaDerivation % Test,
    // VaultApiKeyProviderSpec (#2479), a @Docker suite against Vault in dev mode
    secretsVault % Test,
    // AwsSecretsManagerApiKeyProviderIntegrationSpec (#2479), a @Docker suite against moto's Secrets Manager
    secretsAws % Test,
    // JCheckpointersPostgresSpec (#4499), a @Docker suite: a Java agent's conversations on the pgvector service
    javaApi % Test,
    // Container contract suites and ScalaTest/JUnit 5 examples for llm4s-testcontainers (#4495), @Docker tier
    testcontainers    % Test,
    springBootStarter % Test
  )
  .settings(
    name := "llm4s-it",
    commonSettings,
    publish / skip := true,
    // Not measured: `modules/it` has no src/main at all - it is a test-only host for
    // integration/smoke suites that exercise the OTHER modules' code, so its own
    // statement count is zero and any floor would be meaningless. It gets a real
    // policy (and a codecov flag) when it is populated with sources in a later slice.
    coverageDisabled,
    Test / fork := true,
    // The default run - including the aggregated `sbt test` - is the Local tier only.
    // Everything else needs a database, an image build, a model server or a paid API key.
    // The tier aliases swap this `-n` for their own tag, keeping the other options (see ItTiers.alias).
    //
    // Scoped to `test` rather than to the whole Test configuration on purpose: `testOnly`
    // names a suite explicitly, so `it/testOnly org.llm4s.vectorstore.PgVectorStoreSpec`
    // must run that suite whatever tier it is in. A filter there would answer a request for
    // one suite by running nothing, which is the failure this whole change is about.
    Test / test / testOptions += Tests.Argument(TestFrameworks.ScalaTest, "-n", ItTiers.Local),
    // ContainerisedWorkspaceTest runs against whatever `workspaceRunner/Docker/publishLocal`
    // produced; take the tag from the build so the test and the image cannot drift apart.
    Test / envVars += "LLM4S_WORKSPACE_IMAGE" -> s"llm4s/workspace-runner:${(workspaceRunner / Docker / version).value}",
    // KafkaTicketPipelineSpec (#2297) runs the Kafka pipeline of docs/guide/kafka.md against a broker. Its two sources are
    // compiled into this project's tests instead of depending on `samples`, whose resources (its application.conf, and
    // termflow's reference.conf) would change the configuration every other suite here loads.
    Test / unmanagedSources ++= {
      val dir = (samples / baseDirectory).value / "src" / "main" / "scala" / "org" / "llm4s" / "samples" / "kafka"
      Seq(dir / "Tickets.scala", dir / "TicketPipeline.scala")
    },
    // The GraphStore contract Neo4jGraphStoreContractSpec (#2970) and PostgresGraphStoreContractSpec (#2985) pass,
    // compiled here the same way
    Test / unmanagedSources +=
      (knowledgegraph / baseDirectory).value / "src" / "test" / "scala" / "org" / "llm4s" / "knowledgegraph" /
        "storage" / "GraphStoreContract.scala",
    itTierCheck := {
      val conv = fileConverter.value
      ItTiers.check(
        (Test / definedTests).value.map(_.name),
        (Test / fullClasspath).value.map(a => conv.toPath(a.data).toFile),
        streams.value.log
      )
      ItTiers.checkSearchTag((Test / sources).value, streams.value.log)
    },
    // One forked JVM per service group, run side by side when LLM4S_TEST_FORKS allows (Integration Tests sets it):
    // the @Docker suites took 5.6 min one after another (#3209). See project/ItGroups.scala.
    Test / testGrouping := ItGroups.grouping.value,
    // Any tier run proves its own membership first, so a mistagged suite fails where it is
    // noticed rather than by quietly running nothing.
    Test / test := (Test / test).dependsOn(itTierCheck).evaluated,
    libraryDependencies ++= Seq(
      Deps.cats                       % Test,
      Deps.scalatest                  % Test,
      Deps.fs2Kafka                   % Test,
      Deps.kafkaClients               % Test,
      Deps.junitJupiterApi            % Test,
      Deps.junitJupiterEngine         % Test,
      Deps.junitPlatformLauncher      % Test,
      Deps.springBootStarterTest      % Test,
      Deps.springBootTestcontainers   % Test,
      Deps.testcontainersJunitJupiter % Test
    )
  )

// ---- unified Scaladoc across the published modules ----
// The docs site publishes ONE API tree at /scaladoc/org/llm4s/..., and `pages.yml` used to
// build it from `core/doc` alone. That was right when core was the whole library; each carve
// slice (#1126) moves public API out of it, so by slice 3 the published Scaladoc had silently
// lost `rag`, `knowledgegraph`, `memory` and `memory-postgres` - the pages were simply not
// generated, which reads as "this API does not exist" rather than as a failure.
//
// This project owns no sources of its own: it borrows every published module's `Compile /
// sources` and depends on them for the classpath, so `docs/doc` is one Scaladoc run across
// the whole public API, with one index and one working search. It is a hand-rolled unidoc
// because sbt-unidoc 0.5.0 still invokes `dotty.tools.dottydoc.Main`, which does not exist in
// Scala 3.7 - it fails with ClassNotFoundException before generating anything.
//
// A module is listed here if and only if it is published. When a slice adds one, add it in
// the same commit, or its API silently vanishes from the site.
lazy val docs = (project in file("modules/docs"))
  .dependsOn(
    media,
    core,
    llm4sEval,
    ragLoaderApi,
    ragLoaderTestkit,
    ragCore,
    ragDocuments,
    ragS3,
    rag,
    ragTestkit,
    vectorstoreChroma,
    vectorstoreElasticsearch,
    vectorstoreRedis,
    knowledgegraph,
    memory,
    memoryPostgres,
    memoryTestkit,
    mcp,
    image,
    speech,
    ollama,
    gemini,
    anthropic,
    openai,
    azureIdentity,
    spiffe,
    vectorstoreSkunk,
    secretsVault,
    secretsAws,
    openaiCompatible,
    voyage,
    bedrock,
    jina,
    jev,
    cohere,
    watsonx,
    perplexity,
    jlama,
    providerTestkit,
    schemaDerivation,
    schemaIron,
    prompt,
    testkit,
    testcontainers,
    capabilities,
    doctor,
    repl,
    workspaceShared,
    workspaceClient,
    observability,
    observabilityPrometheus,
    observabilityMicrometer,
    traceOpentelemetry,
    agent,
    agentTestkit,
    agentCheckpointSqlite,
    agentCheckpointPostgres,
    agentMemory,
    agentA2a,
    agentAgui,
    agentTools,
    llm4sTapir,
    llm4sSttp,
    knowledgegraphNeo4j,
    knowledgegraphPostgres,
    llm4sEffect,
    llm4sZio,
    zioHttp,
    llm4sPekko,
    llm4sOx,
    javaApi,
    javaRag,
    reactor,
    springBootStarter,
    springAi
  )
  .settings(
    name := "llm4s-docs",
    commonSettings,
    publish / skip := true,
    // Provided-scope in spring-boot-starter and spring-ai, so not on the classpath they export.
    libraryDependencies ++= Seq(
      Deps.springBootActuator,
      Deps.springBoot4HealthApi,
      Deps.springWebmvc,
      Deps.springAiModel,
      Deps.springBootTestcontainers
    ),
    // Not measured: no sources of its own - it exists only to host the aggregate `doc` task.
    coverageDisabled,
    // A flat Seq, not a chain of `++`: each `++` nests the tree one level deeper, and at 57 modules the chain overflowed
    // scalac's stack while sbt compiled the build on CI's runners.
    Compile / sources := Seq(
      (media / Compile / sources).value,
      (core / Compile / sources).value,
      (llm4sEval / Compile / sources).value,
      (ragLoaderApi / Compile / sources).value,
      (ragLoaderTestkit / Compile / sources).value,
      (ragCore / Compile / sources).value,
      (ragDocuments / Compile / sources).value,
      (ragS3 / Compile / sources).value,
      (rag / Compile / sources).value,
      (ragTestkit / Compile / sources).value,
      (vectorstoreChroma / Compile / sources).value,
      (vectorstoreElasticsearch / Compile / sources).value,
      (vectorstoreRedis / Compile / sources).value,
      (knowledgegraph / Compile / sources).value,
      (memory / Compile / sources).value,
      (memoryPostgres / Compile / sources).value,
      (memoryTestkit / Compile / sources).value,
      (mcp / Compile / sources).value,
      (image / Compile / sources).value,
      (speech / Compile / sources).value,
      (ollama / Compile / sources).value,
      (gemini / Compile / sources).value,
      (anthropic / Compile / sources).value,
      (openai / Compile / sources).value,
      (azureIdentity / Compile / sources).value,
      (spiffe / Compile / sources).value,
      (vectorstoreSkunk / Compile / sources).value,
      (secretsVault / Compile / sources).value,
      (secretsAws / Compile / sources).value,
      (openaiCompatible / Compile / sources).value,
      (voyage / Compile / sources).value,
      (bedrock / Compile / sources).value,
      (jina / Compile / sources).value,
      (jev / Compile / sources).value,
      (cohere / Compile / sources).value,
      (watsonx / Compile / sources).value,
      (perplexity / Compile / sources).value,
      (jlama / Compile / sources).value,
      (providerTestkit / Compile / sources).value,
      (schemaDerivation / Compile / sources).value,
      (schemaIron / Compile / sources).value,
      (prompt / Compile / sources).value,
      (testkit / Compile / sources).value,
      (testcontainers / Compile / sources).value,
      (capabilities / Compile / sources).value,
      (doctor / Compile / sources).value,
      (repl / Compile / sources).value,
      (workspaceShared / Compile / sources).value,
      (workspaceClient / Compile / sources).value,
      (observability / Compile / sources).value,
      (observabilityPrometheus / Compile / sources).value,
      (observabilityMicrometer / Compile / sources).value,
      (traceOpentelemetry / Compile / sources).value,
      (agent / Compile / sources).value,
      (agentTestkit / Compile / sources).value,
      (agentCheckpointSqlite / Compile / sources).value,
      (agentCheckpointPostgres / Compile / sources).value,
      (agentMemory / Compile / sources).value,
      (agentA2a / Compile / sources).value,
      (agentAgui / Compile / sources).value,
      (agentTools / Compile / sources).value,
      (llm4sTapir / Compile / sources).value,
      (llm4sSttp / Compile / sources).value,
      (knowledgegraphNeo4j / Compile / sources).value,
      (knowledgegraphPostgres / Compile / sources).value,
      (llm4sEffect / Compile / sources).value,
      (llm4sZio / Compile / sources).value,
      (zioHttp / Compile / sources).value,
      (llm4sPekko / Compile / sources).value,
      (llm4sOx / Compile / sources).value,
      (javaApi / Compile / sources).value,
      (javaRag / Compile / sources).value,
      (reactor / Compile / sources).value,
      (springBootStarter / Compile / sources).value,
      (springAi / Compile / sources).value
    ).flatten,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    // Cross-links (#2291): a source link on every member, to the release tag (`main` for a snapshot); links out to
    // the JDK, Scala, cats, cats-effect, upickle and ZIO types in signatures; and a root page linking to the guides.
    // scripts/check-scaladoc-crosslinks.sh checks the generated HTML in CI's ScalaDoc job and before a deploy.
    Compile / doc / scalacOptions ++= {
      val root     = (ThisBuild / baseDirectory).value
      val revision = if (isSnapshot.value) "main" else s"v${version.value}"
      // Matched against the classpath entry a symbol comes from, first match wins, so the JDK's (a `jrt:` module
      // path, not a jar) comes last.
      val external = Seq(
        ".*/cats-effect[^/]*\\.jar.*::scaladoc2::https://typelevel.org/cats-effect/api/3.x/",
        ".*/cats-(core|kernel)[^/]*\\.jar.*::scaladoc2::https://typelevel.org/cats/api/",
        s".*/upickle_3[^/]*\\.jar.*::scaladoc3::https://javadoc.io/doc/com.lihaoyi/upickle_3/${Versions.upickle}/",
        s".*/upickle-core_3[^/]*\\.jar.*::scaladoc3::https://javadoc.io/doc/com.lihaoyi/upickle-core_3/${Versions.upickle}/",
        s".*/ujson_3[^/]*\\.jar.*::scaladoc3::https://javadoc.io/doc/com.lihaoyi/ujson_3/${Versions.upickle}/",
        s".*/zio_3[^/]*\\.jar.*::scaladoc3::https://javadoc.io/doc/dev.zio/zio_3/${Versions.zio}/",
        s".*/zio-streams_3[^/]*\\.jar.*::scaladoc3::https://javadoc.io/doc/dev.zio/zio-streams_3/${Versions.zio}/",
        ".*/scala3?-library[^/]*\\.jar.*::scaladoc3::https://scala-lang.org/api/3.x/",
        ".*java\\.base.*::javadoc::https://docs.oracle.com/en/java/javase/21/docs/api/java.base/"
      )
      Seq(
        "-project-version",
        version.value,
        "-project-logo",
        (root / "docs" / "image_assets" / "llm4s_logo.png").getPath,
        "-social-links:github::https://github.com/llm4s/llm4s",
        "-doc-root-content",
        (baseDirectory.value / "rootdoc.md").getPath,
        "-sourceroot",
        root.getPath,
        s"-source-links:github://llm4s/llm4s/$revision",
        external.mkString("-external-mappings:", ",", "")
      )
    }
  )

// The provider modules are optional dependencies (#1496): the facade compiles its typed client builders against them,
// but its POM marks them `<optional>`, so a Java user receives only core and the agent and declares the provider
// modules they call (`llm4s-ollama`, `llm4s-openai`, ...). A builder whose module is absent fails with a
// ConfigurationError naming the artifact to add (`ProviderModules`), not a NoClassDefFoundError.
lazy val javaApi = (project in file("modules/java-api"))
  .dependsOn(
    core % "compile->compile;test->test",
    agent,
    openai           % "optional",
    anthropic        % "optional",
    ollama           % "optional",
    gemini           % "optional",
    openaiCompatible % "optional",
    providerTestkit  % Test,
    // JCheckpointersSpec (#4499): the stores JCheckpointers finds on an application's classpath
    agentCheckpointSqlite   % Test,
    agentCheckpointPostgres % Test
  )
  .settings(
    name := "llm4s-java-api",
    commonSettings,
    // Measured 100.00% statement coverage (with the integration spec) (`sbt "coverage; javaApi/test; javaApi/coverageReport"`);
    // floor is the measured value rounded down to the nearest 5.
    coverageFloor(100),
    // JavaGuideSpec checks what the guide's snippets print by redirecting System.out and System.err, which are
    // process-wide. Run the suites one at a time, so another suite's snippets and stream threads cannot print into it,
    // and in a JVM of their own, so another module's unforked tests (an http4s server's log line) cannot either.
    Test / parallelExecution := false,
    Test / fork              := true,
    libraryDependencies ++= Seq(
      Deps.scalatest       % Test,
      Deps.junitJupiterApi % Test
    )
  )

// The Java facade for RAG (#1491): `JRag` over `llm4s-rag`'s pipeline. A module of its own, not part of
// `llm4s-java-api`, so a Java caller who only wants chat does not receive Tika, POI, PDFBox, the AWS SDKs and the
// JDBC drivers `llm4s-rag` brings. Experimental, like any new module until it has users.
lazy val javaRag = (project in file("modules/java-rag"))
  // java-api's test classes: `GuideDocs`, which reads docs/guide/java-rag.md for `JavaRagGuideSpec`, and its test
  // `application.conf`, whose canned providers let the guide's first snippet build from configuration.
  .dependsOn(javaApi % "compile->compile;test->test", rag)
  .settings(
    name := "llm4s-java-rag",
    commonSettings,
    // Measured 100.00% statement coverage (`sbt "coverage; javaRag/test; javaRag/coverageReport"`); floor is the measured
    // value rounded down to the nearest 5.
    coverageFloor(100),
    // JavaRagGuideSpec checks what the guide's snippets print by redirecting System.out and System.err, which are
    // process-wide. Run the suites one at a time, in a JVM of their own, so no other suite's output can print into
    // it, as java-api does.
    Test / parallelExecution        := false,
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.cats      % Test,
      Deps.scalatest % Test
    )
  )

// Reactor for the Java facade (#1492): `Streams.toFlux`, a `Flux<String>` over `JLlmClient.streamAsPublisher`'s JDK
// `Flow.Publisher`. A module of its own so that `llm4s-java-api` stays free of reactor-core. Experimental.
lazy val reactor = (project in file("modules/reactor"))
  // java-api's test classes: `StreamFixtures`' scripted clients, and `GuideDocs`, which reads docs/guide/java-reactor.md
  // for `ReactorGuideSpec`. `javaRag` is provided (#2727): `RagStreams` streams a `JRag` answer, so an application that
  // uses it has llm4s-java-rag already, and one that only streams replies gets no llm4s-rag on its classpath. Its test
  // classes carry `RagFakes`.
  .dependsOn(javaApi % "compile->compile;test->test", javaRag % "provided;test->test")
  .settings(
    name := "llm4s-reactor",
    commonSettings,
    // Measured 100.00% statement coverage (`sbt "coverage; reactor/test; reactor/coverageReport"`); floor is the measured
    // value rounded down to the nearest 5.
    coverageFloor(100),
    // ReactorGuideSpec checks what the guide's snippets print by redirecting System.out, which is process-wide. Run
    // the suites one at a time, so another suite's output cannot print into it, as java-api does, and in a JVM of its
    // own, so another module's tests, run alongside in a coverage leg (#3208), cannot either.
    Test / parallelExecution        := false,
    Test / fork                     := true,
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.reactorCore,
      Deps.reactorTest % Test,
      Deps.scalatest   % Test
    )
  )

lazy val springBootStarter = (project in file("modules/spring-boot-starter"))
  // core's test classes carry the `fixturechat` provider and its services entry, and the provider testkit a
  // local HTTP server: the specs for providers other than openai, anthropic and ollama use both (#1467).
  // `observabilityMicrometer` is provided, like Actuator: `LlmMetricsAutoConfiguration` records into the
  // application's MeterRegistry only when the application adds `llm4s-observability-micrometer` itself, so the
  // starter puts no Micrometer jar on a classpath that did not ask for one (#1466).
  // `bedrock` is a test dependency only, for the health indicator's redaction of nested credentials (#1820), and
  // `azureIdentity` for an Azure section with `authentication = entra-id` read from properties (#2274).
  // `openai`, `anthropic` and `ollama` are optional, as in java-api (#1496): the flat `llm4s.provider` keys build
  // their configs, but the application declares the provider module it uses. `gemini` is a test dependency: the
  // specs configure a Gemini section. `reactor` is optional, and Spring MVC provided, as Actuator: the streaming
  // templates are registered only when the application has them (#2279).
  .dependsOn(
    javaApi,
    reactor                 % "optional",
    openai                  % "optional",
    anthropic               % "optional",
    ollama                  % "optional",
    observabilityMicrometer % "provided",
    core                    % "test->test",
    providerTestkit         % Test,
    gemini                  % Test,
    bedrock                 % Test,
    azureIdentity           % Test
  )
  .settings(
    name := "llm4s-spring-boot-starter",
    commonSettings,
    // Measured 100.00% statement coverage (`sbt "coverage; springBootStarter/test;
    // springBootStarter/coverageReport"`); floor is the measured value rounded down to the
    // nearest 5.
    coverageFloor(100),
    // SpringBootGuideSpec captures System.err, which is process-wide: a JVM of its own, so another module's tests, run
    // alongside in a coverage leg (#3208), cannot print into it.
    Test / fork := true,
    libraryDependencies ++= Seq(
      Deps.springBootAutoConfigure,
      Deps.springBootActuator          % Provided,
      Deps.springBootTestcontainers    % Provided,
      Deps.testcontainersOllama        % Provided,
      Deps.scalatest                   % Test,
      Deps.springBootStarterTest       % Test,
      Deps.springBootTestcontainers    % Test,
      Deps.testcontainersOllama        % Test,
      Deps.springBootTestAutoConfigure % Test,
      Deps.springBootActuator          % Test,
      // MeterRegistry and /actuator/metrics as an application gets them, for LlmMetricsAutoConfigurationSpec.
      Deps.springBootActuatorAutoConfigure % Test,
      // Spring Boot 4's HealthIndicator, for LlmBoot4HealthIndicator; Boot 4 applications have it (#1467).
      Deps.springBoot4HealthApi % Provided,
      // @RestController and friends, for the Java migration guide's controller in src/test/web (#2282).
      Deps.springWebAnnotations % Test,
      Deps.springWebmvc         % Provided
    ) ++ Deps.springBootWeb.map(_ % Test),
    // The specs name the health and metrics types Spring Boot 4 moved through BootLine; this is its Boot 3 one.
    // src/test/web holds the Java migration guide's controller and its spec, which need spring-web: only this project
    // compiles it, since springBootStarterBoot4 recompiles src/test/scala and src/test/java on a classpath without it.
    Test / unmanagedSourceDirectories ++= Seq(
      (Test / sourceDirectory).value / "scala-boot3",
      (Test / sourceDirectory).value / "web"
    )
  )

// The starter's specs on Spring Boot 4 (#1467). It tests the starter's classes as published, compiled against Boot 3,
// on a Boot 4 classpath: the specs are the starter's own, recompiled here with boot4/src/test's BootLine. The Boot
// release is `Versions.springBoot4`; CI's "Spring Boot 4.x" job runs this on the 4.0 line and on the latest 4.x.
lazy val springBootStarterBoot4 = (project in file("modules/spring-boot-starter/boot4"))
  // The starter's optional provider modules (#1496) are not inherited: its specs build their configs.
  .dependsOn(
    springBootStarter,
    observabilityMicrometer,
    reactor         % Test,
    core            % "test->test",
    openai          % Test,
    anthropic       % Test,
    ollama          % Test,
    gemini          % Test,
    providerTestkit % Test,
    bedrock         % Test,
    azureIdentity   % Test
  )
  .settings(
    name := "llm4s-spring-boot-starter-boot4-tests",
    commonSettings,
    publish / skip := true,
    // Coverage of the starter is measured on its own specs (springBootStarter's floor); these run the same specs.
    coverageDisabled,
    libraryDependencies ++= Seq(
      Deps.scalatest            % Test,
      Deps.testcontainersOllama % Test
    ) ++ (Deps.springBoot4 ++ Deps.springBoot4Web).map(_ % Test),
    Test / unmanagedSourceDirectories ++= {
      val starterTest = (springBootStarter / Test / sourceDirectory).value
      Seq(starterTest / "scala", starterTest / "java")
    },
    Test / unmanagedResourceDirectories += (springBootStarter / Test / resourceDirectory).value
  )

// Spring AI interop (#2278): an llm4s client as a Spring AI `ChatModel` and `EmbeddingModel`, a Spring AI `ChatModel` as
// an llm4s `LLMClient`, and an auto-configuration that exposes the starter's client as a `ChatModel` bean. Spring AI is
// `provided`: the application brings the Spring AI release it uses (2.0.x, so Spring Boot 4 / Spring Framework 7), and
// no other module depends on this one. Experimental, as Spring AI's API still moves between minors.
lazy val springAi = (project in file("modules/spring-ai"))
  // core's test classes carry the `fixturechat` provider; the starter builds the client the auto-configuration adapts.
  .dependsOn(
    javaApi,
    core              % "test->test",
    testkit           % Test,
    springBootStarter % Test
  )
  .settings(
    name := "llm4s-spring-ai",
    commonSettings,
    // Measured 100.00% statement coverage (`sbt "coverage; springAi/test; springAi/coverageReport"`); floor is the measured
    // value rounded down to the nearest 5.
    coverageFloor(100),
    Compile / mainClass             := None,
    Compile / discoveredMainClasses := Seq.empty,
    libraryDependencies ++= Seq(
      Deps.springAiModel            % Provided,
      Deps.springBoot4AutoConfigure % Provided,
      Deps.scalatest                % Test,
      Deps.springAiClientChat       % Test,
      Deps.springAiOpenAi           % Test,
      Deps.reactorTest              % Test,
      // The native usages Spring AI's Anthropic and Bedrock models report, for SpringAiUsageSpec (#2765)
      Deps.anthropic         % Test,
      Deps.awsBedrockRuntime % Test
    ) ++ Deps.springBoot4.map(_ % Test)
  )

lazy val benchmarks = (project in file("modules/benchmarks"))
  .dependsOn(core, rag)
  .enablePlugins(JmhPlugin)
  .settings(
    name := "llm4s-benchmarks",
    commonSettings,
    publish / skip := true,
    // Measured 100.00% statement/branch coverage (`sbt "coverage; benchmarks/test;
    // benchmarks/coverageReport"`): BenchmarkSmokeTest deliberately instantiates and runs
    // every JMH benchmark. Floor is the measured value rounded down to the nearest 5, i.e.
    // 100, which encodes exactly that policy - a new benchmark must be added to the smoke
    // test. (Codecov ignores modules/benchmarks; this is a build-side gate only.)
    coverageFloor(100),
    appLogging,
    libraryDependencies ++= Seq(
      Deps.scalatest % Test
    )
  )

// ---- comparative benchmarks (#2288) ----
// llm4s, LangChain4j and Spring AI on the same scenarios, against one local mock OpenAI-compatible server (no API key,
// no network). LangChain4j and Spring AI are dependencies of these projects only, and none of them is in the root
// aggregate: `sbt test`, publishing and every published-module check (`frozenDependencyCheck`, `licenseCheck`) never
// see them. One project per library, so each library's cold start and footprint are measured on its own classpath.
// `sbt "benchmarksComparative/comparativeBenchmarks"` runs everything into target/comparative;
// docs/reference/comparative-benchmarks.md has the method. Not measured for coverage: benchmark code, never tested.
@transient lazy val comparativeColdStart = taskKey[File](
  "Time a fresh JVM's first chat call and count the jars, per compared library: target/comparative/coldstart.json"
)
lazy val comparativeColdStartRuns = settingKey[Int]("Fresh JVMs per library in comparativeColdStart")
lazy val comparativeBenchmarks = inputKey[Unit](
  "Cold start, the JMH scenarios (extra arguments go to JMH) and the results tables, into target/comparative"
)

// The Java projects carry no Scala library, so it is not counted in LangChain4j's or Spring AI's footprint.
lazy val comparativeJavaSettings: Seq[Def.Setting[?]] = Seq(
  publish / skip   := true,
  crossPaths       := false,
  autoScalaLibrary := false,
  // `-parameters`: Spring AI and LangChain4j read tool parameter names by reflection.
  javacOptions ++= Seq("--release", javaRelease, "-parameters"),
  // No Scala sources; set for scripts/check-doc-support.sh, which checks every project's bytecode level.
  scalacOptions ++= Seq("-java-output-version", javaRelease)
) ++ coverageDisabled

lazy val benchmarksComparativeHarness = (project in file("modules/benchmarks-comparative/harness"))
  .settings(name := "benchmarks-comparative-harness", comparativeJavaSettings)

lazy val benchmarksComparativeLlm4s = (project in file("modules/benchmarks-comparative/llm4s"))
  .dependsOn(benchmarksComparativeHarness, openaiCompatible, agent)
  .settings(
    name := "benchmarks-comparative-llm4s",
    commonSettings,
    publish / skip := true,
    coverageDisabled
  )

lazy val benchmarksComparativeLangchain4j = (project in file("modules/benchmarks-comparative/langchain4j"))
  .dependsOn(benchmarksComparativeHarness)
  .settings(
    name := "benchmarks-comparative-langchain4j",
    comparativeJavaSettings,
    libraryDependencies ++= Seq(Deps.langchain4j, Deps.langchain4jOpenAi)
  )

lazy val benchmarksComparativeSpringAi = (project in file("modules/benchmarks-comparative/spring-ai"))
  .dependsOn(benchmarksComparativeHarness)
  .settings(
    name := "benchmarks-comparative-spring-ai",
    comparativeJavaSettings,
    libraryDependencies ++= Seq(Deps.benchSpringAiOpenAi, Deps.benchSpringAiClientChat)
  )

lazy val benchmarksComparative = (project in file("modules/benchmarks-comparative/jmh"))
  .dependsOn(
    benchmarksComparativeHarness,
    benchmarksComparativeLlm4s,
    benchmarksComparativeLangchain4j,
    benchmarksComparativeSpringAi
  )
  .enablePlugins(JmhPlugin)
  .settings(
    name := "benchmarks-comparative",
    commonSettings,
    publish / skip := true,
    coverageDisabled,
    appLogging,
    comparativeColdStartRuns := 10,
    comparativeColdStart := {
      val java       = javaHome.value.getOrElse(file(sys.props("java.home"))) / "bin" / "java"
      val conv       = fileConverter.value
      val harnessJar = conv.toPath((benchmarksComparativeHarness / Compile / packageBin).value).toFile
      def library(
        name: String,
        version: String,
        mainClass: String,
        cp: Classpath,
        ownRef: xsbti.HashedVirtualFileRef
      ) = {
        val own  = conv.toPath(ownRef).toFile
        val jars = cp.map(a => conv.toPath(a.data).toFile)
        // The footprint is the library and what it pulls in: not the harness, not the adapter's own few classes.
        ComparativeColdStart.Library(name, version, mainClass, jars, jars.filterNot(j => j == harnessJar || j == own))
      }
      ComparativeColdStart.run(
        java,
        Seq(harnessJar),
        Seq(
          library(
            "llm4s",
            (ThisBuild / version).value,
            "org.llm4s.benchcmp.llm4s.Llm4sColdStart",
            (benchmarksComparativeLlm4s / Runtime / fullClasspathAsJars).value,
            (benchmarksComparativeLlm4s / Compile / packageBin).value
          ),
          library(
            "langchain4j",
            Versions.langchain4j,
            "org.llm4s.benchcmp.langchain4j.LangChain4jColdStart",
            (benchmarksComparativeLangchain4j / Runtime / fullClasspathAsJars).value,
            (benchmarksComparativeLangchain4j / Compile / packageBin).value
          ),
          library(
            "spring-ai",
            Versions.springAiBenchmark,
            "org.llm4s.benchcmp.springai.SpringAiColdStart",
            (benchmarksComparativeSpringAi / Runtime / fullClasspathAsJars).value,
            (benchmarksComparativeSpringAi / Compile / packageBin).value
          )
        ),
        comparativeColdStartRuns.value,
        (ThisBuild / baseDirectory).value / "target" / "comparative" / "coldstart.json",
        streams.value.log
      )
    },
    comparativeBenchmarks := Def.inputTaskDyn {
      val extra   = Def.spaceDelimited("<jmh arguments>").parsed
      val out     = (ThisBuild / baseDirectory).value / "target" / "comparative"
      val jmhArgs = Seq("-prof", "gc", "-rf", "json", "-rff", (out / "jmh.json").getAbsolutePath) ++ extra
      Def.sequential(
        comparativeColdStart,
        (Jmh / run).toTask(jmhArgs.mkString(" ", " ", "")),
        (Compile / runMain).toTask(s" org.llm4s.benchcmp.Report ${out.getAbsolutePath}")
      )
    }.evaluated
  )

lazy val gradleDemo = (project in file("modules/gradle-demo"))
  .dependsOn(core)
  .settings(
    name := "gradle-demo",
    commonSettings,
    publish / skip := true,
    libraryDependencies ++= Seq(
      Deps.scalatest % Test
    ),
    // Measured 100.00% statement coverage (`sbt "coverage; gradleDemo/test;
    // gradleDemo/coverageReport"`); floor is the measured value rounded down to the nearest 5.
    coverageFloor(100)
  )

// ---- Scalafix migration rules (#2330) ----
// Semantic rewrite rules that move user code across llm4s's breaking changes (docs/reference/scalafix.md#migration-rules).
// Scalafix rules compile against `scalafix-core`, which is Scala 2.13 only, so `scalafixRules` is a Scala 2.13
// build-tool module: Scalafix loads it into the build, and it never enters a user's runtime classpath. That does not
// conflict with the Scala 3-only library policy (#1126). It is published with every release as
// `org.llm4s:llm4s-scalafix_2.13` (in the root aggregate, so `sbt ci-release` publishes it), which is what
// `dependency:Llm4sMigrateFrom_0_7@org.llm4s::llm4s-scalafix:<version>` resolves. It is not in the BOM, which pins
// what a project's own resolution brings in: see `PublishedArtifacts.BuildTools`. The testkit projects are not
// published.
//
// The other projects are the scalafix-testkit layout: `scalafixInput` is user code compiled with SemanticDB
// against the *old* release (llm4s-core 0.4.1 from Maven Central), `scalafixOutput` is what the rules must produce,
// compiled against this checkout, and `scalafixTests` runs every rule on the input and compares the result with the
// output. `scalafixInput05` and `scalafixTests05` are the same for the rules from 0.5.x (`Llm4sMigrateFrom_0_5`), whose
// input compiles against the 0.5.1 artifacts; their expected output is in `scalafixOutput` too, under `fix/v1`.
// `scalafixInput06` and `scalafixTests06` test `Llm4sMigrateFrom_0_6` and the rules for the breaks since 0.6.0 on code compiled
// against the 0.6.0 artifacts, with the expected output under `fix/v06`, and `scalafixInput07` and `scalafixTests07`
// `Llm4sMigrateFrom_0_7` on code compiled against the 0.7.0 artifacts, with the expected output under `fix/v07`.
// `scalafixInput10` and `scalafixTests10` are those of `Llm4sMigrateFrom_1_0`, for code compiled against the 1.0.0
// artifacts, with the expected output under `fix/v10`.
// Neither input nor output is formatted
// (.scalafmt.conf excludes them), because the rules' output is compared byte for byte.
lazy val scalafixScala213 = "2.13.18"
// The scalafix-core the rules compile against; sbt-scalafix 0.14 adds scalafix-testkit at its own version (#3191)
lazy val rulesScalafixVersion = "0.12.1"
lazy val scalafixOldLlm4s     = "0.4.1"
lazy val scalafix05Llm4s      = "0.5.1"
lazy val scalafix06Llm4s      = "0.6.0"
lazy val scalafix07Llm4s      = "0.7.0"
lazy val scalafix10Llm4s      = "1.0.0"
lazy val scalafixTestLayout: Seq[Def.Setting[?]] = Seq(
  publish / skip       := true,
  mimaFailOnNoPrevious := false,
  // The fixtures keep `ToolFunction[_, _]` on purpose (the rules must rewrite it), and the release's publish job
  // reads the log of `sbt doc`, which compiles them, for warnings: scripts/check-scaladoc-warnings.sh.
  Compile / scalacOptions ++= {
    if (scalaVersion.value.startsWith("3."))
      Seq("-java-output-version", javaRelease, "-Wconf:msg=is deprecated for wildcard arguments of types:s")
    else Seq("-release", javaRelease)
  },
  Compile / doc / sources         := Seq.empty,
  Compile / mainClass             := None,
  Compile / discoveredMainClasses := Seq.empty
) ++
  // Verified by the golden files of `scalafixTests`; there is nothing of their own to measure.
  coverageDisabled

lazy val scalafixRules = (project in file("modules/scalafix-rules/rules"))
  .settings(
    name                 := "llm4s-scalafix",
    description          := PomDescriptions.of(name.value),
    scalaVersion         := scalafixScala213,
    crossScalaVersions   := Seq(scalafixScala213),
    mimaFailOnNoPrevious := false,
    // The only Scalafix rules the build runs
    // on these sources are syntactic, so neither 2.13 project emits SemanticDB.
    semanticdbEnabled := false,
    scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked", "-Xlint", "-Werror", "-release", javaRelease),
    // `Provided`: Scalafix loads a rule in a class loader whose parent is its own, so the `scalafix-core` (and the
    // scalameta and protobuf-java behind it) that runs is the one of the user's Scalafix, never one this POM names.
    // Declaring it would only make every user download a second, unused copy at the version this build compiles with.
    libraryDependencies += "ch.epfl.scala" %% "scalafix-core" % rulesScalafixVersion % Provided,
    // No Scaladoc of its own: the rules are documented in docs/reference/scalafix.md, and Scala 2.13 sources cannot
    // join the `docs` project's Scala 3 Scaladoc (`docsSourcesCheck` leaves this module out). Like every published
    // module its -javadoc.jar is the pointer (project/JavadocPointer.scala), which Maven Central requires.
    Compile / doc / sources                := Seq.empty,
    Compile / packageDoc / publishArtifact := true,
    Compile / packageDoc / mappings := {
      val conv = fileConverter.value
      JavadocPointer
        .mappings(target.value / "javadoc-pointer", s"${moduleName.value}_${scalaBinaryVersion.value}", version.value)
        .map { case (f, n) => (conv.toVirtualFile(f.toPath): xsbti.HashedVirtualFileRef) -> n }
    },
    Test / packageDoc / publishArtifact := false,
    // The rule code is measured by the golden files of `scalafixTests`, which run in another project; scoverage
    // cannot attribute those measurements here, so the module declares no floor of its own.
    coverageDisabled
  )

lazy val scalafixInput = (project in file("modules/scalafix-rules/input"))
  .settings(
    scalafixTestLayout,
    semanticdbEnabled                  := true,
    libraryDependencies += "org.llm4s" %% "llm4s-core" % scalafixOldLlm4s
  )

lazy val scalafixOutput = (project in file("modules/scalafix-rules/output"))
  .dependsOn(
    core,
    rag,
    agentTools,
    observabilityPrometheus,
    openaiCompatible,
    openai,
    anthropic,
    ollama,
    gemini,
    agent,
    memory,
    memoryPostgres,
    agentCheckpointPostgres,
    jev,
    secretsAws,
    secretsVault,
    knowledgegraph,
    knowledgegraphNeo4j,
    mcp,
    image,
    speech,
    observability,
    workspaceShared
  )
  .settings(scalafixTestLayout)

lazy val scalafixInput05 = (project in file("modules/scalafix-rules/input-0.5"))
  .settings(
    scalafixTestLayout,
    semanticdbEnabled := true,
    libraryDependencies ++= Seq("core", "openai-compatible", "openai", "anthropic", "gemini", "rag", "agent").map(m =>
      "org.llm4s" %% s"llm4s-$m" % scalafix05Llm4s
    )
  )

lazy val scalafixInput06 = (project in file("modules/scalafix-rules/input-0.6"))
  .settings(
    scalafixTestLayout,
    semanticdbEnabled := true,
    libraryDependencies ++= Seq("core", "openai-compatible", "openai", "anthropic", "gemini", "rag", "agent").map(m =>
      "org.llm4s" %% s"llm4s-$m" % scalafix06Llm4s
    )
  )

lazy val scalafixInput07 = (project in file("modules/scalafix-rules/input-0.7"))
  .settings(
    scalafixTestLayout,
    semanticdbEnabled := true,
    libraryDependencies ++= Seq("core", "openai-compatible", "openai", "anthropic", "gemini", "rag", "agent").map(m =>
      "org.llm4s" %% s"llm4s-$m" % scalafix07Llm4s
    )
  )

lazy val scalafixInput10 = (project in file("modules/scalafix-rules/input-1.0"))
  .settings(
    scalafixTestLayout,
    semanticdbEnabled := true,
    libraryDependencies ++= Seq(
      "core",
      "openai-compatible",
      "openai",
      "anthropic",
      "gemini",
      "rag",
      "agent",
      "memory",
      "memory-postgres",
      "agent-tools",
      "agent-checkpoint-postgres",
      "jev",
      "secrets-aws",
      "secrets-vault",
      "knowledgegraph",
      "knowledgegraph-neo4j",
      "mcp",
      "image",
      "speech",
      "observability",
      "workspace-shared"
    ).map(m => "org.llm4s" %% s"llm4s-$m" % scalafix10Llm4s)
  )

lazy val scalafixTests = (project in file("modules/scalafix-rules/tests"))
  .dependsOn(scalafixRules)
  .enablePlugins(ScalafixTestkitPlugin)
  .settings(
    scalafixTestLayout,
    scalaVersion       := scalafixScala213,
    crossScalaVersions := Seq(scalafixScala213),
    semanticdbEnabled  := false,
    libraryDependencies ++= Seq(
      Deps.scalatest % Test
    ),
    scalafixTestkitOutputSourceDirectories := (scalafixOutput / Compile / unmanagedSourceDirectories).value,
    scalafixTestkitInputSourceDirectories  := (scalafixInput / Compile / unmanagedSourceDirectories).value,
    scalafixTestkitInputClasspath := {
      // sbt 2 writes SemanticDB under semanticdbTargetRoot, off the classpath the testkit searches
      val conv = fileConverter.value
      (scalafixInput / Compile / fullClasspath).value :+
        Attributed.blank(
          conv.toVirtualFile((scalafixInput / Compile / semanticdbTargetRoot).value.toPath): xsbti.HashedVirtualFileRef
        )
    },
    scalafixTestkitInputScalacOptions := (scalafixInput / Compile / scalacOptions).value,
    scalafixTestkitInputScalaVersion  := (scalafixInput / Compile / scalaVersion).value,
    // The output must compile against this checkout: that is what proves a rewrite lands on the new API.
    Test / test     := (Test / test).dependsOn(scalafixOutput / Compile / compile).evaluated,
    Test / testOnly := (Test / testOnly).dependsOn(scalafixOutput / Compile / compile).evaluated
  )

lazy val scalafixTests05 = (project in file("modules/scalafix-rules/tests-0.5"))
  .dependsOn(scalafixRules)
  .enablePlugins(ScalafixTestkitPlugin)
  .settings(
    scalafixTestLayout,
    scalaVersion       := scalafixScala213,
    crossScalaVersions := Seq(scalafixScala213),
    semanticdbEnabled  := false,
    libraryDependencies ++= Seq(
      Deps.scalatest % Test
    ),
    scalafixTestkitOutputSourceDirectories := (scalafixOutput / Compile / unmanagedSourceDirectories).value,
    scalafixTestkitInputSourceDirectories  := (scalafixInput05 / Compile / unmanagedSourceDirectories).value,
    scalafixTestkitInputClasspath := {
      // sbt 2 writes SemanticDB under semanticdbTargetRoot, off the classpath the testkit searches
      val conv = fileConverter.value
      (scalafixInput05 / Compile / fullClasspath).value :+
        Attributed.blank(
          conv
            .toVirtualFile((scalafixInput05 / Compile / semanticdbTargetRoot).value.toPath): xsbti.HashedVirtualFileRef
        )
    },
    scalafixTestkitInputScalacOptions := (scalafixInput05 / Compile / scalacOptions).value,
    scalafixTestkitInputScalaVersion  := (scalafixInput05 / Compile / scalaVersion).value,
    Test / test                       := (Test / test).dependsOn(scalafixOutput / Compile / compile).evaluated,
    Test / testOnly                   := (Test / testOnly).dependsOn(scalafixOutput / Compile / compile).evaluated
  )

lazy val scalafixTests06 = (project in file("modules/scalafix-rules/tests-0.6"))
  .dependsOn(scalafixRules)
  .enablePlugins(ScalafixTestkitPlugin)
  .settings(
    scalafixTestLayout,
    scalaVersion       := scalafixScala213,
    crossScalaVersions := Seq(scalafixScala213),
    semanticdbEnabled  := false,
    libraryDependencies ++= Seq(
      Deps.scalatest % Test
    ),
    scalafixTestkitOutputSourceDirectories := (scalafixOutput / Compile / unmanagedSourceDirectories).value,
    scalafixTestkitInputSourceDirectories  := (scalafixInput06 / Compile / unmanagedSourceDirectories).value,
    scalafixTestkitInputClasspath := {
      // sbt 2 writes SemanticDB under semanticdbTargetRoot, off the classpath the testkit searches
      val conv = fileConverter.value
      (scalafixInput06 / Compile / fullClasspath).value :+
        Attributed.blank(
          conv
            .toVirtualFile((scalafixInput06 / Compile / semanticdbTargetRoot).value.toPath): xsbti.HashedVirtualFileRef
        )
    },
    scalafixTestkitInputScalacOptions := (scalafixInput06 / Compile / scalacOptions).value,
    scalafixTestkitInputScalaVersion  := (scalafixInput06 / Compile / scalaVersion).value,
    Test / test                       := (Test / test).dependsOn(scalafixOutput / Compile / compile).evaluated,
    Test / testOnly                   := (Test / testOnly).dependsOn(scalafixOutput / Compile / compile).evaluated
  )

lazy val scalafixTests07 = (project in file("modules/scalafix-rules/tests-0.7"))
  .dependsOn(scalafixRules)
  .enablePlugins(ScalafixTestkitPlugin)
  .settings(
    scalafixTestLayout,
    scalaVersion       := scalafixScala213,
    crossScalaVersions := Seq(scalafixScala213),
    semanticdbEnabled  := false,
    libraryDependencies ++= Seq(
      Deps.scalatest % Test
    ),
    scalafixTestkitOutputSourceDirectories := (scalafixOutput / Compile / unmanagedSourceDirectories).value,
    scalafixTestkitInputSourceDirectories  := (scalafixInput07 / Compile / unmanagedSourceDirectories).value,
    scalafixTestkitInputClasspath := {
      // sbt 2 writes SemanticDB under semanticdbTargetRoot, off the classpath the testkit searches
      val conv = fileConverter.value
      (scalafixInput07 / Compile / fullClasspath).value :+
        Attributed.blank(
          conv
            .toVirtualFile((scalafixInput07 / Compile / semanticdbTargetRoot).value.toPath): xsbti.HashedVirtualFileRef
        )
    },
    scalafixTestkitInputScalacOptions := (scalafixInput07 / Compile / scalacOptions).value,
    scalafixTestkitInputScalaVersion  := (scalafixInput07 / Compile / scalaVersion).value,
    Test / test                       := (Test / test).dependsOn(scalafixOutput / Compile / compile).evaluated,
    Test / testOnly                   := (Test / testOnly).dependsOn(scalafixOutput / Compile / compile).evaluated
  )

lazy val scalafixTests10 = (project in file("modules/scalafix-rules/tests-1.0"))
  .dependsOn(scalafixRules)
  .enablePlugins(ScalafixTestkitPlugin)
  .settings(
    scalafixTestLayout,
    scalaVersion       := scalafixScala213,
    crossScalaVersions := Seq(scalafixScala213),
    semanticdbEnabled  := false,
    libraryDependencies ++= Seq(
      Deps.scalatest % Test
    ),
    scalafixTestkitOutputSourceDirectories := (scalafixOutput / Compile / unmanagedSourceDirectories).value,
    scalafixTestkitInputSourceDirectories  := (scalafixInput10 / Compile / unmanagedSourceDirectories).value,
    scalafixTestkitInputClasspath := {
      // sbt 2 writes SemanticDB under semanticdbTargetRoot, off the classpath the testkit searches
      val conv = fileConverter.value
      (scalafixInput10 / Compile / fullClasspath).value :+
        Attributed.blank(
          conv
            .toVirtualFile((scalafixInput10 / Compile / semanticdbTargetRoot).value.toPath): xsbti.HashedVirtualFileRef
        )
    },
    scalafixTestkitInputScalacOptions := (scalafixInput10 / Compile / scalacOptions).value,
    scalafixTestkitInputScalaVersion  := (scalafixInput10 / Compile / scalaVersion).value,
    Test / test                       := (Test / test).dependsOn(scalafixOutput / Compile / compile).evaluated,
    Test / testOnly                   := (Test / testOnly).dependsOn(scalafixOutput / Compile / compile).evaluated
  )

// ---- relocation stubs for the 0.4.0 artifact rename ----
// Each project below publishes ONLY a POM at the retired coordinate, carrying a Maven
// `<relocation>` that points at its replacement. They deliberately carry no sources, no
// `commonSettings` and no Scala library, so they compile nothing (and have no MiMa baseline); see project/Relocation.scala
// for what a relocation POM does and does not achieve.
//
// Only coordinates with real published history on Maven Central get a stub - publishing a
// relocation for something that never existed would be noise. Verified present under
// https://repo1.maven.org/maven2/org/llm4s/ : core_3, workspaceclient_3, workspaceshared_3,
// trace-opentelemetry_3, knowledgegraph-neo4j_3 (all through 0.3.4).
//
// `workspacerunner`, `samples` and the other unpublished modules have `publish / skip` and
// no Central history, so they need no stub.

// The bill of materials: a POM that pins every published artifact to one version. Generated, not listed by
// hand: see project/Bom.scala. Its dependencyManagement block is written when the POM is made, because the
// list comes from tasks (`publish / skip` of every project) that `pomPostProcess` cannot read.
lazy val bom = (project in file("modules/bom"))
  .settings(Bom.settings)
  .settings(
    // Named here, not in Bom.settings: scripts/check-tier-drift.sh reads project names from this file.
    name                 := "llm4s-bom",
    mimaFailOnNoPrevious := false,
    // Uncached: the POM is edited in place after the plugin writes it, which sbt 2's cache of makePom would not see.
    makePom := Def.uncached {
      val conv     = fileConverter.value
      val pom      = conv.toPath(makePom.value).toFile
      val projects = Def.task((name.value, (publish / skip).value)).all(ScopeFilter(inAnyProject)).value
      val written = Bom.writeManagedDependencies(
        pom,
        PublishedArtifacts.managed(projects, (ThisBuild / scalaBinaryVersion).value),
        version.value
      )
      conv.toVirtualFile(written.toPath)
    }
  )

lazy val relocationCore = (project in file("modules/relocations/core"))
  .settings(Relocation.settings("core", "llm4s-core_3"), mimaFailOnNoPrevious := false)

lazy val relocationWorkspaceClient = (project in file("modules/relocations/workspaceclient"))
  .settings(Relocation.settings("workspaceclient", "llm4s-workspace-client_3"), mimaFailOnNoPrevious := false)

lazy val relocationWorkspaceShared = (project in file("modules/relocations/workspaceshared"))
  .settings(Relocation.settings("workspaceshared", "llm4s-workspace-shared_3"), mimaFailOnNoPrevious := false)

lazy val relocationTraceOpentelemetry = (project in file("modules/relocations/trace-opentelemetry"))
  .settings(Relocation.settings("trace-opentelemetry", "llm4s-observability-otel_3"), mimaFailOnNoPrevious := false)

lazy val relocationKnowledgegraphNeo4j = (project in file("modules/relocations/knowledgegraph-neo4j"))
  .settings(Relocation.settings("knowledgegraph-neo4j", "llm4s-knowledgegraph-neo4j_3"), mimaFailOnNoPrevious := false)
