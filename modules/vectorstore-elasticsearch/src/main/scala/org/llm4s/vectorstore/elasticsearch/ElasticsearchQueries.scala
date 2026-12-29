package org.llm4s.vectorstore.elasticsearch

import org.llm4s.vectorstore.MetadataFilter

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.HexFormat

/**
 * The Elasticsearch documents and query DSL [[ElasticsearchVectorStore]] sends.
 *
 * A record is one document whose `_id` is the record's ID:
 *
 * {{{
 * { "id": "doc-1", "embedding": [0.1, 0.2], "content": "text", "metadata": { "a.b": "en" },
 *   "metadata_entries": ["3:a.ben"], "metadata_keys": ["a.b"], "seq": 1730000000000000 }
 * }}}
 *
 * `id` repeats `_id` as a `keyword`, because a prefix query on `_id` is not allowed; `seq` is a per-write sequence
 * that `list` sorts on, so records come back in insertion order.
 *
 * `metadata` is kept as written in `_source` but not indexed (`"enabled": false`), so no metadata key ever becomes a
 * field path: a key holding `.` would otherwise map `metadata.a` as an object, and a later record with a plain `a`
 * key would be refused (#3167). Filters run on two `keyword` arrays instead: `metadata_keys`, every key as written,
 * for `HasKey`, and `metadata_entries`, each entry as [[entry]] encodes it, for `Equals`, `In` and `Contains`. An
 * entry is the key's length, `:`, the key and the value, so two entries are equal exactly when key and value are, and
 * a `Contains` is a `wildcard` behind the literal key prefix. An entry over [[MaxTermBytes]] is indexed as its digest
 * instead ([[indexedEntry]]), so its record is written and `Equals` and `In` stay exact on it. `Contains` does not see
 * into a digest: it never matches such a value, and so `Not(Contains(...))` always does, in a `delete` too. A key over
 * the limit is left out of `metadata_keys`, so `HasKey` on it matches nothing and `Not(HasKey(...))` every record.
 * A `flattened` field (Elasticsearch) would also keep keys from being paths, but it reads `a.b` and a nested `a` → `b`
 * as one key, has no OpenSearch counterpart that takes a `wildcard`, and leaves no exact way to tell one key from
 * another; nested `{key, value}` documents would cost one hidden document per entry and a `nested` query inside every
 * kNN filter.
 *
 * OpenSearch shares all of this but the vector field and the kNN query; those are in
 * [[org.llm4s.vectorstore.opensearch.OpenSearchQueries]].
 */
private[vectorstore] object ElasticsearchQueries {

  val IdField        = "id"
  val EmbeddingField = "embedding"
  val ContentField   = "content"
  val MetadataField  = "metadata"
  val EntriesField   = "metadata_entries"
  val KeysField      = "metadata_keys"
  val SeqField       = "seq"

  /** The longest term Lucene indexes, in UTF-8 bytes; it refuses a longer one, and the whole document with it. */
  val MaxTermBytes = 32766

  /** The body of `PUT /<index>`: the mapping, with the vector sized and the similarity set. */
  def indexDefinition(dimensions: Int, similarity: ElasticsearchSimilarity): ujson.Obj =
    ujson.Obj(
      "mappings" -> mappings(
        ujson.Obj(
          "type"       -> "dense_vector",
          "dims"       -> dimensions,
          "index"      -> true,
          "similarity" -> similarity.wireName
        )
      )
    )

  /** The index mapping around `vectorField`, the mapping of the `embedding` field. */
  def mappings(vectorField: ujson.Obj): ujson.Obj =
    ujson.Obj(
      "properties" -> ujson.Obj(
        IdField        -> ujson.Obj("type" -> "keyword"),
        EmbeddingField -> vectorField,
        ContentField   -> ujson.Obj("type" -> "text"),
        MetadataField  -> ujson.Obj("type" -> "object", "enabled" -> false),
        EntriesField   -> ujson.Obj("type" -> "keyword"),
        KeysField      -> ujson.Obj("type" -> "keyword"),
        SeqField       -> ujson.Obj("type" -> "long")
      )
    )

  /**
   * Whether `mapping`, an index's mapping as `GET /<index>` reports it, was created by an llm4s before #3167: it maps
   * `metadata` as an object of fields and has no `metadata_entries`. Filters on such an index match nothing, and a
   * write may be refused, so the store refuses it with [[legacyLayoutMessage]].
   */
  def isLegacyMapping(mapping: ujson.Value): Boolean =
    mapping.objOpt.flatMap(_.get("properties")).flatMap(_.objOpt).exists { props =>
      props.contains(MetadataField) && !props.contains(EntriesField)
    }

  /** Why a pre-#3167 index is refused, and what to do. */
  def legacyLayoutMessage(product: String, index: String): String =
    s"the $product index '$index' was created by an earlier llm4s, which indexed metadata keys as field paths; " +
      "filters on it would match nothing. Reindex it into a new index (docs/reference/migration.md, " +
      "Vector stores agree on dotted keys, list order and large batches)"

  /** The encoded metadata entry `key` → `value`: the key's length, `:`, the key, then the value. */
  def entry(key: String, value: String): String = s"${key.length}:$key$value"

  /**
   * The term `key` → `value` is indexed and looked up as: its [[entry]], or, when that is over [[MaxTermBytes]], `#` and
   * the entry's SHA-256 in hex. An entry starts with a digit, so a digest never equals one. The form is stored in the
   * index, so it must not change.
   */
  def indexedEntry(key: String, value: String): String = {
    val plain = entry(key, value)
    if (fitsInTerm(plain)) plain
    else "#" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(plain.getBytes(UTF_8)))
  }

  /** Whether Lucene can index `term` as it is (see [[MaxTermBytes]]). */
  private def fitsInTerm(term: String): Boolean = term.getBytes(UTF_8).length <= MaxTermBytes

  /** A vector as a JSON array. */
  def vector(values: Array[Float]): ujson.Arr = ujson.Arr.from(values.iterator.map(f => ujson.Num(f.toDouble)))

  /** The source document of a record. */
  def document(
    id: String,
    embedding: Array[Float],
    content: Option[String],
    metadata: Map[String, String],
    seq: Long
  ): ujson.Obj = {
    val doc = ujson.Obj(
      IdField        -> id,
      EmbeddingField -> vector(embedding),
      MetadataField  -> ujson.Obj.from(metadata.map { case (k, v) => k -> ujson.Str(v) }),
      EntriesField   -> ujson.Arr.from(metadata.toSeq.sorted.map { case (k, v) => ujson.Str(indexedEntry(k, v)) }),
      KeysField      -> ujson.Arr.from(metadata.keys.toSeq.filter(fitsInTerm).sorted.map(ujson.Str(_))),
      SeqField       -> ujson.Num(seq.toDouble)
    )
    content.foreach(c => doc(ContentField) = c)
    doc
  }

  /** A query that matches every document. */
  val MatchAll: ujson.Obj = ujson.Obj("match_all" -> ujson.Obj())

  /** A query that matches no document. */
  val MatchNone: ujson.Obj = ujson.Obj("match_none" -> ujson.Obj())

  /**
   * The query DSL clause for `filter`. `Equals` and `In` look an entry up by its [[indexedEntry]]. A `Contains` or `HasKey`
   * over [[MaxTermBytes]] is `match_none`: nothing that long is indexed as written, and Elasticsearch refuses such a term.
   */
  def filterQuery(filter: MetadataFilter): ujson.Obj = filter match {
    case MetadataFilter.All =>
      MatchAll

    case MetadataFilter.Equals(key, value) =>
      ujson.Obj("term" -> ujson.Obj(EntriesField -> indexedEntry(key, value)))

    case MetadataFilter.Contains(key, substring) if !fitsInTerm(entry(key, substring)) =>
      MatchNone

    case MetadataFilter.Contains(key, substring) =>
      ujson.Obj(
        "wildcard" -> ujson.Obj(
          EntriesField -> ujson.Obj("value" -> s"${escapeWildcard(entry(key, ""))}*${escapeWildcard(substring)}*")
        )
      )

    case MetadataFilter.HasKey(key) if !fitsInTerm(key) =>
      MatchNone

    case MetadataFilter.HasKey(key) =>
      ujson.Obj("term" -> ujson.Obj(KeysField -> key))

    case MetadataFilter.In(_, values) if values.isEmpty =>
      MatchNone

    case MetadataFilter.In(key, values) =>
      val terms = values.toSeq.map(indexedEntry(key, _)).sorted
      ujson.Obj("terms" -> ujson.Obj(EntriesField -> ujson.Arr.from(terms.map(ujson.Str(_)))))

    // the store refuses these before they get here; if one did, match nothing, never everything
    case _: MetadataFilter.Gt | _: MetadataFilter.Gte | _: MetadataFilter.Lt | _: MetadataFilter.Lte |
        _: MetadataFilter.CompareTime | _: MetadataFilter.CompareInteger | _: MetadataFilter.ContainsAny |
        _: MetadataFilter.ContainsAll =>
      MatchNone

    case MetadataFilter.And(left, right) =>
      ujson.Obj("bool" -> ujson.Obj("filter" -> ujson.Arr(filterQuery(left), filterQuery(right))))

    case MetadataFilter.Or(left, right) =>
      ujson.Obj(
        "bool" -> ujson.Obj(
          "should"               -> ujson.Arr(filterQuery(left), filterQuery(right)),
          "minimum_should_match" -> 1
        )
      )

    case MetadataFilter.Not(inner) =>
      ujson.Obj("bool" -> ujson.Obj("must_not" -> ujson.Arr(filterQuery(inner))))
  }

  /** The query for an optional filter: every document when there is none. */
  def query(filter: Option[MetadataFilter]): ujson.Obj = filter.fold(MatchAll)(filterQuery)

  /** The query matching records whose ID starts with `prefix`. */
  def idPrefixQuery(prefix: String): ujson.Obj =
    ujson.Obj("prefix" -> ujson.Obj(IdField -> ujson.Obj("value" -> prefix)))

  /** The `_search` body of a kNN search. */
  def knnSearch(queryVector: Array[Float], topK: Int, numCandidates: Int, filter: Option[MetadataFilter]): ujson.Obj = {
    val knn = ujson.Obj(
      "field"          -> EmbeddingField,
      "query_vector"   -> vector(queryVector),
      "k"              -> topK,
      "num_candidates" -> numCandidates
    )
    filter.foreach(f => knn("filter") = filterQuery(f))
    ujson.Obj("knn" -> knn, "size" -> topK)
  }

  /** The `_search` body of one page of records in insertion order. */
  def listPage(limit: Int, offset: Int, filter: Option[MetadataFilter]): ujson.Obj =
    ujson.Obj(
      "query" -> query(filter),
      "from"  -> offset,
      "size"  -> limit,
      "sort"  -> ujson.Arr(ujson.Obj(SeqField -> "asc"), ujson.Obj(IdField -> "asc"))
    )

  /**
   * The `_search` body of the page after `after` (a hit's `sort` values) in `list`'s order, every record matching
   * (#4419): `search_after` instead of `from`, so a walk is not limited by the index's `max_result_window` and each
   * page costs the same.
   */
  def pageAfter(limit: Int, after: Option[ujson.Value]): ujson.Obj = {
    val body = ujson.Obj(
      "query"            -> query(None),
      "size"             -> limit,
      "sort"             -> ujson.Arr(ujson.Obj(SeqField -> "asc"), ujson.Obj(IdField -> "asc")),
      "track_total_hits" -> false
    )
    after.foreach(sort => body("search_after") = sort)
    body
  }

  /** Escapes the wildcard query's special characters, so a substring matches literally. */
  private def escapeWildcard(s: String): String =
    s.flatMap {
      case c @ ('\\' | '*' | '?') => s"\\$c"
      case c                      => c.toString
    }
}
