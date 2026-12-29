package org.llm4s.configpolicy

import org.scalatest.funspec.AnyFunSpec
import org.scalatest.matchers.should.Matchers

class EnvConfigPolicySpec extends AnyFunSpec with Matchers {

  private val base = ConfigSnapshot(
    provider = Some("openai"),
    model = Some("gpt-4o-mini"),
    maxTokens = Some(2048),
    reasoningBudget = Some(5000),
    region = Some("eastus"),
    baseUrl = None
  )

  describe("PolicyBuilder.allowedProviders") {
    it("should pass when provider is in allowed list") {
      val p = PolicyBuilder.allowedProviders(Set("openai", "azure"), Set("prod"))
      p.evaluate(base, "prod") shouldBe PolicyPass("allowed-providers")
    }

    it("should fail when provider is not in allowed list") {
      val p = PolicyBuilder.allowedProviders(Set("azure"), Set("prod"))
      p.evaluate(base, "prod").isInstanceOf[PolicyFail] shouldBe true
    }

    it("should skip when environment doesn't match") {
      val p = PolicyBuilder.allowedProviders(Set("azure"), Set("dev"))
      p.evaluate(base, "prod") shouldBe PolicySkip("allowed-providers")
    }

    it("should match a mixed-case provider against a mixed-case allowlist (#2504)") {
      val p = PolicyBuilder.allowedProviders(Set("OpenAI"), Set("prod"))
      p.evaluate(base, "prod") shouldBe PolicyPass("allowed-providers")
      p.evaluate(base.copy(provider = Some("OpenAI")), "prod") shouldBe PolicyPass("allowed-providers")
    }

    it("should trim and case-normalize the allowlist entries (#2504)") {
      val p = PolicyBuilder.allowedProviders(Set(" openai "), Set("prod"))
      p.evaluate(base, "prod") shouldBe PolicyPass("allowed-providers")
    }

    it("should fail with its own message when the provider is unset (#2504)") {
      val p = PolicyBuilder.allowedProviders(Set("openai"), Set("prod"))
      p.evaluate(base.copy(provider = None), "prod") shouldBe PolicyFail(
        "allowed-providers",
        "provider is not set (env 'prod')"
      )
    }
  }

  describe("PolicyBuilder.allowedModels") {
    it("should fail with its own message when the model is unset (#2504)") {
      val p = PolicyBuilder.allowedModels(Set("gpt-4o-mini"), Set("prod"))
      p.evaluate(base.copy(model = None), "prod") shouldBe PolicyFail("allowed-models", "model is not set (env 'prod')")
    }

    it("should keep model matching case-sensitive (#2504)") {
      val p = PolicyBuilder.allowedModels(Set("gpt-4o-mini"), Set("prod"))
      p.evaluate(base.copy(model = Some("GPT-4O-MINI")), "prod").isInstanceOf[PolicyFail] shouldBe true
    }
    it("should trim the configured model before the lookup (#3580)") {
      val p = PolicyBuilder.allowedModels(Set("gpt-4o-mini"), Set("prod"))
      p.evaluate(base.copy(model = Some(" gpt-4o-mini ")), "prod") shouldBe PolicyPass("allowed-models")
    }

    it("should trim the allowed entries (#3580)") {
      val p = PolicyBuilder.allowedModels(Set("  gpt-4o-mini"), Set("prod"))
      p.evaluate(base, "prod") shouldBe PolicyPass("allowed-models")
    }

    it("should not fold the case of a trimmed model (#3580)") {
      val p = PolicyBuilder.allowedModels(Set("gpt-4o-mini"), Set("prod"))
      p.evaluate(base.copy(model = Some(" GPT-4o-mini ")), "prod") shouldBe PolicyFail(
        "allowed-models",
        "model ' GPT-4o-mini ' is not allowed in env 'prod'"
      )
    }

    it("should still fail with its own message when the model is blank (#3580)") {
      val p = PolicyBuilder.allowedModels(Set("gpt-4o-mini"), Set("prod"))
      p.evaluate(base.copy(model = Some("   ")), "prod") shouldBe PolicyFail(
        "allowed-models",
        "model is not set (env 'prod')"
      )
    }

    it("should skip when the environment does not match (#3580)") {
      val p = PolicyBuilder.allowedModels(Set("gpt-4o-mini"), Set("prod"))
      p.evaluate(base, "dev") shouldBe PolicySkip("allowed-models")
    }

    it("should pass when model is in allowed list") {
      val p = PolicyBuilder.allowedModels(Set("gpt-4o-mini"), Set("prod"))
      p.evaluate(base, "prod") shouldBe PolicyPass("allowed-models")
    }

    it("should fail when model is not in allowed list") {
      val p = PolicyBuilder.allowedModels(Set("claude-3-5-sonnet"), Set("prod"))
      p.evaluate(base, "prod").isInstanceOf[PolicyFail] shouldBe true
    }
  }

  describe("PolicyBuilder.allowedModelPatterns") {
    it("should pass a model that matches one of several patterns") {
      val p = PolicyBuilder.allowedModelPatterns(Seq("claude-.*", "gpt-4o-.*"), Set("prod"))
      p.evaluate(base, "prod") shouldBe PolicyPass("allowed-models")
    }

    it("should match a pattern against the whole model id") {
      val exact = PolicyBuilder.allowedModelPatterns(Seq("gpt-4o"), Set("prod"))
      exact.evaluate(base, "prod") shouldBe PolicyFail(
        "allowed-models",
        "model 'gpt-4o-mini' is not allowed in env 'prod'"
      )
      exact.evaluate(base.copy(model = Some("my-gpt-4o")), "prod") shouldBe PolicyFail(
        "allowed-models",
        "model 'my-gpt-4o' is not allowed in env 'prod'"
      )
      exact.evaluate(base.copy(model = Some("gpt-4o")), "prod") shouldBe PolicyPass("allowed-models")

      val prefix = PolicyBuilder.allowedModelPatterns(Seq("gpt-4o.*"), Set("prod"))
      prefix.evaluate(base, "prod") shouldBe PolicyPass("allowed-models")
    }

    it("should fail a model that matches none of the patterns, naming the model and env") {
      val p = PolicyBuilder.allowedModelPatterns(Seq("claude-.*", "gemini-.*"), Set("prod"))
      p.evaluate(base.copy(model = Some("x")), "prod") shouldBe PolicyFail(
        "allowed-models",
        "model 'x' is not allowed in env 'prod'"
      )
    }

    it("should fail an unset model, even against a pattern that matches the empty string") {
      val p = PolicyBuilder.allowedModelPatterns(Seq(".*"), Set("prod"))
      p.evaluate(base.copy(model = None), "prod") shouldBe PolicyFail(
        "allowed-models",
        "model '' is not allowed in env 'prod'"
      )
      p.evaluate(base.copy(model = Some("")), "prod") shouldBe PolicyFail(
        "allowed-models",
        "model '' is not allowed in env 'prod'"
      )
    }

    it("should trim the configured model before matching, as allowedModels does (#4462)") {
      val p = PolicyBuilder.allowedModelPatterns(Seq(ConfigPolicy.ModelFamilies.OpenAI), Set("prod"))
      p.evaluate(base.copy(model = Some(" gpt-6-luna ")), "prod") shouldBe PolicyPass("allowed-models")
    }

    it("should fail a blank model, even against a pattern that matches spaces (#4462)") {
      Seq(ConfigPolicy.ModelFamilies.OpenAI, ".*").foreach { pattern =>
        val p = PolicyBuilder.allowedModelPatterns(Seq(pattern), Set("prod"))
        p.evaluate(base.copy(model = Some("   ")), "prod") shouldBe PolicyFail(
          "allowed-models",
          "model '   ' is not allowed in env 'prod'"
        )
      }
    }

    it("should not trim the patterns, and should report a refused model as configured (#4462)") {
      val p = PolicyBuilder.allowedModelPatterns(Seq(" gpt-4o-mini"), Set("prod"))
      p.evaluate(base.copy(model = Some(" gpt-4o-mini")), "prod") shouldBe PolicyFail(
        "allowed-models",
        "model ' gpt-4o-mini' is not allowed in env 'prod'"
      )
    }

    it("should fail every model when there are no patterns") {
      val p = PolicyBuilder.allowedModelPatterns(Seq.empty, Set("prod"))
      p.evaluate(base, "prod") shouldBe PolicyFail(
        "allowed-models",
        "model 'gpt-4o-mini' is not allowed in env 'prod'"
      )
    }

    it("should skip outside its envs, and apply in every env when envs is empty") {
      val scoped = PolicyBuilder.allowedModelPatterns(Seq("claude-.*"), Set("prod"))
      scoped.evaluate(base, "dev") shouldBe PolicySkip("allowed-models")

      val everywhere = PolicyBuilder.allowedModelPatterns(Seq("claude-.*"))
      everywhere.evaluate(base, "dev") shouldBe PolicyFail(
        "allowed-models",
        "model 'gpt-4o-mini' is not allowed in env 'dev'"
      )
      everywhere.evaluate(base.copy(model = Some("claude-3-5-sonnet")), "staging") shouldBe PolicyPass(
        "allowed-models"
      )
    }

    it("should throw when a pattern does not compile, as the policy is built rather than as a PolicyFail") {
      intercept[java.util.regex.PatternSyntaxException] {
        PolicyBuilder.allowedModelPatterns(Seq("("))
      }
    }
  }

  describe("PolicyBuilder.maxTokensLimit") {
    it("should pass when tokens are within limit") {
      val p = PolicyBuilder.maxTokensLimit(4096, Set("prod"))
      p.evaluate(base, "prod") shouldBe PolicyPass("max-tokens-limit")
    }

    it("should fail when tokens exceed limit") {
      val p = PolicyBuilder.maxTokensLimit(1000, Set("prod"))
      p.evaluate(base, "prod").isInstanceOf[PolicyFail] shouldBe true
    }

    it("should warn when maxTokens is not set") {
      val p = PolicyBuilder.maxTokensLimit(4096, Set("prod"))
      p.evaluate(base.copy(maxTokens = None), "prod").isInstanceOf[PolicyWarn] shouldBe true
    }
  }

  describe("PolicyBuilder.requiredRegion") {
    it("should pass when region is set (no specific regions)") {
      val p = PolicyBuilder.requiredRegion(envs = Set("prod"))
      p.evaluate(base, "prod") shouldBe PolicyPass("required-region")
    }

    it("should fail when region is not set but required") {
      val p = PolicyBuilder.requiredRegion(envs = Set("prod"))
      p.evaluate(base.copy(region = None), "prod").isInstanceOf[PolicyFail] shouldBe true
    }

    it("should pass when region matches allowed list") {
      val p = PolicyBuilder.requiredRegion(Set("eastus", "westeurope"), Set("prod"))
      p.evaluate(base, "prod") shouldBe PolicyPass("required-region")
    }

    it("should fail when region is not in allowed list") {
      val p = PolicyBuilder.requiredRegion(Set("westeurope"), Set("prod"))
      p.evaluate(base, "prod").isInstanceOf[PolicyFail] shouldBe true
    }

    it("should fail for a blank region, with or without an allowed list") {
      val blank = base.copy(region = Some("   "))
      PolicyBuilder.requiredRegion(envs = Set("prod")).evaluate(blank, "prod") shouldBe
        PolicyFail("required-region", "region is required for env 'prod'")
      PolicyBuilder.requiredRegion(Set("eastus"), Set("prod")).evaluate(blank, "prod") shouldBe
        PolicyFail("required-region", "region is required for env 'prod'")
    }

    it("should fail for an empty region") {
      PolicyBuilder.requiredRegion().evaluate(base.copy(region = Some("")), "prod") shouldBe
        PolicyFail("required-region", "region is required for env 'prod'")
    }

    it("should ignore surrounding spaces and case in the configured region") {
      val p = PolicyBuilder.requiredRegion(Set("eastus"), Set("prod"))
      p.evaluate(base.copy(region = Some(" eastus ")), "prod") shouldBe PolicyPass("required-region")
      p.evaluate(base.copy(region = Some("EastUS")), "prod") shouldBe PolicyPass("required-region")
    }

    it("should ignore case and surrounding spaces in the allowed list") {
      val p = PolicyBuilder.requiredRegion(Set("WestEurope", " UKSouth "), Set("prod"))
      p.evaluate(base.copy(region = Some("westeurope")), "prod") shouldBe PolicyPass("required-region")
      p.evaluate(base.copy(region = Some("uksouth")), "prod") shouldBe PolicyPass("required-region")
    }

    it("should name the region as configured when it is not allowed") {
      val p = PolicyBuilder.requiredRegion(Set("eastus"), Set("prod"))
      p.evaluate(base.copy(region = Some(" WestUS ")), "prod") shouldBe
        PolicyFail("required-region", "region ' WestUS ' is not allowed for env 'prod'")
    }

    it("should match regions under a Turkish default locale") {
      val saved = java.util.Locale.getDefault
      try {
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
        val p = PolicyBuilder.requiredRegion(Set("WESTINDIA"), Set("prod"))
        p.evaluate(base.copy(region = Some("westindia")), "prod") shouldBe PolicyPass("required-region")
        PolicyBuilder
          .requiredRegion(Set("westindia"), Set("prod"))
          .evaluate(base.copy(region = Some("WESTINDIA")), "prod") shouldBe PolicyPass("required-region")
      } finally java.util.Locale.setDefault(saved)
    }
  }

  describe("PolicyBuilder.reasoningBudgetLimit") {
    it("should pass when budget is within limit") {
      val p = PolicyBuilder.reasoningBudgetLimit(8000, Set("prod"))
      p.evaluate(base, "prod") shouldBe PolicyPass("reasoning-budget-limit")
    }

    it("should fail when budget exceeds limit") {
      val p = PolicyBuilder.reasoningBudgetLimit(1000, Set("prod"))
      p.evaluate(base, "prod").isInstanceOf[PolicyFail] shouldBe true
    }

    it("should pass when budget is not set") {
      val p = PolicyBuilder.reasoningBudgetLimit(1000, Set("prod"))
      p.evaluate(base.copy(reasoningBudget = None), "prod").isInstanceOf[PolicyPass] shouldBe true
    }
  }

  describe("PolicyBuilder.customPolicy") {
    it("should allow custom evaluation logic") {
      val p = PolicyBuilder.customPolicy("base-url-required", Set("prod")) { (cfg, _) =>
        if (cfg.baseUrl.exists(_.nonEmpty)) Right("ok") else Left("baseUrl required")
      }

      p.evaluate(base.copy(baseUrl = Some("https://api.example.com")), "prod") shouldBe PolicyPass(
        "base-url-required",
        "ok"
      )
      p.evaluate(base, "prod").isInstanceOf[PolicyFail] shouldBe true
    }
  }
}
