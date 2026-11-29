package org.llm4s.agent.graph.postgres

import org.llm4s.agent.encryption.{ EncryptingLongTermStore, EncryptionKey, KeyId, StaticKeySource }
import org.llm4s.agent.graph.{ FencingToken, RunContext, ThreadId }
import org.llm4s.agent.harness.{ LongTermStore, Namespace, StoreChange, StoreLimits }
import org.llm4s.agent.testkit.LongTermStoreContract
import org.llm4s.it.tags.Docker
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec

/**
 * `EncryptingLongTermStore` over `PostgresCheckpointer.longTermStore` passes the contract every long-term store must
 * pass (#2449, #2453), against a real server: its bounds are counted, and its outcomes recorded, inside the
 * database's transaction, under the namespace's lock. A case's store has a schema of its own; its `sibling` is
 * another wrapper, with the same keys, over another `PostgresCheckpointer` on that schema, as a second machine has.
 *
 * Tier 2 (`@Docker`): see [[PgCheckpointerDb]] for the connection.
 */
@Docker
class EncryptedPostgresLongTermStoreContractSpec extends AnyFlatSpec with BeforeAndAfterAll with LongTermStoreContract {

  import EncryptedPostgresLongTermStoreContractSpec.{ keys, stores }

  private def under(store: LongTermStore): LongTermStore = store match {
    case encrypting: EncryptingLongTermStore => encrypting.inner
    case other                               => fail(s"not an encrypting store: $other")
  }

  // the store under it has the room the sealed items of `limits` need, so the wrapper offers exactly `limits`
  protected def newStore(limits: StoreLimits): LongTermStore =
    EncryptingLongTermStore(stores.fresh(EncryptingLongTermStore.storageLimits(limits)), keys)
  protected def appliedKeys(store: LongTermStore): Int = stores.appliedKeys(under(store))
  override protected def sibling(store: LongTermStore): LongTermStore =
    EncryptingLongTermStore(stores.sibling(under(store)), keys)

  "A rewrap over PostgreSQL" should "keep one fence row for every rewrap, however many items it rewrites (#3325)" in {
    PgCheckpointerDb.require()
    val raw = stores.fresh(EncryptingLongTermStore.storageLimits(StoreLimits.default))
    val ns  = Namespace(None, Vector("notes"))
    val k1  = EncryptionKey.generate(KeyId("k1"))
    val old = EncryptingLongTermStore(raw, StaticKeySource(k1))
    val written = (1 to 40).map { i =>
      val effect = RunContext.outsideRuntime(ThreadId("rewrap-writer")).effectKey("spec", s"item-$i")
      old.modify[Unit](ns, s"item-$i", effect, FencingToken(0))(_ => Right(StoreChange.Put(ujson.Str("secret"), ())))
    }
    written.forall(_.isRight) shouldBe true
    def fences(): Int =
      PgCheckpointerDb.scalar(s"""SELECT COUNT(*) FROM "${stores.schemaOf(raw)}".checkpoint_store_fences""")(
        _.getInt(1)
      )
    val before  = fences()
    val rotated = EncryptingLongTermStore(raw, StaticKeySource(EncryptionKey.generate(KeyId("k2"))).withRetiredKey(k1))
    rotated.rewrap(ns, maxItems = 15) shouldBe Right(25)
    rotated.rewrap(ns, maxItems = 100) shouldBe Right(0)
    fences() should be <= before + 1
  }

  override def afterAll(): Unit = {
    stores.close()
    super.afterAll()
  }
}

/** The suite's stores and keys, kept out of the class: the contract's cases are registered while it is constructed. */
private object EncryptedPostgresLongTermStoreContractSpec {
  val stores: PgLongTermStores = new PgLongTermStores
  val keys: StaticKeySource    = StaticKeySource(EncryptionKey.generate(KeyId("contract")))
}
