package org.llm4s.agent.guardrails

import java.util.Locale

/**
 * Runs a block with the JVM default locale set to the given language tag, and restores the previous default
 * afterwards, whether or not the block throws.
 *
 * Useful tags: `tr-TR`, where the default-locale `"I".toLowerCase` is the dotless `ı` and `0.42` prints as `0,42`,
 * and `de-DE`, which also prints `0,42`.
 *
 * The default locale is JVM-global, so the whole save/set/body/restore sequence holds this object's monitor:
 * two callers can never interleave and leave the JVM on another locale. That serialises only callers of this
 * helper. The agent project's forked test JVM runs suites one at a time (`Test / fork := true` without
 * `testForkedParallel`), so no other suite observes the changed locale either; enabling parallel suites there
 * would need these tests isolated in their own JVM.
 */
private[guardrails] object DefaultLocale {

  def apply[A](languageTag: String)(body: => A): A = synchronized {
    val saved = Locale.getDefault
    Locale.setDefault(Locale.forLanguageTag(languageTag))
    try body
    finally Locale.setDefault(saved)
  }
}
