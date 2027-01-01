package org.llm4s.javaapi

import java.nio.file.{ Files, Path }
import java.util.Comparator
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** Cleans up what a test wrote. */
private[javaapi] object TempFiles {

  /** Deletes `directory` with everything in it. */
  def delete(directory: Path): Unit =
    Using.resource(Files.walk(directory))(_.sorted(Comparator.reverseOrder()).toList).asScala.foreach(Files.delete)
}
