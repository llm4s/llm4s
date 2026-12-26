package org.llm4s.knowledgegraph.postgres

import com.zaxxer.hikari.{ HikariConfig, HikariDataSource }
import org.llm4s.annotation.Experimental
import org.llm4s.error.ProcessingError
import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.knowledgegraph.storage._
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.util.{ DurationRounding, Redaction }
import org.llm4s.vectorstore.PgErrors

import java.sql.{ Connection, PreparedStatement, ResultSet, SQLException }
import javax.sql.DataSource
import scala.collection.mutable.ArrayBuffer
import scala.util.{ Failure, Success, Try, Using }

/**
 * A [[org.llm4s.knowledgegraph.storage.GraphStore]] in plain PostgreSQL (#2985): durable, shared by every instance that opens the same schema, and in
 * the same database as pgvector RAG (`PgVectorStore`), agent memory and checkpoints, so the graph lives beside the
 * vectors with no system beyond the database.
 *
 * '''Tables.''' `kg_nodes` (id, label, properties) and `kg_edges` (source, target, relationship, properties), the
 * properties as JSONB so every `ujson` value round-trips, with a GIN index for property filters. An edge is unique on
 * its `Edge.key`, `(source, target, relationship)`, and goes with either end node. `kg_node_sources` and
 * `kg_edge_sources` hold provenance (element to document source id, many to many); this version creates them but
 * does not write them. `kg_nodes.name_words` holds the words of each node's name, with a GIN index for
 * [[findByName]]. Ids, labels, relationship types and property keys are data, bound as parameters, never written into
 * SQL. The schema is versioned in `kg_schema_version` and created on first use, under an advisory lock, so any number
 * of instances may open it at once; it needs no extension, so it runs on any managed PostgreSQL. Only that first open
 * runs DDL: once the schema is at this build's version, a role with `USAGE` on the schema and `SELECT`, `INSERT`,
 * `UPDATE` and `DELETE` on its tables can open the store.
 *
 * '''Order.''' The database sorts ids, labels and relationship types by code point (`COLLATE "C"`), a Scala `String`
 * by UTF-16 code unit. The two differ only between a supplementary character (U+10000 and above) and one in
 * U+E000..U+FFFF. [[traverse]] and the lists of [[schema]] are sorted here, so they are in `String` order as in every
 * other store. The database's order still decides these when ids or names mix those two ranges: which nodes share a
 * page of [[queryPage]] (the pages still cover every node once), which `maxEntries` names [[schema]] lists of a longer
 * vocabulary, which node of a label [[schema]] samples for its property keys and which edge of a relationship type
 * for its pattern (the smallest id, as the database orders them), which of two equally connected nodes is [[stats]]'
 * `densestNodeId`, which of the nodes with equally many words [[findByName]] leaves out when more than its limit
 * match, and the order of [[getNeighbors]]' pairs (by neighbour id).
 *
 * '''Reads.''' [[getNeighbors]] is one query and [[traverse]] one recursive query with the depth cap, the direction
 * and the cycle guard in the database. [[query]], [[queryPage]], [[loadAll]], [[stats]] and [[schema]] read in one
 * repeatable-read snapshot. Every call runs in one transaction, and `callTimeout` ([[PostgresGraphStoreConfig]])
 * bounds each statement of it on the server, not the call: a statement that passes it fails the call, changing
 * nothing, but a call of many statements ([[upsertAll]] sends one per 1000 rows, [[schema]] and [[queryPage]]
 * several) can take longer than `callTimeout` in total.
 *
 * '''Writes.''' [[upsertAll]] writes a whole graph in one transaction: an extraction lands whole or not at all.
 *
 * Text containing the NUL character (`\u0000`) cannot be stored in PostgreSQL; a node, edge or property holding one
 * is a `Left`. Thread-safe: every call takes its own connection from the pool.
 */
@Experimental
final class PostgresGraphStore private (
  dataSource: DataSource,
  ownsDataSource: Boolean,
  val config: PostgresGraphStoreConfig
) extends GraphStore
    with AutoCloseable {

  import PostgresGraphStore._

  private val sql = new PostgresGraphSql(config.schema)

  override def upsertNode(node: Node): Result[Unit] =
    write("upsert node") { c =>
      Using.resource(c.prepareStatement(sql.upsertNode)) { st =>
        bindNode(st, node)
        st.executeUpdate()
      }
      Right(())
    }

  override def upsertEdge(edge: Edge): Result[Unit] =
    GraphTraversal.checkRelationshipType(edge.relationship).flatMap { _ =>
      write("upsert edge") { c =>
        Using.resource(c.prepareStatement(sql.upsertEdge)) { st =>
          bindEdge(st, edge)
          st.executeUpdate()
        }
        Right(())
      }.left.map {
        case e: ProcessingError if e.cause.exists(t => sqlState(t).contains(ForeignKeyViolation)) =>
          ProcessingError(
            "postgres-graph-store",
            s"Source or target node does not exist: '${edge.source}' -[${edge.relationship}]-> '${edge.target}'"
          )
        case other => other
      }
    }

  /**
   * Writes `graph` in one transaction (#2976): every relationship type and every edge end outside the graph is
   * checked first, then the nodes and the combined edges are written in batches. A failure anywhere writes nothing.
   * Nodes are written in id order and edges in key order, so two concurrent calls that share rows lock them in the
   * same order and cannot deadlock each other.
   */
  override def upsertAll(graph: Graph): Result[Unit] = {
    val edges = Graph.distinctEdges(graph.edges)
    val outside =
      edges.iterator.flatMap(e => Iterator(e.source, e.target)).filterNot(graph.nodes.contains).toVector.distinct.sorted
    val checked = edges.foldLeft[Result[Unit]](Right(())) { (acc, e) =>
      acc.flatMap(_ => GraphTraversal.checkRelationshipType(e.relationship))
    }
    checked.flatMap { _ =>
      if (graph.nodes.isEmpty && edges.isEmpty) Right(())
      else
        write("upsert graph") { c =>
          val found   = if (outside.isEmpty) Set.empty[String] else existing(c, outside)
          val missing = outside.filterNot(found.contains)
          GraphTraversal.checkEndpoints(missing).map { _ =>
            batch(c, sql.upsertNode, graph.nodes.values.toVector.sortBy(_.id))(bindNode)
            batch(c, sql.upsertEdge, edges.sortBy(e => (e.source, e.target, e.relationship)))(bindEdge)
          }
        }.left.map {
          // an outside end deleted by another call after `existing` read it
          case e: ProcessingError if e.cause.exists(t => sqlState(t).contains(ForeignKeyViolation)) =>
            ProcessingError(
              "postgres-graph-store",
              "An edge end is in neither the graph nor the store: it was deleted while the graph was being written"
            )
          case other => other
        }
    }
  }

  override def getNode(id: String): Result[Option[Node]] =
    read("get node", snapshot = false)(c => Right(select(c, sql.getNode, Seq(id))(readNode(_, 1)).headOption))

  /** One query for all the names, over the index on the words of the nodes' names (#2985). */
  override def findByName(lookup: NameLookup): Result[Seq[Seq[Node]]] =
    NameSearch.start(lookup).flatMap { search =>
      val asked = search.wanted.zipWithIndex.filter { case (words, _) => words.nonEmpty }
      if (asked.isEmpty) Right(search.result)
      else
        read("find by name", snapshot = false) { c =>
          val rows = Using.resource(c.prepareStatement(sql.findByName)) { st =>
            st.setArray(1, textArray(c, asked.map { case (words, _) => words.mkString(" ") }))
            st.setLong(2, lookup.limit.toLong)
            Using.resource(st.executeQuery())(rs => collect(rs)(r => (r.getInt(1), r.getInt(2), readNode(r, 3))))
          }
          val found = rows.groupBy { case (ord, _, _) => asked(ord - 1)._2 }
          Right(search.wanted.indices.map { i =>
            found.getOrElse(i, Vector.empty).sortBy { case (_, size, node) => (size, node.id) }.map(_._3)
          })
        }
    }

  override def getNeighbors(nodeId: String, direction: Direction = Direction.Both): Result[Seq[EdgeNodePair]] =
    read("get neighbors", snapshot = false) { c =>
      val params = Seq.fill(sql.neighborsParameters(direction))(nodeId)
      Right(select(c, sql.neighbors(direction), params)(rs => EdgeNodePair(readEdge(rs, 1), readNode(rs, 5))))
    }

  override def query(filter: GraphFilter): Result[Graph] =
    GraphTraversal.checkFilter(filter).flatMap { _ =>
      read("query", snapshot = true) { c =>
        val (nodeSql, nodeParams) = sql.queryNodes(filter)
        val (edgeSql, edgeParams) = sql.queryEdges(filter)
        val nodes                 = select(c, nodeSql, nodeParams)(readNode(_, 1))
        val edges                 = select(c, edgeSql, edgeParams)(readEdge(_, 1))
        Right(Graph(nodes.map(n => n.id -> n).toMap, edges.toList))
      }
    }

  /** One page by node id, read with a bounded query rather than cut from the whole result (#2976). */
  override def queryPage(filter: GraphFilter, limit: Int, after: Option[String] = None): Result[GraphPage] =
    for {
      _ <- GraphTraversal.checkPageLimit(limit)
      _ <- GraphTraversal.checkFilter(filter)
      page <- read("query page", snapshot = true) { c =>
        val (nodeSql, nodeParams) = sql.pageNodes(filter, after.isDefined)
        val rows = Using.resource(c.prepareStatement(nodeSql)) { st =>
          val next = bindStrings(st, 1, nodeParams ++ after.toSeq)
          st.setLong(next, limit.toLong + 1)
          Using.resource(st.executeQuery())(rs => collect(rs)(readNode(_, 1)))
        }
        val kept = rows.take(limit)
        val edges =
          if (kept.isEmpty) Vector.empty
          else {
            val (edgeSql, edgeParams) = sql.pageEdges(filter)
            Using.resource(c.prepareStatement(edgeSql)) { st =>
              st.setArray(1, textArray(c, kept.map(_.id)))
              bindStrings(st, 2, edgeParams)
              Using.resource(st.executeQuery())(rs => collect(rs)(readEdge(_, 1)))
            }
          }
        Right(
          GraphPage(
            Graph(kept.map(n => n.id -> n).toMap, edges.toList),
            if (rows.size > limit) kept.lastOption.map(_.id) else None
          )
        )
      }
    } yield page

  /**
   * Breadth-first in one recursive query: by depth, and by id within a depth, as the contract orders it. The ids of
   * a depth are sorted here, as `String`s, because the database sorts by code point (see [[PostgresGraphStore]]).
   * The query reaches each node once and ends on a cycle, but its cost grows with (edges followed) x (nodes reached),
   * so a traversal that reaches much of a large, dense graph runs until `callTimeout` and is then a `Left`: bound
   * it with `TraversalConfig.maxDepth`.
   */
  override def traverse(startId: String, config: TraversalConfig = TraversalConfig()): Result[Seq[Node]] =
    read("traverse", snapshot = true) { c =>
      val visited = config.visitedNodeIds.toArray[AnyRef]
      val nodes = Using.resource(c.prepareStatement(sql.traverse(config.direction))) { st =>
        st.setArray(1, c.createArrayOf("text", visited))
        st.setString(2, startId)
        st.setArray(3, c.createArrayOf("text", visited))
        st.setInt(4, config.maxDepth)
        Using.resource(st.executeQuery())(rs => collect(rs)(row => (row.getInt(1), readNode(row, 2))))
      }
      Right(nodes.sortBy { case (depth, node) => (depth, node.id) }.map(_._2))
    }

  override def deleteNode(id: String): Result[Unit] =
    write("delete node") { c =>
      Using.resource(c.prepareStatement(sql.deleteNode)) { st =>
        st.setString(1, id)
        st.executeUpdate()
      }
      Right(())
    }

  override def deleteEdge(source: String, target: String, relationship: String): Result[Unit] =
    write("delete edge") { c =>
      Using.resource(c.prepareStatement(sql.deleteEdge)) { st =>
        bindStrings(st, 1, Seq(source, target, relationship))
        st.executeUpdate()
      }
      Right(())
    }

  override def loadAll(): Result[Graph] =
    read("load graph", snapshot = true) { c =>
      val nodes = select(c, sql.allNodes, Nil)(readNode(_, 1))
      val edges = select(c, sql.allEdges, Nil)(readEdge(_, 1))
      Right(Graph(nodes.map(n => n.id -> n).toMap, edges.toList))
    }

  override def stats(): Result[GraphStats] =
    read("stats", snapshot = true) { c =>
      val (nodeCount, edgeCount, densest) =
        select(c, sql.stats, Nil)(rs => (rs.getLong(1), rs.getLong(2), Option(rs.getString(3)))).head
      val average = if (nodeCount > 0) edgeCount * 2.0 / nodeCount else 0.0
      Right(GraphStats(nodeCount, edgeCount, average, densest))
    }

  /**
   * Answered by bounded queries rather than by loading the graph (#3336). The lists are sorted as `String`s; which
   * `maxEntries` of a longer vocabulary are listed is decided by the database's order (see [[PostgresGraphStore]]).
   */
  override def schema(maxEntries: Int): Result[GraphSchema] =
    GraphTraversal.checkSchemaLimit(maxEntries).flatMap { _ =>
      read("schema", snapshot = true) { c =>
        val bound     = maxEntries.toLong + 1
        val allLabels = selectLimited(c, sql.schemaLabels, bound)
        val labels    = allLabels.take(maxEntries).sorted
        val samples =
          selectWithArray(c, sql.schemaSampleNodes, labels)(rs => rs.getString(1) -> readProperties(rs.getString(2)))
        val propertyKeys = samples.map { case (label, props) => label -> props.keys.toVector.sorted.take(maxEntries) }
        val allTypes     = selectLimited(c, sql.schemaRelationships, bound)
        val types        = allTypes.take(maxEntries).sorted
        val patterns = selectWithArray(c, sql.schemaPatterns, types) { rs =>
          rs.getString(1) -> EdgePattern(rs.getString(2), rs.getString(1), rs.getString(3))
        }.toMap
        Right(
          GraphSchema(
            labels,
            types,
            propertyKeys.toMap,
            types.flatMap(patterns.get),
            labelsTruncated = allLabels.size > maxEntries,
            relationshipTypesTruncated = allTypes.size > maxEntries
          )
        )
      }
    }

  /** Closes the store's own pool ([[PostgresGraphStore.open]]); a caller-supplied one is left open. */
  override def close(): Unit = if (ownsDataSource) closeDataSource(dataSource)

  // ---- calls ----

  private def write[A](operation: String)(body: Connection => Result[A]): Result[A] =
    transaction(dataSource, operation, begin(readOnly = false, config))(body)

  private def read[A](operation: String, snapshot: Boolean)(body: Connection => Result[A]): Result[A] =
    transaction(dataSource, operation, begin(readOnly = snapshot, config))(body)

  private def existing(c: Connection, ids: Seq[String]): Set[String] =
    selectWithArray(c, sql.existingIds, ids)(_.getString(1)).toSet

  private def selectLimited(c: Connection, query: String, limit: Long): Vector[String] =
    Using.resource(c.prepareStatement(query)) { st =>
      st.setLong(1, limit)
      Using.resource(st.executeQuery())(rs => collect(rs)(_.getString(1)))
    }

  private def selectWithArray[A](c: Connection, query: String, values: Seq[String])(row: ResultSet => A): Vector[A] =
    if (values.isEmpty) Vector.empty
    else
      Using.resource(c.prepareStatement(query)) { st =>
        st.setArray(1, textArray(c, values))
        Using.resource(st.executeQuery())(rs => collect(rs)(row))
      }
}

object PostgresGraphStore {

  /** The schema version this build writes; a newer one is refused, changing nothing. */
  val SchemaVersion: Int = 2

  /** The SQLSTATE of a foreign-key violation: an edge whose end is not a stored node. */
  private[postgres] val ForeignKeyViolation = "23503"

  /** SQLSTATE `query_canceled`: the statement timeout, or a cancel request from an administrator or the driver. */
  private val QueryCanceled = "57014"

  /** SQLSTATE `lock_not_available`: `lock_timeout` passed while a statement waited for a lock. */
  private val LockNotAvailable = "55P03"

  /** SQLSTATE `idle_in_transaction_session_timeout`. */
  private val IdleInTransactionTimeout = "25P03"

  /**
   * Opens the store over a HikariCP pool of its own to `jdbcUrl` (`jdbc:postgresql://host:port/database`), sized and
   * timed out by `config`, and creates or checks its schema (see [[create]]). The pool is closed with the store.
   */
  def open(
    jdbcUrl: String,
    user: String,
    password: Secret,
    config: PostgresGraphStoreConfig = PostgresGraphStoreConfig.default
  ): Result[PostgresGraphStore] =
    Try {
      val hikari = new HikariConfig()
      hikari.setJdbcUrl(jdbcUrl)
      hikari.setUsername(user)
      hikari.setPassword(password.reveal)
      hikari.setMaximumPoolSize(config.maxPoolSize)
      hikari.setMinimumIdle(0)
      hikari.setConnectionTimeout(DurationRounding.ceilMillis(config.connectionTimeout))
      hikari.setPoolName(s"llm4s-knowledgegraph-${config.schema}")
      // the driver's socket timeout, a last resort behind the server-side statement timeout
      hikari.addDataSourceProperty("socketTimeout", (DurationRounding.ceilSeconds(config.callTimeout) + 30).toString)
      hikari.addDataSourceProperty("tcpKeepAlive", "true")
      hikari.addDataSourceProperty("ApplicationName", "llm4s-knowledgegraph-postgres")
      hikari.addDataSourceProperty(PgErrors.DetailProperty, "false")
      new HikariDataSource(hikari)
    }.toEither.left
      .map(e => failure("open", e))
      .flatMap(pool => create(pool, ownsDataSource = true, config))

  /**
   * The store over `dataSource`, a pool the caller already has (the one a `PgVectorStore` or `PostgresMemoryStore`
   * uses, say), closed with the store only if `ownsDataSource`. The schema `config` names is created if it is missing,
   * in one transaction under a transaction-scoped advisory lock; a schema already at [[SchemaVersion]] is only read,
   * so opening it needs no right to create anything. A database that cannot be reached, a missing schema the user
   * may not create, or a schema a newer build wrote is a `Left`, and an owned `dataSource` is then closed.
   *
   * '''Upgrade.''' Opening a schema at version 1 upgrades it, which needs the owner of its tables with `CREATE` on the
   * schema; without that right, opening is a `Left` that changes nothing. It takes two transactions: one adds the
   * column for the words of the names, the next fills it, a page of nodes at a time, and creates its index. Instances
   * of an older build can still read, but can no longer write nodes, and there is no way back to version 1 other than
   * undoing it by hand. If the upgrade fails, opening is a `Left` and the next open goes on with it. `callTimeout`
   * bounds each statement of it, and the index is one statement, so a very large graph can need a higher `callTimeout`
   * for this open. It also bounds two waits: adding the column waits for the reads that are running, and new reads wait
   * behind it; another instance that opens the store waits for the upgrade, and is a `Left` if that takes longer.
   */
  def create(
    dataSource: DataSource,
    ownsDataSource: Boolean,
    config: PostgresGraphStoreConfig = PostgresGraphStoreConfig.default
  ): Result[PostgresGraphStore] = {
    val created = migrate(dataSource, config).map(_ => new PostgresGraphStore(dataSource, ownsDataSource, config))
    if (created.isLeft && ownsDataSource) closeDataSource(dataSource)
    created
  }

  /**
   * Creates the schema at [[SchemaVersion]] when it has no version yet, and upgrades an older one; refuses a newer one.
   * The stored version is read first and DDL runs only when it is not this build's, as `PostgresSchema.migrate` of
   * `llm4s-agent-checkpoint-postgres` does: `CREATE SCHEMA IF NOT EXISTS` and `CREATE TABLE IF NOT EXISTS` check the
   * right to create before they look for the object, so running them on every open would refuse a role that may only
   * read and write the tables.
   *
   * Adding a column locks readers out until its transaction ends, so an upgrade commits the column before it fills it.
   * Another instance may finish the upgrade in between, so the second transaction reads the version again.
   * The index comes last but needs a right the column does not, so that right is checked before anything changes.
   */
  private def migrate(dataSource: DataSource, config: PostgresGraphStoreConfig): Result[Unit] = {
    val sql = new PostgresGraphSql(config.schema)

    def finish(c: Connection): Unit = {
      execute(c, sql.lockNodes)
      fillNameWords(c, sql)
      execute(c, sql.indexNameWords)
      Using.resource(c.prepareStatement(sql.writeVersion)) { st =>
        st.setInt(1, SchemaVersion)
        st.executeUpdate()
      }: Unit
    }

    withVersion(dataSource, config, sql) {
      case (_, Some(SchemaVersion)) => Right(false)
      case (c, Some(_)) if !isTrue(c, sql.mayCreateInSchema, config.schema) =>
        Left(
          ProcessingError(
            "postgres-graph-store",
            s"Upgrading schema '${config.schema}' to version $SchemaVersion needs a role that owns its tables and has " +
              "CREATE on the schema: nothing was changed"
          )
        )
      case (c, stored) =>
        if (stored.isEmpty) {
          if (!isTrue(c, sql.schemaExists, config.schema)) execute(c, sql.createSchema)
          execute(c, sql.createVersionTable)
          sql.createV1.foreach(execute(c, _))
        }
        if (!isTrue(c, sql.nameWordsExist, sql.nodes)) sql.addNameWords.foreach(execute(c, _))
        if (stored.isEmpty) finish(c) // no other transaction can see the tables yet
        Right(stored.isDefined)
    }.flatMap { unfinished =>
      if (unfinished)
        withVersion(dataSource, config, sql)((c, stored) => Right(if (!stored.contains(SchemaVersion)) finish(c)))
      else Right(())
    }
  }

  /** Writes the words of every node's name, a page of nodes at a time. */
  private def fillNameWords(c: Connection, sql: PostgresGraphSql): Unit = {
    @scala.annotation.tailrec
    def fill(after: Option[String]): Unit = {
      val (page, _) = sql.pageNodes(GraphFilter(), after.isDefined)
      val nodes = Using.resource(c.prepareStatement(page)) { st =>
        st.setLong(bindStrings(st, 1, after.toSeq), BatchSize.toLong)
        Using.resource(st.executeQuery())(rs => collect(rs)(readNode(_, 1)))
      }
      batch(c, sql.fillNameWords, nodes) { (st, node) =>
        st.setArray(1, nameWords(st.getConnection, node))
        st.setString(2, node.id)
      }
      if (nodes.size == BatchSize) fill(nodes.lastOption.map(_.id))
    }
    fill(None)
  }

  /**
   * Runs `body` with the schema's stored version, if it has one, in one transaction under the schema's advisory lock.
   * A version newer than this build's is a `Left`. The transaction is read committed whatever the database's default:
   * a repeatable-read one would keep the snapshot it took before it had the lock, and miss what the last holder did.
   */
  private def withVersion[A](dataSource: DataSource, config: PostgresGraphStoreConfig, sql: PostgresGraphSql)(
    body: (Connection, Option[Int]) => Result[A]
  ): Result[A] =
    transaction(dataSource, "create or upgrade schema", beginSchema(config)) { c =>
      Using.resource(c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) { st =>
        st.setString(1, sql.lockKey)
        Using.resource(st.executeQuery())(_.next())
      }
      val stored =
        if (isTrue(c, sql.versionTableExists, sql.version)) select(c, sql.readVersion, Nil)(_.getInt(1)).headOption
        else None
      stored match {
        case Some(v) if v > SchemaVersion =>
          Left(
            ProcessingError(
              "postgres-graph-store",
              s"Schema '${config.schema}' holds graph tables at version $v, newer than this build's $SchemaVersion: " +
                "upgrade llm4s-knowledgegraph-postgres"
            )
          )
        case _ => body(c, stored)
      }
    }

  // ---- transactions ----

  /**
   * The statement that opens a call's transaction: the call timeout as `statement_timeout`, `lock_timeout` and
   * `idle_in_transaction_session_timeout`, all `SET LOCAL` so they end with the transaction, and for a read a
   * repeatable-read, read-only snapshot. PostgreSQL applies each of the three to one statement (or one wait), so
   * they do not bound the transaction as a whole.
   */
  private[postgres] def begin(readOnly: Boolean, config: PostgresGraphStoreConfig): String = {
    val millis = DurationRounding.ceilMillis(config.callTimeout)
    val bounds = Vector("statement_timeout", "lock_timeout", "idle_in_transaction_session_timeout")
      .map(name => s"SET LOCAL $name = $millis")
    val mode = if (readOnly) Vector("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY") else Vector.empty
    (mode ++ bounds).mkString("; ")
  }

  /** [[begin]] for the transactions that create or upgrade the schema (see [[withVersion]]). */
  private[postgres] def beginSchema(config: PostgresGraphStoreConfig): String =
    "SET TRANSACTION ISOLATION LEVEL READ COMMITTED; " + begin(readOnly = false, config)

  /**
   * Runs `body` in one transaction on a connection of `dataSource`: committed when it returns a `Right`, rolled back
   * when it returns a `Left` or throws, and the connection given back with auto-commit as it was either way.
   */
  private[postgres] def transaction[A](dataSource: DataSource, operation: String, opening: String)(
    body: Connection => Result[A]
  ): Result[A] =
    Try {
      Using.resource(dataSource.getConnection()) { c =>
        val autoCommit = c.getAutoCommit
        c.setAutoCommit(false)
        val outcome = Try {
          execute(c, opening)
          body(c)
        }.flatMap {
          case right @ Right(_) => Try(c.commit()).map(_ => right)
          case left             => Success(left)
        }
        if (!outcome.toOption.exists(_.isRight)) Try(c.rollback()): Unit
        Try(c.setAutoCommit(autoCommit)): Unit
        outcome
      }
    }.flatten match {
      case Success(result) => result
      case Failure(e)      => Left(failure(operation, e))
    }

  private[postgres] def failure(operation: String, e: Throwable): ProcessingError = {
    val cause = PgErrors.withoutRow(e)
    val detail = sqlState(e) match {
      case Some(QueryCanceled) =>
        "a statement was cancelled: it passed the statement timeout (callTimeout), or a cancel was requested"
      case Some(LockNotAvailable) => "a statement timed out waiting for a lock (callTimeout)"
      case Some(IdleInTransactionTimeout) =>
        "the call timed out (callTimeout) with its transaction idle, and the server closed it"
      case _ => Option(cause.getMessage).map(Redaction.scrubKnown).getOrElse(e.getClass.getSimpleName)
    }
    ProcessingError("postgres-graph-store", s"Failed to $operation: $detail", Some(cause))
  }

  private[postgres] def sqlState(e: Throwable): Option[String] =
    Iterator.iterate(e)(_.getCause).takeWhile(_ != null).take(8).collectFirst {
      case s: SQLException if s.getSQLState != null => s.getSQLState
    }

  private def closeDataSource(dataSource: DataSource): Unit = dataSource match {
    case closeable: AutoCloseable => Try(closeable.close()): Unit
    case _                        => ()
  }

  // ---- rows ----

  private def execute(c: Connection, statement: String): Unit =
    Using.resource(c.createStatement())(_.execute(statement)): Unit

  private def isTrue(c: Connection, query: String, param: String): Boolean =
    Using.resource(c.prepareStatement(query)) { st =>
      st.setString(1, param)
      Using.resource(st.executeQuery())(rs => rs.next() && rs.getBoolean(1))
    }

  private def bindStrings(st: PreparedStatement, from: Int, values: Seq[String]): Int = {
    values.zipWithIndex.foreach { case (v, i) => st.setString(from + i, v) }
    from + values.size
  }

  private def select[A](c: Connection, query: String, params: Seq[String])(row: ResultSet => A): Vector[A] =
    Using.resource(c.prepareStatement(query)) { st =>
      bindStrings(st, 1, params)
      Using.resource(st.executeQuery())(rs => collect(rs)(row))
    }

  private def collect[A](rs: ResultSet)(row: ResultSet => A): Vector[A] = {
    val out = ArrayBuffer.empty[A]
    while (rs.next()) out += row(rs)
    out.toVector
  }

  private def batch[A](c: Connection, statement: String, items: Seq[A])(bind: (PreparedStatement, A) => Unit): Unit =
    if (items.nonEmpty)
      Using.resource(c.prepareStatement(statement)) { st =>
        items.grouped(BatchSize).foreach { group =>
          group.foreach { item =>
            bind(st, item)
            st.addBatch()
          }
          st.executeBatch()
        }
      }

  /** Rows sent to the server per JDBC batch in [[PostgresGraphStore.upsertAll]], and nodes per page of an upgrade. */
  private val BatchSize = 1000

  private def textArray(c: Connection, values: Seq[String]): java.sql.Array =
    c.createArrayOf("text", values.toArray[AnyRef])

  /** The words [[PostgresGraphStore.findByName]] finds `node` by. */
  private def nameWords(c: Connection, node: Node): java.sql.Array =
    textArray(c, NameSearch.words(node).toVector.sorted)

  private[postgres] def renderProperties(properties: Map[String, ujson.Value]): String =
    ujson.Obj.from(properties).render()

  private[postgres] def readProperties(json: String): Map[String, ujson.Value] =
    ujson.read(json) match {
      case obj: ujson.Obj => obj.value.toMap
      case _              => Map.empty
    }

  private def bindNode(st: PreparedStatement, node: Node): Unit = {
    st.setString(1, node.id)
    st.setString(2, node.label)
    st.setString(3, renderProperties(node.properties))
    st.setArray(4, nameWords(st.getConnection, node))
  }

  private def bindEdge(st: PreparedStatement, edge: Edge): Unit = {
    st.setString(1, edge.source)
    st.setString(2, edge.target)
    st.setString(3, edge.relationship)
    st.setString(4, renderProperties(edge.properties))
  }

  private def readNode(rs: ResultSet, from: Int): Node =
    Node(rs.getString(from), rs.getString(from + 1), readProperties(rs.getString(from + 2)))

  private def readEdge(rs: ResultSet, from: Int): Edge =
    Edge(rs.getString(from), rs.getString(from + 1), rs.getString(from + 2), readProperties(rs.getString(from + 3)))
}
