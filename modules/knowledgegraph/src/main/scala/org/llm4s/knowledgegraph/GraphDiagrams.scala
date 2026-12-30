package org.llm4s.knowledgegraph

/**
 * Renders a [[Graph]] as text a diagram tool can read: a Mermaid `flowchart LR`, and a Graphviz `digraph`.
 *
 * Both renderers are deterministic: nodes come out in id order and edges in edge-list order, so a graph with the same
 * nodes and the same edges in the same order gives the same text. Node properties are never rendered - they may be
 * large or sensitive; only the id, the label and the relationship are.
 */
private[knowledgegraph] object GraphDiagrams {

  /**
   * `graph` as a Mermaid flowchart. Nodes are aliased `n0`, `n1`, ... in id order, so an id never has to be a legal
   * Mermaid identifier; every id, label and relationship is escaped as a Mermaid entity code. An edge whose source or
   * target is not a node of the graph is skipped rather than drawn to a made-up node, and an edge with an empty
   * relationship is drawn without a label.
   */
  def mermaid(graph: Graph): String = {
    val ids   = graph.nodes.keys.toVector.sorted
    val alias = ids.zipWithIndex.map((id, i) => id -> s"n$i").toMap
    val nodes = ids.map { id =>
      val text = id + " (" + graph.nodes(id).label + ")"
      s"""  ${alias(id)}["${label(text)}"]"""
    }
    val edges = graph.edges.flatMap { edge =>
      for
        from <- alias.get(edge.source)
        to   <- alias.get(edge.target)
      yield
        if (edge.relationship.isEmpty) s"  $from --> $to"
        else s"""  $from -->|"${label(edge.relationship)}"| $to"""
    }
    (Vector("flowchart LR") ++ nodes ++ edges).mkString("\n")
  }

  /**
   * `graph` as a Graphviz `digraph`. Nodes are aliased `n0`, `n1`, ... in id order, each drawn with `id (label)` as
   * its label, so two ids that differ only in something the format cannot tell apart stay two nodes. Every quoted
   * string has `\` and `"` escaped and line breaks turned into `\n`, so no id, label or relationship can close its
   * quote or inject an attribute. An edge whose source or target is not a node is skipped.
   */
  def dot(graph: Graph): String = {
    val ids   = graph.nodes.keys.toVector.sorted
    val alias = ids.zipWithIndex.map((id, i) => id -> s"n$i").toMap
    val nodes = ids.map { id =>
      val text = id + " (" + graph.nodes(id).label + ")"
      s"""  ${alias(id)} [label="${escape(text)}"];"""
    }
    val edges = graph.edges.flatMap { edge =>
      for
        from <- alias.get(edge.source)
        to   <- alias.get(edge.target)
      yield s"""  $from -> $to [label="${escape(edge.relationship)}"];"""
    }
    (Vector("digraph G {") ++ nodes ++ edges :+ "}").mkString("\n")
  }

  /**
   * A label safe inside a quoted Mermaid string. `#` goes first: it starts every entity code, so an id that already
   * holds one (`step#lt;2`) is drawn as written and the codes added below are not escaped again. A backtick would open
   * a Markdown string, which only a backtick and a quote close, and `%` would let `%%{...}%%` in a label be read as a
   * directive, so both are written as entity codes too.
   */
  private def label(text: String): String =
    text
      .replace("#", "#35;")
      .replace("&", "#amp;")
      .replace("\"", "#quot;")
      .replace("<", "#lt;")
      .replace(">", "#gt;")
      .replace("`", "#96;")
      .replace("%", "#37;")
      .replace("\r", " ")
      .replace("\n", " ")

  /** A string safe inside a quoted DOT string: the quote and the escape character, and no raw line breaks. */
  private def escape(text: String): String =
    text
      .replace("\\", "\\\\")
      .replace("\"", "\\\"")
      .replace("\r\n", "\\n")
      .replace("\n", "\\n")
      .replace("\r", "\\n")
}
