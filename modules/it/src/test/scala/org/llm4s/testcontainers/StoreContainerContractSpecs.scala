package org.llm4s.testcontainers

import org.llm4s.it.Tier
import org.llm4s.it.tags.{ Docker, SearchEngines }
import org.llm4s.vectorstore.{ KeywordIndex, PgKeywordIndex, PgVectorStore, QdrantVectorStore, VectorStore }
import org.llm4s.vectorstore.elasticsearch.{ ElasticsearchConfig, ElasticsearchVectorStore }
import org.llm4s.vectorstore.opensearch.{ OpenSearchConfig, OpenSearchVectorStore }
import org.llm4s.vectorstore.redis.RedisVectorStore
import org.llm4s.vectorstore.testkit.{ KeywordIndexContract, VectorStoreContract }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import org.testcontainers.DockerClientFactory

import java.util.concurrent.ConcurrentHashMap
import scala.util.Try

/** Availability check and lazy container holder shared by `llm4s-testcontainers` `@Docker` contract suites. */
private[testcontainers] object ContainerTestGate {

  lazy val dockerAvailable: Boolean =
    Try(DockerClientFactory.instance().isDockerAvailable).getOrElse(false)

  def requireDocker(): Unit =
    Tier.require(dockerAvailable, "Docker daemon is not available for llm4s-testcontainers tests")

  private val instances = new ConcurrentHashMap[String, AutoCloseable]()

  def started[C <: AutoCloseable](key: String)(createAndStart: => C): C = {
    val existing = instances.get(key)
    if (existing != null) existing.asInstanceOf[C]
    else {
      requireDocker()
      val c = createAndStart
      instances.put(key, c)
      c
    }
  }

  def stop(key: String): Unit =
    Option(instances.remove(key)).foreach(c => Try(c.close()))
}

private[testcontainers] trait ManagedContainer extends BeforeAndAfterAll {
  self: AnyFunSuite =>

  protected def containerKey: String

  override protected def afterAll(): Unit = {
    ContainerTestGate.stop(containerKey)
    super.afterAll()
  }
}

/** `PgVectorLlm4sContainer` returns a config that passes [[VectorStoreContract]]. */
@Docker
class PgVectorContainerContractSpec extends AnyFunSuite with VectorStoreContract with ManagedContainer {
  override protected def containerKey: String      = "pgvector-vector"
  override protected def supportsRanges: Boolean   = true
  override protected def supportsTimes: Boolean    = true
  override protected def supportsIntegers: Boolean = true
  override protected def supportsLists: Boolean    = true

  protected def newStore(): VectorStore = {
    val container = ContainerTestGate.started("pgvector-vector") {
      val c = PgVectorLlm4sContainer()
      c.start()
      c
    }
    PgVectorStore(container.config(s"tc_v_${System.nanoTime()}")).fold(e => fail(e.formatted), identity)
  }

  protected def releaseStore(store: VectorStore): Unit = {
    Try(store.clear())
    store.close()
  }
}

/** `PgVectorLlm4sContainer.keywordIndexConfig` passes [[KeywordIndexContract]]. */
@Docker
class PgKeywordContainerContractSpec extends AnyFunSuite with KeywordIndexContract with ManagedContainer {
  override protected def containerKey: String      = "pgvector-keyword"
  override protected def supportsRanges: Boolean   = true
  override protected def supportsTimes: Boolean    = true
  override protected def supportsIntegers: Boolean = true
  override protected def supportsLists: Boolean    = true

  protected def newStore(): KeywordIndex = {
    val container = ContainerTestGate.started("pgvector-keyword") {
      val c = PgVectorLlm4sContainer()
      c.start()
      c
    }
    PgKeywordIndex(container.keywordIndexConfig(s"tc_k_${System.nanoTime()}")).fold(e => fail(e.formatted), identity)
  }

  protected def releaseStore(index: KeywordIndex): Unit = {
    Try(index.clear())
    index.close()
  }

  override protected def unsupported: Map[String, String] = Map(
    "unsegmented text is found by a word inside it" ->
      "the built-in text search parser makes a run of CJK one word; it needs a CJK parser's configuration, such as zhparser's"
  )
}

/** `QdrantLlm4sContainer` returns a config that passes [[VectorStoreContract]]. */
@Docker
class QdrantContainerContractSpec extends AnyFunSuite with VectorStoreContract with ManagedContainer {
  override protected def containerKey: String = "qdrant"

  protected def newStore(): VectorStore = {
    val container = ContainerTestGate.started("qdrant") {
      val c = QdrantLlm4sContainer()
      c.start()
      c
    }
    QdrantVectorStore(container.config(s"tc_qdrant_${System.nanoTime()}")).fold(e => fail(e.formatted), identity)
  }

  protected def releaseStore(store: VectorStore): Unit = {
    Try(store.clear())
    store.close()
  }
}

/** `RedisLlm4sContainer` (Redis Stack) returns a config that passes [[VectorStoreContract]]. */
@Docker
class RedisContainerContractSpec extends AnyFunSuite with VectorStoreContract with ManagedContainer {
  override protected def containerKey: String = "redis"

  protected def newStore(): VectorStore = {
    val container = ContainerTestGate.started("redis") {
      val c = RedisLlm4sContainer()
      c.start()
      c
    }
    RedisVectorStore(container.config(s"tc-redis-${System.nanoTime()}")).fold(e => fail(e.formatted), identity)
  }

  protected def releaseStore(store: VectorStore): Unit = {
    Try(store.clear())
    store.close()
  }
}

/** `RedisLlm4sContainer.valkey()` returns a config that passes [[VectorStoreContract]] (matching `ValkeyVectorStoreContractSpec`). */
@Docker
class ValkeyContainerContractSpec extends AnyFunSuite with VectorStoreContract with ManagedContainer {
  override protected def containerKey: String = "valkey"

  protected def newStore(): VectorStore = {
    val container = ContainerTestGate.started("valkey") {
      val c = RedisLlm4sContainer.valkey()
      c.start()
      c
    }
    RedisVectorStore(container.config(s"tc-valkey-${System.nanoTime()}")).fold(e => fail(e.formatted), identity)
  }

  protected def releaseStore(store: VectorStore): Unit = {
    Try(store.clear())
    store.close()
  }

  override protected def supportsContains: Boolean = false
  override protected def unsupported: Map[String, String] = Seq(
    "deleteByFilter removes the matching records and says how many",
    "the filter matrix selects the same records in list",
    "the filter matrix selects the same records in count",
    "the filter matrix selects the same records in deleteByFilter",
    "list returns records in insertion order",
    "list pages hold every record once, without repeats or skips",
    "count counts every record, or those a filter selects"
  ).map(_ -> "valkey-search 9.0 answers only vector queries: no count, list or deleteByFilter over an index").toMap
}

/** `ElasticsearchLlm4sContainer` returns a config that passes [[VectorStoreContract]]. */
@Docker
@SearchEngines
class ElasticsearchContainerContractSpec extends AnyFunSuite with VectorStoreContract with ManagedContainer {
  override protected def containerKey: String = "elasticsearch"

  protected def newStore(): VectorStore = {
    val container = ContainerTestGate.started("elasticsearch") {
      val c = ElasticsearchLlm4sContainer()
      c.start()
      c
    }
    val cfg: ElasticsearchConfig = container.config(s"tc-es-${System.nanoTime()}")
    ElasticsearchVectorStore(cfg).fold(e => fail(e.formatted), identity)
  }

  protected def releaseStore(store: VectorStore): Unit = {
    Try(store.clear())
    store.close()
  }

  override protected def oppositeVectorScore: Double = 0.5
}

/** `OpenSearchLlm4sContainer` returns a config that passes [[VectorStoreContract]]. */
@Docker
@SearchEngines
class OpenSearchContainerContractSpec extends AnyFunSuite with VectorStoreContract with ManagedContainer {
  override protected def containerKey: String = "opensearch"

  protected def newStore(): VectorStore = {
    val container = ContainerTestGate.started("opensearch") {
      val c = OpenSearchLlm4sContainer()
      c.start()
      c
    }
    val cfg: OpenSearchConfig = container.config(s"tc-os-${System.nanoTime()}")
    OpenSearchVectorStore(cfg).fold(e => fail(e.formatted), identity)
  }

  protected def releaseStore(store: VectorStore): Unit = {
    Try(store.clear())
    store.close()
  }
}
