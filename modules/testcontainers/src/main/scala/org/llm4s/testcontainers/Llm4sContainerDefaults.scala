package org.llm4s.testcontainers

import org.llm4s.annotation.Experimental

/**
 * Default Docker images, ports, models and environment settings for the `llm4s-testcontainers` containers.
 *
 * The image tags, ports, environment variables and default models match the service containers in
 * `.github/workflows/ci.yml` and `modules/it/README.md` so tests run against the same versions as llm4s CI.
 */
@Experimental
object Llm4sContainerDefaults {

  /** Base repository and tag used by `.github/workflows/ci.yml` (`ollama/ollama`, digest comment `0.40.15`). */
  final val OllamaRepository: String = "ollama/ollama"
  final val OllamaImage: String      = "ollama/ollama:0.40.15"
  final val OllamaPort: Int          = 11434

  /** Default small chat model pulled by CI (`qwen2.5:0.5b`). */
  final val OllamaDefaultChatModel: String = "qwen2.5:0.5b"

  /** Default embedding model pulled by CI (`nomic-embed-text`). */
  final val OllamaDefaultEmbeddingModel: String = "nomic-embed-text"

  /** Default named Docker volume mounted at `/root/.ollama` to cache pulled models across runs. */
  final val OllamaModelCacheVolume: String = "llm4s-ollama-models"

  /** PostgreSQL + pgvector image matching `.github/workflows/ci.yml` and `modules/it/README.md`. */
  final val PgVectorRepository: String = "pgvector/pgvector"
  final val PgVectorImage: String      = "pgvector/pgvector:pg16"
  final val PgVectorPort: Int          = 5432
  final val PgVectorDatabase: String   = "postgres"
  final val PgVectorUser: String       = "postgres"
  final val PgVectorPassword: String   = "postgres"

  /** Qdrant image matching `.github/workflows/ci.yml`. */
  final val QdrantRepository: String = "qdrant/qdrant"
  final val QdrantImage: String      = "qdrant/qdrant:v1.13.0"
  final val QdrantHttpPort: Int      = 6333
  final val QdrantGrpcPort: Int      = 6334

  /** Redis Stack image (with Redis Query Engine) matching `.github/workflows/ci.yml`. */
  final val RedisStackImage: String = "redis/redis-stack-server:7.4.0-v8"
  final val RedisPort: Int          = 6379

  /** Valkey image (with `valkey-search`) matching `.github/workflows/ci.yml`. */
  final val ValkeyImage: String = "valkey/valkey-bundle:9.0.6"

  /** Elasticsearch image matching `.github/workflows/ci.yml`. */
  final val ElasticsearchRepository: String = "docker.elastic.co/elasticsearch/elasticsearch"
  final val ElasticsearchImage: String      = "docker.elastic.co/elasticsearch/elasticsearch:8.15.3"
  final val ElasticsearchPort: Int          = 9200
  final val ElasticsearchJavaOpts: String   = "-Xms512m -Xmx512m"

  /** OpenSearch image matching `.github/workflows/ci.yml`. */
  final val OpenSearchImage: String    = "opensearchproject/opensearch:2.19.1"
  final val OpenSearchPort: Int        = 9200
  final val OpenSearchJavaOpts: String = "-Xms512m -Xmx512m"
}
