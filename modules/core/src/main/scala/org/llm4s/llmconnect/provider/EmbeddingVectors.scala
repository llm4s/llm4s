package org.llm4s.llmconnect.provider

/** The vectors of an embeddings reply paired with the inputs they embed. */
private[llm4s] object EmbeddingVectors {

  /**
   * The `embedding` of each item of a reply's `data`, in input order. An API that tags each item with the `index` of
   * the input it answers does not promise the array is sorted, so position is not trusted when indices are present.
   * A count or index set that does not match the inputs throws: a short or duplicated reply would otherwise pair
   * vectors with the wrong texts (#3424). Callers turn the throw into an `EmbeddingError`.
   */
  def aligned(items: Seq[ujson.Value], expected: Int): Seq[Vector[Double]] = {
    if (items.size != expected)
      throw new IllegalStateException(s"expected $expected embeddings for $expected inputs but received ${items.size}")
    // a whole number, or the reply cannot be paired: a fractional index names no input
    val indices = items.map(_.obj.get("index").map { n =>
      val i = n.num.toInt
      if (i.toDouble != n.num) throw new IllegalStateException(s"response index ${n.num} is not a whole number")
      i
    })
    val ordered =
      if (indices.forall(_.isEmpty)) items
      else if (indices.forall(_.isDefined) && indices.flatten.sorted == (0 until expected)) items.sortBy(_("index").num)
      else
        throw new IllegalStateException(
          s"response indices are not 0 until $expected: ${indices.map(_.fold("-")(_.toString)).mkString(",")}"
        )
    ordered.map(r => r("embedding").arr.map(_.num).toVector)
  }
}
