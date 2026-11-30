package org.llm4s.shared

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class WorkspaceSandboxConfigJsonSpec extends AnyFlatSpec with Matchers {

  "WorkspaceSandboxConfig.fromJson" should "read what upickle writes" in {
    val cfg = WorkspaceSandboxConfig.Permissive.copy(
      readOnlyPaths = List("ro"),
      allowedPaths = List("src", "ro"),
      networkAllowed = true
    )
    WorkspaceSandboxConfig.fromJson(upickle.default.write(cfg)) shouldBe Right(cfg)
  }

  it should "fill missing keys from the defaults" in {
    WorkspaceSandboxConfig.fromJson("""{"networkAllowed":true}""").map(_.networkAllowed) shouldBe Right(true)
  }

  it should "read a config written before readExecPaths, inheritedVariables and maxConcurrentCommands (#3064)" in {
    // an llm4s 1.0 client's JSON: the new settings are their defaults, and the old ones read as before
    val old = """{"networkAllowed":true,"allowedCommands":["ls","cat"],"defaultCommandTimeoutSeconds":45}"""
    val cfg = WorkspaceSandboxConfig.fromJson(old).fold(fail(_), identity)
    (cfg.readExecPaths, cfg.inheritedVariables, cfg.maxConcurrentCommands) shouldBe ((Nil, Set.empty, None))
    cfg.allowedCommands shouldBe Set("ls", "cat")
    // and what is written without them set has none of their keys, so an older runner reads it unchanged
    val written = upickle.default.write(WorkspaceSandboxConfig.Permissive)
    Seq("readExecPaths", "inheritedVariables", "maxConcurrentCommands").foreach(k => (written should not).include(k))
    val set = WorkspaceSandboxConfig.Permissive.copy(
      readExecPaths = List("/nix"),
      inheritedVariables = Set("SBT_OPTS"),
      maxConcurrentCommands = Some(2)
    )
    WorkspaceSandboxConfig.fromJson(upickle.default.write(set)) shouldBe Right(set)
  }

  it should "read a config written before the per-command limits as having none, and round-trip them (#3379)" in {
    val old = """{"networkAllowed":true,"maxConcurrentCommands":2}"""
    val cfg = WorkspaceSandboxConfig.fromJson(old).fold(fail(_), identity)
    (cfg.commandMemoryBytes, cfg.commandPidsLimit, cfg.commandCpus) shouldBe ((None, None, None))
    cfg.hasCommandLimits shouldBe false
    val written = upickle.default.write(WorkspaceSandboxConfig.Permissive)
    Seq("commandMemoryBytes", "commandPidsLimit", "commandCpus").foreach(k => (written should not).include(k))
    val set = WorkspaceSandboxConfig.Permissive.copy(
      commandMemoryBytes = Some(512L << 20),
      commandPidsLimit = Some(256),
      commandCpus = Some(1.5)
    )
    set.hasCommandLimits shouldBe true
    WorkspaceSandboxConfig.fromJson(upickle.default.write(set)) shouldBe Right(set)
  }

  it should "refuse per-command limits out of range (#3379)" in {
    def refused(cfg: WorkspaceSandboxConfig) = WorkspaceSandboxConfig.validate(cfg).swap.getOrElse("")
    val base                                 = WorkspaceSandboxConfig.Permissive
    refused(base.copy(commandMemoryBytes = Some(1000L))) should include("commandMemoryBytes")
    refused(base.copy(commandPidsLimit = Some(0))) should include("commandPidsLimit")
    refused(base.copy(commandCpus = Some(0.0))) should include("commandCpus")
    refused(base.copy(commandCpus = Some(Double.NaN))) should include("commandCpus")
    refused(base.copy(commandCpus = Some(Double.PositiveInfinity))) should include("commandCpus")
    WorkspaceSandboxConfig.validate(
      base.copy(commandMemoryBytes = Some(1L << 20), commandPidsLimit = Some(1), commandCpus = Some(0.01))
    ) shouldBe Right(())
  }

  it should "refuse malformed JSON, naming the variable" in {
    val left = WorkspaceSandboxConfig.fromJson("{not json").swap.getOrElse("")
    left should include(WorkspaceSandboxConfig.ConfigEnvVar)
  }

  it should "refuse a config validate refuses" in {
    WorkspaceSandboxConfig.fromJson("""{"defaultCommandTimeoutSeconds":0}""").isLeft shouldBe true
  }
}
