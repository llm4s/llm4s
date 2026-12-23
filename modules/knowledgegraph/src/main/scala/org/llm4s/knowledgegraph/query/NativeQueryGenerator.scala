package org.llm4s.knowledgegraph.query

import org.llm4s.error.ProcessingError
import org.llm4s.knowledgegraph.PromptFence
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, SystemMessage, UserMessage }
import org.llm4s.types.Result

/**
 * Supported native graph query languages.
 */
sealed trait QueryLanguage {
  def name: String
}

object QueryLanguage {
  case object Cypher  extends QueryLanguage { val name = "Cypher"  }
  case object Gremlin extends QueryLanguage { val name = "Gremlin" }
  case object SPARQL  extends QueryLanguage { val name = "SPARQL"  }
}

/**
 * A generated native query string for a specific graph query language.
 *
 * A query [[NativeQueryGenerator]] returns has passed [[readOnly]]. Still run it in a read-only transaction, or as a
 * database user that can only read: the check is lexical and the query comes from a model that read the question.
 *
 * @param language The target query language
 * @param queryString The generated query string
 * @param explanation Optional human-readable explanation of what the query does
 */
case class NativeQuery(
  language: QueryLanguage,
  queryString: String,
  explanation: String = ""
) {

  /**
   * This query, or a `Left` naming its write clauses (#2982). Refused, conservatively:
   *  - Cypher: `CREATE`, `INSERT`, `MERGE`, `DELETE`, `DETACH`, `SET`, `REMOVE`, `DROP`, `CALL` (procedures and
   *    `CALL { }` subqueries), `FOREACH`, `LOAD CSV`, `USE`, the admin commands, any `apoc.` call, and a
   *    backtick-quoted name called or used as a namespace;
   *  - Gremlin: anything but read-only traversals. Each `;`-separated statement must start with `g.`, and every
   *    name must be an allowed read-only step (`V`, `out`, `has`, `hasLabel`, `values`, `valueMap`, `count`, `order`,
   *    `by`, `repeat`, `select`, `toList`, `next`, ...), a numeric literal, a predicate (`P.gt`, `within`, `TextP.containing`, ...) or a
   *    constant of `T`, `Order`, `Scope` or `Column`. So a write step, an element method (`next().remove()`), a
   *    closure, a quoted method call, a GString and any other name are refused;
   *  - SPARQL: the update operations (`INSERT`, `DELETE`, `LOAD`, `CLEAR`, `CREATE`, `DROP`, `COPY`, `MOVE`, `ADD`),
   *    `SERVICE`, and any `\u` escape.
   * Keywords inside string literals, quoted identifiers, IRIs and comments do not count. Some read-only queries are
   * refused too, such as a Cypher procedure `CALL`.
   */
  def readOnly: Result[NativeQuery] =
    ReadOnlyQueryCheck.writeClauses(language, queryString) match {
      case Seq() => Right(this)
      case found =>
        Left(
          ProcessingError(
            "native_query_not_read_only",
            s"The generated ${language.name} query can write (${found.distinct.mkString(", ")}); it was refused"
          )
        )
    }
}

/**
 * Generates native graph query strings (Cypher, Gremlin, SPARQL) from natural language
 * or structured [[GraphQuery]] operations using an LLM.
 *
 * This is an extension point for graph databases that support native query languages.
 * The primary query path uses [[GraphQueryExecutor]] against the `GraphStore` trait;
 * this generator provides an alternative for engines where native queries are more efficient.
 *
 * The query is model output, written from a question that may carry a prompt injection. A query that can write is
 * refused ([[NativeQuery.readOnly]]), but the check is lexical: run what this returns in a read-only transaction (in
 * Neo4j, `session.executeRead`) or as a user that can only read (#2982). The question and schema context are fenced in
 * the prompt as data.
 *
 * @example
 * {{{
 * val generator = new NativeQueryGenerator(llmClient)
 * val result = generator.generate(
 *   question = "Find all people who work at Acme",
 *   language = QueryLanguage.Cypher
 * )
 * // result: Right(NativeQuery(Cypher, "MATCH (p:Person)-[:WORKS_FOR]->(o {name:'Acme'}) RETURN p", ...))
 * }}}
 *
 * @param llmClient The LLM client to use for query generation
 */
class NativeQueryGenerator(llmClient: LLMClient) {

  /**
   * Generates a native query from a natural language question.
   *
   * @param question The natural language question
   * @param language The target query language
   * @param schemaContext Optional schema description for the target database
   * @return Right(nativeQuery) on success, Left(error) on failure
   */
  def generate(
    question: String,
    language: QueryLanguage,
    schemaContext: String = ""
  ): Result[NativeQuery] = {
    val prompt = buildPrompt(question, language, schemaContext)
    val conversation = Conversation(
      messages = List(
        SystemMessage(systemPromptFor(language)),
        UserMessage(prompt)
      )
    )

    llmClient
      .complete(conversation, CompletionOptions(temperature = Some(0.0)))
      .flatMap(completion => parseResponse(completion.content, language))
      .flatMap(_.readOnly)
  }

  /**
   * Generates a native query from a structured GraphQuery.
   *
   * @param query The structured graph query
   * @param language The target query language
   * @param schemaContext Optional schema description for the target database
   * @return Right(nativeQuery) on success, Left(error) on failure
   */
  def fromGraphQuery(
    query: GraphQuery,
    language: QueryLanguage,
    schemaContext: String = ""
  ): Result[NativeQuery] = {
    val description = describeQuery(query)
    generate(description, language, schemaContext)
  }

  private def describeQuery(query: GraphQuery): String = query match {
    case GraphQuery.FindNodes(label, properties) =>
      val labelStr = label.map(l => s"with label '$l'").getOrElse("")
      val propsStr = if (properties.nonEmpty) {
        s"where ${properties.map { case (k, v) => s"$k = '$v'" }.mkString(" and ")}"
      } else ""
      s"Find all nodes $labelStr $propsStr".trim

    case GraphQuery.FindNeighbors(nodeId, direction, relType, maxDepth) =>
      val dirStr = direction.toString.toLowerCase(java.util.Locale.ROOT)
      val relStr = relType.map(r => s"via '$r' relationships").getOrElse("")
      s"Find $dirStr neighbors of node '$nodeId' $relStr within $maxDepth hops".trim

    case GraphQuery.FindPath(from, to, maxHops, direction) =>
      val dirStr = direction match {
        case org.llm4s.knowledgegraph.storage.Direction.Outgoing => "following edges only in their direction"
        case org.llm4s.knowledgegraph.storage.Direction.Incoming => "following edges only against their direction"
        case org.llm4s.knowledgegraph.storage.Direction.Both     => "following edges either way"
      }
      s"Find paths from node '$from' to node '$to' $dirStr within $maxHops hops"

    case GraphQuery.DescribeNode(nodeId, includeNeighbors) =>
      val neighborsStr = if (includeNeighbors) "including neighbors" else ""
      s"Describe node '$nodeId' $neighborsStr".trim

    case GraphQuery.CompositeQuery(steps) =>
      steps.map(describeQuery).mkString("; then ")
  }

  private def systemPromptFor(language: QueryLanguage): String = language match {
    case QueryLanguage.Cypher =>
      """You are a Cypher query expert. Given a natural language question and optional schema,
        |generate a valid Neo4j Cypher query. Output ONLY valid JSON with "query" and "explanation" fields.
        |Example: {"query": "MATCH (p:Person {name: 'Alice'}) RETURN p", "explanation": "Find person named Alice"}""".stripMargin

    case QueryLanguage.Gremlin =>
      """You are a Gremlin query expert. Given a natural language question and optional schema,
        |generate a valid Apache TinkerPop Gremlin traversal. Output ONLY valid JSON with "query" and "explanation" fields.
        |Example: {"query": "g.V().hasLabel('Person').has('name','Alice')", "explanation": "Find person named Alice"}""".stripMargin

    case QueryLanguage.SPARQL =>
      """You are a SPARQL query expert. Given a natural language question and optional schema,
        |generate a valid SPARQL query. Output ONLY valid JSON with "query" and "explanation" fields.
        |Example: {"query": "SELECT ?s WHERE { ?s rdf:type :Person ; :name 'Alice' }", "explanation": "Find person named Alice"}""".stripMargin
  }

  private def buildPrompt(question: String, language: QueryLanguage, schemaContext: String): String = {
    // The question comes from a user and the schema usually from documents: fenced, after the instructions (#2982)
    val schema = if (schemaContext.nonEmpty) Seq("Database Schema:" -> schemaContext) else Seq.empty
    PromptFence.render(
      s"Write a read-only ${language.name} query that answers the question in the block below. Never write a query " +
        "that creates, changes or deletes data.",
      schema :+ ("Question:" -> question),
      closing = s"""Generate a ${language.name} query as JSON with "query" and "explanation" fields:"""
    )
  }

  private def parseResponse(jsonStr: String, language: QueryLanguage): Result[NativeQuery] = {
    // The JSON object may come fenced or with prose around it; a null or missing explanation is an empty one (#2973)
    val parsed = for {
      json        <- ModelJson.obj(jsonStr, "native query")
      queryString <- ModelJson.string(json, "query", "native query")
      explanation <- ModelJson.optString(json, "explanation", "native query")
    } yield NativeQuery(language = language, queryString = queryString, explanation = explanation.getOrElse(""))
    parsed.left.map(e => ProcessingError("native_query_parse", s"Failed to parse native query response: ${e.message}"))
  }
}
