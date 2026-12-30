package org.llm4s.vectorstore.elasticsearch

import org.llm4s.http.Llm4sHttpClient
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ KeywordDocument, KeywordIndex, KeywordIndexStats, KeywordSearchResult, MetadataFilter }

import scala.concurrent.duration.FiniteDuration

/**
 * A [[org.llm4s.vectorstore.KeywordIndex]] over one Elasticsearch index, through its REST API (#4421): the keyword leg
 * of a hybrid search on the cluster that holds the vectors, so a RAG over Elasticsearch needs no second database for
 * it, and its keyword index outlives the process.
 *
 * {{{
 * val rag = RAG.builder()
 *   .withVectorStore(ElasticsearchVectorStore(esConfig).toOption.get)
 *   .withKeywordIndex(ElasticsearchKeywordIndex(esConfig.withIndex("docs-keywords")).toOption.get)
 *   .build()
 * }}}
 *
 * '''An index of its own.''' The keyword index never shares the vector store's index: the two are written
 * separately, and a keyword write would replace each record without its vector. The index is created on the first
 * write with `"dynamic": "strict"`, so a vector store pointed at it has its writes refused, and an index that holds
 * vectors is refused here with a [[org.llm4s.error.ConfigurationError]]. Of [[ElasticsearchConfig]] the index uses
 * `baseUrl`, `index`, `auth`, `refreshOnWrite` and `timeout`; the vector settings do not apply.
 *
 * '''Search.''' `search` is a `match` query on the content: the text is read as words, never as query syntax, so
 * quotes, `AND`, `*` and `:` are searched for rather than failing, and a document needs only one of the words. Results
 * are ranked by BM25 with Elasticsearch's `_score` as the score, highest first; it is not normalised, as SQLite's and
 * PostgreSQL's are not, which fusion by rank (`FusionStrategy.RRF`, the default) does not need. `searchWithHighlights`
 * marks the matched words with `<b>` and `</b>` in one fragment of about `snippetLength` characters. `topK` is at
 * most 10,000, an index's default `max_result_window`. The content is analysed by the [[SearchTextAnalyzer]] the index
 * was created with.
 *
 * '''Metadata''' is kept and filtered exactly as [[ElasticsearchVectorStore]] keeps and filters it, so a
 * [[org.llm4s.vectorstore.MetadataFilter]] selects the same chunks in both legs. A filter that compares numbers or
 * times, or reads lists, is refused with a [[org.llm4s.error.ValidationError]], as the vector store refuses it.
 *
 * '''Writes''' go through `_bulk`, 500 documents or 20 MB per request, waiting for a refresh with `refreshOnWrite`.
 * Re-indexing an id replaces the document, so none of its old words stay searchable. A failed request fails the call,
 * leaving the requests before it written. `deleteByPrefix` is a `prefix` query on the id: literal, so `a_` and `a%`
 * match only themselves.
 *
 * Reads of an index that does not exist yet answer as an empty index, and `clear()` deletes the index, which the next
 * write creates again. Every operation returns a `Result`, typed as the vector store's are: a transport failure is
 * the client's [[org.llm4s.error.NetworkError]] or [[org.llm4s.error.TimeoutError]], a 401 or 403 an
 * [[org.llm4s.error.AuthenticationError]], a 429 a [[org.llm4s.error.RateLimitError]], any other non-2xx status a
 * [[org.llm4s.error.ServiceError]] carrying the status and the (redacted) body.
 */
final class ElasticsearchKeywordIndex private (
  val config: ElasticsearchConfig,
  val analyzer: SearchTextAnalyzer,
  httpClient: Llm4sHttpClient,
  ownsClient: Boolean
) extends KeywordIndex {

  private val store = new SearchKeywordStore(new ElasticsearchEndpoint(config), analyzer, httpClient, ownsClient)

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

object ElasticsearchKeywordIndex {

  /** The index used by [[local]] unless one is given: never the vector store's default, `llm4s-vectors`. */
  val DefaultIndex: String = "llm4s-keywords"

  /**
   * An index over `config`'s index, its content analysed by `analyzer`, sending through `httpClient`, which stays the
   * caller's to close. No request is made: the index is created on the first write.
   *
   * @return the index, or a [[org.llm4s.error.ConfigurationError]] when [[ElasticsearchConfig#validate]] refuses the
   *         config
   */
  def apply(
    config: ElasticsearchConfig,
    analyzer: SearchTextAnalyzer,
    httpClient: Llm4sHttpClient
  ): Result[ElasticsearchKeywordIndex] =
    config.validate.map(valid => new ElasticsearchKeywordIndex(valid, analyzer, httpClient, ownsClient = false))

  /** An index analysed by [[SearchTextAnalyzer.Standard]], sending through `httpClient`, which stays the caller's. */
  def apply(config: ElasticsearchConfig, httpClient: Llm4sHttpClient): Result[ElasticsearchKeywordIndex] =
    apply(config, SearchTextAnalyzer.Standard, httpClient)

  /** An index with a JDK HTTP client of its own, closed by [[ElasticsearchKeywordIndex#close]]. */
  def apply(config: ElasticsearchConfig, analyzer: SearchTextAnalyzer): Result[ElasticsearchKeywordIndex] =
    config.validate.map(valid =>
      new ElasticsearchKeywordIndex(valid, analyzer, Llm4sHttpClient.create(), ownsClient = true)
    )

  /** An index analysed by [[SearchTextAnalyzer.Standard]], with a JDK HTTP client of its own. */
  def apply(config: ElasticsearchConfig): Result[ElasticsearchKeywordIndex] =
    apply(config, SearchTextAnalyzer.Standard)

  /** An index over `index` of a local cluster with security disabled (`http://localhost:9200`). */
  def local(index: String = DefaultIndex): Result[ElasticsearchKeywordIndex] =
    apply(ElasticsearchConfig(index = index))
}

/** How every llm4s type reaches an Elasticsearch index: what the vector store and the keyword index share. */
private[vectorstore] class ElasticsearchEndpoint(config: ElasticsearchConfig) extends SearchEndpoint {
  def product: String                  = "Elasticsearch"
  def errorId: String                  = "elasticsearch"
  def root: String                     = config.root
  def index: String                    = config.index
  def timeout: FiniteDuration          = config.timeout
  def refreshOnWrite: Boolean          = config.refreshOnWrite
  def authHeaders: Map[String, String] = config.auth.headers
  def secrets: Seq[String]             = config.auth.secrets
}
