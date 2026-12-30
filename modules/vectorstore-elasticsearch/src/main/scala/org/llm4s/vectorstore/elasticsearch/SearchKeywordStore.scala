package org.llm4s.vectorstore.elasticsearch

import org.llm4s.error.{ ConfigurationError, ValidationError }
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ KeywordDocument, KeywordIndex, KeywordIndexStats, KeywordSearchResult, MetadataFilter }

import java.nio.charset.StandardCharsets.UTF_8

/**
 * The [[org.llm4s.vectorstore.KeywordIndex]] operations over one index of Elasticsearch or OpenSearch (#4421): the
 * public indexes, [[ElasticsearchKeywordIndex]] and [[org.llm4s.vectorstore.opensearch.OpenSearchKeywordIndex]],
 * delegate to it. The two products share every request it sends.
 *
 * A document is one search document whose `_id` is its ID:
 *
 * {{{
 * { "id": "doc-1", "content": "text", "metadata": { "a.b": "en" }, "metadata_entries": ["3:a.ben"],
 *   "metadata_keys": ["a.b"] }
 * }}}
 *
 * Metadata is kept and filtered exactly as the vector stores keep and filter it ([[ElasticsearchQueries]]), so a
 * [[org.llm4s.vectorstore.MetadataFilter]] selects the same chunks in both legs of a hybrid search. The index is
 * created on the first write with `dynamic: strict`, so a vector store pointed at it by mistake has its writes refused
 * rather than mixed in; an index that holds vectors is refused here for the same reason.
 */
final private[vectorstore] class SearchKeywordStore(
  endpoint: SearchEndpoint,
  analyzer: SearchTextAnalyzer,
  httpClient: Llm4sHttpClient,
  ownsClient: Boolean
) extends KeywordIndex {

  import ElasticsearchQueries.{ ContentField, EmbeddingField, IdField, MetadataField, idPrefixQuery, query }
  import SearchKeywordStore.*

  private val http = new SearchHttp(endpoint, httpClient)
  import http.*

  /**
   * Set once `GET /<index>` has shown the index is not a vector store's, so a read need not ask again; `clear()`
   * resets it. Writes ask every time, as the vector stores do: another process may delete the index, and a `_bulk` to
   * a missing index would create one with dynamic mappings.
   */
  @volatile private var checked = false

  // ============================================================
  // Writes
  // ============================================================

  override def index(doc: KeywordDocument): Result[Unit] = indexBatch(Seq(doc))

  override def indexBatch(docs: Seq[KeywordDocument]): Result[Unit] =
    if (docs.isEmpty) Right(())
    else
      ensureIndex().flatMap { _ =>
        val lines = docs.map { d =>
          s"${ujson.write(ujson.Obj("index" -> ujson.Obj("_id" -> d.id)))}\n${ujson.write(document(d))}\n"
        }
        bulkAll("index", requests(lines), tolerateNotFound = false)
      }

  override def delete(id: String): Result[Unit] = deleteBatch(Seq(id))

  override def deleteBatch(ids: Seq[String]): Result[Unit] =
    if (ids.isEmpty) Right(())
    else
      indexState().flatMap {
        case IndexState.Missing => Right(())
        case IndexState.Present =>
          val bodies = ids.grouped(SearchIndexStore.IdChunk).map { chunk =>
            chunk.map(id => s"${ujson.write(ujson.Obj("delete" -> ujson.Obj("_id" -> id)))}\n").mkString
          }
          bulkAll("delete", bodies, tolerateNotFound = true)
      }

  override def deleteByPrefix(prefix: String): Result[Long] =
    verified().flatMap(_ => deleteByQuery("delete by prefix", idPrefixQuery(prefix)))

  /** Deletes the index, after checking it is a keyword index: a vector store's index is refused, never deleted. */
  override def clear(): Result[Unit] =
    indexState().flatMap {
      case IndexState.Missing => Right(())
      case IndexState.Present =>
        httpClient.delete(indexUrl, headers = authHeaders, timeout = endpoint.timeout).flatMap { response =>
          checked = false
          if (response.statusCode == 404 || isSuccess(response)) Right(())
          else Left(failure("clear", response))
        }
    }

  // ============================================================
  // Reads
  // ============================================================

  override def search(query: String, topK: Int, filter: Option[MetadataFilter]): Result[Seq[KeywordSearchResult]] =
    find("search", query, topK, filter, highlight = None)

  override def searchWithHighlights(
    query: String,
    topK: Int,
    snippetLength: Int,
    filter: Option[MetadataFilter]
  ): Result[Seq[KeywordSearchResult]] =
    if (snippetLength <= 0) Left(ValidationError("snippetLength", s"must be positive, got $snippetLength"))
    else find("search with highlights", query, topK, filter, highlight = Some(snippetLength))

  override def get(id: String): Result[Option[KeywordDocument]] =
    verified().flatMap { _ =>
      httpClient.get(s"$indexUrl/_doc/${encode(id)}", headers = authHeaders, timeout = endpoint.timeout).flatMap {
        response =>
          if (response.statusCode == 404) Right(None)
          else
            json("get", response).flatMap { doc =>
              parse("get")(if (doc.obj.get("found").contains(ujson.Bool(true))) Some(toDocument(doc)) else None)
            }
      }
    }

  override def count(): Result[Long] = verified().flatMap(_ => countMatching(ElasticsearchQueries.MatchAll))

  override def stats(): Result[KeywordIndexStats] =
    indexState().flatMap {
      case IndexState.Missing => Right(KeywordIndexStats(totalDocuments = 0L))
      case IndexState.Present =>
        for {
          total <- countMatching(ElasticsearchQueries.MatchAll)
          store <- getJson("stats", s"$indexUrl/_stats/store")
          size <- parse("stats") {
            store.obj
              .get("_all")
              .flatMap(_.obj.get("primaries"))
              .flatMap(_.obj.get("store"))
              .flatMap(_.obj.get("size_in_bytes"))
              .collect { case ujson.Num(n) => n.toLong }
          }
        } yield KeywordIndexStats(totalDocuments = total, indexSizeBytes = size)
    }

  /** Closes the HTTP client when the index created it; a client passed in belongs to the caller. */
  override def close(): Unit =
    if (ownsClient) httpClient.close()

  /**
   * One `_search`: a `match` query on the content, which reads the text as words and never as syntax, so quotes,
   * `AND`, `*` and `:` are searched for rather than failing; a document needs only one of the words, ranked by BM25.
   */
  private def find(
    operation: String,
    text: String,
    topK: Int,
    filter: Option[MetadataFilter],
    highlight: Option[Int]
  ): Result[Seq[KeywordSearchResult]] =
    if (topK <= 0 || text.trim.isEmpty) Right(Seq.empty)
    else if (topK > MaxTopK)
      Left(ValidationError("topK", s"must be at most $MaxTopK for an $product keyword search, got $topK"))
    else
      MetadataFilter.refuseComparisons(product, filter) match {
        case Some(error) => Left(error)
        case None =>
          verified()
            .flatMap(_ => postOptional(operation, s"$indexUrl/_search", searchBody(text, topK, filter, highlight)))
            .flatMap {
              case None => Right(Seq.empty)
              case Some(json) =>
                parse(operation) {
                  hits(json).map { hit =>
                    val doc   = toDocument(hit)
                    val score = hit.obj.get("_score").collect { case ujson.Num(n) => n }.getOrElse(0.0)
                    val marked = hit.obj
                      .get("highlight")
                      .flatMap(_.obj.get(ContentField))
                      .map(_.arr.toSeq.map(_.str))
                      .getOrElse(Seq.empty)
                    KeywordSearchResult(doc.id, doc.content, score, doc.metadata, marked)
                  }
                }
            }
      }

  // ============================================================
  // Index management
  // ============================================================

  /** Whether the index exists, asked of the cluster every time; an index that holds vectors is refused. */
  private def indexState(): Result[IndexState] =
    httpClient.get(indexUrl, headers = authHeaders, timeout = endpoint.timeout).flatMap { response =>
      if (response.statusCode == 404) Right(IndexState.Missing)
      else
        json("check index", response).flatMap { indices =>
          val holdsVectors = indices.objOpt.exists(_.values.exists { idx =>
            idx.objOpt
              .flatMap(_.get("mappings"))
              .flatMap(_.objOpt)
              .flatMap(_.get("properties"))
              .flatMap(_.objOpt)
              .exists(_.contains(EmbeddingField))
          })
          if (holdsVectors) Left(ConfigurationError(vectorIndexMessage(product, endpoint.index)))
          else {
            checked = true
            Right(IndexState.Present)
          }
        }
    }

  /** Before a read: the index is checked once, not on every read; a missing index reads as an empty one. */
  private def verified(): Result[Unit] =
    if (checked) Right(()) else indexState().map(_ => ())

  private def ensureIndex(): Result[Unit] =
    indexState().flatMap {
      case IndexState.Present => Right(())
      case IndexState.Missing =>
        httpClient
          .put(
            indexUrl,
            headers = jsonHeaders,
            body = ujson.write(indexDefinition(analyzer)),
            timeout = endpoint.timeout
          )
          .flatMap { response =>
            // Another writer may have created it between the check and this request: that is the same outcome.
            if (isSuccess(response) || response.body.contains("resource_already_exists_exception")) {
              checked = true
              Right(())
            } else Left(failure("create index", response))
          }
    }

  // ============================================================
  // Documents
  // ============================================================

  private def toDocument(hit: ujson.Value): KeywordDocument = {
    val source  = hit("_source").obj
    val id      = source.get(IdField).collect { case ujson.Str(s) => s }.getOrElse(hit("_id").str)
    val content = source.get(ContentField).collect { case ujson.Str(s) => s }.getOrElse("")
    val metadata = source.get(MetadataField) match {
      case Some(ujson.Obj(values)) =>
        values.iterator.collect {
          case (k, ujson.Str(v)) => k -> v
          case (k, ujson.Null)   => k -> ""
          case (k, other)        => k -> ujson.write(other)
        }.toMap
      case _ => Map.empty[String, String]
    }
    KeywordDocument(id, content, metadata)
  }

  private def searchBody(
    text: String,
    topK: Int,
    filter: Option[MetadataFilter],
    highlight: Option[Int]
  ): ujson.Obj = {
    val body = ujson.Obj(
      "query" -> ujson.Obj(
        "bool" -> ujson.Obj(
          "must"   -> ujson.Obj("match" -> ujson.Obj(ContentField -> ujson.Obj("query" -> text))),
          "filter" -> ujson.Arr(query(filter))
        )
      ),
      "size" -> topK
    )
    highlight.foreach { length =>
      body("highlight") = ujson.Obj(
        "pre_tags"  -> ujson.Arr("<b>"),
        "post_tags" -> ujson.Arr("</b>"),
        "fields" -> ujson.Obj(
          ContentField -> ujson.Obj("fragment_size" -> length, "number_of_fragments" -> 1, "no_match_size" -> length)
        )
      )
    }
    body
  }
}

private[vectorstore] object SearchKeywordStore {

  /** The largest `topK` a search accepts: an index's default `max_result_window`. */
  val MaxTopK: Int = 10000

  /** The most documents one `_bulk` request carries. */
  val IndexChunk: Int = 500

  /**
   * The most bytes one `_bulk` request carries, a fifth of the servers' default `http.max_content_length` (100 MB). A
   * single document larger than this still goes, alone in its request.
   */
  val MaxRequestBytes: Long = 20L * 1024 * 1024

  private enum IndexState {
    case Missing, Present
  }

  /** The body of `PUT /<index>`: the keyword index's mapping, the content analysed by `analyzer`. */
  def indexDefinition(analyzer: SearchTextAnalyzer): ujson.Obj = {
    import ElasticsearchQueries.*
    ujson.Obj(
      "mappings" -> ujson.Obj(
        "dynamic" -> "strict",
        "properties" -> ujson.Obj(
          IdField       -> ujson.Obj("type" -> "keyword"),
          ContentField  -> ujson.Obj("type" -> "text", "analyzer" -> analyzer.name),
          MetadataField -> ujson.Obj("type" -> "object", "enabled" -> false),
          EntriesField  -> ujson.Obj("type" -> "keyword"),
          KeysField     -> ujson.Obj("type" -> "keyword")
        )
      )
    )
  }

  /** The source document of `doc`, its metadata encoded as the vector stores encode it. */
  def document(doc: KeywordDocument): ujson.Obj = {
    import ElasticsearchQueries.*
    ujson.Obj(
      IdField       -> doc.id,
      ContentField  -> doc.content,
      MetadataField -> ujson.Obj.from(doc.metadata.map { case (k, v) => k -> ujson.Str(v) }),
      EntriesField  -> ujson.Arr.from(doc.metadata.toSeq.sorted.map { case (k, v) => ujson.Str(indexedEntry(k, v)) }),
      KeysField -> ujson.Arr.from(
        doc.metadata.keys.toSeq.filter(_.getBytes(UTF_8).length <= MaxTermBytes).sorted.map(ujson.Str(_))
      )
    )
  }

  /**
   * `lines`, each a `_bulk` action and its document, grouped into request bodies of at most [[IndexChunk]] documents
   * and [[MaxRequestBytes]] bytes.
   */
  def requests(lines: Seq[String]): Iterator[String] = {
    // (finished bodies, the lines of the one being filled, its size in bytes)
    val (done, open, _) = lines.foldLeft((Vector.empty[Vector[String]], Vector.empty[String], 0L)) {
      case ((done, open, bytes), line) =>
        val size = line.getBytes(UTF_8).length.toLong
        if (open.nonEmpty && (open.size >= IndexChunk || bytes + size > MaxRequestBytes))
          (done :+ open, Vector(line), size)
        else (done, open :+ line, bytes + size)
    }
    (if (open.isEmpty) done else done :+ open).iterator.map(_.mkString)
  }

  /** Why an index holding vectors is refused as a keyword index, and what to do. */
  def vectorIndexMessage(product: String, index: String): String =
    s"the $product index '$index' holds vectors: it is a vector store's index, and a keyword index writing to it " +
      "would replace each record without its vector. Give the keyword index an index of its own, " +
      "with config.withIndex(...)"
}
