package org.llm4s.rag.permissions

/**
 * A collection in the search index hierarchy.
 *
 * Collections organize documents and define access permissions.
 * They form a tree structure where:
 * - Parent collections can have their own queryable_by permissions
 * - Sub-collections inherit every restriction above them and can add further ones ([[EffectiveAccess]])
 * - Documents can only be added to leaf collections
 *
 * @param id Database primary key
 * @param path The unique collection path (e.g., "confluence/EN")
 * @param parentPath The parent collection path, if not a root collection
 * @param queryableBy Set of principal IDs that can query this collection (empty = public); [[visibility]] reads it
 *                    without that ambiguity. On a collection [[CollectionStore.findAccessible]] or a `*(…, auth)` read
 *                    returned to a non-admin, only the caller's own principals that grant access (#3350).
 * @param isLeaf True if this is a leaf collection (can contain documents)
 * @param metadata Optional key-value metadata for the collection
 */
final case class Collection(
  id: Int,
  path: CollectionPath,
  parentPath: Option[CollectionPath],
  queryableBy: Set[PrincipalId],
  isLeaf: Boolean,
  metadata: Map[String, String] = Map.empty
) {

  /** True if this collection is public (queryable by anyone) */
  def isPublic: Boolean = queryableBy.isEmpty

  /** Who may query this collection at its own level: public, restricted, or no one but an admin (#3350). */
  def visibility: Visibility = Visibility.ofStored(queryableBy)

  /** This collection as a non-admin `auth` may see it: `queryableBy` cut to the principals of `auth` it names. */
  private[permissions] def seenBy(auth: UserAuthorization): Collection =
    if (auth.isAdmin) this else copy(queryableBy = queryableBy.intersect(auth.principalIds))

  /** True if this is a root collection (no parent) */
  def isRoot: Boolean = parentPath.isEmpty

  /** The collection name (final path segment) */
  def name: String = path.name

  /** The depth of this collection in the hierarchy (1 for root) */
  def depth: Int = path.depth

  /**
   * Check if a user with the given authorization passes this collection's own `queryableBy`.
   *
   * A user passes if:
   * - The collection is public (empty queryableBy), OR
   * - The user is an admin, OR
   * - The user's principal IDs overlap with the collection's queryableBy set
   *
   * It does not see the collection's ancestors, so a public child of a restricted parent passes everyone.
   */
  @deprecated(
    "checks only this collection, not its ancestors; use CollectionStore.canQuery or CollectionStore.effectiveAccess",
    since = "1.1.0"
  )
  def canQuery(auth: UserAuthorization): Boolean =
    isPublic || auth.isAdmin || auth.principalIds.exists(queryableBy.contains)
}

/**
 * Configuration for creating a new collection.
 *
 * @param path The collection path to create
 * @param queryableBy Set of principal IDs that can query this collection (empty = public)
 * @param isLeaf True if this is a leaf collection (can contain documents)
 * @param metadata Optional key-value metadata for the collection
 */
final case class CollectionConfig(
  path: CollectionPath,
  queryableBy: Set[PrincipalId] = Set.empty,
  isLeaf: Boolean = true,
  metadata: Map[String, String] = Map.empty
) {

  /** True if this collection is public (queryable by anyone) */
  def isPublic: Boolean = queryableBy.isEmpty

  /** Who may query the collection at its own level (#3350). */
  def visibility: Visibility = Visibility.ofStored(queryableBy)

  /** The collection with `visibility`, replacing its `queryableBy` (#3350). */
  def withVisibility(visibility: Visibility): CollectionConfig = copy(queryableBy = visibility.principals)

  /** The parent path, derived from the collection path */
  def parentPath: Option[CollectionPath] = path.parent

  /** Add a principal to the queryableBy set */
  def withQueryableBy(principalId: PrincipalId): CollectionConfig =
    copy(queryableBy = queryableBy - PrincipalId.NobodyMarker + principalId)

  /** Add multiple principals to the queryableBy set */
  def withQueryableBy(principalIds: Set[PrincipalId]): CollectionConfig =
    if (principalIds.isEmpty) this else copy(queryableBy = queryableBy - PrincipalId.NobodyMarker ++ principalIds)

  /** Mark this collection as a leaf (can contain documents) */
  def asLeaf: CollectionConfig = copy(isLeaf = true)

  /** Mark this collection as non-leaf (can only contain sub-collections) */
  def asParent: CollectionConfig = copy(isLeaf = false)

  /** Add metadata to this collection */
  def withMetadata(key: String, value: String): CollectionConfig =
    copy(metadata = metadata + (key -> value))

  /** Add multiple metadata entries */
  def withMetadata(entries: Map[String, String]): CollectionConfig =
    copy(metadata = metadata ++ entries)
}

object CollectionConfig {

  /**
   * A leaf collection (it holds documents) with `visibility`: [[Visibility.Public]], [[Visibility.Nobody]] or a
   * [[Visibility.restricted]] set, which is never empty (#3350).
   */
  def leaf(path: CollectionPath, visibility: Visibility): CollectionConfig =
    CollectionConfig(path, isLeaf = true).withVisibility(visibility)

  /** A parent collection (it holds sub-collections, no documents) with `visibility`, as [[leaf]]. */
  def parent(path: CollectionPath, visibility: Visibility): CollectionConfig =
    CollectionConfig(path, isLeaf = false).withVisibility(visibility)

  /**
   * Create a public leaf collection configuration.
   *
   * @param path The collection path
   * @return A configuration for a public, leaf collection
   */
  def publicLeaf(path: CollectionPath): CollectionConfig =
    CollectionConfig(path, isLeaf = true)

  /**
   * Create a restricted leaf collection configuration.
   *
   * @param path The collection path
   * @param queryableBy The set of principals that can query this collection; not empty. An empty set means public,
   *                    so a set built from a lookup that found no principal (an unknown group, a typo) would have
   *                    made a confidential collection public: it is refused (#3014). Use [[publicLeaf]] for a
   *                    public one.
   * @return A configuration for a restricted, leaf collection
   * @throws IllegalArgumentException when `queryableBy` is empty
   */
  def restrictedLeaf(path: CollectionPath, queryableBy: Set[PrincipalId]): CollectionConfig = {
    require(queryableBy.nonEmpty, s"restrictedLeaf(${path.value}) needs at least one principal; use publicLeaf")
    CollectionConfig(path, queryableBy = queryableBy, isLeaf = true)
  }

  /**
   * Create a public parent collection configuration (cannot contain documents).
   *
   * @param path The collection path
   * @return A configuration for a public, parent collection
   */
  def publicParent(path: CollectionPath): CollectionConfig =
    CollectionConfig(path, isLeaf = false)

  /**
   * Create a restricted parent collection configuration.
   *
   * @param path The collection path
   * @param queryableBy The set of principals that can query this collection; not empty, as for [[restrictedLeaf]]
   * @return A configuration for a restricted, parent collection
   * @throws IllegalArgumentException when `queryableBy` is empty
   */
  def restrictedParent(path: CollectionPath, queryableBy: Set[PrincipalId]): CollectionConfig = {
    require(queryableBy.nonEmpty, s"restrictedParent(${path.value}) needs at least one principal; use publicParent")
    CollectionConfig(path, queryableBy = queryableBy, isLeaf = false)
  }
}
