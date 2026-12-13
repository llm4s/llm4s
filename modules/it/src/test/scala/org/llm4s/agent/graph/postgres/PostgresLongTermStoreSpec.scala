package org.llm4s.agent.graph.postgres

import org.llm4s.agent.graph.*
import org.llm4s.agent.harness.{ BackendRefused, FileContext, LongTermStore, Namespace, StoreChange }
import org.llm4s.agent.testkit.LongTermStoreContract
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.it.tags.Docker
import org.llm4s.types.Result
import org.scalatest.{ BeforeAndAfterAll, EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/**
 * What `PostgresCheckpointer.longTermStore` adds to the contract every long-term store passes
 * (`PostgresLongTermStoreContractSpec`), against a real server (#2453): the database's clock, storage that outlives
 * the instance, what PostgreSQL text cannot hold, the upgrade of a version-5 schema, the rows an operator reads, the
 * call bound, and what `deleteThread` and a sweep do to a thread's applied keys and fence.
 *
 * Tier 2 (`@Docker`): see [[PgCheckpointerDb]] for the connection.
 */
@Docker
class PostgresLongTermStoreSpec
    extends AnyFlatSpec
    with Matchers
    with EitherValues
    with OptionValues
    with BeforeAndAfterAll {

  private val stores = new PgLongTermStores
  private val ns     = Namespace(None, Vector("notes"))

  private def thread(): ThreadId = ThreadId(s"store-spec-${UUID.randomUUID()}")

  private def keyOf(threadId: ThreadId): EffectKey =
    RunContext.outsideRuntime(threadId).effectKey("spec", UUID.randomUUID().toString)

  private def put(
    store: LongTermStore,
    key: String,
    value: String,
    in: Namespace = ns,
    effect: EffectKey = keyOf(thread()),
    token: Long = 0
  ): Result[Unit] =
    store.modify[Unit](in, key, effect, FencingToken(token))(_ => Right(StoreChange.Put(ujson.Str(value), ())))

  private def count(schema: String, table: String): Int =
    PgCheckpointerDb.scalar(s"""SELECT COUNT(*) FROM "$schema".$table""")(_.getInt(1))

  private val waitBound = 60.seconds

  private def fork[A](call: => A): (Thread, LinkedBlockingQueue[A]) = {
    val results = new LinkedBlockingQueue[A]()
    val thread  = Thread.ofVirtual().start(() => results.put(call))
    thread -> results
  }

  private def await[A](running: (Thread, LinkedBlockingQueue[A])): A = {
    running._1.join(waitBound.toMillis)
    running._1.isAlive shouldBe false
    running._2.size shouldBe 1
    running._2.take()
  }

  /** Executes `sql` on `connection`, whose session and transaction state the statement may change. */
  private def execute(connection: java.sql.Connection, sql: String): Unit =
    Using.resource(connection.createStatement())(_.execute(sql): Unit)

  /** A vector write's deadlock is only logged: it must not hide behind the search's deliberately successful answer. */
  private def withoutDeadlockLogging[A](schema: String)(body: => A): A = {
    val logger = org.slf4j.LoggerFactory
      .getLogger(classOf[PostgresLongTermStore])
      .asInstanceOf[ch.qos.logback.classic.Logger]
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]()
    appender.start()
    logger.addAppender(appender)
    val result = Using.resource(new AutoCloseable {
      def close(): Unit = {
        logger.detachAppender(appender)
        appender.stop()
      }
    })(_ => body)
    val deadlocks = appender.list.asScala.toVector.map(_.getFormattedMessage).filter { message =>
      message.contains(schema) && message.toLowerCase(java.util.Locale.ROOT).contains("deadlock")
    }
    deadlocks shouldBe empty
    result
  }

  /**
   * Waits until a statement that starts `verb "schema".table` is blocked by a PostgreSQL lock. Matching the statement's
   * start, not any mention of the table, keeps the write-back (whose `WHERE EXISTS` names the items table) from
   * standing in for the delete it waits behind.
   */
  private def awaitBlocked(schema: String, verb: String, table: String): Unit = {
    val sql =
      s"""SELECT COUNT(*) FROM pg_stat_activity
         |WHERE datname = current_database() AND pid <> pg_backend_pid() AND wait_event_type = 'Lock'
         |AND query LIKE '$verb "$schema".$table %'""".stripMargin
    val deadline = System.nanoTime() + waitBound.toNanos
    var blocked  = false
    while !blocked && System.nanoTime() < deadline do
      blocked = PgCheckpointerDb.scalar(sql)(_.getInt(1)) > 0
      if !blocked then Thread.sleep(10)
    blocked shouldBe true
  }

  /**
   * Makes the database reproduce a reported lock cycle rather than hoping two calls happen to overlap. After the
   * first vector statement, its trigger waits on an advisory lock the test holds: that statement's item or vector
   * locks are then held. A delete's statement trigger explicitly locks item rows from `b` to `a`, so the test can
   * release write-back only when the delete holds `b` and waits for `a` (or holds both items and waits for vector
   * `a`). The sequence gates only the first vector statement, leaving every later transaction independent.
   */
  private def installLockSequencing(schema: String): Unit = {
    PgCheckpointerDb.execute(s"""CREATE SEQUENCE "$schema".it_vector_statements""")
    PgCheckpointerDb.execute(
      s"""CREATE FUNCTION "$schema".it_writeback_gate() RETURNS trigger LANGUAGE plpgsql AS
         |$$$$ BEGIN
         |  IF nextval('"$schema".it_vector_statements') = 1 THEN
         |    PERFORM pg_advisory_xact_lock(hashtextextended('$schema', 0));
         |  END IF;
         |  RETURN NULL;
         |END $$$$""".stripMargin
    )
    PgCheckpointerDb.execute(
      s"""CREATE TRIGGER it_writeback_gate AFTER INSERT ON "$schema".checkpoint_store_vectors
         |FOR EACH STATEMENT EXECUTE FUNCTION "$schema".it_writeback_gate()""".stripMargin
    )
    PgCheckpointerDb.execute(
      s"""CREATE FUNCTION "$schema".it_delete_in_reverse_key_order() RETURNS trigger LANGUAGE plpgsql AS
         |$$$$ DECLARE item RECORD;
         |BEGIN
         |  FOR item IN SELECT item_key FROM "$schema".checkpoint_store_items ORDER BY item_key DESC LOOP
         |    PERFORM 1 FROM "$schema".checkpoint_store_items WHERE item_key = item.item_key FOR UPDATE;
         |  END LOOP;
         |  RETURN NULL;
         |END $$$$""".stripMargin
    )
    PgCheckpointerDb.execute(
      s"""CREATE TRIGGER it_delete_in_reverse_key_order BEFORE DELETE ON "$schema".checkpoint_store_items
         |FOR EACH STATEMENT EXECUTE FUNCTION "$schema".it_delete_in_reverse_key_order()""".stripMargin
    )
  }

  /** Runs either both-new-vector interleaving A, or stale-`a`-plus-new-`b` interleaving B, against `delete`. */
  private def exerciseDeleteCycle(
    delete: (LongTermStore, Namespace) => Result[Int],
    staleExisting: Boolean
  ): Unit = {
    val embedder = new LongTermStoreContract.WordEmbedder(Vector("cat", "dog"))
    val store    = stores.fresh(index = Some(embedder.index()))
    val schema   = stores.schemaOf(store)
    put(store, "a", "cat").value
    put(store, "b", "cat").value
    if staleExisting then
      store.semanticSearch(ns, "cat", 10).value.items should have size 2
      put(store, "a", "dog").value
      PgCheckpointerDb.execute(s"""DELETE FROM "$schema".checkpoint_store_vectors WHERE item_key = 'b'""")
    installLockSequencing(schema)

    withoutDeadlockLogging(schema) {
      Using.resource(PgCheckpointerDb.connect()) { control =>
        execute(control, s"SELECT pg_advisory_lock(hashtextextended('$schema', 0))")
        val searching = fork(store.semanticSearch(ns, "cat", 10))
        awaitBlocked(schema, "INSERT INTO", "checkpoint_store_vectors")
        val deleting = fork(delete(store, ns))
        awaitBlocked(schema, "DELETE FROM", "checkpoint_store_items")
        execute(control, s"SELECT pg_advisory_unlock(hashtextextended('$schema', 0))")
        await(searching).value.items.map(_.entry.key).toSet shouldBe Set("a", "b")
        await(deleting).value shouldBe 2
      }
    }
    store.list(ns, "", 10).value.items shouldBe empty
    count(schema, "checkpoint_store_vectors") shouldBe 0
  }

  "PostgresCheckpointer.longTermStore" should "stamp an item with the database's clock, never the host's" in {
    val schema = stores.freshSchema()
    val clocks = new PgCheckpointerDb.Clocks(schema)
    val at     = Instant.parse("2001-02-03T04:05:06.123456Z")
    val store  = stores.checkpointer(schema, clocks.sql(clocks.create(at))).longTermStore()
    put(store, "k", "v").value
    store.get(ns, "k").value.value.updated shouldBe at
    store.list(ns, "", 10).value.items.map(_.item.updated) shouldBe Vector(at)
  }

  it should "keep items, applied keys and fences for an instance opened after the first closed" in {
    val schema = stores.freshSchema()
    val first  = stores.checkpointer(schema)
    val t      = thread()
    val effect = keyOf(t)
    put(first.longTermStore(), "k", "kept", effect = effect, token = 5).value
    first.close()
    first.longTermStore().get(ns, "k").left.value shouldBe a[GraphError.StoreClosed]

    val second = stores.checkpointer(schema).longTermStore()
    second.get(ns, "k").value.map(_.value.str) shouldBe Some("kept")
    // the applied key answers a replay, and the fence refuses a claim older than the newest the store saw
    second
      .modify[Unit](ns, "k", effect, FencingToken(5))(_ => Right(StoreChange.Put(ujson.Str("again"), ())))
      .value
    second.get(ns, "k").value.map(_.value.str) shouldBe Some("kept")
    put(second, "k", "stale", effect = keyOf(t), token = 4).left.value.message should include("stale claim")
  }

  it should "refuse a key or a tenant PostgreSQL text cannot hold, and read one as absent" in {
    val store = stores.fresh()
    val nul   = put(store, "a\u0000b", "v").left.value
    nul shouldBe a[BackendRefused]
    nul.message should include("NUL")
    store.get(ns, "a\u0000b").value shouldBe None
    store.list(ns, "a\u0000", 10).value.items shouldBe empty
    store.get(ns, "bad\ud800").value shouldBe None
    Vector("ten\u0000ant", "ten\ud800ant").foreach { name =>
      val tenant  = Namespace(Some(TenantId(name)), Vector("notes"))
      val refused = put(store, "k", "v", in = tenant).left.value
      refused shouldBe a[BackendRefused]
      refused.message should include("tenant")
      store.get(tenant, "k").value shouldBe None
      store.list(tenant, "", 10).value.items shouldBe empty
      store.search(tenant, "k", 10).value.items shouldBe empty
    }
    // a path segment, a value and a search query may hold both
    val path = Namespace(None, Vector("no\u0000tes", "sur\ud800rogate"))
    put(store, "k", "va\u0000l\ud800ue", in = path).value
    store.get(path, "k").value.map(_.value.str) shouldBe Some("va\u0000l\ud800ue")
    store.search(path, "a\u0000l", 10).value.items.map(_.key) shouldBe Vector("k")
    store.get(Namespace(None, Vector("no\u0000tes", "sur\ud801rogate")), "k").value shouldBe None
    count(stores.schemaOf(store), "checkpoint_store_items") shouldBe 1
  }

  it should "order keys by their UTF-8 bytes, whatever the database's collation" in {
    val store = stores.fresh()
    val keys  = Vector("B", "a", "Z", "é", "_", "a b", "a-b", "aB", "ab", "😀", "￮")
    keys.foreach(k => put(store, k, k).value)
    val byBytes = keys.sortBy(k => k.getBytes("UTF-8").map(b => f"${b & 0xff}%02x").mkString)
    store.list(ns, "", 100).value.items.map(_.key) shouldBe byBytes
    store.search(ns, "", 100).value.items.map(_.key) shouldBe byBytes
  }

  it should "page a search through a namespace larger than one page" in {
    val store = stores.fresh()
    val n     = PostgresLongTermStore.SearchPage * 2 + 7
    (1 to n).foreach(i => put(store, f"k$i%04d", if (i % 100 == 0) "needle" else "hay").value)
    store.search(ns, "NEEDLE", 100).value.items.map(_.key) shouldBe Vector("k0100", "k0200", "k0300", "k0400", "k0500")
    val cut = store.search(ns, "hay", 300).value
    cut.items should have size 300
    cut.truncated shouldBe true
    store.search(ns, "k", n).value.truncated shouldBe false
  }

  it should "write rows an operator can read and delete by tenant" in {
    val store  = stores.fresh()
    val schema = stores.schemaOf(store)
    val acme   = Namespace(Some(TenantId("acme")), Vector("memories", "café"))
    put(store, "/a.md", "héllo", in = acme).value
    put(store, "/b.md", "other", in = Namespace(Some(TenantId("other")), Vector("memories"))).value
    put(store, "/c.md", "none").value
    val row = PgCheckpointerDb.withConnection { c =>
      Using.resource(c.createStatement()) { st =>
        Using.resource(
          st.executeQuery(
            s"""SELECT tenant_key, namespace::jsonb ->> 2, value_json::jsonb #>> '{}', item_bytes
               |FROM "$schema".checkpoint_store_items WHERE item_key = '/a.md'""".stripMargin
          )
        ) { rows =>
          rows.next()
          (rows.getString(1), rows.getString(2), rows.getString(3), rows.getLong(4))
        }
      }
    }
    // the key's 5 bytes, and the value's 2 quotes and 6 bytes of text: the size StoreLimits counts
    row shouldBe ("=acme", "café", "héllo", 13L)
    PgCheckpointerDb.execute(s"""DELETE FROM "$schema".checkpoint_store_items WHERE tenant_key = '=acme'""")
    store.get(acme, "/a.md").value shouldBe None
    store.get(ns, "/c.md").value.map(_.value.str) shouldBe Some("none")
    count(schema, "checkpoint_store_items") shouldBe 2
  }

  it should "fail a modify at its call timeout while another transaction holds its namespace, changing nothing" in {
    PgCheckpointerDb.require()
    val schema = stores.freshSchema()
    val config = PostgresCheckpointerConfig(schema = schema, callTimeout = 1.second)
    val owner  = PgCheckpointerDb.store(config)
    val store  = owner.longTermStore()
    val effect = keyOf(thread())
    val began  = System.nanoTime()
    val held = PgCheckpointerDb.withConnection { c =>
      c.setAutoCommit(false)
      Using.resource(c.prepareStatement(Sql.lockStoreNamespace)) { st =>
        st.setString(1, s"""llm4s.agent.store:"$schema":${PostgresLongTermStore.id(ns)}""")
        st.executeQuery().close()
      }
      val refused = put(store, "k", "v", effect = effect)
      c.rollback()
      refused
    }
    // the call's bound reached before its commit: unavailable, nothing changed (#3264)
    held.left.value shouldBe a[GraphError.StoreUnavailable]
    (System.nanoTime() - began).nanos should be < 10.seconds
    store.get(ns, "k").value shouldBe None
    count(schema, "checkpoint_store_applied") shouldBe 0
    // and once the lock is free the same effect applies
    put(store, "k", "v", effect = effect).value
    store.get(ns, "k").value.map(_.value.str) shouldBe Some("v")
    owner.close()
  }

  "A version-5 schema" should "open at the current version with an empty long-term store, its threads untouched" in {
    PgCheckpointerDb.require()
    val schema = stores.freshSchema()
    PgCheckpointerDb.withConnection { c =>
      c.setAutoCommit(false)
      PostgresSchema.migrate(c, schema, target = 5).value
      c.commit()
    }
    val q = s""""$schema""""
    PgCheckpointerDb.scalar(s"SELECT version FROM $q.checkpoint_schema")(_.getInt(1)) shouldBe 5
    PgCheckpointerDb.scalar(s"SELECT to_regclass('$q.checkpoint_store_items') IS NULL")(_.getBoolean(1)) shouldBe true
    PgCheckpointerDb.execute(
      s"INSERT INTO $q.checkpoint_threads (thread_id, next_seq, earliest_seq, first_seq) VALUES ('before', 4, 1, 1)"
    )
    val upgraded = stores.checkpointer(schema)
    PgCheckpointerDb.scalar(s"SELECT version FROM $q.checkpoint_schema")(_.getInt(1)) shouldBe PostgresSchema.Current
    PgCheckpointerDb.scalar(s"SELECT next_seq FROM $q.checkpoint_threads WHERE thread_id = 'before'")(
      _.getLong(1)
    ) shouldBe 4L
    val store = upgraded.longTermStore()
    store.list(ns, "", 10).value.items shouldBe empty
    put(store, "k", "v").value
    store.get(ns, "k").value.map(_.value.str) shouldBe Some("v")
  }

  private def checkpoint(id: String, on: ThreadId) =
    Checkpoint(
      Checkpoint.CurrentFormat,
      id,
      None,
      on.value,
      "run",
      CheckpointStatus.Running,
      Instant.now(),
      GraphSnapshot("g", "v1", "f", 0, Map.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty, false)
    )

  "deleteThread" should "remove the thread's applied keys at once, and its fence with its tombstone; never an item" in {
    val schema       = stores.freshSchema()
    val checkpointer = stores.checkpointer(schema)
    val store        = checkpointer.longTermStore()
    // a thread that numbered an event leaves a tombstone; one that numbered none leaves no row
    val numbered = thread()
    val bare     = thread()
    val other    = thread()
    val tokens = Vector(numbered, bare, other).map { t =>
      t -> checkpointer.claim(t, ClaimRequest(RunId("run"), None, 30.seconds)).value.token
    }.toMap
    val event = EventDraft("run", None, None, None, Instant.now(), RunEvent.Custom("e", 1, ujson.Obj()))
    checkpointer
      .commit(numbered, Commit(tokens(numbered), Some(checkpoint("c1", numbered)), events = Vector(event)))
      .value
    Vector(numbered, bare, other).foreach { t =>
      put(store, s"item-${t.value}", "kept", effect = keyOf(t), token = tokens(t).value).value
    }
    count(schema, "checkpoint_store_applied") shouldBe 3
    count(schema, "checkpoint_store_fences") shouldBe 3

    checkpointer.deleteThread(numbered, tokens(numbered), None).value
    count(schema, "checkpoint_store_applied") shouldBe 2
    count(schema, "checkpoint_store_fences") shouldBe 3
    // the tombstone's fence still refuses the deleted thread's older claims
    put(store, "late", "stale", effect = keyOf(numbered), token = tokens(numbered).value - 1).left.value.message should
      include("stale claim")

    checkpointer.deleteThread(bare, tokens(bare), None).value
    count(schema, "checkpoint_store_applied") shouldBe 1
    count(schema, "checkpoint_store_fences") shouldBe 2

    // a sweep that reclaims the tombstone takes its fence, and nothing of a live thread
    val policy = SweepPolicy(tombstoneAge = Some(1.hour))
    checkpointer.sweep(policy, None, SweepGuard.none).value.reclaimed shouldBe 0
    count(schema, "checkpoint_store_fences") shouldBe 2
    PgCheckpointerDb.execute(
      s"""UPDATE "$schema".checkpoint_threads SET deleted_at = deleted_at - INTERVAL '2 hours'"""
    )
    checkpointer.sweep(policy, None, SweepGuard.none).value.reclaimed shouldBe 1
    count(schema, "checkpoint_store_fences") shouldBe 1
    count(schema, "checkpoint_store_applied") shouldBe 1

    // items belong to no thread: every one is still there
    store.list(ns, "item-", 10).value.items should have size 3
  }

  "release" should "take a thread's fence and applied keys with the row it drops, as a delete does (#3101)" in {
    val schema       = stores.freshSchema()
    val checkpointer = stores.checkpointer(schema)
    val store        = checkpointer.longTermStore()
    // a claim on a thread that never committed: releasing it drops the thread's row
    val bare  = thread()
    val token = checkpointer.claim(bare, ClaimRequest(RunId("run"), None, 30.seconds)).value.token
    put(store, s"item-${bare.value}", "kept", effect = keyOf(bare), token = token.value).value
    count(schema, "checkpoint_store_fences") shouldBe 1
    checkpointer.release(bare, token).value
    count(schema, "checkpoint_store_fences") shouldBe 0
    count(schema, "checkpoint_store_applied") shouldBe 0
    store.list(ns, "item-", 10).value.items should have size 1
  }

  // #2771: the vectors are the schema's, shared, kept with their model, and deleted with their items
  "A long-term store with an index" should "keep one vector per item, embed again for a new model, and drop it with the item" in {
    val embedder = new LongTermStoreContract.WordEmbedder(Vector("cat", "dog"))
    val store    = stores.fresh(index = Some(embedder.index()))
    val schema   = stores.schemaOf(store)
    def models: String =
      PgCheckpointerDb.scalar(s"""SELECT string_agg(DISTINCT model, ',') FROM "$schema".checkpoint_store_vectors""")(
        _.getString(1)
      )
    put(store, "a", "cat").value
    put(store, "b", "dog").value
    store.semanticSearch(ns, "cat", 10).value.items.map(_.entry.key) shouldBe Vector("a", "b")
    count(schema, "checkpoint_store_vectors") shouldBe 2
    models shouldBe "contract-words/2"
    embedder.documentsEmbedded shouldBe 2

    val renamed = embedder.index().withModel(embedder.model.withName(ModelName("other-words")))
    stores.reindexed(store, renamed).semanticSearch(ns, "dog", 10).value.items.head.entry.key shouldBe "b"
    embedder.documentsEmbedded shouldBe 4
    models shouldBe "other-words/2"

    store.delete(ns, "a", FileContext.withoutState(RunContext.outsideRuntime(thread()))).value shouldBe true
    count(schema, "checkpoint_store_vectors") shouldBe 1
    store.deleteTenant(None).value shouldBe 1
    count(schema, "checkpoint_store_vectors") shouldBe 0
  }

  it should "lose only a deleted item's vector, not every vector of the search (#3679)" in {
    val embedder = new LongTermStoreContract.WordEmbedder(Vector("cat", "dog"))
    val store    = stores.fresh(index = Some(embedder.index()))
    val schema   = stores.schemaOf(store)
    put(store, "a", "cat").value
    put(store, "b", "dog").value

    Using.resource(PgCheckpointerDb.connect()) { connection =>
      connection.setAutoCommit(false)
      // The uncommitted delete still lets the search read b and pass WHERE EXISTS; its FK check then waits for us.
      Using.resource(
        connection.prepareStatement(
          s"""DELETE FROM "$schema".checkpoint_store_items WHERE namespace_id = ? AND item_key = ?"""
        )
      ) { statement =>
        statement.setString(1, PostgresLongTermStore.id(ns))
        statement.setString(2, "b")
        statement.executeUpdate() shouldBe 1
      }
      val searching = fork(store.semanticSearch(ns, "cat", 10))
      awaitBlocked(schema, "INSERT INTO", "checkpoint_store_vectors")
      connection.commit()
      await(searching).value.items.map(_.entry.key).toSet shouldBe Set("a", "b")
    }

    store.list(ns, "", 10).value.items.map(_.key) shouldBe Vector("a")
    count(schema, "checkpoint_store_vectors") shouldBe 1
    PgCheckpointerDb.scalar(s"""SELECT item_key FROM "$schema".checkpoint_store_vectors""")(_.getString(1)) shouldBe "a"
  }

  it should "not deadlock new-vector write-back against deleteNamespace (#3679)" in {
    exerciseDeleteCycle((store, namespace) => store.deleteNamespace(namespace), staleExisting = false)
  }

  it should "not deadlock stale-existing-vector write-back against deleteNamespace (#3679)" in {
    exerciseDeleteCycle((store, namespace) => store.deleteNamespace(namespace), staleExisting = true)
  }

  it should "not deadlock new-vector write-back against deleteTenant (#3679)" in {
    exerciseDeleteCycle((store, _) => store.deleteTenant(None), staleExisting = false)
  }

  it should "not deadlock stale-existing-vector write-back against deleteTenant (#3679)" in {
    exerciseDeleteCycle((store, _) => store.deleteTenant(None), staleExisting = true)
  }

  it should "answer with no index, as the in-memory store does" in {
    stores.fresh().semanticSearch(ns, "cat", 10).left.value shouldBe a[org.llm4s.error.ValidationError]
  }

  override def afterAll(): Unit = {
    stores.close()
    super.afterAll()
  }
}
