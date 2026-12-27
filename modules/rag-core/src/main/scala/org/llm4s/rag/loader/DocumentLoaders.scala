package org.llm4s.rag.loader

/**
 * Factory and combinators for DocumentLoaders.
 */
object DocumentLoaders {

  /**
   * Combine multiple loaders into one.
   *
   * Documents are loaded in sequence from each loader.
   */
  def combine(loaders: Seq[DocumentLoader]): DocumentLoader = new DocumentLoader {
    def load(): Iterator[LoadResult] = loaders.iterator.flatMap(_.load())

    override def loadChanged(isCurrent: (String, DocumentVersion) => Boolean): Iterator[LoadResult] =
      loaders.iterator.flatMap(_.loadChanged(isCurrent))

    /** Closes every loader, each even when one before it throws; the first failure is rethrown. */
    override def close(): Unit = closeAll(loaders)

    override def estimatedCount: Option[Int] = {
      val counts = loaders.flatMap(_.estimatedCount)
      if (counts.size == loaders.size) Some(counts.sum) else None
    }

    def description: String = s"Combined(${loaders.map(_.description).mkString(", ")})"
  }

  /**
   * Create a loader that applies a transformation to documents.
   */
  def map(loader: DocumentLoader)(f: Document => Document): DocumentLoader =
    new DocumentLoader {
      def load(): Iterator[LoadResult] = loader.load().map {
        case LoadResult.Success(doc) => LoadResult.Success(f(doc))
        case other                   => other
      }

      override def estimatedCount: Option[Int] = loader.estimatedCount

      def description: String = s"Mapped(${loader.description})"

      override def close(): Unit = loader.close()
    }

  /**
   * Create a loader that filters documents.
   */
  def filter(loader: DocumentLoader)(predicate: Document => Boolean): DocumentLoader =
    new DocumentLoader {
      def load(): Iterator[LoadResult] = loader.load().filter {
        case LoadResult.Success(doc) => predicate(doc)
        case _                       => true // Keep errors for reporting
      }

      def description: String = s"Filtered(${loader.description})"

      override def close(): Unit = loader.close()
    }

  /**
   * Create a loader that filters out per-document failures and skips.
   *
   * A [[LoadResult.ListingFailure]] is kept: it says the set of documents is unknown, not that
   * one document failed, and `RAG.sync` relies on seeing it - without it a failed listing looks
   * like an empty source, and sync would delete everything it indexed from there.
   *
   * Per-document [[LoadResult.Failure]]s are dropped, and with them what `RAG.sync` needs to
   * keep a document whose read failed: syncing through this combinator deletes such a document
   * as if it were gone from the source. Sync the unwrapped loader to keep it.
   */
  def successesOnly(loader: DocumentLoader): DocumentLoader =
    new DocumentLoader {
      def load(): Iterator[LoadResult] = loader.load().filter {
        case _: LoadResult.ListingFailure => true
        case result                       => result.isSuccess
      }

      def description: String = s"SuccessesOnly(${loader.description})"

      override def close(): Unit = loader.close()
    }

  /**
   * Create an empty loader.
   */
  val empty: DocumentLoader = new DocumentLoader {
    def load(): Iterator[LoadResult]         = Iterator.empty
    override def estimatedCount: Option[Int] = Some(0)
    def description: String                  = "Empty"
  }

  /**
   * Create a loader from a function that produces documents.
   */
  def fromIterator(iter: => Iterator[Document], desc: String = "Custom"): DocumentLoader =
    new DocumentLoader {
      def load(): Iterator[LoadResult] = iter.map(LoadResult.success)
      def description: String          = desc
    }

  /**
   * Create a loader from a sequence of documents.
   */
  def fromDocuments(docs: Seq[Document]): DocumentLoader =
    new DocumentLoader {
      def load(): Iterator[LoadResult]         = docs.iterator.map(LoadResult.success)
      override def estimatedCount: Option[Int] = Some(docs.size)
      def description: String                  = s"Documents(${docs.size})"
    }

  /**
   * Create a loader that loads documents lazily.
   */
  def defer(loader: => DocumentLoader): DocumentLoader = new DocumentLoader {
    @volatile private var built              = false
    private lazy val underlying              = { built = true; loader }
    def load(): Iterator[LoadResult]         = underlying.load()
    override def estimatedCount: Option[Int] = underlying.estimatedCount
    def description: String                  = s"Deferred"

    override def loadChanged(isCurrent: (String, DocumentVersion) => Boolean): Iterator[LoadResult] =
      underlying.loadChanged(isCurrent)

    /** Closes the loader if it was ever built; never builds one only to close it. */
    override def close(): Unit = if (built) underlying.close()
  }

  /**
   * Create a loader that adds metadata to all documents.
   */
  def withMetadata(loader: DocumentLoader, metadata: Map[String, String]): DocumentLoader =
    map(loader)(_.withMetadata(metadata))

  /**
   * Create a loader that adds hints to all documents.
   */
  def withHints(loader: DocumentLoader, hints: DocumentHints): DocumentLoader =
    map(loader)(doc => doc.copy(hints = Some(doc.hints.map(_.merge(hints)).getOrElse(hints))))

  /**
   * Create a loader that limits the number of documents.
   */
  def take(loader: DocumentLoader, n: Int): DocumentLoader =
    new DocumentLoader {
      def load(): Iterator[LoadResult]         = loader.load().take(n)
      override def estimatedCount: Option[Int] = loader.estimatedCount.map(c => math.min(c, n))
      def description: String                  = s"Take($n, ${loader.description})"
      override def close(): Unit               = loader.close()
    }

  /**
   * Create a loader that skips the first n documents.
   */
  def drop(loader: DocumentLoader, n: Int): DocumentLoader =
    new DocumentLoader {
      // Drops the first `n` documents, never a ListingFailure: it is usually the first result,
      // and dropping it would make a failed listing look empty to `RAG.sync` (see successesOnly).
      def load(): Iterator[LoadResult] =
        loader
          .load()
          .scanLeft((0, Option.empty[LoadResult])) { case ((dropped, _), result) =>
            result match {
              case failure: LoadResult.ListingFailure => (dropped, Some(failure))
              case _ if dropped < n                   => (dropped + 1, None)
              case _                                  => (dropped, Some(result))
            }
          }
          .flatMap(_._2)
      override def estimatedCount: Option[Int] = loader.estimatedCount.map(c => math.max(0, c - n))
      def description: String                  = s"Drop($n, ${loader.description})"
      override def close(): Unit               = loader.close()
    }

  /** Closes each of `closeables`, each even when one before it throws; the first failure is rethrown, others added. */
  private[loader] def closeAll(closeables: Seq[AutoCloseable]): Unit = {
    val failures = closeables.flatMap(c => scala.util.Try(c.close()).failed.toOption)
    failures.headOption.foreach { first =>
      failures.tail.foreach(first.addSuppressed)
      throw first
    }
  }
}
