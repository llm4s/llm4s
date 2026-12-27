package org.llm4s.rag.permissions

import org.llm4s.error.{ ConfigurationError, LLMError, ValidationError }
import org.llm4s.types.Result

/**
 * Storage for collections with permission management.
 *
 * Manages the hierarchical collection structure and enforces
 * permission inheritance rules:
 * - A sub-collection inherits every restriction above it: a non-admin user needs a principal at each restricted
 *   level ([[EffectiveAccess]])
 * - A sub-collection of a restricted collection may not be public, but may name any principals; it need not repeat
 *   its parent's
 * - Documents can only be added to leaf collections, and a leaf holding documents cannot be given children
 *
 * '''Trusted writes.''' Creating, changing and deleting collections, and every method without a [[UserAuthorization]], is
 * the trusted side of the API: it authorises nothing, and must be called only by code that has decided the caller may
 * do it (an indexing job, an admin console). The reads a user's request makes take its `UserAuthorization`:
 * [[findAccessible]], [[canQuery]] and the `get`, `list`, `countDocuments`, `countChunks` and `stats` overloads that take
 * one (#3350).
 */
trait CollectionStore {

  /**
   * Create a new collection.
   *
   * Validates that:
   * - The parent exists (if not a root collection)
   * - The collection is not public under a restricted parent
   * - The parent, if it is a leaf, holds no documents: it becomes a non-leaf, and a non-leaf holds none
   * - The path is valid and not already taken
   *
   * Making the parent a non-leaf and creating the collection succeed or fail together.
   *
   * @param config The collection configuration
   * @return The created collection, or error
   */
  def create(config: CollectionConfig): Result[Collection]

  /**
   * Get a collection by path.
   *
   * @param path The collection path
   * @return The collection if found, None otherwise
   */
  def get(path: CollectionPath): Result[Option[Collection]]

  /**
   * Get a collection by its database ID.
   *
   * @param id The collection ID
   * @return The collection if found, None otherwise
   */
  def getById(id: Int): Result[Option[Collection]]

  /**
   * List all collections matching a pattern.
   *
   * Does NOT apply permission filtering - returns all matching collections.
   * Use findAccessible for permission-filtered queries.
   *
   * @param pattern The pattern to match (default: all)
   * @return All matching collections
   */
  def list(pattern: CollectionPattern = CollectionPattern.All): Result[Seq[Collection]]

  /**
   * Find collections accessible by user matching a pattern.
   *
   * This is the key permission-filtered query used during search.
   * Returns only collections where:
   * - Pattern matches, AND
   * - User has access (public OR user's principals overlap with queryableBy)
   *
   * Also respects inheritance - if a parent is not accessible, its
   * children are also not accessible.
   *
   * For a non-admin each collection's `queryableBy` is cut to the user's own principals that it names, so a caller
   * learns which of its principals grant access, never who else may (#3350).
   *
   * @param auth The user's authorization context
   * @param pattern The pattern to match
   * @return Accessible collections matching the pattern
   */
  def findAccessible(
    auth: UserAuthorization,
    pattern: CollectionPattern
  ): Result[Seq[Collection]]

  /**
   * Update collection permissions.
   *
   * Validates that the collection is not made public under a restricted parent.
   *
   * @param path The collection path
   * @param queryableBy The new set of queryable principals
   * @return The updated collection, or error
   */
  @deprecated("an empty set makes the collection public; use updateVisibility", since = "1.1.0")
  def updatePermissions(
    path: CollectionPath,
    queryableBy: Set[PrincipalId]
  ): Result[Collection]

  /**
   * Sets who may query the collection at its own level (#3350): [[Visibility.Public]], [[Visibility.Nobody]] or a
   * [[Visibility.restricted]] set. Validated as [[updatePermissions]] is: a collection under a restricted one may not
   * be made public.
   *
   * @param path The collection path
   * @param visibility The collection's new visibility
   * @return The updated collection, or error
   */
  @annotation.nowarn("cat=deprecation")
  def updateVisibility(path: CollectionPath, visibility: Visibility): Result[Collection] =
    updatePermissions(path, visibility.principals)

  /**
   * Sets who may query the collection, only if its `queryableBy` is still `expected` (#4254): for a caller that read the
   * collection, had someone edit the list, and must not undo a change made meanwhile.
   *
   * The comparison and the write are one atomic step, and the change is validated as the unconditional
   * `updateVisibility` validates it. `expected` is compared, as a set, with the whole stored list, so read it with
   * `get(path)`: the reads that take a [[UserAuthorization]] cut the list for a non-admin. A list that was changed and
   * changed back matches.
   *
   * The default refuses with a `ConfigurationError`: comparing with `get(path)` and then writing would leave the gap this
   * method closes. A store that can do both in one step (`PgCollectionStore`) overrides it.
   *
   * @param path The collection path
   * @param visibility The collection's new visibility
   * @param expected The collection's `queryableBy` as the caller read it; empty for a public collection
   * @return The updated collection; a [[VisibilityConflict]], with nothing changed, if the list is another one; or the
   *         error the unconditional update gives
   */
  @annotation.nowarn("msg=unused explicit parameter")
  def updateVisibility(
    path: CollectionPath,
    visibility: Visibility,
    expected: Set[PrincipalId]
  ): Result[Collection] =
    Left(
      ConfigurationError(
        s"${getClass.getSimpleName} does not support a conditional update: override " +
          "updateVisibility(path, visibility, expected)"
      )
    )

  /**
   * Update collection metadata.
   *
   * @param path The collection path
   * @param metadata The new metadata (replaces existing)
   * @return The updated collection, or error
   */
  def updateMetadata(
    path: CollectionPath,
    metadata: Map[String, String]
  ): Result[Collection]

  /**
   * Delete a collection.
   *
   * The collection must be empty (no documents or sub-collections).
   *
   * @param path The collection path
   * @return Success or error
   */
  def delete(path: CollectionPath): Result[Unit]

  /**
   * Who may query a collection, considering every collection above it.
   *
   * The default reads the collection and each ancestor with [[get]]; a store that can read them in one query should
   * override it.
   *
   * @param path The collection path
   * @return The collection's effective access, or an error if it or an ancestor does not exist
   */
  def effectiveAccess(path: CollectionPath): Result[EffectiveAccess] = {
    val chain = Iterator.iterate(Option(path))(_.flatMap(_.parent)).takeWhile(_.isDefined).flatten.toList.reverse
    chain
      .foldLeft[Result[List[Collection]]](Right(Nil)) { (acc, p) =>
        acc.flatMap(found =>
          get(p).flatMap(
            _.toRight(ValidationError("collection", s"Collection not found: ${p.value}"))
              .map(found :+ _)
          )
        )
      }
      .map(EffectiveAccess.of)
  }

  /**
   * Get effective permissions for a collection considering inheritance.
   *
   * An empty set means public. A collection whose levels no single principal satisfies (`company` queryable by
   * `employees`, `company/executive` by `managers`) has no answer of this shape, and returns an error rather than
   * an empty set.
   *
   * @param path The collection path
   * @return The principals any one of which may query the collection, or empty for public
   */
  @deprecated("an empty set reads as public; use effectiveAccess", since = "1.1.0")
  def getEffectivePermissions(path: CollectionPath): Result[Set[PrincipalId]]

  /**
   * Check if a user can query a collection.
   *
   * Applies the rule [[findAccessible]] does, the collection and every ancestor ([[EffectiveAccess]]): a public
   * child of a restricted parent is not public.
   *
   * @param path The collection path
   * @param auth The user's authorization context
   * @return True if the user can query this collection, or an error if it does not exist
   */
  def canQuery(path: CollectionPath, auth: UserAuthorization): Result[Boolean]

  /**
   * List direct children of a collection.
   *
   * @param parentPath The parent collection path
   * @return Direct child collections
   */
  def listChildren(parentPath: CollectionPath): Result[Seq[Collection]]

  /**
   * Count documents in a collection.
   *
   * @param path The collection path
   * @return Number of documents (not chunks)
   */
  def countDocuments(path: CollectionPath): Result[Long]

  /**
   * Count chunks in a collection.
   *
   * @param path The collection path
   * @return Number of chunks
   */
  def countChunks(path: CollectionPath): Result[Long]

  /**
   * Get collection statistics.
   *
   * @param path The collection path
   * @return Collection statistics
   */
  def stats(path: CollectionPath): Result[CollectionStats]

  // ── Reads for one user (#3350) ──────────────────────────────────────────

  /**
   * The collection, if `auth` may query it ([[canQuery]]): `None` for one that is missing or that `auth` may not see,
   * so the answer does not tell them apart. For a non-admin `queryableBy` is cut as [[findAccessible]] cuts it.
   */
  def get(path: CollectionPath, auth: UserAuthorization): Result[Option[Collection]] =
    get(path).flatMap {
      case None => Right(None)
      case Some(collection) =>
        canQuery(path, auth).map(allowed => Option.when(allowed)(collection.seenBy(auth)))
    }

  /** The collections matching `pattern` that `auth` may query: [[findAccessible]]. */
  def list(pattern: CollectionPattern, auth: UserAuthorization): Result[Seq[Collection]] =
    findAccessible(auth, pattern)

  /**
   * The documents of the collection that `auth` may read: in a collection it may query, those whose `readableBy`
   * admits it. A collection that is missing or that `auth` may not query is the same `ValidationError`.
   *
   * The default answers an admin with [[countDocuments]] and refuses anyone else, since it cannot see each document's
   * `readableBy`: a store that can (`PgCollectionStore`) overrides it.
   */
  def countDocuments(path: CollectionPath, auth: UserAuthorization): Result[Long] =
    visible(path, auth).flatMap(_ => if (auth.isAdmin) countDocuments(path) else Left(cannotCountFor("countDocuments")))

  /** The chunks of the documents [[countDocuments(path, auth)]] counts; the same default. */
  def countChunks(path: CollectionPath, auth: UserAuthorization): Result[Long] =
    visible(path, auth).flatMap(_ => if (auth.isAdmin) countChunks(path) else Left(cannotCountFor("countChunks")))

  /**
   * [[stats]] as `auth` may see them: the documents and chunks it may read ([[countDocuments(path, auth)]]) and the
   * direct sub-collections it may query.
   */
  def stats(path: CollectionPath, auth: UserAuthorization): Result[CollectionStats] =
    for {
      documents <- countDocuments(path, auth)
      chunks    <- countChunks(path, auth)
      children  <- findAccessible(auth, CollectionPattern.ImmediateChildren(path))
    } yield CollectionStats(documents, chunks, children.size)

  /** `Right` when `auth` may query the collection; the same error for a missing one and a hidden one. */
  protected def visible(path: CollectionPath, auth: UserAuthorization): Result[Unit] =
    get(path, auth).flatMap(
      _.toRight(ValidationError("collection", s"Collection not found: ${path.value}")).map(_ => ())
    )

  private def cannotCountFor(method: String): ConfigurationError =
    ConfigurationError(
      s"${getClass.getSimpleName} cannot count what one non-admin user may read: override $method(path, auth)"
    )

  /**
   * Check if a collection exists.
   *
   * @param path The collection path
   * @return True if exists
   */
  def exists(path: CollectionPath): Result[Boolean] =
    get(path).map(_.isDefined)

  /**
   * Ensure a collection exists, creating it if necessary.
   *
   * Creates parent collections as needed (as public, non-leaf).
   *
   * @param config The collection configuration
   * @return The existing or newly created collection
   */
  def ensureExists(config: CollectionConfig): Result[Collection]
}

/**
 * A conditional `CollectionStore.updateVisibility` changed nothing, because the collection's `queryableBy` is no longer
 * the one the caller expected (#4254). An HTTP API can answer it with 409.
 *
 * It is not retryable: read the collection again and decide on the change anew. It does not say who may query the
 * collection, so it can be logged or shown.
 *
 * @param path The collection that was not updated
 */
final case class VisibilityConflict(path: CollectionPath) extends LLMError {
  override val message: String =
    s"The visibility of collection ${path.value} changed since it was read; read it again before updating it"
}
