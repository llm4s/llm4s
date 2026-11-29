package org.llm4s.toolapi.builtin

/**
 * File system tools for reading, writing, and managing files.
 *
 * These tools provide safe access to the file system with configurable
 * path restrictions and size limits.
 *
 * == Configuration ==
 *
 * All file system tools accept [[FileConfig]] for read operations or
 * [[WriteConfig]] for write operations. These configurations allow:
 *
 * - Path allowlists and blocklists for security
 * - File size limits
 * - Symbolic link handling
 *
 * == Available Tools ==
 *
 * - [[ReadFileTool]]: Read file contents
 * - [[WriteFileTool]]: Write content to files (requires explicit path allowlist)
 * - [[ListDirectoryTool]]: List directory contents
 * - [[FileInfoTool]]: Get file metadata
 *
 * @example
 * {{{
 * import org.llm4s.toolapi.builtin.filesystem._
 * import org.llm4s.toolapi.ToolRegistry
 *
 * // Read-only tools with default config (blocked: FileConfig.DefaultBlockedPaths)
 * for {
 *   readFile <- ReadFileTool.toolSafe
 *   listDir  <- ListDirectoryTool.toolSafe
 *   fileInfo <- FileInfoTool.toolSafe
 *   registry <- ToolRegistry.of(Seq(readFile, listDir, fileInfo))
 * } yield registry
 *
 * // Or use the convenience val
 * readOnlyToolsSafe.flatMap(ToolRegistry.of)
 *
 * // Tools with custom restrictions
 * val config = FileConfig(
 *   maxFileSize = 512 * 1024,
 *   allowedPaths = Some(Seq("/tmp", "/home/user/workspace"))
 * )
 *
 * for {
 *   readFile <- ReadFileTool.createSafe(config)
 *   listDir  <- ListDirectoryTool.createSafe(config)
 *   registry <- ToolRegistry.of(Seq(readFile, listDir))
 * } yield registry
 *
 * // Write tool with explicit allowlist
 * val writeConfig = WriteConfig(
 *   allowedPaths = Seq("/tmp/output"),
 *   allowOverwrite = true
 * )
 *
 * for {
 *   writeTool <- WriteFileTool.createSafe(writeConfig)
 *   registry <- ToolRegistry.of(Seq(writeTool))
 * } yield registry
 * }}}
 */
package object filesystem {

  /**
   * Why `e` failed, for a tool's error message: the exception's class and its message, so a failure whose message is
   * only a path (`NoSuchFileException: /x`) still says what went wrong (#3056).
   */
  private[filesystem] def reason(e: Throwable): String =
    Option(e.getMessage).filter(_.nonEmpty).fold(e.getClass.getSimpleName)(m => s"${e.getClass.getSimpleName}: $m")

  /**
   * All file system tools with default configuration (read-only, excludes write),
   * returning a Result for safe error handling.
   */
  val readOnlyToolsSafe: org.llm4s.types.Result[Seq[org.llm4s.toolapi.ToolFunction[_]]] = for {
    readFile <- ReadFileTool.toolSafe
    listDir  <- ListDirectoryTool.toolSafe
    fileInfo <- FileInfoTool.toolSafe
  } yield Seq(readFile, listDir, fileInfo)

}
