package org.llm4s.vectorstore.chroma

import java.util.Locale

/**
 * The distance metric a Chroma collection uses in its HNSW index (`hnsw:space` / `configuration.hnsw.space`).
 *
 * `Cosine` is the default so scores map directly to `(1 + cos) / 2` in `[0, 1]`.
 */
enum ChromaDistanceMetric(val wireName: String) {
  case Cosine       extends ChromaDistanceMetric("cosine")
  case L2           extends ChromaDistanceMetric("l2")
  case InnerProduct extends ChromaDistanceMetric("ip")
}

object ChromaDistanceMetric {

  /** Parses a metric name case-insensitively (`cosine`, `l2`, `ip`, `innerproduct`, `inner_product`). */
  def fromString(value: String): Option[ChromaDistanceMetric] =
    value.trim.toLowerCase(Locale.ROOT) match {
      case "cosine"                                => Some(Cosine)
      case "l2"                                    => Some(L2)
      case "ip" | "innerproduct" | "inner_product" => Some(InnerProduct)
      case _                                       => None
    }
}
