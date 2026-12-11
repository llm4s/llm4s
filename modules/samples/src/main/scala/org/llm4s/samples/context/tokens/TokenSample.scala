package org.llm4s.samples.context.tokens

import org.llm4s.context.tokens.TokenizerId.{ CL100K_BASE, O200K_BASE, R50K_BASE }
import org.llm4s.context.tokens.Tokenizer
import org.slf4j.LoggerFactory

/** Encodes one sentence with the `r50k_base`, `cl100k_base` and `o200k_base` tokenizers and prints the token ids. */
object TokenSample {
  private val logger = LoggerFactory.getLogger(getClass)

  def main(args: Array[String]): Unit =
    for (tokenizerId <- List(R50K_BASE, CL100K_BASE, O200K_BASE)) {
      val tokenizer = Tokenizer.lookupStringTokenizer(tokenizerId).get
      val message   = "Hello Scala!"
      val tokens    = tokenizer.encode(message)
      logger.info("`{}` / {} -> {}", message, tokenizerId, tokens)
    }
}
