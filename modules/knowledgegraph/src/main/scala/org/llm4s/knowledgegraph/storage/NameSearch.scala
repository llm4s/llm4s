package org.llm4s.knowledgegraph.storage

import org.llm4s.error.ProcessingError
import org.llm4s.knowledgegraph.Node
import org.llm4s.types.Result

import java.text.Normalizer
import java.util.Locale

/**
 * The rules of [[GraphStore.findByName]] (#2985), in one place so that every store finds the same nodes: how a name is
 * split into words, which words a node has, and which nodes come first.
 */
private[knowledgegraph] object NameSearch {

  /** The nodes the default of [[GraphStore.findByName]] reads per page. */
  val ScanPageSize: Int = 1000

  /** The characters (code points) of a word that count: at most 800 bytes of UTF-8, which a PostgreSQL index can hold. */
  val MaxWordLength: Int = 200

  private val NameKeys   = Set("name", "title")
  private val Separators = "[^\\p{L}\\p{M}\\p{Nd}]+".r

  /** The different words of `text`: its runs of letters, marks and digits, in one case and in Unicode's NFC form. */
  def words(text: String): Set[String] =
    Separators.split(nfc(text)).iterator.filter(_.nonEmpty).map(word).toSet

  /** The words of the node's `name` and `title` together, or of its id when those have none. */
  def words(node: Node): Set[String] = {
    val named = node.properties.iterator
      .collect {
        case (key, ujson.Str(value)) if NameKeys.contains(key.toLowerCase(Locale.ROOT)) => words(value)
      }
      .flatten
      .toSet
    if (named.isEmpty) words(node.id) else named
  }

  private def word(raw: String): String = {
    // Upper case first: "STRASSE" and "Straße", or the two small sigmas of Greek, differ if only lower-cased. A change of
    // case can leave a letter and its mark apart, so the form is restored after it.
    val folded = nfc(raw.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT))
    if (folded.codePointCount(0, folded.length) <= MaxWordLength) folded
    else folded.substring(0, folded.offsetByCodePoints(0, MaxWordLength))
  }

  private def nfc(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC)

  /** An empty search for `lookup`, or a `Left` when its limit is below 1. */
  def start(lookup: NameLookup): Result[Search] =
    if (lookup.limit < 1)
      Left(ProcessingError("graph-name-lookup", s"A name lookup's limit must be at least 1, was ${lookup.limit}"))
    else {
      val wanted = lookup.names.toVector.map(words)
      Right(Search(lookup.limit, wanted, wanted.map(_ => Vector.empty)))
    }

  final private[knowledgegraph] case class Match(node: Node, wordCount: Int)

  /** For each name, the words it asks for and the best nodes among those seen so far. */
  final private[knowledgegraph] case class Search(
    limit: Int,
    wanted: Vector[Set[String]],
    found: Vector[Vector[Match]]
  ) {

    /** Whether no name has a word, so that no node can match. */
    def matchesNothing: Boolean = wanted.forall(_.isEmpty)

    /** This search after `nodes` too. Takes them in groups, so the words of a whole graph are never held at once. */
    def in(nodes: Iterator[Node]): Search =
      if (matchesNothing) this else nodes.grouped(ScanPageSize).foldLeft(this)(_.withGroup(_))

    private def withGroup(nodes: Seq[Node]): Search = {
      val named = nodes.map(n => n -> words(n))
      copy(found = wanted.zip(found).map { case (text, best) =>
        val more =
          if (text.isEmpty) Seq.empty else named.collect { case (n, ws) if text.subsetOf(ws) => Match(n, ws.size) }
        if (more.isEmpty) best else (best ++ more).sortBy(m => (m.wordCount, m.node.id)).take(limit)
      })
    }

    def result: Seq[Seq[Node]] = found.map(_.map(_.node))
  }
}
