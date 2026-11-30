package org.llm4s.shared

import upickle.default.{ ReadWriter, macroRW }

import scala.concurrent.duration.FiniteDuration

/**
 * Core trait for all workspace agent commands.
 *
 * Commands are sent from the client to the workspace agent to perform
 * file operations, execute shell commands, or query workspace information.
 * Each command has a unique commandId for request-response correlation.
 *
 * @see [[WorkspaceAgentResponse]] for corresponding responses
 */
sealed trait WorkspaceAgentCommand {

  /** Unique identifier for correlating responses with requests */
  def commandId: String
}

object WorkspaceAgentCommand {
  implicit val rw: ReadWriter[WorkspaceAgentCommand] = ReadWriter.merge(
    macroRW[ExploreFilesCommand],
    macroRW[ReadFileCommand],
    macroRW[WriteFileCommand],
    macroRW[ModifyFileCommand],
    macroRW[SearchFilesCommand],
    macroRW[ExecuteCommandCommand],
    macroRW[GetWorkspaceInfoCommand],
    macroRW[FileSnapshotCommand],
    macroRW[DeleteFileCommand]
  )
}

/**
 * Core trait for all workspace agent responses.
 *
 * Responses are sent from the workspace agent back to the client
 * in response to commands. Each response includes the commandId
 * to correlate with the original request.
 *
 * @see [[WorkspaceAgentCommand]] for corresponding commands
 * @see [[WorkspaceAgentErrorResponse]] for error cases
 */
sealed trait WorkspaceAgentResponse {

  /** The commandId of the request this response corresponds to */
  def commandId: String
}

object WorkspaceAgentResponse {
  implicit val rw: ReadWriter[WorkspaceAgentResponse] = ReadWriter.merge(
    macroRW[ExploreFilesResponse],
    macroRW[ReadFileResponse],
    macroRW[WriteFileResponse],
    macroRW[ModifyFileResponse],
    macroRW[SearchFilesResponse],
    macroRW[ExecuteCommandResponse],
    macroRW[GetWorkspaceInfoResponse],
    macroRW[FileSnapshotResponse],
    macroRW[DeleteFileResponse],
    macroRW[WorkspaceAgentErrorResponse]
  )
}

// Error response for any command
case class WorkspaceAgentErrorResponse(
  commandId: String,
  error: String,
  code: String,
  details: Option[String] = None
) extends WorkspaceAgentResponse

object WorkspaceAgentErrorResponse {
  implicit val rw: ReadWriter[WorkspaceAgentErrorResponse] = macroRW
}

// File metadata representation
case class FileMetadata(
  path: String,
  size: Long,
  isDirectory: Boolean,
  lastModified: String
)

object FileMetadata {
  implicit val rw: ReadWriter[FileMetadata] = macroRW
}

// 1. ExploreFiles Command and Response
case class ExploreFilesCommand(
  commandId: String,
  path: String,
  recursive: Option[Boolean] = None,
  excludePatterns: Option[List[String]] = None,
  maxDepth: Option[Int] = None,
  returnMetadata: Option[Boolean] = None
) extends WorkspaceAgentCommand

object ExploreFilesCommand {
  implicit val rw: ReadWriter[ExploreFilesCommand] = macroRW
}

case class FileEntry(
  path: String,
  isDirectory: Boolean,
  metadata: Option[FileMetadata] = None
)

object FileEntry {
  implicit val rw: ReadWriter[FileEntry] = macroRW
}

case class ExploreFilesResponse(
  commandId: String,
  files: List[FileEntry],
  isTruncated: Boolean,
  totalFound: Int
) extends WorkspaceAgentResponse

object ExploreFilesResponse {
  implicit val rw: ReadWriter[ExploreFilesResponse] = macroRW
}

// 2. ReadFile Command and Response
case class ReadFileCommand(
  commandId: String,
  path: String,
  startLine: Option[Int] = None,
  endLine: Option[Int] = None
) extends WorkspaceAgentCommand

object ReadFileCommand {
  implicit val rw: ReadWriter[ReadFileCommand] = macroRW
}

case class ReadFileResponse(
  commandId: String,
  content: String,
  metadata: FileMetadata,
  isTruncated: Boolean,
  totalLines: Int,
  returnedLines: Int
) extends WorkspaceAgentResponse

object ReadFileResponse {
  implicit val rw: ReadWriter[ReadFileResponse] = macroRW
}

// 3. WriteFile Command and Response
case class WriteFileCommand(
  commandId: String,
  path: String,
  content: String,
  mode: Option[String] = None, // "create", "overwrite", or "append"
  createDirectories: Option[Boolean] = None,
  // A compare-and-set: written, atomically and only in mode "overwrite", if the path's current
  // FileSnapshotResponse.hash is this one; refused with HASH_MISMATCH, writing nothing, otherwise.
  expectedHash: Option[String] = None
) extends WorkspaceAgentCommand

object WriteFileCommand {
  implicit val rw: ReadWriter[WriteFileCommand] = macroRW
}

case class WriteFileResponse(
  commandId: String,
  success: Boolean,
  path: String,
  bytesWritten: Long
) extends WorkspaceAgentResponse

object WriteFileResponse {
  implicit val rw: ReadWriter[WriteFileResponse] = macroRW
}

// 4. ModifyFile Command and Response
sealed trait FileOperation

object FileOperation {
  implicit val rw: ReadWriter[FileOperation] = ReadWriter.merge(
    macroRW[ReplaceOperation],
    macroRW[InsertOperation],
    macroRW[DeleteOperation],
    macroRW[RegexReplaceOperation]
  )
}

case class ReplaceOperation(
  `type`: String = "replace",
  startLine: Int,
  endLine: Int,
  newContent: String
) extends FileOperation

object ReplaceOperation {
  implicit val rw: ReadWriter[ReplaceOperation] = macroRW
}

case class InsertOperation(
  `type`: String = "insert",
  afterLine: Int,
  newContent: String
) extends FileOperation

object InsertOperation {
  implicit val rw: ReadWriter[InsertOperation] = macroRW
}

case class DeleteOperation(
  `type`: String = "delete",
  startLine: Int,
  endLine: Int
) extends FileOperation

object DeleteOperation {
  implicit val rw: ReadWriter[DeleteOperation] = macroRW
}

case class RegexReplaceOperation(
  `type`: String = "regexReplace",
  pattern: String,
  replacement: String,
  flags: Option[String] = None
) extends FileOperation

object RegexReplaceOperation {
  implicit val rw: ReadWriter[RegexReplaceOperation] = macroRW
}

case class ModifyFileCommand(
  commandId: String,
  path: String,
  operations: List[FileOperation]
) extends WorkspaceAgentCommand

object ModifyFileCommand {
  implicit val rw: ReadWriter[ModifyFileCommand] = macroRW
}

case class ModifyFileResponse(
  commandId: String,
  success: Boolean,
  path: String
) extends WorkspaceAgentResponse

object ModifyFileResponse {
  implicit val rw: ReadWriter[ModifyFileResponse] = macroRW
}

// 5. SearchFiles Command and Response
case class SearchFilesCommand(
  commandId: String,
  paths: List[String],
  query: String,
  `type`: String, // "regex" or "literal"
  recursive: Option[Boolean] = None,
  excludePatterns: Option[List[String]] = None,
  contextLines: Option[Int] = None
) extends WorkspaceAgentCommand

object SearchFilesCommand {
  implicit val rw: ReadWriter[SearchFilesCommand] = macroRW
}

case class SearchMatch(
  path: String,
  line: Int,
  matchText: String,
  contextBefore: List[String],
  contextAfter: List[String]
)

object SearchMatch {
  implicit val rw: ReadWriter[SearchMatch] = macroRW
}

case class SearchFilesResponse(
  commandId: String,
  matches: List[SearchMatch],
  isTruncated: Boolean,
  totalMatches: Int
) extends WorkspaceAgentResponse

object SearchFilesResponse {
  implicit val rw: ReadWriter[SearchFilesResponse] = macroRW
}

// 6. ExecuteCommand Command and Response
case class ExecuteCommandCommand(
  commandId: String,
  command: String,
  workingDirectory: Option[String] = None,
  timeout: Option[FiniteDuration] = None,
  environment: Option[Map[String, String]] = None,
  // The most bytes of each of stdout and stderr the runner keeps, UTF-8 and JSON-escaped; its own maxOutputSize bounds
  // it too.
  maxOutputBytes: Option[Long] = None
) extends WorkspaceAgentCommand

object ExecuteCommandCommand {
  import WireDurations.wholeSecondsRW
  implicit val rw: ReadWriter[ExecuteCommandCommand] = macroRW
}

/**
 * A command's outcome.
 *
 * @param outOfMemory whether the kernel's out-of-memory killer killed a process of the command (its cgroup's
 *                    `memory.events` `oom_kill`), most often for passing the sandbox's `commandMemoryBytes` (#3379):
 *                    its exit is then 137, and its stderr starts with a line saying so. Known only where commands get
 *                    a cgroup of their own; `false` from a runner that predates it (the key is absent)
 */
case class ExecuteCommandResponse(
  commandId: String,
  stdout: String,
  stderr: String,
  exitCode: Int,
  isOutputTruncated: Boolean,
  @upickle.implicits.key("durationMs") duration: FiniteDuration,
  outOfMemory: Boolean = false
) extends WorkspaceAgentResponse

object ExecuteCommandResponse {
  implicit private val durationRW: ReadWriter[FiniteDuration] = WireDurations.millisRW
  implicit val rw: ReadWriter[ExecuteCommandResponse]         = macroRW
}

// 7. GetWorkspaceInfo Command and Response
case class GetWorkspaceInfoCommand(
  commandId: String
) extends WorkspaceAgentCommand

object GetWorkspaceInfoCommand {
  implicit val rw: ReadWriter[GetWorkspaceInfoCommand] = macroRW
}

case class WorkspaceLimits(
  maxFileSize: Long,
  maxDirectoryEntries: Int,
  maxSearchResults: Int,
  maxOutputSize: Long
)

object WorkspaceLimits {
  implicit val rw: ReadWriter[WorkspaceLimits] = macroRW
}

/**
 * The runner's description of its workspace, and of itself.
 *
 * @param protocolVersion the [[WorkspaceProtocol.Version]] the runner speaks; `0` from a runner that predates the
 *                        version (llm4s 1.0), whose JSON has no such key. `ContainerisedWorkspace` checks it when it
 *                        starts, and refuses a runner that speaks another (#3063)
 * @param runnerVersion   the runner's llm4s version, from its jar's manifest; `None` when it is not known (a runner
 *                        run from classes, or one that predates the field)
 */
case class GetWorkspaceInfoResponse(
  commandId: String,
  root: String,
  defaultExclusions: List[String],
  limits: WorkspaceLimits,
  protocolVersion: Int = 0,
  runnerVersion: Option[String] = None
) extends WorkspaceAgentResponse

object GetWorkspaceInfoResponse {
  implicit val rw: ReadWriter[GetWorkspaceInfoResponse] = macroRW
}

// 8. FileSnapshot Command and Response
case class FileSnapshotCommand(
  commandId: String,
  path: String,
  includeContent: Boolean = true,
  // false: a symbolic link at `path` is described as itself (kind `link`), not as what it names, as a delete needs
  followLinks: Boolean = true
) extends WorkspaceAgentCommand

object FileSnapshotCommand {
  implicit val rw: ReadWriter[FileSnapshotCommand] = macroRW
}

/**
 * What is at a path, as a compare-and-set reads it.
 *
 * @param kind      `absent`, `file` or `directory` ([[FileSnapshotResponse.Kind]])
 * @param hash      `absent`, `directory`, `oversized` (a file over `maxFileSize`, never read), or `sha256:` and the 64 lowercase hex digits of the SHA-256 of the
 *                  file's bytes: what `WriteFileCommand.expectedHash` and `DeleteFileCommand.expectedHash`
 *                  are compared with
 * @param size      the file's size in bytes; 0 for a directory or nothing
 * @param content   the file's exact text, when asked for, if it is at most `maxFileSize` bytes of valid UTF-8
 * @param textError why a file's `content` is absent although it was asked for
 */
case class FileSnapshotResponse(
  commandId: String,
  path: String,
  kind: String,
  hash: String,
  size: Long,
  content: Option[String] = None,
  textError: Option[String] = None
) extends WorkspaceAgentResponse

object FileSnapshotResponse {
  implicit val rw: ReadWriter[FileSnapshotResponse] = macroRW

  /** The values of `kind`, and of `hash` for what is not a file. */
  object Kind {
    val Absent: String    = "absent"
    val File: String      = "file"
    val Directory: String = "directory"

    /** The `hash` of a file over the workspace's `maxFileSize`: never read, so it has no digest to compare. */
    val Oversized: String = "oversized"

    /** The `kind` and `hash` of a symbolic link to nothing: an entry a delete removes, which a read cannot. */
    val Dangling: String = "dangling"

    /** The `kind` of a symbolic link described as itself (`followLinks = false`); its hash is `link:<hex>`. */
    val Link: String = "link"

    /**
     * The `hash` of a link to nothing (kind [[Dangling]]): `dangling:` and a digest of where it points, so a link
     * retargeted at another missing file is a different state.
     */
    def danglingHash(target: String): String = Dangling + ":" + linkHash(target).stripPrefix("link:")

    /** Whether `hash` is a [[danglingHash]]. */
    def isDangling(hash: String): Boolean = hash.startsWith(Dangling + ":")

    /** The `hash` of a link described as itself: what it points to, as written. */
    def linkHash(target: String): String =
      "link:" + FileSnapshotResponse
        .hashOf(target.getBytes(java.nio.charset.StandardCharsets.UTF_8))
        .stripPrefix("sha256:")
  }

  /** The `hash` of a file of `bytes`. */
  def hashOf(bytes: Array[Byte]): String =
    "sha256:" + java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(bytes)
      .map(b => f"${b & 0xff}%02x")
      .mkString
}

// 9. DeleteFile Command and Response
case class DeleteFileCommand(
  commandId: String,
  path: String,
  // A compare-and-set, as WriteFileCommand.expectedHash.
  expectedHash: Option[String] = None
) extends WorkspaceAgentCommand

object DeleteFileCommand {
  implicit val rw: ReadWriter[DeleteFileCommand] = macroRW
}

case class DeleteFileResponse(
  commandId: String,
  path: String,
  wasDirectory: Boolean
) extends WorkspaceAgentResponse

object DeleteFileResponse {
  implicit val rw: ReadWriter[DeleteFileResponse] = macroRW
}

/**
 * The version of the protocol between `ContainerisedWorkspace` and the workspace runner (#3063).
 *
 * Bumped whenever a message, a command or a response changes in a way the other side cannot read, or would read
 * wrongly. The client asks the runner for its version (`GetWorkspaceInfoResponse.protocolVersion`) as soon as it has
 * connected, and stops a runner that speaks another one, so a mismatched image fails at once, naming both versions,
 * rather than on the first command the older side cannot parse.
 */
object WorkspaceProtocol {

  /**
   * This build's protocol version. `0` is a runner that predates the version (llm4s 1.0); `1` adds the version
   * itself, the runner's answer to a message it cannot parse naming the command it was, and the sandbox config's
   * `readExecPaths`, `inheritedVariables` and `maxConcurrentCommands`.
   */
  val Version: Int = 1

  /**
   * The command id a message holds, read from its JSON alone, for a message that does not parse as any message this
   * side knows (a newer peer's): a command's (`{"command": {"commandId": ...}}`), a response's
   * (`{"response": {"commandId": ...}}`) or the message's own (`{"commandId": ...}`). The side that cannot parse it
   * then answers, or fails, that command at once instead of leaving it to time out. `None` when the text is not a
   * JSON object or names no id.
   */
  private[llm4s] def commandIdOf(json: String): Option[String] =
    scala.util.Try(ujson.read(json)).toOption.flatMap { value =>
      def idIn(v: ujson.Value): Option[String] =
        v.objOpt.flatMap(_.get("commandId")).flatMap(_.strOpt).filter(_.nonEmpty)
      value.objOpt.flatMap { obj =>
        obj.get("command").flatMap(idIn).orElse(obj.get("response").flatMap(idIn)).orElse(idIn(value))
      }
    }
}

// WebSocket Protocol Messages
sealed trait WebSocketMessage

object WebSocketMessage {
  implicit val rw: ReadWriter[WebSocketMessage] = ReadWriter.merge(
    macroRW[CommandMessage],
    macroRW[ResponseMessage],
    macroRW[HeartbeatMessage],
    macroRW[HeartbeatResponseMessage],
    macroRW[StreamingOutputMessage],
    macroRW[CommandStartedMessage],
    macroRW[CommandCompletedMessage],
    macroRW[CancelCommandMessage],
    macroRW[ErrorMessage]
  )
}

// Client to Server Messages
case class CommandMessage(
  command: WorkspaceAgentCommand
) extends WebSocketMessage

object CommandMessage {
  implicit val rw: ReadWriter[CommandMessage] = macroRW
}

case class HeartbeatMessage(
  timestamp: Long = System.currentTimeMillis()
) extends WebSocketMessage

object HeartbeatMessage {
  implicit val rw: ReadWriter[HeartbeatMessage] = macroRW
}

// Server to Client Messages
case class ResponseMessage(
  response: WorkspaceAgentResponse
) extends WebSocketMessage

object ResponseMessage {
  implicit val rw: ReadWriter[ResponseMessage] = macroRW
}

case class HeartbeatResponseMessage(
  timestamp: Long = System.currentTimeMillis()
) extends WebSocketMessage

object HeartbeatResponseMessage {
  implicit val rw: ReadWriter[HeartbeatResponseMessage] = macroRW
}

// Streaming command output (for long-running commands)
case class StreamingOutputMessage(
  commandId: String,
  outputType: String, // "stdout" or "stderr"
  content: String,
  isComplete: Boolean = false
) extends WebSocketMessage

object StreamingOutputMessage {
  implicit val rw: ReadWriter[StreamingOutputMessage] = macroRW
}

// Command lifecycle messages
case class CommandStartedMessage(
  commandId: String,
  command: String
) extends WebSocketMessage

object CommandStartedMessage {
  implicit val rw: ReadWriter[CommandStartedMessage] = macroRW
}

case class CommandCompletedMessage(
  commandId: String,
  exitCode: Int,
  @upickle.implicits.key("durationMs") duration: FiniteDuration
) extends WebSocketMessage

object CommandCompletedMessage {
  implicit private val durationRW: ReadWriter[FiniteDuration] = WireDurations.millisRW
  implicit val rw: ReadWriter[CommandCompletedMessage]        = macroRW
}

// Cancellation message for terminating running commands
case class CancelCommandMessage(
  commandId: String
) extends WebSocketMessage

object CancelCommandMessage {
  implicit val rw: ReadWriter[CancelCommandMessage] = macroRW
}

// Generic error message
case class ErrorMessage(
  error: String,
  code: String,
  commandId: Option[String] = None
) extends WebSocketMessage

object ErrorMessage {
  implicit val rw: ReadWriter[ErrorMessage] = macroRW
}
