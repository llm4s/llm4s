package org.llm4s.knowledgegraph.postgres

import org.llm4s.knowledgegraph.storage.{ Direction, GraphFilter }

/**
 * The statements of a [[PostgresGraphStore]] in one schema (#2985). The schema name is the only thing written into
 * SQL, quoted, and only after [[PostgresGraphStoreConfig]] has checked it is a plain lower-case identifier; ids,
 * labels, relationship types, property keys and values are always bound parameters.
 *
 * Ids, labels and relationship types are `COLLATE "C"`: they compare and sort by their UTF-8 bytes, which is by code
 * point, whatever the database's locale, and the primary-key indexes serve the by-id order of a page. That is the
 * order of a Scala `String` (UTF-16 code units) except between a supplementary character (U+10000 and above, an emoji
 * say) and one in U+E000..U+FFFF: PostgreSQL puts the supplementary character last, `String` puts it first. So
 * [[PostgresGraphStore]] sorts in Scala what the `GraphStore` contract returns in id order, and documents where the
 * database's order shows.
 */
final private[postgres] class PostgresGraphSql(schema: String) {

  private val s = "\"" + schema + "\""

  val nodes: String       = s"$s.kg_nodes"
  val edges: String       = s"$s.kg_edges"
  val nodeSources: String = s"$s.kg_node_sources"
  val edgeSources: String = s"$s.kg_edge_sources"
  val version: String     = s"$s.kg_schema_version"

  /** The key of the advisory lock that serialises creating and migrating this schema's graph tables. */
  val lockKey: String = s"llm4s-knowledgegraph:$schema"

  val createSchema: String = s"CREATE SCHEMA IF NOT EXISTS $s"

  val createVersionTable: String =
    s"CREATE TABLE IF NOT EXISTS $version (" +
      "singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton), version integer NOT NULL)"

  /**
   * Whether the relation `?` (bind [[version]]) exists: read before [[readVersion]], so opening a schema that is
   * already current runs no DDL and needs no right to create anything.
   */
  val versionTableExists: String = "SELECT to_regclass(?) IS NOT NULL"

  /** Whether the schema `?` (bind the unquoted name) exists. */
  val schemaExists: String = "SELECT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = ?)"

  /** Whether this role may create an index or a table in the schema `?` (bind the unquoted name). */
  val mayCreateInSchema: String = "SELECT has_schema_privilege(?, 'CREATE')"

  val readVersion: String = s"SELECT version FROM $version"

  val writeVersion: String =
    s"INSERT INTO $version (singleton, version) VALUES (true, ?) " +
      "ON CONFLICT (singleton) DO UPDATE SET version = EXCLUDED.version"

  /**
   * Version 1: nodes, edges unique on (source, target, relationship) and removed with either end, a GIN index for
   * property filters, and the provenance side tables (element to document source id, many to many) that phase 2
   * fills, so it needs no migration of stored data.
   */
  val createV1: Seq[String] = Seq(
    s"""CREATE TABLE IF NOT EXISTS $nodes (
       |  id text COLLATE "C" PRIMARY KEY,
       |  label text COLLATE "C" NOT NULL,
       |  properties jsonb NOT NULL DEFAULT '{}'::jsonb
       |)""".stripMargin,
    s"CREATE INDEX IF NOT EXISTS kg_nodes_label_idx ON $nodes (label, id)",
    s"CREATE INDEX IF NOT EXISTS kg_nodes_properties_idx ON $nodes USING gin (properties jsonb_path_ops)",
    s"""CREATE TABLE IF NOT EXISTS $edges (
       |  source text COLLATE "C" NOT NULL REFERENCES $nodes (id) ON DELETE CASCADE,
       |  target text COLLATE "C" NOT NULL REFERENCES $nodes (id) ON DELETE CASCADE,
       |  relationship text COLLATE "C" NOT NULL,
       |  properties jsonb NOT NULL DEFAULT '{}'::jsonb,
       |  PRIMARY KEY (source, target, relationship)
       |)""".stripMargin,
    s"CREATE INDEX IF NOT EXISTS kg_edges_target_idx ON $edges (target, source)",
    s"CREATE INDEX IF NOT EXISTS kg_edges_relationship_idx ON $edges (relationship, source, target)",
    s"""CREATE TABLE IF NOT EXISTS $nodeSources (
       |  node_id text COLLATE "C" NOT NULL REFERENCES $nodes (id) ON DELETE CASCADE,
       |  source_id text COLLATE "C" NOT NULL,
       |  PRIMARY KEY (node_id, source_id)
       |)""".stripMargin,
    s"CREATE INDEX IF NOT EXISTS kg_node_sources_source_idx ON $nodeSources (source_id)",
    s"""CREATE TABLE IF NOT EXISTS $edgeSources (
       |  source text COLLATE "C" NOT NULL,
       |  target text COLLATE "C" NOT NULL,
       |  relationship text COLLATE "C" NOT NULL,
       |  source_id text COLLATE "C" NOT NULL,
       |  PRIMARY KEY (source, target, relationship, source_id),
       |  FOREIGN KEY (source, target, relationship) REFERENCES $edges (source, target, relationship) ON DELETE CASCADE
       |)""".stripMargin,
    s"CREATE INDEX IF NOT EXISTS kg_edge_sources_source_idx ON $edgeSources (source_id)"
  )

  /**
   * Version 2, first half: the words of each node's name, for [[findByName]]. The default is there only for the rows
   * that exist and is dropped at once, so a build that does not know the column cannot write a node without its words.
   */
  val addNameWords: Seq[String] = Seq(
    s"""ALTER TABLE $nodes ADD COLUMN name_words text[] COLLATE "C" NOT NULL DEFAULT '{}'""",
    s"ALTER TABLE $nodes ALTER COLUMN name_words DROP DEFAULT"
  )

  /** Whether the table `?` (bind [[nodes]]) has the column of [[addNameWords]]. */
  val nameWordsExist: String =
    "SELECT EXISTS (SELECT 1 FROM pg_attribute " +
      "WHERE attrelid = to_regclass(?) AND attname = 'name_words' AND NOT attisdropped)"

  /**
   * Keeps other writers of nodes out while the words are filled in; reads go on. Without it, a node deleted meanwhile
   * waits for the fill and the index waits for that delete, which PostgreSQL ends as a deadlock.
   */
  val lockNodes: String = s"LOCK TABLE $nodes IN SHARE ROW EXCLUSIVE MODE"

  val fillNameWords: String = s"UPDATE $nodes SET name_words = ? WHERE id = ?"

  /** Version 2, second half: the index, created after the fill. */
  val indexNameWords: String =
    s"CREATE INDEX IF NOT EXISTS kg_nodes_name_words_idx ON $nodes USING gin (name_words)"

  // ---- writes ----

  val upsertNode: String =
    s"INSERT INTO $nodes (id, label, properties, name_words) VALUES (?, ?, ?::jsonb, ?) " +
      "ON CONFLICT (id) DO UPDATE SET label = EXCLUDED.label, properties = EXCLUDED.properties, " +
      "name_words = EXCLUDED.name_words"

  val upsertEdge: String =
    s"INSERT INTO $edges (source, target, relationship, properties) VALUES (?, ?, ?, ?::jsonb) " +
      "ON CONFLICT (source, target, relationship) DO UPDATE SET properties = EXCLUDED.properties"

  val deleteNode: String = s"DELETE FROM $nodes WHERE id = ?"

  val deleteEdge: String = s"DELETE FROM $edges WHERE source = ? AND target = ? AND relationship = ?"

  /** The ids among `?` (a `text[]`) that are stored nodes. */
  val existingIds: String = s"SELECT id FROM $nodes WHERE id = ANY (?::text[])"

  // ---- reads ----

  private val nodeColumns = "n.id, n.label, n.properties::text"
  private val edgeColumns = "e.source, e.target, e.relationship, e.properties::text"

  val getNode: String = s"SELECT $nodeColumns FROM $nodes n WHERE n.id = ?"

  /**
   * For each element of `?` (a `text[]`, each the words of one name with a space between them), the nodes with all of
   * its words: the element's position from 1, the number of words the node has, and the node. At most `?` nodes for
   * each element, those with the fewest words first, then by id. An element without words would match every node, so it
   * must not be sent.
   */
  val findByName: String =
    s"""SELECT q.ord, n.size, $nodeColumns
       |FROM unnest(?::text[]) WITH ORDINALITY AS q (words, ord)
       |CROSS JOIN LATERAL (
       |  SELECT k.id, k.label, k.properties, cardinality(k.name_words) AS size
       |  FROM $nodes k WHERE k.name_words @> string_to_array(q.words, ' ')
       |  ORDER BY size, k.id LIMIT ?
       |) n""".stripMargin

  /**
   * Each edge incident to `?` in `direction` with the node at its other end; a self-loop is one row in every
   * direction. Parameters: the id once for `Outgoing` and `Incoming`, three times for `Both`.
   */
  def neighbors(direction: Direction): String = {
    val (other, where) = direction match {
      case Direction.Outgoing => ("e.target", "e.source = ?")
      case Direction.Incoming => ("e.source", "e.target = ?")
      case Direction.Both =>
        ("CASE WHEN e.source = ? THEN e.target ELSE e.source END", "(e.source = ? OR e.target = ?)")
    }
    s"SELECT $edgeColumns, $nodeColumns FROM $edges e JOIN $nodes n ON n.id = $other WHERE $where " +
      "ORDER BY n.id, e.relationship, e.source"
  }

  /** How many times [[neighbors]] binds the node id. */
  def neighborsParameters(direction: Direction): Int = direction match {
    case Direction.Both => 3
    case _              => 1
  }

  /**
   * Breadth-first traversal in one recursive query: each step is one row holding the level's ids (`frontier`) and every
   * id seen so far (`seen`), so a node is reached once, at its least depth, and a cycle ends the walk instead of
   * repeating it. Parameters: the visited ids (`text[]`), the start id, the visited ids again, and the depth cap.
   * Rows come by depth, then by id in the database's order.
   *
   * It never enumerates paths: the walk is one row per level, and ends at the level that reaches no new node, so the
   * default depth cap of `Int.MaxValue` is not a risk on a cyclic graph. Its cost is not linear, though. A candidate
   * (an edge end of the level) is checked against `seen` by scanning that array, and `seen` is copied at each level:
   * about (edges followed) x (nodes reached) comparisons, plus (levels) x (nodes reached) for the copies. A traversal
   * that reaches much of a dense graph, or walks a very long chain, is therefore quadratic, and is ended by the
   * statement timeout, not by this query.
   */
  def traverse(direction: Direction): String = {
    val step = direction match {
      case Direction.Outgoing => s"SELECT e.target AS id FROM $edges e WHERE e.source = ANY (b.frontier)"
      case Direction.Incoming => s"SELECT e.source AS id FROM $edges e WHERE e.target = ANY (b.frontier)"
      case Direction.Both =>
        s"SELECT e.target AS id FROM $edges e WHERE e.source = ANY (b.frontier) " +
          s"UNION ALL SELECT e.source AS id FROM $edges e WHERE e.target = ANY (b.frontier)"
    }
    s"""WITH RECURSIVE bfs (depth, frontier, seen) AS (
       |  SELECT 0, ARRAY[n.id], ARRAY[n.id] || (?::text[] COLLATE "C")
       |  FROM $nodes n WHERE n.id = ? AND NOT (n.id = ANY (?::text[] COLLATE "C"))
       |  UNION ALL
       |  SELECT b.depth + 1, nxt.ids, b.seen || nxt.ids
       |  FROM bfs b
       |  CROSS JOIN LATERAL (
       |    SELECT array_agg(DISTINCT o.id) AS ids FROM ($step) o WHERE NOT (o.id = ANY (b.seen))
       |  ) nxt
       |  WHERE b.depth < ? AND nxt.ids IS NOT NULL
       |)
       |SELECT b.depth, $nodeColumns
       |FROM bfs b CROSS JOIN LATERAL unnest(b.frontier) AS f (id) JOIN $nodes n ON n.id = f.id
       |ORDER BY b.depth, n.id""".stripMargin
  }

  /**
   * The conditions `filter` puts on the node aliased `alias`, as SQL with `?` placeholders, and the parameters they
   * bind, in order. A property value matches a stored value equal to it as a JSON string, or as the JSON value it
   * spells when it is written as `ujson` writes that value (`30`, `true`, `null`): the comparison
   * `GraphStore.query` makes in memory.
   */
  def nodeConditions(alias: String, filter: GraphFilter): (Seq[String], Seq[String]) = {
    val label = filter.nodeLabel.map(l => (s"$alias.label = ?", Seq(l)))
    val property = filter.propertyKey.zip(filter.propertyValue).map { case (key, value) =>
      val candidates = PostgresGraphSql.propertyCandidates(value)
      val sql = candidates
        .map(_ => s"($alias.properties @> ?::jsonb AND $alias.properties -> ? = ?::jsonb)")
        .mkString("(", " OR ", ")")
      val params = candidates.flatMap(v => Seq(ujson.Obj(key -> v).render(), key, v.render()))
      (sql, params)
    }
    val parts = label.toSeq ++ property.toSeq
    (parts.map(_._1), parts.flatMap(_._2))
  }

  private def where(conditions: Seq[String]): String =
    if (conditions.isEmpty) "" else conditions.mkString(" WHERE ", " AND ", "")

  /** The nodes `filter` matches, by id; with [[queryNodes]]'s parameters. */
  def queryNodes(filter: GraphFilter): (String, Seq[String]) = {
    val (conditions, params) = nodeConditions("n", filter)
    (s"SELECT $nodeColumns FROM $nodes n${where(conditions)} ORDER BY n.id", params)
  }

  /** The edges whose ends `filter` both matches, of its relationship type if it has one. */
  def queryEdges(filter: GraphFilter): (String, Seq[String]) = {
    val (sourceConditions, sourceParams) = nodeConditions("s", filter)
    val (targetConditions, targetParams) = nodeConditions("t", filter)
    val relationship                     = filter.relationshipType.toSeq
    val conditions = sourceConditions ++ targetConditions ++ relationship.map(_ => "e.relationship = ?")
    (
      s"SELECT $edgeColumns FROM $edges e JOIN $nodes s ON s.id = e.source JOIN $nodes t ON t.id = e.target" +
        s"${where(conditions)} ORDER BY e.source, e.target, e.relationship",
      sourceParams ++ targetParams ++ relationship
    )
  }

  /**
   * At most `limit + 1` of the nodes `filter` matches after the cursor, by id. Parameters: the filter's, then the
   * cursor when there is one, then the row limit (a `bigint`).
   */
  def pageNodes(filter: GraphFilter, after: Boolean): (String, Seq[String]) = {
    val (conditions, params) = nodeConditions("n", filter)
    val all                  = conditions ++ Option.when(after)("n.id > ?")
    (s"SELECT $nodeColumns FROM $nodes n${where(all)} ORDER BY n.id LIMIT ?", params)
  }

  /**
   * The outgoing edges of the page's nodes (`?`, a `text[]`, bound first) whose target `filter` matches, of its
   * relationship type if it has one.
   */
  def pageEdges(filter: GraphFilter): (String, Seq[String]) = {
    val (targetConditions, targetParams) = nodeConditions("t", filter)
    val relationship                     = filter.relationshipType.toSeq
    val conditions =
      Seq("e.source = ANY (?::text[])") ++ targetConditions ++ relationship.map(_ => "e.relationship = ?")
    (
      s"SELECT $edgeColumns FROM $edges e JOIN $nodes t ON t.id = e.target${where(conditions)} " +
        "ORDER BY e.source, e.target, e.relationship",
      targetParams ++ relationship
    )
  }

  val allNodes: String = s"SELECT $nodeColumns FROM $nodes n ORDER BY n.id"
  val allEdges: String = s"SELECT $edgeColumns FROM $edges e ORDER BY e.source, e.target, e.relationship"

  /**
   * Node count, edge count, and the node with the most incident edges (a self-loop counting once), the smallest id on
   * a tie, in one statement.
   */
  val stats: String =
    s"""WITH degree AS (
       |  SELECT x.id, count(*) AS d FROM (
       |    SELECT e.source AS id FROM $edges e
       |    UNION ALL SELECT e.target AS id FROM $edges e WHERE e.target <> e.source
       |  ) x GROUP BY x.id
       |)
       |SELECT (SELECT count(*) FROM $nodes), (SELECT count(*) FROM $edges),
       |  (SELECT n.id FROM $nodes n LEFT JOIN degree g ON g.id = n.id ORDER BY coalesce(g.d, 0) DESC, n.id LIMIT 1)""".stripMargin

  /** At most `?` distinct labels, sorted. */
  val schemaLabels: String = s"SELECT DISTINCT n.label FROM $nodes n ORDER BY n.label LIMIT ?"

  /** The properties of the smallest-id node of each label in `?` (a `text[]`). */
  val schemaSampleNodes: String =
    s"SELECT DISTINCT ON (n.label) n.label, n.properties::text FROM $nodes n " +
      "WHERE n.label = ANY (?::text[]) ORDER BY n.label, n.id"

  /** At most `?` distinct relationship types, sorted. */
  val schemaRelationships: String = s"SELECT DISTINCT e.relationship FROM $edges e ORDER BY e.relationship LIMIT ?"

  /** The end labels of the smallest (source, target) edge of each relationship type in `?` (a `text[]`). */
  val schemaPatterns: String =
    s"SELECT DISTINCT ON (e.relationship) e.relationship, s.label, t.label FROM $edges e " +
      s"JOIN $nodes s ON s.id = e.source JOIN $nodes t ON t.id = e.target " +
      "WHERE e.relationship = ANY (?::text[]) ORDER BY e.relationship, e.source, e.target"
}

private[postgres] object PostgresGraphSql {

  /** The deepest array or object nesting of a filter value that is still read as JSON. */
  val MaxNesting: Int = 64

  // shortcut: counts brackets inside JSON strings too, so it can only over-count; use a real scanner if that matters
  private def nesting(value: String): Int =
    value.iterator
      .scanLeft(0) { (depth, ch) =>
        if (ch == '[' || ch == '{') depth + 1 else if (ch == ']' || ch == '}') depth - 1 else depth
      }
      .max

  /**
   * The JSON values a filter's property value is compared with: the string itself, and the value it spells if it is
   * written exactly as `ujson` writes that value, so `"30"` also matches the number 30 and `"true"` the boolean,
   * as `GraphStore.query` compares a value that is not a string by its `toString`. A value nested deeper than
   * [[MaxNesting]] is compared as text only: `ujson` renders by recursion, and a `StackOverflowError` is not a `Left`.
   */
  def propertyCandidates(value: String): Seq[ujson.Value] = {
    val spelled = Option
      .when(nesting(value) <= MaxNesting)(value)
      .flatMap(v => scala.util.Try(ujson.read(v)).toOption)
      .filter {
        case _: ujson.Str => false
        case v            => v.render() == value
      }
    ujson.Str(value) +: spelled.toSeq
  }
}
