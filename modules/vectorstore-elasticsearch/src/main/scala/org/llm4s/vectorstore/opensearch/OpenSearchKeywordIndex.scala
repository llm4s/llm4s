package org.llm4s.vectorstore.opensearch

import org.llm4s.http.Llm4sHttpClient
import org.llm4s.types.Result
import org.llm4s.vectorstore.elasticsearch.{ SearchEndpoint, SearchKeywordStore, SearchTextAnalyzer }
import org.llm4s.vectorstore.{ KeywordDocument, KeywordIndex, KeywordIndexStats, KeywordSearchResult, MetadataFilter }

import scala.concurrent.duration.FiniteDuration

/**
 * A [[org.llm4s.vectorstore.KeywordIndex]] over one OpenSearch index, through its REST API (#4421): the keyword leg of
 * a hybrid search on the cluster that holds the vectors, so a RAG over OpenSearch needs no second database for it.
 *
 * {{{
 * val rag = RAG.builder()
 *   .withVectorStore(OpenSearchVectorStore(osConfig).toOption.get)
 *   .withKeywordIndex(OpenSearchKeywordIndex(osConfig.withIndex("docs-keywords")).toOption.get)
 *   .build()
 * }}}
 *
 * It sends exactly what [[org.llm4s.vectorstore.elasticsearch.ElasticsearchKeywordIndex]] sends, whose Scaladoc
 * describes the index: an index of its own, never the vector store's; `match` queries ranked by BM25 with the raw
 * `_score`; metadata filtered as [[OpenSearchVectorStore]] filters it; and the errors each status becomes. Of
 * [[OpenSearchConfig]] the index uses `baseUrl`, `index`, `auth`, `refreshOnWrite` and `timeout`; the vector settings
 * do not apply.
 */
final class OpenSearchKeywordIndex private (
  val config: OpenSearchConfig,
  val analyzer: SearchTextAnalyzer,
  httpClient: Llm4sHttpClient,
  ownsClient: Boolean
) extends KeywordIndex {

  private val store = new SearchKeywordStore(new OpenSearchEndpoint(config), analyzer, httpClient, ownsClient)

  override def index(doc: KeywordDocument): Result[Unit]            = store.index(doc)
  override def indexBatch(docs: Seq[KeywordDocument]): Result[Unit] = store.indexBatch(docs)

  /** Re-indexes `doc`: one write, which replaces the document of that id. */
  override def update(doc: KeywordDocument): Result[Unit]       = store.index(doc)
  override def get(id: String): Result[Option[KeywordDocument]] = store.get(id)
  override def delete(id: String): Result[Unit]                 = store.delete(id)
  override def deleteBatch(ids: Seq[String]): Result[Unit]      = store.deleteBatch(ids)
  override def deleteByPrefix(prefix: String): Result[Long]     = store.deleteByPrefix(prefix)
  override def count(): Result[Long]                            = store.count()
  override def clear(): Result[Unit]                            = store.clear()
  override def stats(): Result[KeywordIndexStats]               = store.stats()

  override def search(query: String, topK: Int, filter: Option[MetadataFilter]): Result[Seq[KeywordSearchResult]] =
    store.search(query, topK, filter)

  override def searchWithHighlights(
    query: String,
    topK: Int,
    snippetLength: Int,
    filter: Option[MetadataFilter]
  ): Result[Seq[KeywordSearchResult]] =
    store.searchWithHighlights(query, topK, snippetLength, filter)

  /** Closes the HTTP client when this index created it; a client passed in belongs to the caller. */
  override def close(): Unit = store.close()
}

object OpenSearchKeywordIndex {

  /** The index used by [[local]] unless one is given: never the vector store's default, `llm4s-vectors`. */
  val DefaultIndex: String = "llm4s-keywords"

  /**
   * An index over `config`'s index, its content analysed by `analyzer`, sending through `httpClient`, which stays the
   * caller's to close. No request is made: the index is created on the first write.
   *
   * @return the index, or a [[org.llm4s.error.ConfigurationError]] when [[OpenSearchConfig#validate]] refuses the
   *         config
   */
  def apply(
    config: OpenSearchConfig,
    analyzer: SearchTextAnalyzer,
    httpClient: Llm4sHttpClient
  ): Result[OpenSearchKeywordIndex] =
    config.validate.map(valid => new OpenSearchKeywordIndex(valid, analyzer, httpClient, ownsClient = false))

  /** An index analysed by [[org.llm4s.vectorstore.elasticsearch.SearchTextAnalyzer.Standard]], sending through `httpClient`, which stays the caller's. */
  def apply(config: OpenSearchConfig, httpClient: Llm4sHttpClient): Result[OpenSearchKeywordIndex] =
    apply(config, SearchTextAnalyzer.Standard, httpClient)

  /** An index with a JDK HTTP client of its own, closed by [[OpenSearchKeywordIndex#close]]. */
  def apply(config: OpenSearchConfig, analyzer: SearchTextAnalyzer): Result[OpenSearchKeywordIndex] =
    config.validate.map(valid =>
      new OpenSearchKeywordIndex(valid, analyzer, Llm4sHttpClient.create(), ownsClient = true)
    )

  /** An index analysed by [[org.llm4s.vectorstore.elasticsearch.SearchTextAnalyzer.Standard]], with a JDK HTTP client of its own. */
  def apply(config: OpenSearchConfig): Result[OpenSearchKeywordIndex] =
    apply(config, SearchTextAnalyzer.Standard)

  /** An index over `index` of a local cluster with the security plugin disabled (`http://localhost:9200`). */
  def local(index: String = DefaultIndex): Result[OpenSearchKeywordIndex] =
    apply(OpenSearchConfig(index = index))
}

/** How every llm4s type reaches an OpenSearch index: what the vector store and the keyword index share. */
private[vectorstore] class OpenSearchEndpoint(config: OpenSearchConfig) extends SearchEndpoint {
  def product: String                  = "OpenSearch"
  def errorId: String                  = "opensearch"
  def root: String                     = config.root
  def index: String                    = config.index
  def timeout: FiniteDuration          = config.timeout
  def refreshOnWrite: Boolean          = config.refreshOnWrite
  def authHeaders: Map[String, String] = config.auth.headers
  def secrets: Seq[String]             = config.auth.secrets
}
