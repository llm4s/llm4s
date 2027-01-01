package org.llm4s.vectorstore

import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import scala.collection.mutable.ArrayBuffer

/**
 * `inner` behind only the abstract members, so `foreachPage` is the default; `list` refuses `offset + limit` past
 * `cap`, as Elasticsearch, OpenSearch and Redis do past 10,000, and every call's offset is recorded.
 */
final class OffsetOnlyVectorStore(inner: VectorStore, cap: Int = Int.MaxValue) extends VectorStore {
  val offsets: ArrayBuffer[Int]                             = ArrayBuffer.empty
  def upsert(record: VectorRecord): Result[Unit]            = inner.upsert(record)
  def upsertBatch(records: Seq[VectorRecord]): Result[Unit] = inner.upsertBatch(records)
  def search(queryVector: Array[Float], topK: Int, filter: Option[MetadataFilter]): Result[Seq[ScoredRecord]] =
    inner.search(queryVector, topK, filter)
  def get(id: String): Result[Option[VectorRecord]]         = inner.get(id)
  def getBatch(ids: Seq[String]): Result[Seq[VectorRecord]] = inner.getBatch(ids)
  def delete(id: String): Result[Unit]                      = inner.delete(id)
  def deleteBatch(ids: Seq[String]): Result[Unit]           = inner.deleteBatch(ids)
  def deleteByPrefix(prefix: String): Result[Long]          = inner.deleteByPrefix(prefix)
  def deleteByFilter(filter: MetadataFilter): Result[Long]  = inner.deleteByFilter(filter)
  def count(filter: Option[MetadataFilter]): Result[Long]   = inner.count(filter)
  def list(limit: Int, offset: Int, filter: Option[MetadataFilter]): Result[Seq[VectorRecord]] = {
    offsets += offset
    if (offset.toLong + limit > cap)
      Left(ValidationError("offset", s"Result window is too large, from + size must be at most $cap"))
    else inner.list(limit, offset, filter)
  }
  def clear(): Result[Unit]             = inner.clear()
  def stats(): Result[VectorStoreStats] = inner.stats()
  def close(): Unit                     = inner.close()
}
