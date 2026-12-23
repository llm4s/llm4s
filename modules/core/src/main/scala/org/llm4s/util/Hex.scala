package org.llm4s.util

/**
 * Lower-case hex, two digits per byte: what `f"${b & 0xff}%02x"`, `f"$b%02x"` and `"%02x".format(b)` each give for
 * a byte, without a `String.format` per byte (#2642).
 */
private[llm4s] object Hex:
  private val lower = java.util.HexFormat.of()

  def of(bytes: Array[Byte]): String = lower.formatHex(bytes)

  /** The SHA-256 of `bytes`, as 64 lower-case hex digits. */
  def sha256(bytes: Array[Byte]): String = of(java.security.MessageDigest.getInstance("SHA-256").digest(bytes))

  /** The SHA-256 of `text`'s UTF-8 bytes. */
  def sha256(text: String): String = sha256(text.getBytes(java.nio.charset.StandardCharsets.UTF_8))
