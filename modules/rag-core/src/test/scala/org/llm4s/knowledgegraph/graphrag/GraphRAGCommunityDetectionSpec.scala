package org.llm4s.knowledgegraph.graphrag

import org.llm4s.knowledgegraph.storage.InMemoryGraphStore
import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.llm4s.vectorstore.HybridSearchResult
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters._
import scala.util.Random

/** The communities `GraphRAG.detectCommunities` finds, on graphs whose communities are known (#651). */
class GraphRAGCommunityDetectionSpec extends AnyFunSuite with Matchers {

  /** Answers every prompt alike, and keeps the prompts. */
  private class RecordingLLM extends LLMClient {
    val prompts = new ConcurrentLinkedQueue[(String, String)]()

    def promptsFor(system: String): Seq[String] =
      prompts.asScala.toSeq.collect { case (s, u) if s.contains(system) => u }

    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      val system = conversation.messages.collectFirst { case s: SystemMessage => s.content }.getOrElse("")
      val user   = conversation.messages.collect { case u: UserMessage => u.content }.mkString("\n")
      prompts.add(system -> user)
      Right(
        Completion(
          id = "test",
          created = Instant.ofEpochSecond(1L),
          model = ModelName("test-model"),
          message = AssistantMessage(text = Some("a team")),
          usage = None
        )
      )
    }

    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)

    override def contextWindow: Int     = 8192
    override def reserveCompletion: Int = 1024
  }

  private def graphOf(ids: Iterable[String], links: Iterable[(String, String)]): Graph =
    Graph(ids.map(id => id -> Node(id, "Person")).toMap, links.map { case (a, b) => Edge(a, b, "KNOWS") }.toList)

  private def clique(ids: Seq[String]): Seq[(String, String)] =
    ids.combinations(2).map(pair => pair.head -> pair(1)).toSeq

  private def ragOver(graph: Graph, config: GraphRAGConfig, llm: LLMClient = new RecordingLLM) =
    new GraphRAG(InMemoryGraphStore.fromGraph(graph).toOption.get, llm, config)

  private def detect(graph: Graph, config: GraphRAGConfig = GraphRAGConfig()): GraphCommunityHierarchy =
    ragOver(graph, config).detectCommunities().toOption.get

  /** `count` groups of `size` ids dealt out at random, so no result depends on a group's ids being neighbours. */
  private def dealtGroups(random: Random, count: Int, size: Int): Vector[Vector[String]] =
    random.shuffle((0 until count * size).map(i => f"n$i%03d").toVector).grouped(size).toVector

  test("two groups joined by a single edge are two communities") {
    val left  = Seq("a", "b", "c", "d")
    val right = Seq("e", "f", "g", "h")
    val graph = graphOf(left ++ right, clique(left) ++ clique(right) :+ ("d" -> "e"))

    detect(graph).levels.head.map(_.nodeIds) shouldBe Vector(left.toSet, right.toSet)
  }

  test("the groups of a ring of cliques are found, whatever the ids are") {
    (0 until 50).foreach { seed =>
      val random = new Random(seed)
      val groups = dealtGroups(random, count = 8, size = 6)
      val ring = groups.indices.map { i =>
        groups(i)(random.nextInt(6)) -> groups((i + 1) % groups.size)(random.nextInt(6))
      }
      withClue(s"seed $seed: ") {
        detect(graphOf(groups.flatten, groups.flatMap(clique) ++ ring)).levels.head.map(_.nodeIds).toSet shouldBe
          groups.map(_.toSet).toSet
      }
    }
  }

  test("a parent level joins the communities with the most edges between them") {
    (0 until 20).foreach { seed =>
      // 12 cliques in a ring, joined by 4 edges and by 1 in turn: only the number of edges tells the pairs apart
      val groups = dealtGroups(new Random(seed), count = 12, size = 6)
      val pairs  = groups.grouped(2).toVector
      val within = pairs.flatMap(pair => pair(0).zip(pair(1)).take(4))
      val across = pairs.zip(pairs.tail :+ pairs.head).map { case (p, q) => p(1)(5) -> q(0)(5) }

      val hierarchy = detect(graphOf(groups.flatten, groups.flatMap(clique) ++ within ++ across))
      withClue(s"seed $seed: ") {
        hierarchy.levels(0).map(_.nodeIds).toSet shouldBe groups.map(_.toSet).toSet
        hierarchy.levels(1).map(_.nodeIds).toSet shouldBe pairs.map(_.flatten.toSet).toSet
      }
    }
  }

  test("every level is a partition into connected communities, each inside its parent, and edge order is irrelevant") {
    (0 until 60).foreach { seed =>
      val random = new Random(seed)
      val ids    = (0 until 40).map(i => f"n$i%02d")
      val links  = clique(ids).filter(_ => random.nextDouble() < 0.03 + 0.12 * (seed % 5) / 4)
      // self-loops and repeats in both directions are legal edges of a graph
      val graph = graphOf(ids, links ++ links.take(5).map(_.swap) ++ ids.take(3).map(id => id -> id))
      // minCommunitySize 1: no unclustered lump, so every community must be connected
      val config    = GraphRAGConfig(minCommunitySize = 1, maxCommunityLevels = 5)
      val hierarchy = detect(graph, config)
      withClue(s"seed $seed: ") {
        hierarchy.levels.foreach { level =>
          level.flatMap(_.nodeIds).sorted shouldBe ids
          level.foreach { c =>
            connected(c.nodeIds, graph) shouldBe true
            c.edgeCount shouldBe graph.edges.count(e => c.nodeIds(e.source) && c.nodeIds(e.target))
          }
        }
        hierarchy.levels.zip(hierarchy.levels.tail).foreach { case (children, parents) =>
          val byId = parents.map(p => p.id -> p).toMap
          parents.size should be < children.size
          children.foreach(c => c.nodeIds.subsetOf(byId(c.parentCommunityId.get).nodeIds) shouldBe true)
        }
        hierarchy.topLevel.forall(_.parentCommunityId.isEmpty) shouldBe true
        detect(graph.copy(edges = random.shuffle(graph.edges)), config) shouldBe hierarchy
      }
    }
  }

  /** Twelve paired cliques as above, plus a linked pair of nodes too small to be a community of three. */
  private def pairedCliquesAndStragglers: Graph = {
    val groups = (0 until 12).map(g => (0 until 6).map(i => f"g$g%02d-$i"))
    val within = groups.grouped(2).flatMap(pair => pair(0).zip(pair(1)).take(4))
    graphOf(groups.flatten ++ Seq("yan", "zed"), groups.flatMap(clique) ++ within :+ ("yan" -> "zed"))
  }

  test("a minCommunitySize larger than the first round's groups folds them, so no node is left unclustered") {
    val groups = (0 until 20).map(g => (0 until 4).map(i => f"g$g%02d-$i"))
    val ring   = groups.indices.map(g => groups(g).last -> groups((g + 1) % groups.size).head)
    val path   = (0 until 100).map(i => f"p$i%03d")
    val cases = Seq(
      (graphOf(groups.flatten, groups.flatMap(clique) ++ ring), 5, groups.flatten.toSet),
      (graphOf(path, path.zip(path.tail)), 3, path.toSet)
    )
    cases.foreach { case (graph, minSize, all) =>
      val hierarchy = detect(graph, GraphRAGConfig(minCommunitySize = minSize))
      hierarchy.levels.foreach { level =>
        level.flatMap(_.nodeIds).toSet shouldBe all
        level.foreach { community =>
          community.summary shouldBe None // no unclustered lump
          community.nodeIds.size should be >= minSize
        }
      }
    }
  }

  test("unclustered nodes stay listed, and are not summarised by the model, at the parent levels too") {
    val llm = new RecordingLLM
    val hierarchy = ragOver(pairedCliquesAndStragglers, GraphRAGConfig(minCommunitySize = 3), llm)
      .summarizeCommunities()
      .toOption
      .get

    hierarchy.levels.size should be > 1
    hierarchy.levels.foreach { level =>
      val lump = level.find(_.nodeIds("zed")).get
      lump.nodeIds shouldBe Set("yan", "zed")
      lump.summary.get should include("not summarised")
    }
    llm.promptsFor("Summarize the graph community").filter(_.contains("zed")) shouldBe empty
  }

  test("a community that is the same at two levels is read once by every search") {
    val llm = new RecordingLLM
    // the lone clique has no neighbour to join, so it is a community of both levels
    val lone  = (0 until 6).map(i => s"lone-$i")
    val base  = pairedCliquesAndStragglers
    val graph = graphOf(base.nodes.keys ++ lone, base.edges.map(e => e.source -> e.target) ++ clique(lone))
    val rag   = ragOver(graph, GraphRAGConfig(minCommunitySize = 3), llm)

    rag.detectCommunities().toOption.get.allCommunities.count(_.nodeIds == lone.toSet) shouldBe 2
    val ranked = rag.globalSearch("Which team?", topK = 100).toOption.get.rankedCommunities.map(_._1.nodeIds)
    ranked should contain(lone.toSet)
    ranked.distinct shouldBe ranked

    val local = rag.localSearch("Who works with lone-1?").toOption.get.supportingCommunities.map(_.nodeIds)
    local.count(_ == lone.toSet) shouldBe 1
    val hit    = HybridSearchResult("c1", "a chunk", 0.9, metadata = Map("entityId" -> "lone-1"))
    val hybrid = rag.hybridSearch("Who works with them?", Seq(hit)).toOption.get.communities.map(_.nodeIds)
    hybrid shouldBe Seq(lone.toSet)
  }

  private def connected(ids: Set[String], graph: Graph): Boolean = {
    @annotation.tailrec
    def reach(frontier: Set[String], seen: Set[String]): Set[String] =
      if (frontier.isEmpty) seen
      else {
        val next = graph.edges.flatMap { e =>
          Option.when(frontier(e.source))(e.target) ++ Option.when(frontier(e.target))(e.source)
        }.toSet
        val fresh = next.intersect(ids) -- seen
        reach(fresh, seen ++ fresh)
      }
    reach(Set(ids.head), Set(ids.head)) == ids
  }
}
