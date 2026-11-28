package org.llm4s.knowledgegraph.extraction

import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.knowledgegraph.storage.GraphTraversal
import org.llm4s.syntax.toResult
import org.llm4s.types.Result
import org.llm4s.error.ProcessingError
import org.llm4s.util.{ BoundedJson, Redaction }
import org.slf4j.LoggerFactory

/**
 * Shared utility for parsing LLM JSON output into a [[org.llm4s.knowledgegraph.Graph Graph]].
 *
 * Both [[KnowledgeGraphGenerator]] and [[SchemaGuidedExtractor]] produce the same
 * JSON structure from the LLM. This object centralises the parsing and validation
 * logic so it is not duplicated.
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

  /**
   * Parses a JSON string (optionally wrapped in a markdown code fence) into a [[org.llm4s.knowledgegraph.Graph Graph]].
   *
   * Expected JSON structure:
   * {{{
   * {
   *   "nodes": [{"id": "...", "label": "...", "properties": {...}}],
   *   "edges": [{"source": "...", "target": "...", "relationship": "...", "properties": {...}}]
   * }
   * }}}
   *
   * An edge whose `relationship` is empty or whitespace-only is dropped, with a WARN line, because no store accepts
   * one (#3334).
   *
   * @param jsonStr   Raw string returned by the LLM (may contain ```json fences)
   * @param errorCode Error code used in [[org.llm4s.error.ProcessingError ProcessingError]] on failure
   * @return The parsed and integrity-validated [[org.llm4s.knowledgegraph.Graph Graph]], or a [[org.llm4s.error.ProcessingError ProcessingError]]
   */
  def parse(jsonStr: String, errorCode: String): Result[Graph] = {
    val cleanJson = jsonStr.trim
      .stripPrefix("```json")
      .stripPrefix("```")
      .stripSuffix("```")
      .trim

    // Parse JSON and map parsing errors to ProcessingError without throwing. The text is model
    // output, so a document nested more than 512 levels deep is refused before it is parsed: a
    // value that deep overflows the stack of whatever renders it (#1562).
    val parsedJsonResult = BoundedJson.read(cleanJson).left.map { error =>
      logger.error(s"Failed to parse graph JSON: ${preview(cleanJson)}", error)
      ProcessingError(errorCode, s"Failed to parse LLM output as graph: ${error.message}")
    }

    parsedJsonResult.flatMap { json =>
      // Ensure the JSON is an object with the required top-level fields. A model can answer with
      // any JSON value, and `json.obj` throws for all but an object, which the parse's `Try` does
      // not cover, so read it as an `Option`.
      if (!json.objOpt.exists(fields => fields.contains("nodes") && fields.contains("edges"))) {
        Left(ProcessingError(errorCode, "JSON must be an object containing 'nodes' and 'edges' fields"))
      } else {
        // Guard the field extraction/construction so we return a ProcessingError
        // instead of throwing exceptions for malformed or missing fields.
        scala.util
          .Try {
            val nodes = json("nodes").arr
              .map { n =>
                val id    = n("id").str
                val label = n("label").str
                val props = if (n.obj.contains("properties")) {
                  n("properties").obj.toMap
                } else {
                  Map.empty[String, ujson.Value]
                }
                Node(id, label, props)
              }
              .map(n => n.id -> n)
              .toMap

            val edges = json("edges").arr.map { e =>
              val source = e("source").str
              val target = e("target").str
              val rel    = e("relationship").str
              val props = if (e.obj.contains("properties")) {
                e("properties").obj.toMap
              } else {
                Map.empty[String, ujson.Value]
              }
              Edge(source, target, rel, props)
            }.toList

            // No store accepts an edge with a blank relationship type (#3334); a model that answers with one has named
            // no relationship, so the edge is dropped rather than failing the store write after the nodes are in.
            val (blank, typed) = edges.partition(e => GraphTraversal.checkRelationshipType(e.relationship).isLeft)
            if (blank.nonEmpty)
              logger.warn(s"Dropped ${blank.size} extracted edge(s) with an empty or whitespace-only relationship type")

            Graph(nodes, typed)
          }
          .toResult
          .left
          .map { error =>
            // the reply as received, not the parsed value re-rendered: rendering it costs as much as
            // it is long, only to be cut to a preview
            logger.error(s"Failed to extract graph structure from JSON: ${preview(cleanJson)}", error)
            ProcessingError(errorCode, s"Failed to extract graph structure: ${error.message}")
          }
          .flatMap { graph =>
            // Validate graph integrity at extraction boundary
            graph.validate().map(_ => graph)
          }
      }
    }
  }
}
