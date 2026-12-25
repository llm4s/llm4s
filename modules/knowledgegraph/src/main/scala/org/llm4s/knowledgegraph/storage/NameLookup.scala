package org.llm4s.knowledgegraph.storage

/**
 * The names [[GraphStore.findByName]] looks for (#2985).
 *
 * Build one with `NameLookup(...)` and change it with the `with*` setters; the constructor and `copy` are private, so a
 * new field never breaks callers.
 *
 * @param names The names to look for; the result has one list of nodes for each, in this order
 * @param limit The most nodes to return for one name; at least 1
 */
final case class NameLookup private (names: Seq[String], limit: Int) {
  def withNames(names: Seq[String]): NameLookup = copy(names = names)
  def withLimit(limit: Int): NameLookup         = copy(limit = limit)
}

object NameLookup {

  /** The most nodes returned for one name, unless the lookup says otherwise. */
  val DefaultLimit: Int = 10

  /** Creates a [[NameLookup]]. */
  def apply(names: Seq[String], limit: Int = DefaultLimit): NameLookup = new NameLookup(names, limit)
}
