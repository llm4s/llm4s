package org.llm4s.rag.permissions

import org.llm4s.error.{ ConfigurationError, ValidationError }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * [[Visibility]] (#3350): public, restricted to a non-empty set, or nobody, said without an empty set that reads as
 * public; and the [[CollectionStore]] reads for one user, which answer a hidden collection as they answer a missing
 * one and hand a non-admin only its own principals.
 */
class VisibilitySpec extends AnyFlatSpec with Matchers {

  private val hr              = PrincipalId.group(1)
  private val finance         = PrincipalId.group(2)
  private val alice           = PrincipalId.user(1)
  private def path(p: String) = CollectionPath.unsafe(p)

  private def coll(id: Int, p: String, v: Visibility): Collection =
    Collection(id, path(p), path(p).parent, v.principals, isLeaf = true)

  private val store = new MapStore(
    Seq(
      coll(1, "public", Visibility.Public),
      coll(2, "hr", Visibility.restrictedTo(hr, finance)),
      coll(3, "vault", Visibility.Nobody)
    )
  )
  private val hrUser = UserAuthorization.forUser(alice, Set(hr))

  "Visibility.restricted" should "refuse an empty set, which would read as public" in {
    Visibility.restricted(Set.empty).left.map(_.getClass) shouldBe Left(classOf[ValidationError])
    Visibility.restricted(Set(hr)).map(_.principals) shouldBe Right(Set(hr))
    Visibility.restrictedTo(hr, finance).principals shouldBe Set(hr, finance)
  }

  "A stored set" should "read back as the visibility it was written from" in {
    Seq(Visibility.Public, Visibility.Nobody, Visibility.restrictedTo(hr)).foreach { v =>
      Visibility.ofStored(v.principals) shouldBe v
    }
  }

  "CollectionConfig" should "say nobody without making the collection public" in {
    val config = CollectionConfig.leaf(path("vault"), Visibility.Nobody)
    config.visibility shouldBe Visibility.Nobody
    config.isPublic shouldBe false
    config.isLeaf shouldBe true
    CollectionConfig.parent(path("org"), Visibility.Public).isPublic shouldBe true
    // granting a principal to a closed collection opens it to that principal only
    config.withQueryableBy(hr).visibility shouldBe Visibility.restrictedTo(hr)
    config.withQueryableBy(Set.empty[PrincipalId]).visibility shouldBe Visibility.Nobody
  }

  "EffectiveAccess" should "admit only an admin below a collection no one may query" in {
    val access = EffectiveAccess.of(Seq(coll(1, "vault", Visibility.Nobody), coll(2, "vault/x", Visibility.Public)))
    access shouldBe EffectiveAccess.Nobody
    access.permits(UserAuthorization.forUser(alice, Set(hr))) shouldBe false
    access.permits(UserAuthorization.Admin) shouldBe true
  }

  "An authorization holding the reserved id 0" should "be refused by apply, and open nothing when built with new" in {
    an[IllegalArgumentException] should be thrownBy UserAuthorization(Set(PrincipalId.NobodyMarker))
    an[IllegalArgumentException] should be thrownBy hrUser.withPrincipal(PrincipalId.NobodyMarker)
    val forged = new UserAuthorization(Set(PrincipalId.NobodyMarker, hr))
    forged.asSeq shouldBe Seq(hr.value)
    forged.includes(PrincipalId.NobodyMarker) shouldBe false
    EffectiveAccess.of(Seq(coll(9, "x", Visibility.Nobody))).permits(forged) shouldBe false
    store.get(path("vault"), forged) shouldBe Right(None)
  }

  "CollectionStore.get(path, auth)" should "answer a hidden collection as a missing one, and show only the caller's principals" in {
    store.get(path("vault"), hrUser) shouldBe Right(None)
    store.get(path("missing"), hrUser) shouldBe Right(None)
    store.get(path("hr"), hrUser).map(_.map(_.queryableBy)) shouldBe Right(Some(Set(hr)))
    store.get(path("hr"), UserAuthorization.Admin).map(_.map(_.queryableBy)) shouldBe Right(Some(Set(hr, finance)))
    store.get(path("vault"), UserAuthorization.Admin).map(_.map(_.visibility)) shouldBe Right(Some(Visibility.Nobody))
  }

  "CollectionStore.countDocuments(path, auth)" should "refuse a hidden collection as a missing one" in {
    val hidden  = store.countDocuments(path("vault"), hrUser)
    val missing = store.countDocuments(path("missing"), hrUser)
    hidden.left.map(_.message.replace("vault", "missing")) shouldBe missing.left.map(_.message)
    hidden.left.map(_.getClass) shouldBe Left(classOf[ValidationError])
  }

  it should "count for an admin, and refuse a non-admin by default rather than count what it may not read" in {
    store.countDocuments(path("hr"), UserAuthorization.Admin) shouldBe Right(7L)
    store.countDocuments(path("hr"), hrUser).left.map(_.getClass) shouldBe Left(classOf[ConfigurationError])
    store.stats(path("hr"), UserAuthorization.Admin) shouldBe Right(CollectionStats(7L, 21L, 0))
  }

  "CollectionStore.updateVisibility" should "store the visibility's set" in {
    store.updateVisibility(path("hr"), Visibility.Nobody).map(_.visibility) shouldBe Right(Visibility.Nobody)
  }

  it should "refuse an expected set by default, whether or not it matches, rather than compare and then write" in {
    Seq(Set(hr, finance), Set(hr)).foreach { expected =>
      val refused = store.updateVisibility(path("hr"), Visibility.Nobody, expected)
      refused.left.map(_.getClass) shouldBe Left(classOf[ConfigurationError])
      refused.fold(_.message, _ => "updated") should include("MapStore does not support a conditional update")
    }
  }

  "VisibilityConflict" should "name the collection and not be retried as it is" in {
    val conflict = VisibilityConflict(path("hr"))
    conflict.message should include("collection hr ")
    conflict.isRetryable shouldBe false
  }

  /** An in-memory store over `collections`, answering access with [[EffectiveAccess]]; every collection holds 7. */
  final private class MapStore(collections: Seq[Collection]) extends CollectionStore {
    private val byPath                                        = collections.map(c => c.path -> c).toMap
    def get(path: CollectionPath): Result[Option[Collection]] = Right(byPath.get(path))
    def create(config: CollectionConfig): Result[Collection]  = ???
    def getById(id: Int): Result[Option[Collection]]          = ???
    def list(pattern: CollectionPattern): Result[Seq[Collection]] =
      Right(collections.filter(c => pattern.matches(c.path)))
    def findAccessible(a: UserAuthorization, p: CollectionPattern): Result[Seq[Collection]] =
      list(p).map(_.filter(c => effectiveAccess(c.path).exists(_.permits(a))).map(_.seenBy(a)))
    @deprecated("test", since = "1.1.0")
    def updatePermissions(p: CollectionPath, q: Set[PrincipalId]): Result[Collection] =
      get(p).map(_.get.copy(queryableBy = q))
    def updateMetadata(p: CollectionPath, m: Map[String, String]): Result[Collection] = ???
    def delete(path: CollectionPath): Result[Unit]                                    = ???
    @deprecated("test", since = "1.1.0")
    def getEffectivePermissions(path: CollectionPath): Result[Set[PrincipalId]] = ???
    def canQuery(path: CollectionPath, auth: UserAuthorization): Result[Boolean] =
      effectiveAccess(path).map(_.permits(auth))
    def listChildren(parentPath: CollectionPath): Result[Seq[Collection]] = Right(Seq.empty)
    def countDocuments(path: CollectionPath): Result[Long]                = Right(7L)
    def countChunks(path: CollectionPath): Result[Long]                   = Right(21L)
    def stats(path: CollectionPath): Result[CollectionStats]              = ???
    def ensureExists(config: CollectionConfig): Result[Collection]        = ???
  }
}
