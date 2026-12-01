package org.llm4s.knowledgegraph.extraction

import org.llm4s.knowledgegraph.{ Edge, Graph, Node, PromptFence }
import org.llm4s.knowledgegraph.storage.GraphTraversal
import org.llm4s.llmconnect.JsonReply
import org.llm4s.types.Result
import org.llm4s.error.ProcessingError
import org.llm4s.util.{ BoundedJson, Redaction }
import org.slf4j.LoggerFactory

/**
 * A graph read from a model's reply, and a description of each element the parser dropped or repaired.
 *
 * @param graph   The nodes and edges that could be read, every edge joining two of the nodes
 * @param dropped One line per element dropped or repaired, such as `edge 3 (a -[KNOWS]-> ghost): its target is not a
 *                node`; it names ids and positions, never property values
 */
final private[extraction] case class ParsedGraph(graph: Graph, dropped: Seq[String]) {

  /**
   * This graph with the prompt fence's escaping undone in its ids, labels, relationship types and string values: the
   * document reached the model fenced, so a reply can echo `AT&amp;T` for `AT&T` (#2982). Unchanged when `original`
   * itself holds an escape sequence.
   */
  def unescaped(original: String): ParsedGraph = {
    def u(s: String): String = PromptFence.unescape(s, original)
    def value(v: ujson.Value): ujson.Value = v match {
      case ujson.Str(s) => ujson.Str(u(s))
      case ujson.Arr(a) => ujson.Arr.from(a.map(value))
      case ujson.Obj(o) => ujson.Obj.from(o.map { case (k, x) => u(k) -> value(x) })
      case other        => other
    }
    def props(p: Map[String, ujson.Value]): Map[String, ujson.Value] = p.map { case (k, v) => u(k) -> value(v) }
    val nodes = graph.nodes.values.map(n => u(n.id) -> Node(u(n.id), u(n.label), props(n.properties))).toMap
    val edges = graph.edges.map(e => Edge(u(e.source), u(e.target), u(e.relationship), props(e.properties)))
    copy(graph = Graph(nodes, edges))
  }
}

/**
 * Shared utility for parsing LLM JSON output into a [[org.llm4s.knowledgegraph.Graph Graph]].
 *
 * Both [[FreeFormExtractor]] and [[SchemaGuidedExtractor]] produce the same JSON structure from the LLM. This object
 * centralises the parsing so it is not duplicated.
 *
 * The parser is tolerant (#2978): one imperfect element does not lose the rest of the reply.
 *  - The JSON object is found inside a code fence or prose, as `JsonReply` finds JSON for structured output.
 *  - A numeric `id`, `source` or `target` is read as its text; `"properties": null`, or properties that are not an
 *    object, are empty properties; a missing or null `nodes` or `edges` is an empty list, when the other is there.
 *  - A node without an id or a label, an edge without a source, target or relationship, an edge whose source or
 *    target is not a node, and an element that is not an object are dropped and reported.
 *  - Two nodes with one id are merged: the first's label and property values win, the second's other properties are
 *    added, and the merge is reported.
 *
 * Only a reply that holds no JSON object with a `nodes` or `edges` key, or whose `nodes` or `edges` is neither an array
 * nor null, is a `Left`: a malformed reply, which an extractor asks the model to correct once.
 */
private[extraction] object GraphJsonParser {
  private val logger = LoggerFactory.getLogger(getClass)

  /** How much of a reply a failure's ERROR line shows. */
  private val MaxLoggedReplyChars = 512

  /**
   * The reply as a failure logs it. The reply is model output - it can be megabytes, and it echoes the
   * documents the graph was extracted from - so the log line carries its first [[MaxLoggedReplyChars]]
   * and the full length, never the whole reply (#1635).
   */
  private def preview(reply: String): String = Redaction.safeBody(reply, MaxLoggedReplyChars)

  /** [[parseTolerant]]'s graph. */
  def parse(jsonStr: String, errorCode: String): Result[Graph] = parseTolerant(jsonStr, errorCode).map(_.graph)

  /**
   * Parses a model's reply into a graph, dropping what cannot be read.
   *
   * Expected JSON structure:
   * {{{
   * {
   *   "nodes": [{"id": "...", "label": "...", "properties": {...}}],
   *   "edges": [{"source": "...", "target": "...", "relationship": "...", "properties": {...}}]
   * }
   * }}}
   *
   * @param jsonStr   Raw string returned by the LLM (may contain ```json fences or prose)
   * @param errorCode Error code used in [[org.llm4s.error.ProcessingError ProcessingError]] on failure
   * @return The graph and what was dropped, or a [[org.llm4s.error.ProcessingError ProcessingError]] for a malformed
   *         reply
   */
  def parseTolerant(jsonStr: String, errorCode: String): Result[ParsedGraph] =
    // The reply is model output: a document nested more than 512 levels deep is refused before it is parsed, since
    // a value that deep overflows the stack of whatever renders it (#1562)
    BoundedJson.read(JsonReply.extractOf(jsonStr, '{')) match {
      case Left(error) =>
        logger.error(s"Failed to parse graph JSON: ${preview(jsonStr)}")
        Left(ProcessingError(errorCode, s"Failed to parse LLM output as graph: ${error.message}"))
      case Right(json) =>
        // An object with neither key is not a graph: it is the reply's wrong JSON, or a fragment of prose
        json.objOpt.filter(f => f.contains("nodes") || f.contains("edges")).map { fields =>
          (list(fields, "nodes"), list(fields, "edges"))
        } match {
          case Some((Some(nodes), Some(edges))) => Right(build(nodes, edges))
          case found =>
            logger.error(s"Failed to extract graph structure from JSON: ${preview(jsonStr)}")
            val why =
              if (found.isEmpty) "JSON must be an object containing 'nodes' and 'edges' fields"
              else "Failed to extract graph structure: 'nodes' and 'edges' must each be an array"
            Left(ProcessingError(errorCode, why))
        }
    }

  /** The array under `key`: empty when it is absent or null, `None` when it is something else. */
  private def list(fields: collection.Map[String, ujson.Value], key: String): Option[Seq[ujson.Value]] =
    fields.get(key) match {
      case None | Some(ujson.Null) => Some(Seq.empty)
      case Some(ujson.Arr(items))  => Some(items.toSeq)
      case Some(_)                 => None
    }

  /** A non-blank string, or a number as its text (a whole number without a decimal point). */
  private def idOf(value: Option[ujson.Value]): Option[String] = value.collect {
    case ujson.Str(s) if s.trim.nonEmpty           => s
    case ujson.Num(n) if n.isWhole && n.abs < 1e15 => n.toLong.toString
    case ujson.Num(n)                              => n.toString
  }

  private def properties(value: Option[ujson.Value]): Option[Map[String, ujson.Value]] = value match {
    case None | Some(ujson.Null) => Some(Map.empty)
    case Some(ujson.Obj(o))      => Some(o.toMap)
    case Some(_)                 => None
  }

  /** An id as a report line shows it: ids are model text, so a long one is cut. */
  private def short(id: String): String = if (id.length <= 60) id else id.take(60) + "..."

  private def build(nodeValues: Seq[ujson.Value], edgeValues: Seq[ujson.Value]): ParsedGraph = {
    val dropped = Seq.newBuilder[String]
    val nodes   = scala.collection.mutable.LinkedHashMap.empty[String, Node]

    nodeValues.zipWithIndex.foreach { case (value, i) =>
      value.objOpt match {
        case None => dropped += s"node ${i + 1}: not an object"
        case Some(o) =>
          (idOf(o.get("id")), o.get("label").collect { case ujson.Str(s) if s.trim.nonEmpty => s }) match {
            case (None, _)        => dropped += s"node ${i + 1}: no id"
            case (Some(id), None) => dropped += s"node ${i + 1} (${short(id)}): no label"
            case (Some(id), Some(label)) =>
              val props = properties(o.get("properties")).getOrElse {
                dropped += s"node ${i + 1} (${short(id)}): properties are not an object; read as none"
                Map.empty[String, ujson.Value]
              }
              nodes.get(id) match {
                case Some(first) =>
                  dropped += s"node ${i + 1} (${short(id)}): repeats an earlier node's id; merged into it"
                  nodes(id) = first.copy(properties = props ++ first.properties)
                case None => nodes(id) = Node(id, label, props)
              }
          }
      }
    }

    val edges = edgeValues.zipWithIndex.flatMap { case (value, i) =>
      value.objOpt match {
        case None =>
          dropped += s"edge ${i + 1}: not an object"
          None
        case Some(o) =>
          val source = idOf(o.get("source"))
          val target = idOf(o.get("target"))
          val rel    = o.get("relationship").collect { case ujson.Str(s) => s }
          val name =
            s"edge ${i + 1} (${source.fold("?")(short)} -[${rel.fold("?")(short)}]-> ${target.fold("?")(short)})"
          (source, target, rel) match {
            // No store accepts an edge with a blank relationship type (#3334)
            case (Some(s), Some(t), Some(r)) if GraphTraversal.checkRelationshipType(r).isRight =>
              if (!nodes.contains(s)) {
                dropped += s"$name: its source is not a node"
                None
              } else if (!nodes.contains(t)) {
                dropped += s"$name: its target is not a node"
                None
              } else {
                val props = properties(o.get("properties")).getOrElse {
                  dropped += s"$name: properties are not an object; read as none"
                  Map.empty[String, ujson.Value]
                }
                Some(Edge(s, t, r, props))
              }
            case (Some(_), Some(_), _) =>
              dropped += s"$name: no relationship type"
              None
            case _ =>
              dropped += s"$name: no source or target"
              None
          }
      }
    }

    val report = dropped.result()
    if (report.nonEmpty)
      logger.warn(
        s"Dropped or repaired ${report.size} element(s) of an extraction reply: ${report.take(5).mkString("; ")}" +
          (if (report.size > 5) s"; and ${report.size - 5} more" else "")
      )
    ParsedGraph(Graph(nodes.toMap, edges.toList), report)
  }
}
