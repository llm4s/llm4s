package org.llm4s.rag.loader

import org.llm4s.annotation.Experimental
import org.llm4s.types.Result

/**
 * A document source an application syncs step by step (#4290): it lists changes a page at a time from a saved cursor,
 * without content, and reads one document by id. The application keeps the cursor, queues the reads and stores the
 * documents; a [[org.llm4s.rag.loader.SourceConnector]] keeps no state of its own between calls.
 *
 * '''Rounds.''' A sync is a round of pages. The first call passes no cursor; every later one passes the cursor of the
 * last page the caller has safely stored. The round ends with the page whose `hasMore` is false, and the call after it,
 * with that page's cursor, starts the next round. All pages of one round have the same [[ChangePage.listing]].
 *
 * '''Repeats.''' A caller that stops before it saved a page's cursor is given that page's changes again, so applying a
 * change twice must do no harm. No change and no deletion may be missed: a change made while a round runs is reported
 * by that round or the next. A source whose change times are not exact goes back by an overlap when a round starts, a
 * setting of the connector's own, and so repeats some changes.
 *
 * '''Deletions.''' An incremental round reports the deletions its source knows of as [[DocumentChange.Deleted]]. Many
 * sources report none: then only a full round shows them, by not listing the document. The caller may remove unlisted
 * documents only after the last page of a round whose listing is [[Listing.Full]], and only those that no page of the
 * whole round listed, also if the caller restarted during it. Passing no cursor asks for a full round at any time.
 *
 * It is not a [[org.llm4s.rag.loader.DocumentSource]]'s replacement: `RAG.sync` does not take a connector, and the
 * wrappers for loaders (`map`, `filter`, `combine`) do not apply to one, since they could hide a deletion or a cursor.
 *
 * `llm4s-rag-loader-testkit`'s `SourceConnectorContract` tests an implementation. Experimental until two different
 * connectors use it.
 */
@Experimental
trait SourceConnector extends AutoCloseable {

  /**
   * The page of changes after `cursor`, or from the beginning, as a full listing, when it is `None`.
   *
   * @return the page; [[ChangesResult.CursorExpired]] when the source cannot continue from `cursor`, and the caller
   *         starts again with `None`; or a `Left` when the source could not be asked, and the caller retries later
   *         with the same cursor. A page never leaves out something it could not list: that is a `Left`.
   */
  def changes(cursor: Option[SyncCursor]): Result[ChangesResult]

  /**
   * Reads the document listed as `id`. A document that is gone or may no longer be read is an answer, not a `Left`:
   * a `Left` says nothing about the document, and the caller keeps what it has and retries.
   */
  def read(id: String): Result[ReadResult]

  /** Human-readable description of this source, for logs. */
  def description: String

  /** Releases what the connector holds, such as an HTTP client. The default does nothing. */
  override def close(): Unit = ()
}

/** What [[SourceConnector.changes]] answers. */
@Experimental
sealed trait ChangesResult

object ChangesResult {

  /** The next page. */
  final case class Page(page: ChangePage) extends ChangesResult

  /** The cursor is no longer valid, or was never this source's. The caller drops it and starts a full round. */
  case object CursorExpired extends ChangesResult
}

/**
 * One page of a round.
 *
 * @param changes what changed, to be applied in order: of two changes to one id the later holds
 * @param cursor  where to continue; to be saved only once everything in `changes` is safely stored
 * @param listing whether the round this page belongs to lists every document of the source
 * @param hasMore false on the round's last page
 */
@Experimental
final case class ChangePage(
  changes: Seq[DocumentChange],
  cursor: SyncCursor,
  listing: Listing,
  hasMore: Boolean
) {

  /** Whether this page completes a full listing: only then may documents the round did not list be removed. */
  def completesFullListing: Boolean = listing == Listing.Full && !hasMore
}

/** Whether a round lists every document of the source, or only what changed. */
@Experimental
enum Listing {

  /** Every document the source holds is listed, changed or not. */
  case Full

  /** Only changes are listed. A document that is not listed is unchanged, or was deleted without the source saying. */
  case Incremental
}

/** One document's entry in a [[ChangePage]]. */
@Experimental
sealed trait DocumentChange {

  /** The id the document is indexed under, and that [[SourceConnector.read]] takes. */
  def id: String
}

object DocumentChange {

  /**
   * The document exists, as `ref` and readable by `readers`. In an incremental round its content or its readers
   * changed; in a full one it may be unchanged, which `ref.toVersion` tells. `ref.metadata` may hold a link to it.
   */
  final case class Present(ref: DocumentRef, readers: Readers) extends DocumentChange {
    def id: String = ref.id
  }

  /** The document no longer exists. The caller may never have seen it. */
  final case class Deleted(id: String) extends DocumentChange
}

/**
 * Who may read a document, as its source says, by the source's own names. The application turns the names into its
 * own principals, and a name it does not know gives access to no one.
 *
 * A source whose rule is not "any of these users and groups", such as members of both of two groups, resolves it to
 * the users it admits, or answers [[Readers.Unknown]]. It never answers with more readers than the source admits.
 */
@Experimental
sealed trait Readers

object Readers {

  /** The source does not restrict the document, or has no permissions for single documents. */
  case object Unrestricted extends Readers

  /** Any of these users and members of these groups. Never empty: [[restricted]] answers [[Nobody]] instead. */
  final case class Restricted private[Readers] (users: Set[String], groups: Set[String]) extends Readers

  /** No one. */
  case object Nobody extends Readers

  /** The source could not say. It never means [[Unrestricted]]: the caller hides the document until it is known. */
  case object Unknown extends Readers

  /** Any of `users` and the members of `groups`; [[Nobody]] when both are empty, so an empty lookup opens nothing. */
  def restricted(users: Set[String], groups: Set[String]): Readers =
    if (users.isEmpty && groups.isEmpty) Nobody else Restricted(users, groups)
}

/** What [[SourceConnector.read]] answers. */
@Experimental
sealed trait ReadResult

object ReadResult {

  /** The document, with the version read, which may be newer than the one listed. */
  final case class Found(document: RawDocument) extends ReadResult

  /** The document no longer exists. */
  case object Gone extends ReadResult

  /** The document may exist, but the connector may no longer read it. */
  case object NoAccess extends ReadResult
}
