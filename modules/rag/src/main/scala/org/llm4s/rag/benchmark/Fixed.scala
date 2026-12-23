package org.llm4s.rag.benchmark

import java.util.Locale

/**
 * A number as the benchmark's reports, summaries and log lines write it: `.` as the decimal separator and ASCII
 * digits, whatever the JVM's default locale is. `f"$score%.3f"` follows that locale, and writes `0,850` on a German
 * host.
 */
private[benchmark] object Fixed {

  /** `value` rounded to `decimals` places. */
  def apply(value: Double, decimals: Int): String = s"%.${decimals}f".formatLocal(Locale.ROOT, value)

  /** As `apply`, with the sign of a positive value written too: `+0.100`. */
  def signed(value: Double, decimals: Int): String = s"%+.${decimals}f".formatLocal(Locale.ROOT, value)
}
