package org.llm4s.knowledgegraph.extraction

import org.llm4s.knowledgegraph.{ Edge, Graph, Node, PromptFence }
import org.llm4s.error.LLMError
import org.llm4s.llmconnect.{ JsonReply, LLMClient }
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, ResponseFormat, SystemMessage, UserMessage }
import org.llm4s.syntax.toResult
import org.llm4s.types.Result
import org.llm4s.util.BoundedJson
import org.slf4j.LoggerFactory

import scala.util.Try

/**
 * Links and deduplicates entities across a knowledge graph.
 *
 * Performs two passes:
 *  1. Deterministic same-name merging: nodes with the same label and normalized name
 *     property are merged, with edges rewritten to point at the surviving node.
 *  2. LLM-assisted disambiguation (optional): ambiguous clusters (e.g., "Jobs" vs
 *     "Steve Jobs") are sent to the LLM to confirm or reject merges.
 *
 * How nodes merge (#2967):
 *  - A blank or missing `name` is no name: such a node is keyed by its id, so it merges with nothing by name.
 *  - The surviving (canonical) id is one of `preferredIds` when the group has one (the ids of a graph built earlier, so
 *    adding documents never renames a node that already exists), else the smallest id in the deterministic pass and
 *    the longest name (then the smallest id) in the model-driven one.
 *  - The canonical node's properties win; a property the canonical node lacks is taken from the others, in id order.
 *    Each value dropped because the merged nodes disagreed is logged at DEBUG and, from [[linkTracked]], reported as a
 *    [[PropertyConflict]] in [[SourceTrackedGraph.propertyConflicts]] (#3335).
 *  - Confirmed model merges are grouped transitively (`A = B` and `B = C` merge all three), and each group is merged
 *    once against the current graph.
 *  - After rewriting, edges are one per (source, target, relationship), their properties merged as nodes' are. A
 *    self-loop the rewrite created is dropped; one that was in the graph is kept.
 *
 * @example
 * {{{
 * // Deterministic linking only
 * val linker = new EntityLinker(None)
 * val deduped = linker.link(graphWithDuplicates)
 *
 * // With LLM-assisted disambiguation
 * val smartLinker = new EntityLinker(Some(llmClient))
 * val result = smartLinker.link(graphWithAmbiguousEntities)
 * }}}
 *
 * Model-driven disambiguation scales and degrades (#2978): candidates come from a token index (two nodes of one label
 * pair when one name's words are all among the other's, so "Jobs" pairs with "Steve Jobs" but "al" not with "Alice"),
 * at most `maxCandidates` of them, asked about `batchSize` pairs per call. A provider error or an unreadable reply
 * skips that batch's merges and is counted in the [[LinkingReport]]; the deterministic result always stands.
 *
 * @param llmClient Optional LLM client for disambiguation. If None, only deterministic merging is performed.
 * @param maxCandidates The most candidate pairs sent to the model, in label then id order; the rest are counted as
 *                      skipped in the report
 * @param batchSize The most pairs in one disambiguation call
 */
class EntityLinker(
  llmClient: Option[LLMClient] = None,
  maxCandidates: Int = EntityLinker.DefaultMaxCandidates,
  batchSize: Int = EntityLinker.DefaultBatchSize
) {
  private val logger = LoggerFactory.getLogger(getClass)

  /**
   * Links (deduplicates) entities in the given graph.
   *
   * @param graph The graph whose entities should be linked
   * @return A new graph with duplicate entities merged and edges rewritten
   */
  def link(graph: Graph): Result[Graph] = linkWithReport(graph).map(_._1)

  /** [[link]], with a [[LinkingReport]] of what each pass did and what disambiguation could not do (#2978). */
  def linkWithReport(graph: Graph): Result[(Graph, LinkingReport)] =
    linkWithMapping(graph, Set.empty).map { case (g, _, _, report) => (g, report) }

  /**
   * Links entities in a SourceTrackedGraph, updating provenance mappings to reflect merges.
   *
   * Every merge, deterministic or model-driven, moves the removed node's sources to the node it merged into, and an
   * edge's sources are the union over every edge rewritten onto it (#2967, #2962).
   *
   * @param tracked The source-tracked graph to link
   * @param preferredIds Ids that stay canonical when they merge with others, such as the node ids of a graph built
   *                     before; adding documents then never renames a node that already exists
   * @return A new SourceTrackedGraph with entities linked, provenance updated, and each property value the merges
   *         dropped appended to its `propertyConflicts` (#3335)
   */
  def linkTracked(tracked: SourceTrackedGraph, preferredIds: Set[String] = Set.empty): Result[SourceTrackedGraph] =
    linkTrackedWithReport(tracked, preferredIds).map(_._1)

  /** [[linkTracked]], with a [[LinkingReport]] of what each pass did and what disambiguation could not do (#2978). */
  def linkTrackedWithReport(
    tracked: SourceTrackedGraph,
    preferredIds: Set[String] = Set.empty
  ): Result[(SourceTrackedGraph, LinkingReport)] =
    linkWithMapping(tracked.graph, preferredIds).map { case (finalGraph, idMapping, conflicts, report) =>
      def canonical(id: String): String = idMapping.getOrElse(id, id)

      val newNodeSources: Map[String, Set[String]] =
        tracked.nodeSources.toSeq.groupMapReduce { case (id, _) => canonical(id) }(_._2)(_ ++ _)

      val newEdgeSources: Map[(String, String, String), Set[String]] =
        tracked.edgeSources.toSeq
          .flatMap { case ((src, tgt, rel), srcs) =>
            val key = (canonical(src), canonical(tgt), rel)
            // A self-loop the merge created is no longer an edge of the graph
            if (src != tgt && key._1 == key._2) None else Some(key -> srcs)
          }
          .groupMapReduce(_._1)(_._2)(_ ++ _)

      val linked = tracked
        .withGraph(finalGraph)
        .withUpdatedNodeSources(newNodeSources)
        .withUpdatedEdgeSources(newEdgeSources)
        .withPropertyConflicts(tracked.propertyConflicts ++ conflicts)
      (linked, report)
    }

  /**
   * Both passes, returning every removed id mapped to the id it ends up merged into, the property conflicts of both
   * passes' merges, in order, and the report.
   */
  private def linkWithMapping(
    graph: Graph,
    preferredIds: Set[String]
  ): Result[(Graph, Map[String, String], List[PropertyConflict], LinkingReport)] = {
    val (afterDeterministic, deterministic, deterministicConflicts) = deterministicMergeTracked(graph, preferredIds)
    val base = LinkingReport.empty.copy(deterministicMerges = deterministic.size)
    val (finalGraph, modelMapping, modelConflicts, report) = llmClient match {
      case Some(client) => llmDisambiguate(afterDeterministic, client, preferredIds, base)
      case None         => (afterDeterministic, Map.empty[String, String], Nil, base)
    }
    val composed = deterministic.map { case (old, mid) => old -> modelMapping.getOrElse(mid, mid) } ++
      modelMapping.filterNot { case (id, _) => deterministic.contains(id) }
    Right((finalGraph, composed, deterministicConflicts ++ modelConflicts, report))
  }

  /** A merged graph, every removed id mapped to its canonical id, and the property values the merges dropped. */
  private type Merged = (Graph, Map[String, String], List[PropertyConflict])

  /**
   * Deterministic merge: groups nodes by (label, normalized name) and merges duplicates.
   * Returns the merged graph. Delegates to [[deterministicMergeWithMapping]] internally.
   */
  private[extraction] def deterministicMerge(graph: Graph): Graph =
    deterministicMergeWithMapping(graph)._1

  /**
   * Deterministic merge that also returns the old-ID → canonical-ID mapping.
   *
   * The canonical node of a group is a `preferredIds` member when there is one, else the smallest id, so the choice
   * does not depend on Map iteration order.
   *
   * @return (merged graph, Map[oldId -> canonicalId])
   */
  private[extraction] def deterministicMergeWithMapping(
    graph: Graph,
    preferredIds: Set[String] = Set.empty
  ): (Graph, Map[String, String]) = {
    val (merged, mapping, _) = deterministicMergeTracked(graph, preferredIds)
    (merged, mapping)
  }

  private def deterministicMergeTracked(graph: Graph, preferredIds: Set[String]): Merged = {
    val groups = graph.nodes.values.toList.groupBy(nodeKey).values.toList
    mergeGroups(graph, groups.map(g => chooseCanonical(g, preferredIds, byLongestName = false)))
  }

  /** Orders a group with its canonical node first. */
  private def chooseCanonical(group: List[Node], preferredIds: Set[String], byLongestName: Boolean): List[Node] = {
    val sorted = group.sortBy(_.id)
    val canonical = sorted.filter(n => preferredIds.contains(n.id)) match {
      case preferred if preferred.nonEmpty => preferred.head
      case _ if byLongestName              => sorted.maxBy(n => nodeName(n).length) // maxBy keeps the first maximum
      case _                               => sorted.head
    }
    canonical :: sorted.filterNot(_.id == canonical.id)
  }

  /**
   * Merges each group (canonical node first) into its canonical node, against the current graph, and rewrites the
   * edges. Returns the graph, every removed id mapped to its canonical id, and each property value a merge dropped
   * because the nodes disagreed (one [[PropertyConflict]] per canonical node and key, ordered by canonical id, then key, so the order does not
   * depend on Map iteration order).
   */
  private def mergeGroups(graph: Graph, groups: List[List[Node]]): Merged = {
    val merging                      = groups.filter(_.size > 1)
    val mapping: Map[String, String] = merging.flatMap(g => g.tail.map(_.id -> g.head.id)).toMap
    if (mapping.isEmpty) (graph.copy(edges = EntityLinker.rewriteEdges(graph.edges, Map.empty)), Map.empty, Nil)
    else {
      val merged = merging.map { g =>
        val current = g.flatMap(n => graph.nodes.get(n.id))
        val keep    = current.head
        val (props, dropped) =
          current.tail.foldLeft((keep.properties, Map.empty[String, Map[String, ujson.Value]])) {
            case ((acc, droppedByKey), other) =>
              val conflicting = other.properties.keySet.filter(k => acc.get(k).exists(_ != other.properties(k)))
              if (conflicting.nonEmpty)
                logger.debug(
                  s"Merging ${other.id} into ${keep.id}: kept ${keep.id}'s value of ${conflicting.toSeq.sorted.mkString(", ")}"
                )
              val updated = conflicting.foldLeft(droppedByKey) { (d, k) =>
                d.updated(k, d.getOrElse(k, Map.empty) + (other.id -> other.properties(k)))
              }
              (other.properties ++ acc, updated)
          }
        val conflicts = dropped.toList.sortBy(_._1).map { case (k, values) =>
          PropertyConflict(keep.id, k, props(k), values)
        }
        (keep.id -> keep.copy(properties = props), conflicts)
      }
      val nodes = (graph.nodes -- mapping.keys) ++ merged.map(_._1)
      (
        Graph(nodes, EntityLinker.rewriteEdges(graph.edges, mapping)),
        mapping,
        merged.flatMap(_._2).sortBy(c => (c.canonicalId, c.key))
      )
    }
  }

  /**
   * Builds a canonical key for a node: (lowercased label, normalized name property). A node without a non-blank
   * "name" is keyed by its own id, in a separate variant, so it never shares a key with a named node (an id `alice`
   * is not the name "Alice") and merges with nothing (#2967).
   */
  private def nodeKey(node: Node): (String, Either[String, String]) =
    (node.label.toLowerCase, givenName(node).toRight(node.id))

  /**
   * Normalizes a name for comparison: lowercase, trim, collapse whitespace.
   */
  private[extraction] def normalizeName(name: String): String =
    name.trim.toLowerCase.replaceAll("\\s+", " ")

  /**
   * LLM-assisted disambiguation for ambiguous entity clusters: the candidates, capped, asked about in batches. A batch
   * whose call fails or whose reply cannot be read merges nothing; every confirmed pair, from every batch, is merged
   * once, transitively.
   */
  private def llmDisambiguate(
    graph: Graph,
    client: LLMClient,
    preferredIds: Set[String],
    report: LinkingReport
  ): (Graph, Map[String, String], List[PropertyConflict], LinkingReport) = {
    val all        = findDisambiguationCandidates(graph)
    val candidates = all.take(math.max(0, maxCandidates))
    if (all.size > candidates.size)
      logger.warn(s"Disambiguation asks about ${candidates.size} of ${all.size} candidate pairs (maxCandidates)")
    val batches = candidates.grouped(math.max(1, batchSize)).toList
    val outcomes = batches.map { batch =>
      client
        .complete(
          Conversation(
            messages = List(
              SystemMessage(
                "You are an entity disambiguation assistant. Determine whether entity pairs refer to the same real-world entity."
              ),
              UserMessage(buildDisambiguationPrompt(batch))
            )
          ),
          EntityLinker.Options
        )
        .map(completion => confirmedPairs(completion.content, batch))
    }
    val confirmed = outcomes.flatMap(_.toOption.flatMap(_.toOption)).flatten
    val failed    = outcomes.flatMap(_.left.toOption)
    failed.foreach(e => logger.warn(s"A disambiguation call failed; its pairs are not merged: ${e.message}"))
    val groups = EntityLinker.components(confirmed.map { case (a, b) => (a.id, b.id) }).map { ids =>
      chooseCanonical(ids.toList.flatMap(graph.nodes.get), preferredIds, byLongestName = true)
    }
    val (merged, mapping, conflicts) = mergeGroups(graph, groups)
    val updated = report.copy(
      candidatePairs = all.size,
      candidatesSkipped = all.size - candidates.size,
      batches = batches.size,
      failedBatches = failed,
      malformedBatches = outcomes.count(_.exists(_.isLeft)),
      modelMerges = mapping.size
    )
    (merged, mapping, conflicts, updated)
  }

  /**
   * Finds pairs of nodes with the same label that might refer to the same entity: one's name's words are all among
   * the other's (#2978). Each node is checked only against the nodes that share its rarest word, so the search is
   * not quadratic in the graph. Pairs are in label order, then by the first node's id, then the second's.
   */
  private[extraction] def findDisambiguationCandidates(graph: Graph): List[(Node, Node)] = {
    val named = graph.nodes.values.toList.flatMap(n => givenName(n).map(name => (n, name, EntityLinker.words(name))))
    named
      .groupBy(_._1.label.toLowerCase)
      .toList
      .sortBy(_._1)
      .flatMap { case (_, nodes) =>
        val index: Map[String, List[(Node, String, Set[String])]] =
          nodes.flatMap(entry => entry._3.map(_ -> entry)).groupMap(_._1)(_._2)
        nodes
          .filter(_._3.nonEmpty)
          .flatMap { case (a, nameA, wordsA) =>
            val rarest = wordsA.minBy(w => (index(w).size, w))
            index(rarest).collect {
              case (b, nameB, wordsB) if b.id != a.id && nameA != nameB && wordsA.subsetOf(wordsB) =>
                if (a.id < b.id) (a, b) else (b, a)
            }
          }
          .distinctBy { case (a, b) => (a.id, b.id) }
          .sortBy { case (a, b) => (a.id, b.id) }
      }
  }

  /** The normalized `name` property, when it is a non-blank string. */
  private def givenName(node: Node): Option[String] =
    node.properties.get("name").collect { case ujson.Str(s) if s.trim.nonEmpty => normalizeName(s) }

  /** The normalized `name` property, or the normalized id when the name is missing, not a string, or blank. */
  private def nodeName(node: Node): String =
    givenName(node).getOrElse(normalizeName(node.id))

  private def buildDisambiguationPrompt(candidates: List[(Node, Node)]): String = {
    val pairs = candidates.zipWithIndex.map { case ((a, b), idx) =>
      s"""Pair ${idx + 1}:
         |  Entity A: "${nodeName(a)}" (type: ${a.label}, id: ${a.id})
         |  Entity B: "${nodeName(b)}" (type: ${b.label}, id: ${b.id})""".stripMargin
    }

    // Names, labels and ids come from documents: fenced, so a name cannot steer the merges (#2982)
    PromptFence.render(
      """For each pair of entities in the block below, determine if they refer to the same real-world entity.

Respond in strict JSON format:
{"merges": [{"pair": 1, "merge": true}, {"pair": 2, "merge": false}]}""",
      Seq("Entity pairs:" -> pairs.mkString("\n\n"))
    )
  }

  /**
   * The pairs a disambiguation reply confirms, or a `Left` when the reply is not a JSON object with a `merges` array.
   * Within the array each element is read on its own, so a malformed one is skipped (with a warning) and the others
   * still count (#2967).
   */
  private def confirmedPairs(reply: String, candidates: List[(Node, Node)]): Either[String, List[(Node, Node)]] =
    // The reply is model output: a document nested more than 512 levels deep is refused before it is parsed (#1562)
    BoundedJson
      .read(JsonReply.extractOf(reply, '{'))
      .flatMap(json => Try(json("merges").arr.toList).toResult) match {
      case Left(error) =>
        logger.warn(s"Failed to parse a disambiguation reply; its pairs are not merged: ${error.message}")
        Left(error.message)
      case Right(elements) =>
        Right(elements.flatMap { m =>
          Try((m("pair").num.toInt - 1, m("merge").bool)).toOption match {
            case Some((idx, true)) if idx >= 0 && idx < candidates.size => Some(candidates(idx))
            case Some(_)                                                => None
            case None =>
              logger.warn(s"Skipping a malformed disambiguation element: ${m.toString.take(200)}")
              None
          }
        })
    }
}

/**
 * What [[EntityLinker]] did (#2978).
 *
 * @param deterministicMerges Nodes removed by same-name merging
 * @param candidatePairs Disambiguation candidate pairs found
 * @param candidatesSkipped Candidate pairs past `maxCandidates`, never asked about
 * @param batches Disambiguation calls made
 * @param failedBatches The provider error of each call that failed; its pairs were not merged
 * @param malformedBatches Calls whose reply could not be read; their pairs were not merged
 * @param modelMerges Nodes removed by model-confirmed merges
 */
final case class LinkingReport(
  deterministicMerges: Int,
  candidatePairs: Int,
  candidatesSkipped: Int,
  batches: Int,
  failedBatches: Seq[LLMError],
  malformedBatches: Int,
  modelMerges: Int
) {

  /** Whether disambiguation did all it was asked: every candidate asked about, every reply read. */
  def complete: Boolean = candidatesSkipped == 0 && failedBatches.isEmpty && malformedBatches == 0
}

object LinkingReport {

  /** Nothing done. */
  val empty: LinkingReport = LinkingReport(0, 0, 0, 0, Seq.empty, 0, 0)
}

object EntityLinker {

  /** The default of `maxCandidates`. */
  val DefaultMaxCandidates: Int = 200

  /** The default of `batchSize`. */
  val DefaultBatchSize: Int = 25

  private[extraction] val Options: CompletionOptions =
    CompletionOptions(temperature = Some(0.0)).withResponseFormat(ResponseFormat.Json)

  /** A normalized name's words: runs of letters and digits. */
  private[extraction] def words(name: String): Set[String] =
    name.split("""[^\p{L}\p{N}]+""").iterator.filter(_.nonEmpty).toSet

  /** The connected components of the pairs, each as a set of ids (union-find with path compression). */
  private[extraction] def components(pairs: List[(String, String)]): List[Set[String]] = {
    val parent = scala.collection.mutable.Map.empty[String, String]
    def find(x: String): String = {
      val p = parent.getOrElseUpdate(x, x)
      if (p == x) x
      else {
        val root = find(p)
        parent(x) = root
        root
      }
    }
    pairs.foreach { case (a, b) =>
      val (ra, rb) = (find(a), find(b))
      if (ra != rb) parent(ra) = rb
    }
    parent.keys.toList.groupBy(find).values.map(_.toSet).toList
  }

  /**
   * Rewrites edge endpoints through `mapping`, drops the self-loops the rewrite created (an edge that already was a
   * self-loop stays), and keeps one edge per (source, target, relationship), in first-seen order, its properties
   * merged with the first edge's winning.
   */
  private[extraction] def rewriteEdges(edges: List[Edge], mapping: Map[String, String]): List[Edge] = {
    val rewritten = edges.flatMap { e =>
      val src = mapping.getOrElse(e.source, e.source)
      val tgt = mapping.getOrElse(e.target, e.target)
      if (e.source != e.target && src == tgt) None else Some(e.copy(source = src, target = tgt))
    }
    val merged = scala.collection.mutable.LinkedHashMap.empty[(String, String, String), Edge]
    rewritten.foreach { e =>
      val key = (e.source, e.target, e.relationship)
      merged.get(key) match {
        case Some(first) => merged(key) = first.copy(properties = e.properties ++ first.properties)
        case None        => merged(key) = e
      }
    }
    merged.values.toList
  }
}
