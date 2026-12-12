package org.llm4s.samples.knowledge

import org.llm4s.knowledgegraph.graphrag.{
  GraphCommunityHierarchy,
  GraphGlobalSearchResult,
  GraphLocalSearchResult,
  GraphRAG,
  GraphRAGConfig,
  GraphRAGMode
}
import org.llm4s.knowledgegraph.storage.InMemoryGraphStore
import org.llm4s.knowledgegraph.{ Edge, Node }
import org.llm4s.llmconnect.model.{ AssistantMessage, MessageRole }
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

/**
 * GraphRAG offline: communities, a global search and a local search over an in-memory graph, answered by a scripted
 * model.
 *
 * Nothing here needs an API key, a network or a database. The graph is an
 * [[org.llm4s.knowledgegraph.storage.InMemoryGraphStore]] with two clusters, the people of a fintech and the people
 * of a bank, and the model is the cookbook's [[org.llm4s.samples.cookbook.ScriptedClient]], which answers each kind of
 * request GraphRAG makes from its system prompt. The sample shows, in order:
 *
 *  1. `detectCommunities()`: the communities and the nodes in each,
 *  2. `summarizeCommunities()`: the model's summary of each community,
 *  3. `globalSearch(...)`: a broad question answered from the community summaries (a partial answer per ranked
 *     community, then one reduced answer),
 *  4. `localSearch(...)`: a question that names a node, answered from the neighbourhood around it, and
 *  5. `route(...)`: which of the two modes GraphRAG picks for each question.
 *
 * The scripted model returns fixed text, so the answers say nothing about GraphRAG's quality; what the sample shows is
 * which communities and nodes each search reads and sends to the model. Swap the client for a real one
 * (`GraphRAG` takes any `LLMClient`) to get real answers over the same graph.
 *
 * Run it with:
 * {{{
 * sbt "samples/runMain org.llm4s.samples.knowledge.OfflineGraphRAGExample"
 * }}}
 *
 * The graph, for reference (arrows point from source to target):
 * {{{
 * alice --KNOWS--> bob     alice --WORKS_AT--> fintech     bob   --WORKS_AT--> fintech
 * carol --KNOWS--> dave    carol --WORKS_AT--> bank        dave  --WORKS_AT--> bank
 * }}}
 *
 * @needs none a scripted model, so no API key and no network
 */
object OfflineGraphRAGExample {

  private val logger = LoggerFactory.getLogger(getClass)

  /** The question for the global search: broad, so `route` picks Global. */
  val GlobalQuestion = "What are the main themes?"

  /** The question for the local search: it names Alice, so `route` picks Local. */
  val LocalQuestion = "Who does Alice work with?"

  /** What the scripted model says to each kind of request, so a spec can check what came back. */
  val FintechSummary = "Main themes: Alice and Bob know each other and both work at FinTech Labs."
  val BankSummary    = "Themes: Carol and Dave know each other and both work at Bank Group."
  val GlobalAnswer   = "Two themes: the fintech team at FinTech Labs and the banking team at Bank Group."
  val LocalAnswer    = "Alice works with Bob at FinTech Labs."

  /** What the sample found: one field per step, so a spec can check each. */
  final private[samples] case class Report(
    communities: GraphCommunityHierarchy,
    summarized: GraphCommunityHierarchy,
    global: GraphGlobalSearchResult,
    local: GraphLocalSearchResult,
    globalRoute: GraphRAGMode,
    localRoute: GraphRAGMode
  )

  def main(args: Array[String]): Unit =
    run().fold(
      error => logger.error("[OfflineGraphRAGExample] Failed: {}", error.formatted),
      report => render(report).foreach(println)
    )

  /** Builds the graph, asks GraphRAG the questions above through `client` and returns what it found. */
  private[samples] def run(client: ScriptedClient = script): Result[Report] =
    for {
      store       <- buildStore()
      rag         <- Right(new GraphRAG(store, client, GraphRAGConfig(minCommunitySize = 2)))
      communities <- rag.detectCommunities()
      summarized  <- rag.summarizeCommunities()
      global      <- rag.globalSearch(GlobalQuestion)
      local       <- rag.localSearch(LocalQuestion)
      globalRoute <- rag.route(GlobalQuestion)
      localRoute  <- rag.route(LocalQuestion)
    } yield Report(communities, summarized, global, local, globalRoute, localRoute)

  /** The graph: two clusters that share no edge. Nodes first, because an edge is refused unless both its ends exist. */
  private[samples] def buildStore(): Result[InMemoryGraphStore] = {
    val store = new InMemoryGraphStore()

    val nodes = Seq(
      person("alice", "Alice"),
      person("bob", "Bob"),
      organization("fintech", "FinTech Labs"),
      person("carol", "Carol"),
      person("dave", "Dave"),
      organization("bank", "Bank Group")
    )

    val edges = Seq(
      Edge("alice", "bob", "KNOWS"),
      Edge("alice", "fintech", "WORKS_AT"),
      Edge("bob", "fintech", "WORKS_AT"),
      Edge("carol", "dave", "KNOWS"),
      Edge("carol", "bank", "WORKS_AT"),
      Edge("dave", "bank", "WORKS_AT")
    )

    for {
      _ <- inOrder(nodes)(store.upsertNode)
      _ <- inOrder(edges)(store.upsertEdge)
    } yield store
  }

  /**
   * The model's stand-in. GraphRAG's requests differ in their system prompt, so that is what it answers by (the same
   * markers `GraphRAGSpec` uses): a summary of a community, a partial answer from one summary, the reduced global
   * answer, and a local answer. A summary or partial answer is written for whichever cluster the prompt is about.
   */
  def script: ScriptedClient = new ScriptedClient((conversation, _) => {
    def textOf(role: MessageRole): String = conversation.messages.filter(_.role == role).map(_.content).mkString("\n")
    val system                            = textOf(MessageRole.System)
    val user                              = textOf(MessageRole.User).toLowerCase
    val text =
      if (system.contains("Summarize the graph community")) clusterText(user, FintechSummary, BankSummary)
      else if (system.contains("Answer the question using only the provided community summary.")) {
        clusterText(user, "The FinTech Labs cluster covers its people.", "The Bank Group cluster covers its people.")
      } else if (system.contains("Synthesize a single coherent answer from partial answers.")) GlobalAnswer
      else if (system.contains("local graph neighborhood")) LocalAnswer
      else "Unexpected request"
    Right(AssistantMessage(text))
  })

  /** `fintech` if the prompt is about the fintech cluster, `bank` for the bank cluster. */
  private def clusterText(prompt: String, fintech: String, bank: String): String =
    if (prompt.contains("fintech")) fintech else bank

  private def person(id: String, name: String): Node =
    Node(id, "Person", Map("name" -> ujson.Str(name)))

  private def organization(id: String, name: String): Node =
    Node(id, "Org", Map("name" -> ujson.Str(name)))

  /** Runs `step` over `items` in order and stops at the first failure. */
  private def inOrder[A](items: Seq[A])(step: A => Result[Unit]): Result[Unit] =
    items.foldLeft[Result[Unit]](Right(()))((outcome, item) => outcome.flatMap(_ => step(item)))

  /** The lines the sample prints. */
  private[samples] def render(report: Report): Seq[String] = {
    def nodes(ids: Iterable[String]): String = ids.toSeq.sorted.mkString(", ")
    def communityLines(hierarchy: GraphCommunityHierarchy, withSummary: Boolean): Seq[String] =
      hierarchy.allCommunities.sortBy(c => (c.level, c.nodeIds.toSeq.sorted.mkString(","))).map { c =>
        val summary = if (withSummary) s" -> ${c.summary.getOrElse("(none)")}" else ""
        s"   level ${c.level}: ${nodes(c.nodeIds)}$summary"
      }

    Seq("GraphRAG offline (scripted model, no API key)", "", "1. Communities (detectCommunities):") ++
      communityLines(report.communities, withSummary = false) ++
      Seq("", "2. Summaries (summarizeCommunities):") ++
      communityLines(report.summarized, withSummary = true) ++
      Seq(
        "",
        s"3. Global search: ${report.global.query}",
        s"   answer: ${report.global.answer}",
        "   ranked communities:"
      ) ++
      report.global.rankedCommunities.map { case (c, score) =>
        f"     ${nodes(c.nodeIds)} (score $score%.2f)"
      } ++
      Seq(
        "",
        s"4. Local search: ${report.local.query}",
        s"   answer: ${report.local.answer}",
        s"   seeds: ${report.local.seedNodeIds.mkString(", ")}",
        s"   visited: ${nodes(report.local.visitedNodeIds)}",
        "",
        "5. Routing (route):",
        s"   ${report.global.query} -> ${report.globalRoute}",
        s"   ${report.local.query} -> ${report.localRoute}"
      )
  }
}
