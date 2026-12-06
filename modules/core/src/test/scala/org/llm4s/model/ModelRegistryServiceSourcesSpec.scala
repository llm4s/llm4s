package org.llm4s.model

import org.llm4s.error.ConfigurationError
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files
import java.nio.file.Path

class ModelRegistryServiceSourcesSpec extends AnyFlatSpec with Matchers:

  private val TestResourcePath = "/modelregistry/sources-test-metadata.json"

  // Only present in the curated overrides, not in the LiteLLM snapshot, so it shows whether overrides were applied
  private val OverrideOnlyModel = ModelName("claude-3-7-sonnet-latest")

  private val metadataJson =
    """{
      |  "file-model": {
      |    "litellm_provider": "custom",
      |    "mode": "chat",
      |    "max_input_tokens": 8192
      |  }
      |}""".stripMargin

  private def tempFile(content: String): Path =
    val file = Files.createTempFile("model-registry-file-", ".json")
    Files.writeString(file, content)
    file.toFile.deleteOnExit()
    file

  private def configurationError(result: Result[ModelRegistryService]): ConfigurationError =
    result match
      case Left(error: ConfigurationError) => error
      case other                           => fail(s"expected a ConfigurationError, got $other")

  "ModelRegistryService.fromFile" should "load the models in a metadata file" in:
    val file = tempFile(metadataJson)

    ModelRegistryService.fromFile(file.toString).flatMap(_.lookup(ModelName("file-model"))) match
      case Left(error) => fail(error.message)
      case Right(metadata) =>
        metadata.provider shouldBe ProviderId("custom")
        metadata.maxInputTokens shouldBe Some(8192)

  it should "return a ConfigurationError naming the path for a missing file" in:
    val missing = Files.createTempDirectory("model-registry-missing-").resolve("absent.json").toString

    val error = configurationError(ModelRegistryService.fromFile(missing))
    error.message should include(s"Failed to load model metadata from $missing")

  it should "return an error for a file with malformed JSON" in:
    val file = tempFile("{ invalid json }")

    ModelRegistryService.fromFile(file.toString).isLeft shouldBe true

  "ModelRegistryService.fromResource" should "load the models in a classpath resource" in:
    ModelRegistryService.fromResource(TestResourcePath).flatMap(_.lookup(ModelName("sources-test-model"))) match
      case Left(error)     => fail(error.message)
      case Right(metadata) => metadata.maxInputTokens shouldBe Some(4096)

  it should "return a ConfigurationError for a missing resource" in:
    val error = configurationError(ModelRegistryService.fromResource("/modelregistry/absent.json"))
    error.message shouldBe "Embedded metadata not found: /modelregistry/absent.json"

  it should "apply the curated overrides to the default resource" in:
    ModelRegistryService
      .fromResource(ModelRegistryConfig.DefaultResourcePath)
      .flatMap(_.lookup(OverrideOnlyModel))
      .isRight shouldBe true

  it should "not apply the curated overrides to any other resource" in:
    val registry = ModelRegistryService.fromResource(TestResourcePath)

    registry.isRight shouldBe true
    registry.flatMap(_.lookup(OverrideOnlyModel)).isLeft shouldBe true

  "ModelRegistryService.fromConfig" should "trim a file location before reading it" in:
    val file = tempFile(metadataJson)

    ModelRegistryService
      .fromConfig(ModelRegistryConfig.default.withFilePath(s"  ${file.toString}\t"))
      .flatMap(_.lookup(ModelName("file-model")))
      .isRight shouldBe true

  it should "trim the default resource location and still apply the overrides" in:
    ModelRegistryService
      .fromConfig(ModelRegistryConfig.default.withResourcePath(s" ${ModelRegistryConfig.DefaultResourcePath} "))
      .flatMap(_.lookup(OverrideOnlyModel))
      .isRight shouldBe true

  it should "return a ConfigurationError for a blank location of any source" in:
    val blankConfigs = List(
      ModelRegistryConfig.default.withResourcePath("   "),
      ModelRegistryConfig.default.withFilePath(""),
      ModelRegistryConfig.default.withUrl("\t")
    )

    blankConfigs.foreach { config =>
      configurationError(ModelRegistryService.fromConfig(config)).message shouldBe
        "ModelRegistryConfig's metadata source is blank"
    }
