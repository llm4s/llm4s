package org.llm4s.configpolicy

import org.scalatest.funspec.AnyFunSpec
import org.scalatest.matchers.should.Matchers

class EnvCheckPoliciesSpec extends AnyFunSpec with Matchers {

  describe("EnvCheckPolicies argument parser") {
    it("should parse --env argument correctly") {
      val parsed = EnvCheckPolicies.parseArgs(Array("--env=prod", "--preset=prod-safe", "--verbose"))
      parsed shouldBe Right(EnvCheckPolicies.Options(env = "prod", preset = "prod-safe", verbose = true))
    }

    it("should parse space-separated --env and --preset the same as = forms") {
      val spaced = EnvCheckPolicies.parseArgs(Array("--env", "staging", "--preset", "staging-balanced"))
      spaced shouldBe Right(EnvCheckPolicies.Options(env = "staging", preset = "staging-balanced", verbose = false))
      spaced shouldBe EnvCheckPolicies.parseArgs(Array("--env=staging", "--preset=staging-balanced"))

      val mixed = EnvCheckPolicies.parseArgs(Array("--env", " Staging ", "--preset=STAGING-BALANCED", "--verbose"))
      mixed shouldBe EnvCheckPolicies.parseArgs(Array("--env=staging", "--preset", "staging-balanced", "--verbose"))
    }

    it("should keep defaults when no arguments are given") {
      EnvCheckPolicies.parseArgs(Array.empty) shouldBe Right(EnvCheckPolicies.Options())
    }

    it("should reject an unknown argument or typo instead of falling back to prod") {
      val typo = EnvCheckPolicies.parseArgs(Array("--presets=compliance"))
      typo.left.getOrElse(fail("Expected Left for --presets=compliance")) should include("--presets=compliance")
      typo.left.getOrElse(fail("Expected Left for --presets=compliance")) should include("Usage:")

      val unknownFlag = EnvCheckPolicies.parseArgs(Array("--verbos"))
      unknownFlag.left.getOrElse(fail("Expected Left for --verbos")) should include("--verbos")
      unknownFlag.left.getOrElse(fail("Expected Left for --verbos")) should include("Usage:")
    }

    it("should reject --env or --preset with no following value") {
      val missingEnv = EnvCheckPolicies.parseArgs(Array("--env"))
      missingEnv.left.getOrElse(fail("Expected Left for missing --env value")) should include("--env")
      missingEnv.left.getOrElse(fail("Expected Left for missing --env value")) should include("Usage:")

      val missingPreset = EnvCheckPolicies.parseArgs(Array("--env", "staging", "--preset"))
      missingPreset.left.getOrElse(fail("Expected Left for missing --preset value")) should include("--preset")
      missingPreset.left.getOrElse(fail("Expected Left for missing --preset value")) should include("Usage:")
    }

    it("should reject empty, whitespace-only, and flag-like values for --env and --preset") {
      val usage = "Usage: --env=<name> --preset=<preset> [--verbose] (or --env <name> --preset <preset>)"

      EnvCheckPolicies.parseArgs(Array("--env", "--verbose")) shouldBe
        Left(s"Invalid value '--verbose' for --env. $usage")
      EnvCheckPolicies.parseArgs(Array("--env=--verbose")) shouldBe
        Left(s"Invalid value '--verbose' for --env. $usage")
      EnvCheckPolicies.parseArgs(Array("--env=")) shouldBe
        Left(s"Missing value for --env. $usage")
      EnvCheckPolicies.parseArgs(Array("--env", "")) shouldBe
        Left(s"Missing value for --env. $usage")
      EnvCheckPolicies.parseArgs(Array("--env", "  ")) shouldBe
        Left(s"Missing value for --env. $usage")

      EnvCheckPolicies.parseArgs(Array("--preset", "--verbose")) shouldBe
        Left(s"Invalid value '--verbose' for --preset. $usage")
      EnvCheckPolicies.parseArgs(Array("--preset=--other")) shouldBe
        Left(s"Invalid value '--other' for --preset. $usage")
      EnvCheckPolicies.parseArgs(Array("--preset=")) shouldBe
        Left(s"Missing value for --preset. $usage")
      EnvCheckPolicies.parseArgs(Array("--preset", "  ")) shouldBe
        Left(s"Missing value for --preset. $usage")
    }

    it("should have valid preset definitions") {
      DefaultPolicies.listPresets should contain("prod-safe")
      DefaultPolicies.listPresets should contain("dev-sandbox")
      DefaultPolicies.listPresets should contain("staging-balanced")
    }
  }

  describe("Config snapshot extraction") {
    it("should handle all environment variable cases") {
      val env = Map(
        "LLM_PROVIDER"         -> "openai",
        "LLM_MODEL"            -> "gpt-4o-mini",
        "LLM_MAX_TOKENS"       -> "2048",
        "LLM_REASONING_BUDGET" -> "1000",
        "LLM_REGION"           -> "eastus",
        "OPENAI_BASE_URL"      -> "https://api.openai.com"
      )

      val snapshot = EnvCheckPolicies.snapshotFromEnv(env.get)
      snapshot.provider shouldBe Some("openai")
      snapshot.model shouldBe Some("gpt-4o-mini")
      snapshot.maxTokens shouldBe Some(2048)
      snapshot.reasoningBudget shouldBe Some(1000)
      snapshot.region shouldBe Some("eastus")
      snapshot.baseUrl shouldBe Some("https://api.openai.com")
    }

    it("should read an openai-compatible endpoint from OPENAI_COMPATIBLE_BASE_URL") {
      val env = Map(
        "LLM_MODEL"                  -> "openai-compatible/openai/gpt-oss-120b",
        "OPENAI_BASE_URL"            -> "https://api.openai.com/v1",
        "OPENAI_COMPATIBLE_BASE_URL" -> "https://api.groq.com/openai/v1"
      )
      EnvCheckPolicies.snapshotFromEnv(env.get).baseUrl shouldBe Some("https://api.groq.com/openai/v1")
      EnvCheckPolicies
        .snapshotFromEnv((env - "LLM_MODEL" + ("LLM_PROVIDER" -> "OpenAI-Compatible")).get)
        .baseUrl shouldBe Some("https://api.groq.com/openai/v1")
      EnvCheckPolicies.snapshotFromEnv((env + ("LLM_MODEL" -> "openai/gpt-4o")).get).baseUrl shouldBe
        Some("https://api.openai.com/v1")
    }

    it("should handle missing optional fields") {
      val snapshot = EnvCheckPolicies.snapshotFromEnv(_ => None)
      snapshot.provider shouldBe None
      snapshot.model shouldBe None
      snapshot.maxTokens shouldBe None
      snapshot.reasoningBudget shouldBe None
      snapshot.region shouldBe None
    }
  }

  describe("Policy evaluation integration") {
    it("should work end-to-end for prod environment") {
      val env = Map(
        "LLM_PROVIDER"         -> "openai",
        "LLM_MODEL"            -> "gpt-4o-mini",
        "LLM_MAX_TOKENS"       -> "1024",
        "LLM_REASONING_BUDGET" -> "5000",
        "LLM_REGION"           -> "eastus"
      )

      val code = EnvCheckPolicies.run(EnvCheckPolicies.Options(env = "prod", preset = "prod-safe"), env.get)
      code shouldBe 0
    }

    it("should detect multiple violations in one check") {
      val env = Map(
        "LLM_PROVIDER"         -> "ollama",
        "LLM_MODEL"            -> "unknown-model",
        "LLM_MAX_TOKENS"       -> "50000",
        "LLM_REASONING_BUDGET" -> "999999"
      )

      val code = EnvCheckPolicies.run(EnvCheckPolicies.Options(env = "prod", preset = "prod-safe"), env.get)
      code shouldBe 1
    }
  }

  describe("An unreadable LLM_MAX_TOKENS or LLM_REASONING_BUDGET (#3577)") {
    val valid = Map(
      "LLM_PROVIDER"         -> "openai",
      "LLM_MODEL"            -> "gpt-4o-mini",
      "LLM_MAX_TOKENS"       -> "1024",
      "LLM_REASONING_BUDGET" -> "5000",
      "LLM_REGION"           -> "eastus"
    )
    def runProdSafe(env: Map[String, String]): Int =
      EnvCheckPolicies.run(EnvCheckPolicies.Options(env = "prod", preset = "prod-safe"), env.get)

    it("should fail the check for a reasoning budget that is not a number") {
      runProdSafe(valid + ("LLM_REASONING_BUDGET" -> "50k")) shouldBe 1
    }

    it("should fail the check for a max tokens value too big for an Int") {
      runProdSafe(valid + ("LLM_MAX_TOKENS" -> "99999999999")) shouldBe 1
    }

    it("should fail the check for a negative max tokens value") {
      runProdSafe(valid + ("LLM_MAX_TOKENS" -> "-1")) shouldBe 1
    }

    it("should accept a number with surrounding spaces") {
      runProdSafe(valid + ("LLM_MAX_TOKENS" -> " 2048 ")) shouldBe 0
    }

    it("should behave as before when neither variable is set, or one is blank") {
      runProdSafe(valid - "LLM_MAX_TOKENS" - "LLM_REASONING_BUDGET") shouldBe 0
      runProdSafe(valid + ("LLM_MAX_TOKENS" -> "  ") + ("LLM_REASONING_BUDGET" -> "")) shouldBe 0
    }

    it("should still report an unknown preset first") {
      val env = valid + ("LLM_MAX_TOKENS" -> "8k")
      EnvCheckPolicies.run(EnvCheckPolicies.Options(env = "prod", preset = "no-such-preset"), env.get) shouldBe 2
    }

    it("should name each unreadable variable and the value as it was set") {
      val env = Map("LLM_MAX_TOKENS" -> "8k", "LLM_REASONING_BUDGET" -> "-5")
      EnvCheckPolicies.unreadableNumbers(env.get) shouldBe List(
        s"LLM_MAX_TOKENS is '8k': expected a whole number from 0 to ${Int.MaxValue}",
        s"LLM_REASONING_BUDGET is '-5': expected a whole number from 0 to ${Int.MaxValue}"
      )
      EnvCheckPolicies.unreadableNumbers(valid.get) shouldBe empty
      EnvCheckPolicies.unreadableNumbers(
        Map("LLM_MAX_TOKENS" -> "0", "LLM_REASONING_BUDGET" -> "2147483647").get
      ) shouldBe empty
    }
  }

  describe("When every policy is skipped") {
    val env = Map(
      "LLM_PROVIDER"   -> "some-unapproved-provider",
      "LLM_MODEL"      -> "gpt-4o-mini",
      "LLM_MAX_TOKENS" -> "1024"
    )

    it("should exit with 2 for --env=production with prod-safe") {
      val code = EnvCheckPolicies.run(EnvCheckPolicies.Options(env = "production", preset = "prod-safe"), env.get)
      code shouldBe 2
    }

    it("should exit with 2 for --env=dev with prod-safe") {
      val code = EnvCheckPolicies.run(EnvCheckPolicies.Options(env = "dev", preset = "prod-safe"), env.get)
      code shouldBe 2
    }

    it("should not exit with 2 when the preset's policies apply to any env") {
      val code = EnvCheckPolicies.run(EnvCheckPolicies.Options(env = "production", preset = "cost-controlled"), env.get)
      code should not be 2
    }
  }

  describe("Report formatting") {
    it("should produce valid output structure") {
      val result = PolicyEvaluationResult(List(PolicyPass("test-policy")))
      val report = ConfigPolicyRunner.formatReport(result)
      report should include("CONFIG POLICY CHECK")
      report should include("Summary:")
    }

    it("should pass an allowedModels policy for an LLM_MODEL with a trailing space (#3580)") {
      val env      = Map("LLM_MODEL" -> "gpt-4o-mini ")
      val snapshot = EnvCheckPolicies.snapshotFromEnv(env.get)
      val result =
        ConfigPolicyRunner.evaluate(
          snapshot,
          "prod",
          List(PolicyBuilder.allowedModels(Set("gpt-4o-mini"), Set("prod")))
        )
      result.passed shouldBe true
      result.results shouldBe List(PolicyPass("allowed-models"))
    }

    it("should show correct status codes in output") {
      val env = Map(
        "LLM_PROVIDER"         -> "openai",
        "LLM_MODEL"            -> "gpt-4o-mini",
        "LLM_MAX_TOKENS"       -> "1000",
        "LLM_REASONING_BUDGET" -> "1000",
        "LLM_REGION"           -> "eastus"
      )

      EnvCheckPolicies.run(EnvCheckPolicies.Options(env = "prod", preset = "prod-safe"), env.get) shouldBe 0
    }

    it("should show failure status when policies fail") {
      val env = Map(
        "LLM_PROVIDER"         -> "deepseek",
        "LLM_MODEL"            -> "foo",
        "LLM_MAX_TOKENS"       -> "100000",
        "LLM_REASONING_BUDGET" -> "200000",
        "LLM_REGION"           -> "moon"
      )

      EnvCheckPolicies.run(EnvCheckPolicies.Options(env = "prod", preset = "prod-safe"), env.get) shouldBe 1
    }
  }
}
