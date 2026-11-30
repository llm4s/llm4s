import sbt._
import sbt.Keys._
import sbt.plugins.JvmPlugin

/**
 * sbt 2's `test` is `testQuick` (#3191): it runs only the suites that failed, never ran, or whose classes or their
 * dependencies changed, and its result is kept in the disk cache. CI restores that cache, so on a runner `test` would
 * skip suites whose real input is not a class: the `@DocsSpec` suites and `GuideMirror` (they read `docs/`), the
 * suites that read other repository files, and `modules/it`'s tiers (a database, a container, a model server). The
 * spike (#3180) counted about 180 of them.
 *
 * So wherever the `CI` environment variable is `true` (GitHub Actions sets it on every runner), or with
 * `-Dllm4s.testFull=true`, `Test / test` runs `testFull`: every suite, every time, with the same test options (`test /
 * testOptions` included, which is where `modules/it` keeps its tier filter). On a developer's machine `test` stays
 * incremental. `testOnly` always runs what it is given, so it needs nothing.
 *
 * A project setting that wraps `Test / test` (`(Test / test).dependsOn(x).evaluated`) wraps this definition: plugin
 * settings come first.
 */
object CiTests extends AutoPlugin {
  override def requires = JvmPlugin
  override def trigger  = allRequirements

  val full: Boolean =
    sys.props.get("llm4s.testFull").contains("true") || sys.env.get("CI").contains("true")

  override lazy val projectSettings: Seq[Def.Setting[?]] =
    if (!full) Nil
    else Seq(Test / test := (Test / testFull).value)
}
