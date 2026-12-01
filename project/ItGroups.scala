import sbt._
import sbt.Keys._

/**
 * The service groups of `modules/it`'s suites (#3209, #3188).
 *
 * The `@Docker` suites ran one after another in one JVM: 5 min 39 s of tests, ~300 s of it summed suite time, while the
 * services they use are independent of each other. Each group here is its own forked JVM, and the groups run side by
 * side (`TestConcurrency.forks` of them at once; Integration Tests sets `LLM4S_TEST_FORKS` to their number, 5). Inside a group the suites
 * still run one after another, as before, so two suites that share a database, an index or a graph never overlap
 * unless they are in different groups - and the groups are cut so that they share nothing:
 *
 *   - `elasticsearch` and `opensearch`: the suites `@SearchEngines` tags (by name: they all say which), one group per
 *     engine, since their two contract suites alone are ~75 s each (merge-queue run 46430162562);
 *   - `postgres-agent`: the agent's Postgres checkpointer, run queue and long-term store, the memory store and the
 *     deploy-service suites; each works in tables or schemas of its own;
 *   - `postgres-rag`: every rag suite (not all say `Pg` in their names, RAGWithSearchIndexBugSpec among them) and the
 *     pgvector store suites, which share `llm4s_collections` and `llm4s_principals` and so stay in one group;
 *   - `other`: everything else (Qdrant, Redis/Valkey, Neo4j, Kafka, Vault, moto, LiteLLM, and the other tiers).
 *
 * A suite whose group is wrong still passes alone; what it risks is running beside a suite that shares its state, so a
 * new suite that touches the Postgres tables of the other Postgres group belongs in that group.
 */
object ItGroups {

  val Elasticsearch = "elasticsearch"
  val OpenSearch    = "opensearch"
  val PostgresAgent = "postgres-agent"
  val PostgresRag   = "postgres-rag"
  val Other         = "other"

  /** The group of one suite, by its fully qualified class name. */
  def group(suite: String): String = {
    val simple = suite.split('.').last
    if (simple.contains("Elasticsearch")) Elasticsearch
    else if (simple.contains("OpenSearch")) OpenSearch
    else if (
      suite.startsWith("org.llm4s.agent.graph.postgres.") || suite.startsWith("org.llm4s.agent.memory.Postgres") ||
      suite.startsWith("org.llm4s.deploy.")
    ) PostgresAgent
    else if (suite.startsWith("org.llm4s.rag.") || suite.startsWith("org.llm4s.vectorstore.Pg")) PostgresRag
    else Other
  }

  /** The project's single default group cut into the service groups, each its own JVM with the default's fork options. */
  def grouping: Def.Initialize[Task[Seq[Tests.Group]]] = Def.task {
    (Test / testGrouping).value.flatMap { g =>
      g.tests
        .groupBy(t => group(t.name))
        .toSeq
        .sortBy(_._1)
        .map { case (name, tests) => g.withName(s"${g.name}-$name").withTests(tests.sortBy(_.name)) }
    }
  }
}
