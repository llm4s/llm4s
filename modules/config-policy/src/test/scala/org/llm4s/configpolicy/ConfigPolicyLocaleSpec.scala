package org.llm4s.configpolicy

import org.scalatest.funspec.AnyFunSpec
import org.scalatest.matchers.should.Matchers

import java.util.Locale

/**
 * Env and preset names are read the same whatever the JVM's default locale (#4155). Under Turkish or Azerbaijani,
 * the default-locale `"I".toLowerCase` is the dotless `ı`, so `STAGING` would become `stagıng` and match nothing.
 * `CheckPolicies` already reads `--env` with `Locale.ROOT`; these are the names read elsewhere.
 */
class ConfigPolicyLocaleSpec extends AnyFunSpec with Matchers {

  /**
   * Runs `body` with the default locale set to Turkish, restoring it afterwards. The locale is JVM-global: this
   * project's forked test JVM runs suites one at a time, and the monitor serialises callers within this suite.
   */
  private def turkish[A](body: => A): A = synchronized {
    val saved = Locale.getDefault
    Locale.setDefault(Locale.forLanguageTag("tr-TR"))
    try body
    finally Locale.setDefault(saved)
  }

  describe("Under a Turkish default locale") {

    it("EnvCheckPolicies reads --env and --preset written in capitals") {
      val parsed = turkish(EnvCheckPolicies.parseArgs(Array("--env=STAGING", "--preset=STAGING-BALANCED")))
      parsed match {
        case Right(options) =>
          options.env shouldBe "staging"
          options.preset shouldBe "staging-balanced"
          DefaultPolicies.getPreset(options.preset) shouldBe defined
        case Left(error) =>
          fail(s"Expected Right(Options), got Left($error)")
      }
    }

    it("CatalogEnvironment.fromString reads STAGING as staging, not as the prod fallback") {
      turkish(CatalogEnvironment.fromString("STAGING")) shouldBe CatalogEnvironment.Staging
    }

    it("ConfigPolicy.preset finds PERMISSIVE") {
      turkish(ConfigPolicy.preset("PERMISSIVE")) shouldBe Some(ConfigPolicy.permissive)
    }
  }
}
