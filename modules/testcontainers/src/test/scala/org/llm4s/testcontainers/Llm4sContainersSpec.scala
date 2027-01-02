package org.llm4s.testcontainers

import org.llm4s.error.ConfigurationError
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.testcontainers.DockerClientFactory
import org.testcontainers.utility.DockerImageName

import scala.util.Try

class Llm4sContainersSpec extends AnyFlatSpec with Matchers {

  // Testcontainers' OllamaContainer constructor probes Docker infoCmd() eagerly.
  private lazy val dockerAvailable: Boolean =
    Try(DockerClientFactory.instance().isDockerAvailable).getOrElse(false)

  "Llm4sContainerDefaults" should "pin the images and models matching CI" in {
    Llm4sContainerDefaults.OllamaImage shouldBe "ollama/ollama:0.40.15"
    Llm4sContainerDefaults.OllamaDefaultChatModel shouldBe "qwen2.5:0.5b"
    Llm4sContainerDefaults.OllamaDefaultEmbeddingModel shouldBe "nomic-embed-text"
    Llm4sContainerDefaults.PgVectorImage shouldBe "pgvector/pgvector:pg16"
    Llm4sContainerDefaults.QdrantImage shouldBe "qdrant/qdrant:v1.13.0"
    Llm4sContainerDefaults.RedisStackImage shouldBe "redis/redis-stack-server:7.4.0-v8"
    Llm4sContainerDefaults.ValkeyImage shouldBe "valkey/valkey-bundle:9.0.6"
    Llm4sContainerDefaults.ElasticsearchImage shouldBe "docker.elastic.co/elasticsearch/elasticsearch:8.15.3"
    Llm4sContainerDefaults.OpenSearchImage shouldBe "opensearchproject/opensearch:2.19.1"
  }

  "OllamaLlm4sContainer" should "reject invalid image tags before contacting Docker" in {
    an[IllegalArgumentException] should be thrownBy OllamaLlm4sContainer("")
    an[IllegalArgumentException] should be thrownBy OllamaLlm4sContainer("bad image:1")
    an[IllegalArgumentException] should be thrownBy OllamaLlm4sContainer("INVALID::IMAGE")
  }

  it should "configure default model, cache volume and deduplicated model list" in {
    assume(dockerAvailable, "OllamaContainer constructor requires Docker daemon")
    val c = OllamaLlm4sContainer()
    c.chatModel shouldBe Some("qwen2.5:0.5b")
    c.getModel() shouldBe "qwen2.5:0.5b"
    c.embeddingModel shouldBe None
    c.modelCacheVolume shouldBe Some(Llm4sContainerDefaults.OllamaModelCacheVolume)
    c.configuredModels shouldBe Seq("qwen2.5:0.5b")

    c.withChatModel("llama3.2:1b")
      .withEmbeddingModel("nomic-embed-text")
      .withModels("llama3.2:1b", "all-minilm")
      .withModelCacheVolume("custom-cache")

    c.chatModel shouldBe Some("llama3.2:1b")
    c.getModel() shouldBe "llama3.2:1b"
    c.embeddingModel shouldBe Some("nomic-embed-text")
    c.modelCacheVolume shouldBe Some("custom-cache")
    c.configuredModels shouldBe Seq("llama3.2:1b", "nomic-embed-text", "all-minilm")

    c.withoutChatModel().withoutModelCache()
    c.chatModel shouldBe None
    c.getModel() shouldBe null
    c.modelCacheVolume shouldBe None
    // llama3.2:1b remains because it was also passed explicitly to withModels(...) above.
    c.configuredModels shouldBe Seq("nomic-embed-text", "llama3.2:1b", "all-minilm")

    OllamaLlm4sContainer().withoutChatModel().configuredModels shouldBe empty
  }

  it should "reject blank model or volume names" in {
    assume(dockerAvailable, "OllamaContainer constructor requires Docker daemon")
    an[IllegalArgumentException] should be thrownBy OllamaLlm4sContainer().withChatModel("  ")
    an[IllegalArgumentException] should be thrownBy OllamaLlm4sContainer().withEmbeddingModel("a b")
    an[IllegalArgumentException] should be thrownBy OllamaLlm4sContainer().withModelCacheVolume("")
  }

  it should "fail clearly when queried or pulling before start, and allow idempotent close" in {
    assume(dockerAvailable, "OllamaContainer constructor requires Docker daemon")
    val c = OllamaLlm4sContainer.defaultContainer()
    an[IllegalStateException] should be thrownBy c.baseUrl
    an[IllegalStateException] should be thrownBy c.ollamaConfig
    an[IllegalStateException] should be thrownBy c.providerConfig
    an[IllegalStateException] should be thrownBy c.embeddingConfig
    c.pullModel("qwen2.5:0.5b").left.toOption.get shouldBe a[ConfigurationError]

    c.withoutChatModel()
    an[IllegalStateException] should be thrownBy c.ollamaConfig

    noException should be thrownBy {
      c.close()
      c.close()
    }
  }

  it should "accept a custom mirror image tag" in {
    assume(dockerAvailable, "OllamaContainer constructor requires Docker daemon")
    val c = OllamaLlm4sContainer("mirror.example.com/ai/ollama:0.40.15")
    // Use configuredImage rather than getDockerImageName, which triggers a Docker pull in Testcontainers.
    c.configuredImage.asCanonicalNameString shouldBe "mirror.example.com/ai/ollama:0.40.15"
  }

  "PgVectorLlm4sContainer" should "use CI defaults, reject invalid inputs and guard unstarted access" in {
    val c = PgVectorLlm4sContainer.defaultContainer()
    c.configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.PgVectorImage
    c.getDatabaseName shouldBe "postgres"
    c.getUsername shouldBe "postgres"
    c.getPassword shouldBe "postgres"
    PgVectorLlm4sContainer().configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.PgVectorImage
    PgVectorLlm4sContainer(
      DockerImageName.parse(Llm4sContainerDefaults.PgVectorImage)
    ).configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.PgVectorImage

    an[IllegalArgumentException] should be thrownBy PgVectorLlm4sContainer("")
    an[IllegalArgumentException] should be thrownBy c.config("  ")
    an[IllegalArgumentException] should be thrownBy c.keywordIndexConfig("")
    an[IllegalStateException] should be thrownBy c.port
    an[IllegalStateException] should be thrownBy c.config
    an[IllegalStateException] should be thrownBy c.keywordIndexConfig

    noException should be thrownBy {
      c.close()
      c.close()
    }
  }

  "QdrantLlm4sContainer" should "use CI defaults, reject invalid inputs and guard unstarted access" in {
    val c = QdrantLlm4sContainer.defaultContainer()
    c.configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.QdrantImage
    QdrantLlm4sContainer().configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.QdrantImage
    QdrantLlm4sContainer(
      DockerImageName.parse(Llm4sContainerDefaults.QdrantImage)
    ).configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.QdrantImage

    an[IllegalArgumentException] should be thrownBy QdrantLlm4sContainer("")
    an[IllegalArgumentException] should be thrownBy c.config("   ")
    an[IllegalStateException] should be thrownBy c.port
    an[IllegalStateException] should be thrownBy c.baseUrl
    an[IllegalStateException] should be thrownBy c.config

    noException should be thrownBy c.close()
  }

  "RedisLlm4sContainer" should "configure Redis Stack and Valkey images with matching ping CLIs" in {
    val redis = RedisLlm4sContainer.defaultContainer()
    redis.configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.RedisStackImage
    redis.pingCli shouldBe "redis-cli"
    redis.getExposedPorts should contain(Llm4sContainerDefaults.RedisPort)
    RedisLlm4sContainer().configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.RedisStackImage
    val customRedis = RedisLlm4sContainer("mirror.example.com/redis-stack:7.4.0-v8")
    customRedis.configuredImage.asCanonicalNameString shouldBe "mirror.example.com/redis-stack:7.4.0-v8"
    customRedis.pingCli shouldBe "redis-cli"
    RedisLlm4sContainer(
      DockerImageName.parse(Llm4sContainerDefaults.RedisStackImage)
    ).pingCli shouldBe "redis-cli"

    val valkey = RedisLlm4sContainer.valkey()
    valkey.configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.ValkeyImage
    valkey.pingCli shouldBe "valkey-cli"
    valkey.getExposedPorts should contain(Llm4sContainerDefaults.RedisPort)

    val customValkey = RedisLlm4sContainer.valkey("mirror.example.com/valkey:9.0.6")
    customValkey.configuredImage.asCanonicalNameString shouldBe "mirror.example.com/valkey:9.0.6"
    customValkey.pingCli shouldBe "valkey-cli"

    an[IllegalArgumentException] should be thrownBy RedisLlm4sContainer("")
    an[IllegalArgumentException] should be thrownBy redis.config("bad index")
    an[IllegalStateException] should be thrownBy redis.port
    an[IllegalStateException] should be thrownBy redis.uri
    an[IllegalStateException] should be thrownBy redis.config

    noException should be thrownBy redis.close()
  }

  "ElasticsearchLlm4sContainer" should "configure single-node, security off and small heap" in {
    val c = ElasticsearchLlm4sContainer.defaultContainer()
    c.configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.ElasticsearchImage
    c.getEnvMap.get("discovery.type") shouldBe "single-node"
    c.getEnvMap.get("xpack.security.enabled") shouldBe "false"
    c.getEnvMap.get("ES_JAVA_OPTS") shouldBe "-Xms512m -Xmx512m"
    ElasticsearchLlm4sContainer().configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.ElasticsearchImage
    ElasticsearchLlm4sContainer(
      DockerImageName.parse(Llm4sContainerDefaults.ElasticsearchImage)
    ).configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.ElasticsearchImage

    an[IllegalArgumentException] should be thrownBy ElasticsearchLlm4sContainer("")
    an[IllegalArgumentException] should be thrownBy c.config("bad index")
    an[IllegalStateException] should be thrownBy c.port
    an[IllegalStateException] should be thrownBy c.baseUrl
    an[IllegalStateException] should be thrownBy c.config

    noException should be thrownBy c.close()
  }

  "OpenSearchLlm4sContainer" should "configure single-node, security plugin off and small heap" in {
    val c = OpenSearchLlm4sContainer.defaultContainer()
    c.configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.OpenSearchImage
    c.getEnvMap.get("discovery.type") shouldBe "single-node"
    c.getEnvMap.get("DISABLE_SECURITY_PLUGIN") shouldBe "true"
    c.getEnvMap.get("DISABLE_INSTALL_DEMO_CONFIG") shouldBe "true"
    c.getEnvMap.get("OPENSEARCH_JAVA_OPTS") shouldBe "-Xms512m -Xmx512m"
    c.getExposedPorts should contain(Llm4sContainerDefaults.OpenSearchPort)
    OpenSearchLlm4sContainer().configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.OpenSearchImage
    OpenSearchLlm4sContainer(
      DockerImageName.parse(Llm4sContainerDefaults.OpenSearchImage)
    ).configuredImage.asCanonicalNameString shouldBe Llm4sContainerDefaults.OpenSearchImage

    an[IllegalArgumentException] should be thrownBy OpenSearchLlm4sContainer("")
    an[IllegalArgumentException] should be thrownBy c.config("bad index")
    an[IllegalStateException] should be thrownBy c.port
    an[IllegalStateException] should be thrownBy c.baseUrl
    an[IllegalStateException] should be thrownBy c.config

    noException should be thrownBy c.close()
  }
}
