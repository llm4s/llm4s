package org.llm4s.rag.loader.internal

import java.nio.charset.{ Charset, StandardCharsets }
import scala.util.Try

/**
 * Bytes as text, in the charset they say they are in (#3013): a byte-order mark first (UTF-8, UTF-16 BE or LE, which
 * is then dropped), else the `charset` of a Content-Type, else a `<meta charset>` in the first bytes of an HTML
 * document, else UTF-8. Before, every body was read as UTF-8, so a page served as ISO-8859-1 or Shift_JIS was indexed
 * as replacement characters, and a UTF-8 byte-order mark started the first chunk.
 */
private[llm4s] object TextDecoding {

  private val MetaCharset  = """(?i)<meta[^>]+charset\s*=\s*["']?([A-Za-z0-9_\-:.]+)""".r
  private val CharsetParam = """(?i)charset\s*=\s*"?([A-Za-z0-9_\-:.]+)"?""".r

  /** `bytes` decoded as their byte-order mark, `contentType`'s charset or a `<meta charset>` say, else as UTF-8. */
  def decode(bytes: Array[Byte], contentType: String): String = {
    def startsWith(prefix: Int*): Boolean =
      bytes.length >= prefix.length && prefix.indices.forall(i => (bytes(i) & 0xff) == prefix(i))
    if (startsWith(0xef, 0xbb, 0xbf)) new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8)
    else if (startsWith(0xfe, 0xff)) new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE)
    else if (startsWith(0xff, 0xfe)) new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE)
    else {
      val declared = charsetOf(contentType).orElse(metaCharset(bytes))
      new String(bytes, declared.getOrElse(StandardCharsets.UTF_8))
    }
  }

  /** The charset a Content-Type names, if it names one this JVM knows. */
  def charsetOf(contentType: String): Option[Charset] =
    Option(contentType).flatMap(ct => CharsetParam.findFirstMatchIn(ct)).flatMap(m => known(m.group(1)))

  private def metaCharset(bytes: Array[Byte]): Option[Charset] = {
    val head = new String(bytes, 0, math.min(bytes.length, 2048), StandardCharsets.ISO_8859_1)
    MetaCharset.findFirstMatchIn(head).flatMap(m => known(m.group(1)))
  }

  private def known(name: String): Option[Charset] = Try(Charset.forName(name.trim)).toOption
}
