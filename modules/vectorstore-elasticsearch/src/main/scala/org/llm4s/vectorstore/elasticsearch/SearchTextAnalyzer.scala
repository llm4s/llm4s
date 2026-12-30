package org.llm4s.vectorstore.elasticsearch

import org.llm4s.error.ConfigurationError
import org.llm4s.types.Result

/**
 * The analyzer a keyword index's content is indexed and searched with (#4421), on Elasticsearch and OpenSearch alike:
 * it decides what a word is, and whether case, accents, stopwords and word endings matter.
 *
 * [[SearchTextAnalyzer.Standard]], the default, splits text on Unicode word boundaries, lower-cases it and keeps
 * every word, stopwords included; Chinese and Japanese characters become one word each, so a word inside unsegmented
 * text is found. A language analyzer such as [[SearchTextAnalyzer.English]] also drops that language's stopwords and
 * reduces words to their stems, so `compilers` finds `compiler`.
 *
 * The analyzer is set when the index is created, on its first write, and an existing index keeps the one it was
 * created with. To use an analyzer of your own (synonyms, a custom tokenizer), create the index beforehand with the
 * mapping [[ElasticsearchKeywordIndex]] documents and that analyzer defined in its settings, and name it here.
 */
final case class SearchTextAnalyzer private (name: String)

object SearchTextAnalyzer {

  /** The `standard` analyzer: Unicode word boundaries, lower case, no stopwords. */
  val Standard: SearchTextAnalyzer = new SearchTextAnalyzer("standard")

  /** The `english` analyzer: as [[Standard]], with English stopwords dropped and words stemmed. */
  val English: SearchTextAnalyzer = new SearchTextAnalyzer("english")

  /**
   * The analyzer called `name`: a built-in one (`french`, `german`, `cjk`, ...) or one defined in the settings of an
   * index created beforehand. The cluster checks that it exists when it creates the index.
   *
   * @return the analyzer, or a [[org.llm4s.error.ConfigurationError]] when `name` is not lower-case letters, digits,
   *         `_` and `-`, starting with a letter
   */
  def named(name: String): Result[SearchTextAnalyzer] =
    if (name.matches("[a-z][a-z0-9_-]*")) Right(new SearchTextAnalyzer(name))
    else
      Left(
        ConfigurationError(
          s"an analyzer name is lower-case letters, digits, '_' and '-', starting with a letter; got '$name'"
        )
      )
}
