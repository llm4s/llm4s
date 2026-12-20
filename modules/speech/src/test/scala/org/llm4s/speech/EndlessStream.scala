package org.llm4s.speech

import java.io.InputStream

/**
 * A stream of zero bytes that never ends, counting how many bytes have been read from it, so a spec can check that a
 * reader stopped at its limit instead of reading to the end (#4138).
 */
final class EndlessStream extends InputStream {
  @volatile var bytesRead: Long = 0L

  override def read(): Int = {
    bytesRead += 1
    0
  }

  override def read(b: Array[Byte], off: Int, len: Int): Int = {
    java.util.Arrays.fill(b, off, off + len, 0.toByte)
    bytesRead += len
    len
  }
}
