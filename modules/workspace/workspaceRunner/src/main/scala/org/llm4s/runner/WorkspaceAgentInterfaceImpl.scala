// scalafix:off DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordFinally
package org.llm4s.runner

import scala.concurrent.duration.{ DurationLong, FiniteDuration }

import org.llm4s.shared._

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path, Paths, StandardOpenOption }
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import scala.collection.mutable.ListBuffer
import scala.io.Source
import scala.jdk.CollectionConverters._
import scala.util.{ Failure, Success, Try, Using }
import scala.util.chaining._

/**
 * Implementation of WorkspaceAgentInterface that operates on a local filesystem workspace.
 *
 * @param workspaceRoot The root directory of the workspace
 * @param isWindows     True if the host OS is Windows.  Used to route built-in commands
 *                      (e.g. `echo`, `dir`) through `cmd.exe /c` because those names have
 *                      no standalone `.exe` on Windows.
 * @param sandboxConfig Optional sandbox config; if None, uses [[org.llm4s.shared.WorkspaceSandboxConfig.Permissive WorkspaceSandboxConfig.Permissive]]
 * @param programSearch where the programs a command names are looked for (#1790); the host's, bar in tests
 * @param gateWait      how long a command or a file operation waits at the command gate before it is refused
 *                      (`WORKSPACE_BUSY`)
 * @param startProcess  starts a process for the [[ProcessRegistry]]; the platform's, bar in tests
 * @param commitAfterGate how long after its gate wait a file change may still commit; past it, it is refused unchanged
 * @param confiner      the sandbox helper every `execute` command is started through (design §4.39); the platform's:
 *                      on Linux the helper, elsewhere None, and commands run unconfined
 * @param cgroups       where each confined command gets a cgroup of its own, killed whole when it ends (#2008); the
 *                      platform's: Left, saying why, where the container has no writable cgroup v2 hierarchy, and a
 *                      daemon a command starts can then outlive it
 * @param matchTimeLimit how long one `searchFiles` or `modifyFile` may spend matching before it is refused
 *                      (`TIMEOUT`); [[WorkspaceAgentInterfaceImpl.MatchTimeLimit]] bar in tests
 * @param killWait      how long a kill waits for the process to exit before it reports that it did not;
 *                      [[ProcessRegistry.KillWait]] bar in tests
 * @param durability    how a committed write reaches storage (#3414): the staged file forced before its move, the
 *                      directory after; the platform's, bar in tests
 */
class WorkspaceAgentInterfaceImpl(
  workspaceRoot: String,
  isWindows: Boolean,
  sandboxConfig: Option[WorkspaceSandboxConfig] = None,
  programSearch: ProgramSearch = ProgramSearch.host(),
  gateWait: FiniteDuration = WorkspaceAgentInterfaceImpl.GateWait,
  startProcess: java.lang.ProcessBuilder => Process = _.start(),
  commitAfterGate: FiniteDuration = WorkspaceSandboxConfig.CommitAfterGate,
  confiner: Option[Confiner] = Confiner.platform(),
  cgroups: => Either[String, CommandCgroups] = CommandCgroups.platform,
  matchTimeLimit: FiniteDuration = WorkspaceAgentInterfaceImpl.MatchTimeLimit,
  killWait: FiniteDuration = ProcessRegistry.KillWait,
  durability: WorkspaceAgentInterfaceImpl.Durability = WorkspaceAgentInterfaceImpl.Durability.Platform
) extends WorkspaceAgentInterface {

  private val rootPath = Paths.get(workspaceRoot).toAbsolutePath.normalize()

  /**
   * Where each confined command gets its own scratch directory (its TMPDIR and the helper's status file): made by the
   * runner under `/var/tmp`, never `/tmp` (which commands may share), the workspace or the home directory. Only each
   * command's own `tmp` is granted to it. A failure refuses every confined command `SANDBOX_UNAVAILABLE`.
   */
  private[runner] lazy val scratchParent: scala.util.Try[Path] = {
    scratchParentMade = true
    Confiner.scratchParent(Confiner.ScratchBase, effective(rootPath), commandWritable)
  }

  /**
   * The system paths a confined command may write (`/tmp` when commands share it, the home directory), by real path:
   * the runner's own files (the scratch parent, git's empty directory) must lie outside every one. Empty unconfined.
   */
  private lazy val commandWritable: List[Path] = confiner.toList.flatMap { c =>
    CommandConfinement.writablePaths(CommandConfinement.systemRules(home, javaHome, effective(rootPath), c.sharedTmp))
  }
  @volatile private var scratchParentMade = false

  /** Removes the scratch parent, if it was made, with whatever is left in it; at the runner's shutdown. */
  /**
   * Whether the OOM killer killed a process of the command (its cgroup's `memory.events`, #3379), and the line its
   * stderr then starts with; read once it has exited, before or after its cgroup is removed.
   */
  private[runner] def outOfMemoryOf(prepared: PreparedCommand): (Boolean, String) = {
    val oom = prepared.cgroup.exists(_.oomKilled)
    (oom, WorkspaceAgentInterfaceImpl.oomMarker(oom, config))
  }

  private[runner] def deleteScratch(): Unit =
    if (scratchParentMade) scratchParent.foreach(CommandScratch(_).delete())

  private val home: Path = Paths.get(System.getProperty("user.home")).toAbsolutePath
  // the runner's own directories, which no operator grant may reach (#3064): its JVM's temporary directory and the
  // base the commands' scratch is made in
  private lazy val runnerPrivate: List[Path] =
    (Option(System.getProperty("java.io.tmpdir")).map(Paths.get(_)).toList :+ Confiner.ScratchBase)
      .flatMap(p => Try(p.toRealPath()).toOption)
  private val javaHome: Option[Path] = Option(System.getProperty("java.home")).map(Paths.get(_))

  private val config        = sandboxConfig.getOrElse(WorkspaceSandboxConfig.Permissive)
  private val defaultLimits = config.limits
  // the file size limit as kept: never more than a snapshot can hold whole, whatever an unvalidated config says
  private val maxFileSize: Long = math.min(defaultLimits.maxFileSize, WorkspaceSandboxConfig.MaxFileSize)
  private val defaultExclusions =
    if (config.excludePatterns.nonEmpty) config.excludePatterns
    else WorkspaceSandboxConfig.DefaultExclusions

  // Computed once at construction: allowlist entries are matched by their program key, as the command's first word
  // is - on Windows lower-cased and without a `.exe` / `.com` extension, so `GIT` and `sort.exe` entries are `git` and
  // `sort` and get those programs' rules (#1790, #1761).
  private val allowedCommandsNormalized: Set[String] =
    config.allowedCommands.map(ProgramResolver.programKey(_, isWindows))

  // Pre-formatted for use in EXECUTABLE_NOT_ALLOWED error messages; computed
  // once so we don't sort and join the set on every rejected command.
  private val allowedCommandsString: String =
    allowedCommandsNormalized.toSeq.sorted.mkString(", ")

  /** What an operation does at a path: reads it, or changes it (writes, edits, deletes). */
  private[runner] type Access = WorkspacePathPolicy.Access
  private[runner] val Access = WorkspacePathPolicy.Access

  /**
   * The path policy (design §4.33, #870), whose checks return a [[PathRefusal]] naming the refused path; the methods
   * below turn one into the protocol's `WorkspaceAgentException` at the interface's edge, as every operation of
   * [[org.llm4s.shared.WorkspaceAgentInterface]] reports a failure.
   */
  private val pathPolicy = new WorkspacePathPolicy(rootPath, config)

  private def orRefuse[A](result: Either[PathRefusal, A]): A = result.fold(r => throw r.toException, identity)

  /** The physical location of the entry `lex` names (see [[WorkspacePathPolicy.entryOf]]). */
  private def entryOf(lex: Path): Path = orRefuse(pathPolicy.entryOf(lex))

  /** The path policy's checks on `place` (see [[WorkspacePathPolicy.check]]); no call site checks a path any other way. */
  private def checkPolicy(relativePath: String, place: Path, access: Access): Unit =
    orRefuse(pathPolicy.check(relativePath, place, access))

  /** `relativePath` for an operation that follows it (see [[WorkspacePathPolicy.resolvePath]]). */
  private def resolvePath(relativePath: String, access: Access = Access.Read): Path =
    orRefuse(pathPolicy.resolvePath(relativePath, access))

  /** `relativePath` for an operation on the entry itself (see [[WorkspacePathPolicy.resolveEntry]]). */
  private def resolveEntry(relativePath: String, access: Access): Path =
    orRefuse(pathPolicy.resolveEntry(relativePath, access))

  /** What `path` names on disk, every `..` and link resolved (see [[WorkspacePathPolicy.effective]]). */
  private def effective(path: Path): Path = orRefuse(pathPolicy.effective(path))

  /**
   * The entries within `dir`, to `depth`, as `Files.walk` gives them, but with `dir` itself followed when it is a link:
   * a walk does not follow its starting link, while every other operation (a listing, a read) does. Each entry is
   * named beneath `dir` as written, so its path is the one the caller asked about, and [[withinPolicy]] judges it.
   */
  private def walkFrom(dir: Path, depth: Int, skip: Path => Boolean)(visit: Path => Unit): Unit = {
    val start = if (Files.isSymbolicLink(dir)) Try(dir.toRealPath()).getOrElse(dir) else dir
    // walked with a visitor, not Files.walk (#3061): an excluded directory is never entered (its entries are not
    // listed, checked or read), and a subdirectory that cannot be read is skipped rather than failing the call. Each
    // entry goes to `visit` as it is found, never buffered, so a walk's memory does not grow with the tree
    def named(p: Path): Path = dir.resolve(start.relativize(p))
    Files.walkFileTree(
      start,
      java.util.EnumSet.noneOf(classOf[java.nio.file.FileVisitOption]),
      math.max(depth, 0),
      new java.nio.file.SimpleFileVisitor[Path] {
        override def preVisitDirectory(
          d: Path,
          attrs: java.nio.file.attribute.BasicFileAttributes
        ): java.nio.file.FileVisitResult =
          if (d != start && skip(named(d))) java.nio.file.FileVisitResult.SKIP_SUBTREE
          else { visit(named(d)); java.nio.file.FileVisitResult.CONTINUE }
        override def visitFile(
          f: Path,
          attrs: java.nio.file.attribute.BasicFileAttributes
        ): java.nio.file.FileVisitResult = {
          if (!skip(named(f))) visit(named(f))
          java.nio.file.FileVisitResult.CONTINUE
        }
        override def visitFileFailed(f: Path, e: java.io.IOException): java.nio.file.FileVisitResult =
          java.nio.file.FileVisitResult.CONTINUE
      }
    ): Unit
  }

  /** Each entry of `dir` - beneath it to `depth` when `recursive`, else directly in it - to `visit`, unbuffered. */
  private def eachEntry(dir: Path, recursive: Boolean, depth: Int, skip: Path => Boolean)(visit: Path => Unit): Unit =
    if (recursive) walkFrom(dir, depth, skip)(p => if (p != dir) visit(p))
    else Using.resource(Files.list(dir))(_.iterator().asScala.foreach(visit))

  /** Whether an entry a walk produced passes the path policy, before anything follows it. */
  private def withinPolicy(entry: Path): Boolean =
    Try(rootPath.relativize(entry).toString).toOption.exists(pathPolicy.resolvePath(_, Access.Read).isRight)

  /**
   * The lock every mutating file operation holds, so a compare-and-set (`expectedHash`) is atomic against every other
   * file operation of this runner.
   */
  private val fileLock = new java.util.concurrent.locks.ReentrantLock(true)

  /**
   * Every process this runner starts, and the command gate (design §4.33): the one holder of process references.
   * Cancel, disconnect, shutdown and the gate all act through it, and a process leaves it only when it has exited.
   */
  // each start, inside the registry's locked start step, first re-checks where the command runs
  private[runner] val processes =
    new ProcessRegistry(
      gateWait,
      b => { checkWorkingDirectory(b); startProcess(b) },
      killWait,
      config.maxConcurrentCommands
    )

  /** The owner of the processes the direct [[executeCommand]] starts. */
  private val DirectOwner = new Object

  /**
   * `body` with the file lock and the whole command gate, both taken within one `gateWait` in all: a request queued
   * behind another file operation or a command is refused (`WORKSPACE_BUSY`, having done nothing) rather than started
   * after its client, whose deadline allows for one `gateWait`, has given up on it.
   */
  /** When the current file operation must have committed by: set by [[mutating]] as the request starts. */
  private val commitBy = new ThreadLocal[java.lang.Long]

  /**
   * Refuses (`WORKSPACE_BUSY`, nothing changed) a change about to be committed after its client has given up on it:
   * the client waits `CommandGateWait` plus a margin beyond `CommitAfterGate` for a response, so a request still
   * uncommitted past `gateWait + CommitAfterGate` (a slow hash, a slow ACL copy) is stopped before its write, move or
   * delete, never applied unseen. Called immediately before each commit step.
   */
  private def ensureInTime(path: String): Unit =
    Option(commitBy.get).foreach { by =>
      if (System.nanoTime() > by)
        throw new WorkspaceAgentException(
          s"The change to '$path' took longer than its client waits for it; nothing was changed",
          "WORKSPACE_BUSY",
          None
        )
    }

  private def mutating[A](body: => A): A = {
    val started  = System.nanoTime()
    val deadline = started + gateWait.toNanos
    commitBy.set(started + (gateWait + commitAfterGate).toNanos)
    def remaining = math.max(0L, deadline - System.nanoTime())
    def busy(what: String) =
      new WorkspaceAgentException(
        s"$what is in progress in the workspace; nothing was done (waited $gateWait)",
        "WORKSPACE_BUSY",
        None
      )
    if (!fileLock.tryLock(remaining, TimeUnit.NANOSECONDS)) throw busy("Another file operation")
    try processes.exclusive(remaining)(body)
    finally { fileLock.unlock(); commitBy.remove() }
  }

  /** The current [[org.llm4s.shared.FileSnapshotResponse.hash FileSnapshotResponse.hash]] of `resolved`, its bytes read as a stream. */
  /**
   * The [[org.llm4s.shared.FileSnapshotResponse.hash FileSnapshotResponse.hash]] of what `resolved` names, a link followed (to nothing, for a dangling one): a file
   * over `maxFileSize` is `oversized`, never read, so no snapshot or comparison reads more than the limit.
   */
  /**
   * Refuses (`NOT_A_FILE`) what is neither a directory nor a regular file - a FIFO, a socket, a device - before
   * anything opens it: opening a FIFO with no writer would block, and every file operation reads through here.
   */
  private def refuseSpecial(path: String, resolved: Path): Unit =
    if (Files.exists(resolved) && !Files.isDirectory(resolved) && !Files.isRegularFile(resolved))
      throw new WorkspaceAgentException(
        s"Path '$path' is not a regular file (a FIFO, socket or device); it is not read or written",
        "NOT_A_FILE",
        None
      )

  private def currentHash(resolved: Path): String =
    if (!Files.exists(resolved))
      // a link to nothing is an entry of its own, which a delete removes: it is not the absence of one
      if (Files.isSymbolicLink(resolved))
        // by the missing place the whole chain of links ends at: a link further along retargeted is another state
        FileSnapshotResponse.Kind.danglingHash(effective(resolved).toString)
      else FileSnapshotResponse.Kind.Absent
    else if (Files.isDirectory(resolved)) FileSnapshotResponse.Kind.Directory
    else if (!Files.isRegularFile(resolved)) {
      refuseSpecial(rootPath.relativize(resolved).toString, resolved)
      FileSnapshotResponse.Kind.Absent // not reached: refuseSpecial throws for what is neither a directory nor a file
    } else if (Files.size(resolved) > maxFileSize) FileSnapshotResponse.Kind.Oversized
    else {
      // read at most one byte past the limit, whatever the size said: a file growing while it is read is `oversized`
      val digest = java.security.MessageDigest.getInstance("SHA-256")
      val within = Using.resource(openRead(resolved)) { in =>
        val buffer = new Array[Byte](8192)
        var total  = 0L
        var n      = in.read(buffer)
        while (n != -1 && total <= maxFileSize) {
          digest.update(buffer, 0, n)
          total += n
          n = if (total <= maxFileSize) in.read(buffer) else -1
        }
        total <= maxFileSize
      }
      if (within) "sha256:" + digest.digest().map(b => f"${b & 0xff}%02x").mkString
      else FileSnapshotResponse.Kind.Oversized
    }

  /** What a delete compares: a link as itself (where it points), anything else as [[currentHash]] reads it. */
  private def entryHash(resolved: Path): String =
    if (Files.isSymbolicLink(resolved)) FileSnapshotResponse.Kind.linkHash(Files.readSymbolicLink(resolved).toString)
    else currentHash(resolved)

  private def checkExpected(
    path: String,
    resolved: Path,
    expected: String,
    hashOf: Path => String = currentHash
  ): Unit = {
    val current = hashOf(resolved)
    // an oversized file has no digest, so nothing can be compared with it
    if (current == FileSnapshotResponse.Kind.Oversized || expected == FileSnapshotResponse.Kind.Oversized)
      throw new WorkspaceAgentException(
        s"Path '$path' is larger than the maximum size limit (${maxFileSize} bytes); it cannot be compared",
        "SIZE_LIMIT_EXCEEDED",
        None
      )
    if (current != expected)
      throw new WorkspaceAgentException(
        s"Path '$path' changed: it is now $current, not $expected",
        "HASH_MISMATCH",
        None
      )
  }

  /**
   * Creates file metadata for a given path.
   *
   * @param path The file path
   * @return FileMetadata object
   */
  private def createFileMetadata(path: Path): FileMetadata = {
    val file         = path.toFile
    val relativePath = rootPath.relativize(path).toString

    FileMetadata(
      path = relativePath,
      size = file.length(),
      isDirectory = file.isDirectory,
      lastModified = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(file.lastModified()))
    )
  }

  /**
   * Checks if a path matches any of the exclusion patterns.
   *
   * @param path The path to check
   * @param excludePatterns Patterns to exclude
   * @return true if the path should be excluded
   */
  private def isExcluded(path: String, excludePatterns: List[String]): Boolean =
    WorkspaceAgentInterfaceImpl.ExcludeGlobs.of(excludePatterns).excludes(path)

  /**
   * List files and directories in a specified path, optionally recursively.
   */
  override def exploreFiles(
    path: String,
    recursive: Option[Boolean] = None,
    excludePatterns: Option[List[String]] = None,
    maxDepth: Option[Int] = None,
    returnMetadata: Option[Boolean] = None
  ): ExploreFilesResponse = mutating { // under the gate: no command swaps a link between the checks and the reads
    val resolvedPath = resolvePath(path)
    val isRecursive  = recursive.getOrElse(false)
    maxDepth.filter(_ < 0).foreach { d =>
      throw new WorkspaceAgentException(s"maxDepth must not be negative, got $d", "INVALID_ARGUMENT", None)
    }
    val depth           = maxDepth.getOrElse(if (isRecursive) 3 else 1)
    val includeMetadata = returnMetadata.getOrElse(false)
    // a request's patterns add to the configured ones, never re-expose `.git` or `node_modules` (#3061)
    val patterns = (defaultExclusions ++ excludePatterns.getOrElse(Nil)).distinct
    WorkspaceAgentInterfaceImpl.ExcludeGlobs.validated(patterns)

    if (!Files.exists(resolvedPath)) {
      throw new WorkspaceAgentException(
        s"Path '$path' does not exist",
        "PATH_NOT_FOUND",
        None
      )
    }

    if (!Files.isDirectory(resolvedPath)) {
      throw new WorkspaceAgentException(
        s"Path '$path' is not a directory",
        "NOT_A_DIRECTORY",
        None
      )
    }

    val skipExcluded = (p: Path) => isExcluded(rootPath.relativize(p).toString, patterns)
    // the walk holds the file lock and the command gate: bounded in time as a search is (#3411)
    val deadline = System.nanoTime() + matchTimeLimit.toNanos
    Try {
      // the first maxDirectoryEntries + 1 entries by path, kept as the entries stream past, so a truncated listing is
      // the first entries in order, not an arbitrary subset (#3061), and memory is bounded by the limit, not the tree
      val first = new WorkspaceAgentInterfaceImpl.FirstInOrder[Path](
        defaultLimits.maxDirectoryEntries + 1,
        p => rootPath.relativize(p).toString
      )
      eachEntry(resolvedPath, isRecursive, depth, skipExcluded) { p =>
        if (System.nanoTime() - deadline > 0L)
          throw new WorkspaceAgentException(
            s"The listing of '$path' ran past its time limit ($matchTimeLimit); list a smaller tree or a lower maxDepth",
            "TIMEOUT",
            None
          )
        if (
          withinPolicy(p) && // before anything follows a link it lists
          // the workspace's files and directories (and links to nothing, which a delete removes); a FIFO, socket or
          // device is no file any operation reads or writes, so a listing never offers it as one
          (Files.isDirectory(p) || Files.isRegularFile(p) || (Files.isSymbolicLink(p) && !Files.exists(p))) &&
          !isExcluded(rootPath.relativize(p).toString, patterns)
        ) first.offer(p)
      }
      val filteredFiles = first.sorted

      val isTruncated = filteredFiles.size > defaultLimits.maxDirectoryEntries
      val files = filteredFiles.take(defaultLimits.maxDirectoryEntries).map { p =>
        val relativePath = rootPath.relativize(p).toString
        val isDir        = Files.isDirectory(p)

        FileEntry(
          path = relativePath,
          isDirectory = isDir,
          metadata = if (includeMetadata) Some(createFileMetadata(p)) else None
        )
      }

      ExploreFilesResponse(
        commandId = "local",
        files = files,
        isTruncated = isTruncated,
        totalFound = filteredFiles.size
      )
    }.get
  }

  /**
   * Read the content of a file, with options to read specific line ranges.
   */
  override def readFile(
    path: String,
    startLine: Option[Int] = None,
    endLine: Option[Int] = None
  ): ReadFileResponse = mutating { // under the gate, as every read: see fileSnapshot
    val resolvedPath = resolvePath(path)

    if (!Files.exists(resolvedPath)) {
      throw new WorkspaceAgentException(
        s"File '$path' does not exist",
        "FILE_NOT_FOUND",
        None
      )
    }

    if (Files.isDirectory(resolvedPath)) {
      throw new WorkspaceAgentException(
        s"Path '$path' is a directory, not a file",
        "NOT_A_FILE",
        None
      )
    }
    refuseSpecial(path, resolvedPath)

    val fileSize = Files.size(resolvedPath)
    if (fileSize > maxFileSize) {
      throw new WorkspaceAgentException(
        s"File '$path' exceeds maximum size limit (${maxFileSize} bytes)",
        "SIZE_LIMIT_EXCEEDED",
        Some(s"File size: $fileSize bytes")
      )
    }

    val metadata = createFileMetadata(resolvedPath)

    // read bounded by the limit, whatever the file has grown to since its size was checked, then decoded strictly
    val read = readOrRefuse(path)(readBounded(checkedForRead(path, resolvedPath))).getOrElse(
      throw new WorkspaceAgentException(
        s"File '$path' exceeds maximum size limit (${maxFileSize} bytes)",
        "SIZE_LIMIT_EXCEEDED",
        None
      )
    )
    Try(StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(read)).toString).map { text =>
      val lines      = Source.fromString(text).getLines().toList
      val totalLines = lines.size

      // a start past the end is an empty page, never the last line again, and an end before the start is refused
      // (#3060); a start below 1 is the first line, an end past the file its last
      (startLine, endLine) match {
        case (Some(s), Some(e)) if e < s =>
          throw new WorkspaceAgentException(s"endLine $e is before startLine $s", "INVALID_ARGUMENT", None)
        case _ => ()
      }
      val start = startLine.map(l => math.max(1, l) - 1).getOrElse(0)
      val end   = endLine.map(l => math.min(l, totalLines)).getOrElse(totalLines)

      val selectedLines = if (start >= totalLines) Nil else lines.slice(start, end)
      val content       = selectedLines.mkString("\n")

      ReadFileResponse(
        commandId = "local",
        content = content,
        metadata = metadata,
        isTruncated = selectedLines.size < totalLines,
        totalLines = totalLines,
        returnedLines = selectedLines.size
      )
    } match {
      case Success(response)                   => response
      case Failure(e: WorkspaceAgentException) => throw e
      case Failure(e)                          => throw readError(path, e)
    }
  }

  /**
   * `read`, with a failure that is not already a refusal as `READ_ERROR` (#3926): a file the runner's user cannot
   * open is the caller's to hear of by its code, never an unexpected failure.
   */
  private def readOrRefuse[A](path: String)(read: => A): A =
    Try(read) match {
      case Success(a)                          => a
      case Failure(e: WorkspaceAgentException) => throw e
      case Failure(e)                          => throw readError(path, e)
    }

  /** `READ_ERROR` for `path` as the caller gave it: a file-system failure by its kind, since its message is the absolute path. */
  private def readError(path: String, e: Throwable): WorkspaceAgentException = {
    val why = e match {
      case fs: java.nio.file.FileSystemException => Option(fs.getReason).getOrElse(fs.getClass.getSimpleName)
      case other                                 => other.getMessage
    }
    new WorkspaceAgentException(s"Failed to read file '$path': $why", "READ_ERROR", None)
  }

  /**
   * `getfacl` and `setfacl`, as absolute paths: on Linux from `/usr/bin` or `/bin` only, never `PATH`, since they run
   * unconfined; elsewhere from trusted directories, as a command's program is. Never the workspace, so an agent cannot
   * plant its own. `None` where either is missing, and then no POSIX ACL is copied.
   */
  private lazy val aclTools: Option[(Path, Path)] =
    WorkspaceAgentInterfaceImpl.aclTools(programSearch, Seq(rootPath, effective(rootPath)))

  /**
   * The directory a command is about to start in, checked immediately before it starts (within the registry's start
   * step): it was pinned where it physically was, so it must still resolve to itself (no part of it swapped for a
   * link since) and still pass the path policy. A process never starts in a directory the policy has not just passed.
   */
  private def checkWorkingDirectory(builder: java.lang.ProcessBuilder): Unit =
    Option(builder.directory()).map(_.toPath).foreach { dir =>
      val relative = Try(effective(rootPath).relativize(dir).toString).getOrElse(dir.toString)
      if (effective(dir) != dir || !Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        throw new WorkspaceAgentException(
          s"The working directory '$relative' changed before the command started; it was not started",
          "PATH_ESCAPE_ATTEMPT",
          None
        )
      checkPolicy(relative, dir, Access.Read)
    }

  /**
   * Where `lex` physically leads, held to the path policy for a read: called immediately before a file is opened, so a
   * link retargeted since the request was first checked never leads a read outside the workspace or its allowed paths.
   */
  private def checkedForRead(path: String, lex: Path): Path = {
    val place = effective(lex)
    checkPolicy(path, place, Access.Read)
    // and what is there now must still be a file to open: a link retargeted at a FIFO is refused, never opened (an
    // open of one blocks until a writer comes)
    refuseSpecial(path, place)
    place
  }

  /**
   * The bytes of the file at `path`, read to at most `maxFileSize + 1`: `None` for a file over the limit, however large
   * it has grown since its size was checked, so it is never read whole into memory.
   */
  private def readBounded(path: Path): Option[Array[Byte]] =
    Using.resource(openRead(path)) { in =>
      val bytes = in.readNBytes(math.min(maxFileSize + 1, Int.MaxValue.toLong - 8).toInt)
      if (bytes.length.toLong > maxFileSize) None else Some(bytes)
    }

  /**
   * `secure(dir, name)` on `place`'s final name, relative to its directory held open, where the platform has secure
   * directory streams (Linux). `place`'s directory is a physical path (no link in it); the held directory is first
   * checked to be the one that path names (same file key, the path still resolving to itself), and a mismatch is
   * refused (`HASH_MISMATCH`), so a parent swapped for a link cannot redirect the operation. Only on a platform
   * without secure directory streams is `plain` run, by path, immediately after the caller's checks.
   */
  private def held[A](place: Path)(secure: (java.nio.file.SecureDirectoryStream[Path], Path) => A)(plain: => A): A = {
    import java.nio.file.{ LinkOption, SecureDirectoryStream }
    import java.nio.file.attribute.{ BasicFileAttributeView, BasicFileAttributes }
    val parent = place.getParent
    // a directory that no longer resolves to itself is refused below, never used by path: the plain path is only for a
    // platform without secure directory streams
    if (parent == null) plain
    else {
      val stream = Files.newDirectoryStream(parent)
      stream match {
        case s: SecureDirectoryStream[Path @unchecked] =>
          Try {
            val heldKey =
              Try(s.getFileAttributeView(classOf[BasicFileAttributeView]).readAttributes().fileKey()).toOption
            val namedKey =
              Try(
                Files.readAttributes(parent, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS).fileKey()
              ).toOption
            if (heldKey.isEmpty || heldKey != namedKey || effective(parent) != parent)
              throw new WorkspaceAgentException(
                s"Path '${rootPath.relativize(place)}' changed while it was used: its directory was replaced",
                "HASH_MISMATCH",
                None
              )
            secure(s, place.getFileName)
          }.transform(
            a => { stream.close(); scala.util.Success(a) },
            e => { Try(stream.close()); scala.util.Failure(e) }
          ).get
        case _ =>
          stream.close()
          plain
      }
    }
  }

  /** `place` opened for reading through [[held]]: relative to its held directory, never following a final link. */
  private def openRead(place: Path): java.io.InputStream =
    // where the path leads, every link followed (a read follows them), opened by name through its held directory
    held(effective(place)) { (dir, name) =>
      val options = new java.util.HashSet[java.nio.file.OpenOption]()
      options.add(StandardOpenOption.READ)
      options.add(java.nio.file.LinkOption.NOFOLLOW_LINKS)
      java.nio.channels.Channels.newInputStream(dir.newByteChannel(name, options))
    }(Files.newInputStream(place))

  /** A file's hash, as [[currentHash]] gives it, from the bytes read. */
  private def digestOf(bytes: Array[Byte]): String =
    "sha256:" + java.security.MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

  /**
   * Commits `bytes` as the content of `target`, where `path` really leads, atomically and in time: every file change
   * (a write in any mode, a line edit) is staged in a temporary file beside it and moved into place, so a reader, a
   * crash or a client that gave up sees the old content or the new, never part of either. The staged file is forced
   * to storage before the move, and the directory after it (#3414), so a write reported done survives a crash (where
   * the platform can force a directory; Windows cannot open one). Immediately before the move,
   * the path must still lead to `target` through the same links and pass the path policy, `target` must still be
   * `expected` when that is given (and the path itself `expectedAtPath`), and the change must be within its deadline ([[ensureInTime]]). File operations and
   * this runner's commands cannot change it meanwhile (the mutation lock and the command gate); these checks catch a
   * writer outside the runner, up to the move itself, the one step no file system call can fence.
   */
  private def commitStaged(
    path: String,
    target: Path,
    bytes: Array[Byte],
    expected: Option[String],
    expectedAtPath: Option[String] = None
  ): Unit = {
    import java.nio.file.{ LinkOption, SecureDirectoryStream }
    import java.nio.file.attribute.{ BasicFileAttributeView, BasicFileAttributes }
    val parent   = target.getParent
    val name     = target.getFileName
    val tempName = name.getFileSystem.getPath(s".llm4s-write-${java.util.UUID.randomUUID()}.tmp")
    val temp     = parent.resolve(tempName)
    // the directory held open: where the platform has secure directory streams (Linux), the staged file is created,
    // and moved into place, relative to this handle, so a parent swapped for a link cannot redirect either
    Using.resource(Files.newDirectoryStream(parent)) { stream =>
      val secure = stream match {
        case s: SecureDirectoryStream[Path @unchecked] => Some(s)
        case _                                         => None
      }
      // the handle, and the path, are still the directory the target was resolved in: the path still resolves to
      // itself (no part of it a link since), and the handle is the same directory as what the path names now
      def stillPinned(): Unit = {
        val held = secure.flatMap(s =>
          Try(s.getFileAttributeView(classOf[BasicFileAttributeView]).readAttributes().fileKey()).toOption
            .flatMap(Option(_))
        )
        val named =
          Try(Files.readAttributes(parent, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS).fileKey()).toOption
            .flatMap(Option(_))
        // (without a secure stream there is no handle to compare: the path check alone, immediately before each step)
        if (effective(parent) != parent || (secure.isDefined && held != named))
          throw new WorkspaceAgentException(
            s"Path '$path' changed while it was written: its directory was replaced; nothing was written",
            "HASH_MISMATCH",
            None
          )
      }
      stillPinned()
      Try {
        // created as an ordinary new file is (the process umask applies), not with a temporary file's fixed rw-------
        secure match {
          case Some(s) =>
            val options = new java.util.HashSet[java.nio.file.OpenOption]()
            options.add(StandardOpenOption.CREATE_NEW)
            options.add(StandardOpenOption.WRITE)
            options.add(LinkOption.NOFOLLOW_LINKS)
            Using.resource(s.newByteChannel(tempName, options)) { channel =>
              val buffer = java.nio.ByteBuffer.wrap(bytes)
              while (buffer.hasRemaining) channel.write(buffer): Unit
              // forced before it is moved into place (#3414): a crash after the move must not find it empty
              channel match {
                case fc: java.nio.channels.FileChannel => durability.forceFile(fc, temp)
                case _ =>
                  Using.resource(java.nio.channels.FileChannel.open(temp, StandardOpenOption.WRITE))(
                    durability.forceFile(_, temp)
                  )
              }
            }
          case None =>
            Using.resource(
              java.nio.channels.FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            ) { channel =>
              val buffer = java.nio.ByteBuffer.wrap(bytes)
              while (buffer.hasRemaining) channel.write(buffer): Unit
              durability.forceFile(channel, temp)
            }
        }
        stillPinned()
        // the replacement keeps the file's permissions (an executable script stays executable); a new file keeps the
        // mode it was created with. Not POSIX: the platform's defaults.
        // the name the metadata is copied onto is still the file staged through the handle (same file key), and each
        // change is made without following a link (copyOwnership), so a swapped directory cannot redirect them
        def sameStaged(): Unit = secure.foreach { s =>
          val staged =
            Try(
              s.getFileAttributeView(tempName, classOf[BasicFileAttributeView], LinkOption.NOFOLLOW_LINKS)
                .readAttributes()
                .fileKey()
            ).toOption
          val named =
            Try(Files.readAttributes(temp, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS).fileKey()).toOption
          if (staged.isEmpty || staged != named)
            throw new WorkspaceAgentException(
              s"Path '$path' changed while it was written: its directory was replaced; nothing was written",
              "HASH_MISMATCH",
              None
            )
        }
        // the replacement is a new inode, so it takes the file's metadata as well as its mode: its owner and group
        // (the runner runs as root over a bind mount, and a root-owned replacement would lock its owner out) and its
        // ACL. Each where the platform has it; a runner that may not chown keeps the owner it has.
        if (Files.exists(target)) secure match {
          case Some(s) =>
            // the mode, owner and group read from, and set on, entries of the held directory: no path is resolved
            Try {
              val noFollow = LinkOption.NOFOLLOW_LINKS
              val from =
                s.getFileAttributeView(name, classOf[java.nio.file.attribute.PosixFileAttributeView], noFollow)
                  .readAttributes()
              val onto =
                s.getFileAttributeView(tempName, classOf[java.nio.file.attribute.PosixFileAttributeView], noFollow)
              Try(onto.setPermissions(from.permissions()))
              Try(onto.setOwner(from.owner()))
              Try(onto.setGroup(from.group()))
            }: Unit
            // the ACL and user extended attributes have no directory-relative call in the JVM: by path, never
            // following a link, the staged file's identity checked immediately before
            sameStaged()
            WorkspaceAgentInterfaceImpl.copyExtended(target, temp, aclTools)
          case None =>
            // the mode kept (an executable script stays executable); a new file keeps the mode it was created with
            Try(Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(target)))
            WorkspaceAgentInterfaceImpl.copyOwnership(target, temp, aclTools)
        }
        val again = effective(resolvePath(path, Access.Write))
        if (again != target)
          throw new WorkspaceAgentException(
            s"Path '$path' changed while it was written: it now leads to another file; nothing was written",
            "HASH_MISMATCH",
            None
          )
        checkPolicy(path, target, Access.Write)
        expected.foreach(checkExpected(path, target, _))
        // and, when the change began at a link to nothing, the link itself: still that link, pointing where it did
        expectedAtPath.foreach(checkExpected(path, resolvePath(path, Access.Write), _))
        ensureInTime(path)
        stillPinned()
        secure match {
          // a rename within the held directory: atomic, and it replaces the file there
          case Some(s) => s.move(tempName, s, name)
          case None =>
            Files.move(
              temp,
              target,
              java.nio.file.StandardCopyOption.ATOMIC_MOVE,
              java.nio.file.StandardCopyOption.REPLACE_EXISTING
            ): Unit
        }
        // the rename itself made durable (#3414); a sync that fails is the write's failure, never a reported success
        syncDirectory(path, parent)
      }.recover { case e =>
        secure match {
          case Some(s) => Try(s.deleteFile(tempName)): Unit
          case None    => Try(Files.deleteIfExists(temp)): Unit
        }
        throw e
      }.get
    }
  }

  /**
   * Forces `dir`'s entries to storage for the change at `path` (#3414); refused `WRITE_ERROR` when that fails, so a
   * write is never reported done that a crash could undo. The change itself has landed by then.
   */
  private def syncDirectory(path: String, dir: Path): Unit =
    Try(durability.forceDirectory(dir)).failed.foreach { e =>
      throw new WorkspaceAgentException(
        s"'$path' was written, but it could not be made durable: syncing ${rootPath.relativize(dir)} failed " +
          s"(${Option(e.getMessage).getOrElse(e.toString)})",
        "WRITE_ERROR",
        None
      )
    }

  /**
   * Write content to a file, creating the file if it doesn't exist.
   */
  override def writeFile(
    path: String,
    content: String,
    mode: Option[String] = None,
    createDirectories: Option[Boolean] = None,
    expectedHash: Option[String] = None
  ): WriteFileResponse = mutating {
    val resolvedPath = resolvePath(path, Access.Write)
    refuseSpecial(path, resolvedPath)
    val writeMode  = mode.getOrElse("overwrite")
    val createDirs = createDirectories.getOrElse(false)

    if (expectedHash.isDefined && writeMode != "overwrite")
      throw new WorkspaceAgentException(
        s"expectedHash needs mode 'overwrite', not '$writeMode'",
        "INVALID_ARGUMENT",
        None
      )
    // the content's size bounded before it is encoded: every character is at least one byte (#870)
    if (content.length.toLong > maxFileSize)
      throw new WorkspaceAgentException(
        s"Content for '$path' exceeds maximum size limit (${maxFileSize} bytes)",
        "SIZE_LIMIT_EXCEEDED",
        None
      )
    // compared before anything is created, so a compare-and-set that loses changes nothing
    expectedHash.foreach(checkExpected(path, resolvedPath, _))

    writeMode match {
      case "create" =>
        if (Files.exists(resolvedPath))
          throw new WorkspaceAgentException(s"File '$path' already exists and mode is 'create'", "FILE_EXISTS", None)
      case "append" | "overwrite" => ()
      case _ =>
        throw new WorkspaceAgentException(
          s"Invalid write mode: $writeMode. Must be 'create', 'overwrite', or 'append'",
          "INVALID_ARGUMENT",
          None
        )
    }

    val bytes = content.getBytes(StandardCharsets.UTF_8)
    // the bound is on the file the write leaves: an append adds to what is there (under the mutation lock)
    val resulting =
      bytes.length.toLong + (if (writeMode == "append" && Files.isRegularFile(resolvedPath)) Files.size(resolvedPath)
                             else 0L)
    if (resulting > maxFileSize)
      throw new WorkspaceAgentException(
        s"Writing '$path' would leave it larger than the maximum size limit (${maxFileSize} bytes)",
        "SIZE_LIMIT_EXCEEDED",
        Some(s"Resulting size: $resulting bytes")
      )
    if (Files.isDirectory(resolvedPath))
      throw new WorkspaceAgentException(s"Path '$path' is a directory, not a file", "NOT_A_FILE", None)

    // only now, every refusal made, is anything created: a refused write leaves no directory behind. The directories
    // this request creates are part of its change, so a write that does not commit (refused, failed, or past its
    // deadline) removes them again: a client that gave up never finds them
    // each with its identity (its file key) as made: a roll-back removes only that directory, never one put in its place
    def identity(d: Path): Option[AnyRef] =
      Try(
        Files.readAttributes(
          d,
          classOf[java.nio.file.attribute.BasicFileAttributes],
          java.nio.file.LinkOption.NOFOLLOW_LINKS
        )
      ).toOption
        .filter(_.isDirectory)
        // its file key where the platform has one, else (Windows) its creation time: either tells it from a replacement
        .map(a => Option(a.fileKey()).getOrElse(a.creationTime()))
    var createdDirs = List.empty[(Path, Option[AnyRef])] // deepest first
    def rollBack(): Unit =
      createdDirs.foreach { case (d, made) =>
        // a directory something else filled stays, as does one whose identity is unknown or another's
        if (made.isDefined && identity(d) == made) Try(Files.delete(d))
      }
    // where the write lands, pinned once: its directories are made for it, and the commit must still lead to it
    val pinned = effective(resolvedPath)
    if (createDirs) {
      // the directories are created where the write really lands, checked by the path policy just before: through a
      // dangling link (`link -> new/dir/file`), the link target's directories
      val parent = pinned.getParent
      checkPolicy(path, parent, Access.Write)
      val missing = Iterator
        .iterate(parent)(_.getParent)
        .takeWhile(d => d != null && !Files.exists(d, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        .toList
        .reverse // shallowest first
      Try(missing.foreach { d =>
        // one at a time, each recorded only once this request made it: one another writer made meanwhile is theirs,
        // and a roll-back never removes it. Each is checked where it physically lands immediately before it is made:
        // an ancestor swapped for a link since cannot lead the next one elsewhere
        if (effective(d) != d)
          throw new WorkspaceAgentException(
            s"Path '$path' changed while its directories were created: it now leads elsewhere; nothing more was made",
            "HASH_MISMATCH",
            None
          )
        checkPolicy(path, d, Access.Write)
        Try(Files.createDirectory(d)) match {
          case Success(_) => createdDirs = (d, identity(d)) :: createdDirs
          case Failure(_: java.nio.file.FileAlreadyExistsException) if Files.isDirectory(d) => ()
          case Failure(e)                                                                   => throw e
        }
      }).flatMap { _ =>
        // a file in the way of the directory, already there, is as much a refusal as one met while creating
        if (Files.isDirectory(parent)) Success(())
        else Failure(new java.nio.file.NotDirectoryException(parent.toString))
      }.failed
        .foreach { e =>
          rollBack()
          e match {
            case refused: WorkspaceAgentException => throw refused // a path check's own refusal
            case _                                => ()
          }
          throw new WorkspaceAgentException(
            s"Cannot create the parent directories of '$path': ${e.getMessage}",
            "PARENT_NOT_A_DIRECTORY",
            None
          )
        }
    } else if (!Files.exists(resolvedPath.getParent)) {
      throw new WorkspaceAgentException(
        s"Parent directory for '$path' does not exist",
        "DIRECTORY_NOT_FOUND",
        None
      )
    }

    Try {
      // where the write really lands, held to the path policy now, immediately before anything is created there: a
      // link retargeted since the request was first checked cannot lead the write, or its directories, elsewhere. A
      // link is written through, as Files.write writes through it: the file it names changes and the link stays.
      // The target is the one pinned before any directory was made: the path must still lead there, or nothing is
      // written
      val target = pinned
      if (effective(resolvedPath) != pinned)
        throw new WorkspaceAgentException(
          s"Path '$path' changed while it was written: it now leads to another file; nothing was written",
          "HASH_MISMATCH",
          None
        )
      checkPolicy(path, target, Access.Write)
      if (!Files.isDirectory(target.getParent))
        throw new WorkspaceAgentException(
          s"Path '$path' changed while it was written: its directory is gone; nothing was written",
          "HASH_MISMATCH",
          None
        )
      import FileSnapshotResponse.Kind
      // every mode is staged and committed atomically, in time (commitStaged): what the file must still be when the
      // change commits, and what it then holds
      val (expected, staged) = writeMode match {
        case "create" => (Some(Kind.Absent), bytes)
        case "append" =>
          // what the file is and what it holds, from one read: a file deleted after it is read is still a mismatch
          // and never more of it than the limit allows: a file grown since its size was checked is refused unread
          def tooBig(size: Long) =
            new WorkspaceAgentException(
              s"Writing '$path' would leave it larger than the maximum size limit (${maxFileSize} bytes)",
              "SIZE_LIMIT_EXCEEDED",
              Some(s"Resulting size: at least $size bytes")
            )
          Try(readBounded(target)) match {
            case Success(None) => throw tooBig(maxFileSize + 1)
            case Success(Some(existing)) if existing.length.toLong + bytes.length > maxFileSize =>
              throw tooBig(existing.length.toLong + bytes.length)
            case Success(Some(existing))                       => (Some(digestOf(existing)), existing ++ bytes)
            case Failure(_: java.nio.file.NoSuchFileException) => (Some(Kind.Absent), bytes)
            case Failure(e)                                    => throw e
          }
        case _ =>
          // of `target` itself, the file the move replaces (through a link to nothing, the file it names is nothing)
          (expectedHash.map(e => if (Kind.isDangling(e)) Kind.Absent else e), bytes)
      }
      if (staged.length.toLong > maxFileSize)
        throw new WorkspaceAgentException(
          s"Writing '$path' would leave it larger than the maximum size limit (${maxFileSize} bytes)",
          "SIZE_LIMIT_EXCEEDED",
          Some(s"Resulting size: ${staged.length} bytes")
        )
      // a compare-and-set from a link to nothing compares the link too, as it was first compared, not only its target
      val atPath = expectedHash.filter(Kind.isDangling)
      Try(commitStaged(path, target, staged, expected, atPath)).recover {
        case e: WorkspaceAgentException if writeMode == "create" && e.code == "HASH_MISMATCH" =>
          throw new WorkspaceAgentException(s"File '$path' already exists and mode is 'create'", "FILE_EXISTS", None)
      }.get
      // each directory this request made is an entry in its own parent: those forced too, deepest first, up to the
      // first directory that already existed, so a crash cannot lose the new directories with the file (#3414)
      createdDirs.map(_._1.getParent).distinct.foreach(syncDirectory(path, _))

      WriteFileResponse(
        commandId = "local",
        success = true,
        path = path,
        bytesWritten = bytes.length
      )
    }.recoverWith { case e =>
      rollBack()
      Failure(e)
    }.recover {
      case refused: WorkspaceAgentException => throw refused
      case e: Exception =>
        throw new WorkspaceAgentException(
          s"Failed to write to file '$path': ${e.getMessage}",
          "WRITE_ERROR",
          None
        )
    }.get
  }

  /**
   * Perform targeted modifications to a file without rewriting the entire content.
   */
  override def modifyFile(
    path: String,
    operations: List[FileOperation]
  ): ModifyFileResponse = mutating {
    val resolvedPath = resolvePath(path, Access.Write)

    if (!Files.exists(resolvedPath)) {
      throw new WorkspaceAgentException(
        s"File '$path' does not exist",
        "FILE_NOT_FOUND",
        None
      )
    }

    if (Files.isDirectory(resolvedPath)) {
      throw new WorkspaceAgentException(
        s"Path '$path' is a directory, not a file",
        "NOT_A_FILE",
        None
      )
    }

    refuseSpecial(path, resolvedPath)
    // the file it reads, and the file it leaves, are both within the size limit (#870)
    def tooLarge(size: Long, what: String) =
      new WorkspaceAgentException(
        s"File '$path' $what the maximum size limit (${maxFileSize} bytes)",
        "SIZE_LIMIT_EXCEEDED",
        Some(s"Size: $size bytes")
      )
    // read, and later replaced, where the path really leads, held to the path policy there
    val target = effective(resolvedPath)
    checkPolicy(path, target, Access.Write)
    val currentSize = Files.size(target)
    if (currentSize > maxFileSize) throw tooLarge(currentSize, "exceeds")

    // read once, strictly as UTF-8: the bytes edited are the bytes whose hash the commit compares with
    val read    = readOrRefuse(path)(readBounded(target)).getOrElse(throw tooLarge(Files.size(target), "exceeds"))
    val decoded = Try(StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(read)).toString)
    // the file's own line ending and final newline, re-emitted as they were (#3060)
    val layout = decoded
      .map(WorkspaceAgentInterfaceImpl.LineLayout.of)
      .getOrElse(WorkspaceAgentInterfaceImpl.LineLayout("\n", true))
    val lines = decoded.map(text => Source.fromString(text).getLines().toList) match {
      case Success(fileLines) => fileLines
      case Failure(e)         => throw readError(path, e)
    }

    // Apply operations: a regex replacement within the match time limit, and never building more than the size limit
    val limits = new WorkspaceAgentInterfaceImpl.EditLimits(
      System.nanoTime() + matchTimeLimit.toNanos,
      maxFileSize,
      () =>
        new WorkspaceAgentException(
          s"The regex replacement in '$path' ran past its time limit ($matchTimeLimit); nothing was changed",
          "TIMEOUT",
          None
        ),
      () =>
        new WorkspaceAgentException(
          s"File '$path' would exceed the maximum size limit ($maxFileSize bytes) after its edits; " +
            "nothing was changed",
          "SIZE_LIMIT_EXCEEDED",
          None
        )
    )
    val modifiedLines = applyOperations(lines, operations, limits, layout)
    // measured before it is built: an edit over the limit is refused without rendering it (#3060)
    if (layout.renderedSizeUpTo(modifiedLines, maxFileSize.toLong).isEmpty)
      throw new WorkspaceAgentException(
        s"File '$path' would exceed the maximum size limit ($maxFileSize bytes); nothing was changed",
        "SIZE_LIMIT_EXCEEDED",
        Some(s"Size: more than $maxFileSize bytes")
      )
    val edited = layout.render(modifiedLines).getBytes(StandardCharsets.UTF_8)

    // committed atomically and in time, as a write is, and only if the file is still what was read; no change, no
    // write (#3060)
    if (java.util.Arrays.equals(edited, read)) ModifyFileResponse(commandId = "local", success = true, path = path)
    else
      Try(commitStaged(path, target, edited, Some(digestOf(read)))) match {
        case Success(_) =>
          ModifyFileResponse(
            commandId = "local",
            success = true,
            path = path
          )
        case Failure(refused: WorkspaceAgentException) => throw refused
        case Failure(e) =>
          throw new WorkspaceAgentException(
            s"Failed to write modified content to file '$path': ${e.getMessage}",
            "WRITE_ERROR",
            None
          )
      }
  }

  /**
   * What is at `path`, read under the mutation lock so it is never a write half done: its kind, the hash a
   * compare-and-set compares with and, when asked for, its exact text, with the hash taken from the same bytes.
   */
  override def fileSnapshot(
    path: String,
    includeContent: Boolean = true,
    followLinks: Boolean = true
  ): FileSnapshotResponse =
    // under the gate as well as the lock: a command cannot swap a link it resolved through while it is read
    mutating {
      import FileSnapshotResponse.Kind
      // a link described as itself is never followed; anything else is resolved and checked as any path
      val resolved = if (followLinks) resolvePath(path) else resolveEntry(path, Access.Read)
      def response(kind: String, hash: String, size: Long, content: Option[String], error: Option[String]) =
        FileSnapshotResponse("local", path, kind, hash, size, content, error)
      if (!followLinks && Files.isSymbolicLink(resolved))
        response(Kind.Link, entryHash(resolved), 0L, None, None)
      else if (!Files.exists(resolved) && Files.isSymbolicLink(resolved))
        response(
          Kind.Dangling,
          Kind.danglingHash(effective(resolved).toString), // where the whole chain ends, as currentHash
          0L,
          None,
          Some("a link to something that does not exist")
        )
      else if (!Files.exists(resolved))
        response(Kind.Absent, Kind.Absent, 0L, None, None)
      else if (Files.isDirectory(resolved)) response(Kind.Directory, Kind.Directory, 0L, None, None)
      else {
        // classified, sized, hashed and read from one place: where the path leads now, checked immediately before, so
        // a file deleted or replaced meanwhile is reported as what it has become, never as a file with another's hash
        val place = checkedForRead(path, resolved)
        def size  = Try(Files.size(place)).getOrElse(0L)
        if (!Files.exists(place)) response(Kind.Absent, Kind.Absent, 0L, None, None)
        else if (Files.isDirectory(place)) response(Kind.Directory, Kind.Directory, 0L, None, None)
        else if (!includeContent) {
          val hash = currentHash(place)
          val kind =
            if (hash == Kind.Absent) Kind.Absent else if (hash == Kind.Directory) Kind.Directory else Kind.File
          response(kind, hash, if (kind == Kind.File) size else 0L, None, None)
        } else if (size > maxFileSize)
          response(
            Kind.File,
            Kind.Oversized,
            size,
            None,
            Some(s"the file is $size bytes, larger than the limit of ${maxFileSize} bytes")
          )
        else {
          // read once, bounded by the limit even if the file grew since its size was read
          Try(Using.resource(openRead(place))(_.readNBytes((maxFileSize + 1).toInt))) match {
            // deleted since it was classified: what it has become
            case Failure(_: java.nio.file.NoSuchFileException) => response(Kind.Absent, Kind.Absent, 0L, None, None)
            case Failure(e)                                    => throw e
            case Success(bytes) =>
              if (bytes.length.toLong > maxFileSize)
                response(
                  Kind.File,
                  Kind.Oversized,
                  size,
                  None,
                  Some(s"the file is larger than the limit of ${maxFileSize} bytes")
                )
              else {
                val decoded = Try(
                  StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes))
                    .toString
                )
                response(
                  Kind.File,
                  FileSnapshotResponse.hashOf(bytes),
                  bytes.length.toLong,
                  decoded.toOption,
                  decoded.failed.toOption.map(_ => "the file is not valid UTF-8 text")
                )
              }
          }
        }
      }
    }

  /** Deletes the file, or the empty directory, `path`; with `expectedHash`, only if its hash is still that. */
  override def deleteFile(path: String, expectedHash: Option[String] = None): DeleteFileResponse =
    mutating {
      // the entry itself: a link is removed, never followed, so only its directory is held to the path checks
      val resolved = resolveEntry(path, Access.Write)
      if (resolved == rootPath)
        throw new WorkspaceAgentException("The workspace root cannot be deleted", "INVALID_ARGUMENT", None)
      // acted on where it physically is, the parent resolved through links: the same entry, checked and removed
      val entry = entryOf(resolved)
      expectedHash.foreach(checkExpected(path, entry, _, entryHash))
      if (!Files.exists(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        throw new WorkspaceAgentException(s"File '$path' does not exist", "FILE_NOT_FOUND", None)
      val wasDirectory = Files.isDirectory(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS)
      // immediately before the removal, as before a write's commit: the path still names the same entry, through the
      // same links and passing the path policy, and the change is within its deadline
      if (entryOf(resolveEntry(path, Access.Write)) != entry)
        throw new WorkspaceAgentException(
          s"Path '$path' changed while it was deleted: it now leads elsewhere; nothing was deleted",
          "HASH_MISMATCH",
          None
        )
      expectedHash.foreach(checkExpected(path, entry, _, entryHash)) // and still what was compared
      ensureInTime(path)
      Try(
        held(entry)((dir, name) => if (wasDirectory) dir.deleteDirectory(name) else dir.deleteFile(name))(
          Files.delete(entry)
        )
      ).recoverWith {
        // a held directory's removal of a non-empty one, however the platform words it
        case _ if wasDirectory && Try(Using.resource(Files.list(entry))(_.findAny().isPresent)).getOrElse(false) =>
          scala.util.Failure(new java.nio.file.DirectoryNotEmptyException(entry.toString))
      } match {
        case Success(_) => DeleteFileResponse("local", path, wasDirectory)
        case Failure(_: java.nio.file.DirectoryNotEmptyException) =>
          throw new WorkspaceAgentException(
            s"Directory '$path' is not empty; delete the files in it",
            "DIRECTORY_NOT_EMPTY",
            None
          )
        case Failure(e) =>
          throw new WorkspaceAgentException(s"Failed to delete '$path': ${e.getMessage}", "WRITE_ERROR", None)
      }
    }

  /**
   * Apply file operations to a list of lines.
   *
   * @param lines Original file lines
   * @param operations Operations to apply
   * @param limits     when a regex replacement must end by, and the most characters it may leave
   * @return Modified lines
   */
  private def applyOperations(
    lines: List[String],
    operations: List[FileOperation],
    limits: WorkspaceAgentInterfaceImpl.EditLimits,
    layout: WorkspaceAgentInterfaceImpl.LineLayout
  ): List[String] =
    operations.foldLeft(lines) { (currentLines, operation) =>
      // content over the limit on its own is refused before it is split, and the file is measured after each
      // operation, never built, so a run of edits stops at the limit, not after it (#3060)
      def fits(content: String): String =
        if (WorkspaceAgentInterfaceImpl.utf8Length(content, limits.maxChars) > limits.maxChars) throw limits.tooLarge()
        else content
      val next = operation match {
        case ReplaceOperation(_, startLine, endLine, newContent) =>
          val start = startLine - 1
          val end   = endLine

          // strictly 1 <= start <= end <= the file's lines: never clamped, never an insert in disguise (#3060)
          if (startLine < 1 || endLine < startLine || endLine > currentLines.size) {
            throw new WorkspaceAgentException(
              s"Invalid line range: $startLine-$endLine for file with ${currentLines.size} lines",
              "INVALID_ARGUMENT",
              None
            )
          }

          currentLines.take(start) ++ WorkspaceAgentInterfaceImpl.linesOf(fits(newContent)) ++ currentLines.drop(end)

        case InsertOperation(_, afterLine, newContent) =>
          val pos = afterLine

          if (pos < 0 || pos > currentLines.size) {
            throw new WorkspaceAgentException(
              s"Invalid line position: $afterLine",
              "INVALID_ARGUMENT",
              None
            )
          }

          currentLines.take(pos) ++ WorkspaceAgentInterfaceImpl.linesOf(fits(newContent)) ++ currentLines.drop(pos)

        case DeleteOperation(_, startLine, endLine) =>
          val start = startLine - 1
          val end   = endLine

          if (startLine < 1 || endLine < startLine || endLine > currentLines.size) {
            throw new WorkspaceAgentException(
              s"Invalid line range: $startLine-$endLine for file with ${currentLines.size} lines",
              "INVALID_ARGUMENT",
              None
            )
          }

          currentLines.take(start) ++ currentLines.drop(end)

        case RegexReplaceOperation(_, pattern, replacement, flags) =>
          val patternFlags = flags.getOrElse("")
          val regexFlags = {
            var result = 0
            if (patternFlags.contains("i")) result |= Pattern.CASE_INSENSITIVE
            if (patternFlags.contains("m")) result |= Pattern.MULTILINE
            if (patternFlags.contains("s")) result |= Pattern.DOTALL
            result
          }

          val replaceGlobally = patternFlags.contains("g")

          // Every line's matching shares the request's deadline, and the replaced lines together stay within the
          // file size limit: a pattern or a replacement that would run on or grow without end is stopped, and the
          // file is left unchanged (#3051).
          var produced  = 0L
          def remaining = math.max(0L, limits.maxChars - produced)
          def kept(line: String): String = {
            produced += line.length + 1L
            if (produced > limits.maxChars) throw limits.tooLarge()
            line
          }

          // A pattern refused, invalid or failing on a line is an error, never a silent literal replace (#3060)
          def refused(why: String) =
            new WorkspaceAgentException(
              s"The pattern '$pattern' cannot be used: $why; nothing was changed",
              "INVALID_ARGUMENT",
              None
            )

          WorkspaceRegexSafetyManager.safeCompile(pattern, regexFlags) match {
            case Right(regex) =>
              val deadline = Some(limits.deadline)
              currentLines.map { line =>
                limits.inTime()
                val replaced =
                  if (replaceGlobally)
                    WorkspaceRegexSafetyManager
                      .safeReplaceAll(regex, line, replacement, deadline = deadline, maxOutputChars = remaining)
                  else
                    WorkspaceRegexSafetyManager
                      .safeReplaceFirst(regex, line, replacement, deadline = deadline, maxOutputChars = remaining)
                replaced match {
                  case Right(result)                                        => kept(result)
                  case Left(WorkspaceRegexSafetyManager.OutputLimitReached) => throw limits.tooLarge()
                  case Left(WorkspaceRegexSafetyManager.TimeLimitReached)   => throw limits.timeout()
                  // the step budget and the deadline both bound the matching: whichever trips first is the same refusal
                  case Left(WorkspaceRegexSafetyManager.WorkLimitReached) => throw limits.timeout()
                  case Left(err) =>
                    limits.inTime()
                    throw refused(err)
                }
              }
            case Left(err) => throw refused(err)
          }
      }
      if (layout.renderedSizeUpTo(next, limits.maxChars).isEmpty) throw limits.tooLarge()
      next
    }

  /**
   * Search for content in files across the workspace.
   *
   * Bounded (#3051): it is refused (`TIMEOUT`) once it has matched for `matchTimeLimit`; `contextLines` is clamped to
   * `0..MaxContextLines`; each line returned is cut to `MaxSearchLineChars`; and matches stop being added, with
   * `isTruncated` set, before the matches' text would exceed `maxOutputSize` encoded bytes.
   */
  override def searchFiles(
    paths: List[String],
    query: String,
    searchType: String,
    recursive: Option[Boolean] = None,
    excludePatterns: Option[List[String]] = None,
    contextLines: Option[Int] = None
  ): SearchFilesResponse = mutating { // under the gate, as every read: see fileSnapshot
    import WorkspaceAgentInterfaceImpl.{ clipLine, encodedLength, MaxContextLines, SearchMatchOverhead }
    val deadline    = System.nanoTime() + matchTimeLimit.toNanos
    val isRecursive = recursive.getOrElse(true)
    val context     = math.max(0, math.min(contextLines.getOrElse(2), MaxContextLines))
    // a request's patterns add to the configured ones (#3061)
    val patterns = (defaultExclusions ++ excludePatterns.getOrElse(Nil)).distinct
    WorkspaceAgentInterfaceImpl.ExcludeGlobs.validated(patterns)
    def timedOut() =
      new WorkspaceAgentException(
        s"The search ran past its time limit ($matchTimeLimit); narrow its paths or simplify the query",
        "TIMEOUT",
        None
      )
    def inTime(): Unit = if (System.nanoTime() - deadline > 0L) throw timedOut()

    if (!List("regex", "literal").contains(searchType)) {
      throw new WorkspaceAgentException(
        s"Invalid search type: $searchType. Must be 'regex' or 'literal'",
        "INVALID_ARGUMENT",
        None
      )
    }

    // Prepare regex pattern. An unsafe/invalid regex degrades to literal
    // substring search, which changes match semantics, so we log it rather than
    // failing silently.
    val pattern = if (searchType == "literal") {
      WorkspaceRegexSafetyManager.compileLiteral(query)
    } else {
      // a refused or invalid regex is an error, never a literal search that finds nothing (#3060)
      WorkspaceRegexSafetyManager.safeCompile(query) match {
        case Right(p) => p
        case Left(err) =>
          throw new WorkspaceAgentException(
            s"The search regex '$query' cannot be used: $err; use searchType 'literal' for a plain substring",
            "INVALID_ARGUMENT",
            None
          )
      }
    }

    // Every path checked first, as before: one that does not exist refuses the whole search, having searched nothing
    val roots = paths.map { path =>
      val resolvedPath = resolvePath(path)

      if (!Files.exists(resolvedPath)) {
        throw new WorkspaceAgentException(
          s"Path '$path' does not exist",
          "PATH_NOT_FOUND",
          None
        )
      }

      val isDir = Files.isDirectory(resolvedPath)
      // a path named outright is held to the same rule as a walked one: a FIFO or socket is refused, never opened
      if (!isDir) refuseSpecial(path, resolvedPath)
      (resolvedPath.normalize(), isDir)
    }

    val matches      = ListBuffer.empty[SearchMatch]
    var totalMatches = 0
    var done         = false // used to break out once we've observed one match past the cap

    // stop scanning as soon as we've counted one result beyond the configured
    // max; that allows us to report `isTruncated` correctly while avoiding a
    // full workspace sweep. the `totalMatches` value is therefore only guaranteed
    // to be accurate up to maxSearchResults+1.
    // the matches' text, in the bytes it takes in the response, is kept within the workspace's output limit
    var responseBytes = 0L

    // Each file once, however many of the paths cover it (#3060): a path named twice, or inside a directory another
    // path walks, is not walked again (#3411). Files are searched as the walk finds them, never collected first, and
    // the walk shares the request's deadline: it holds the file lock and the command gate as the matching does
    def search(file: Path): Unit = {
      inTime()
      val relativePath = rootPath.relativize(file).toString

      // opened where it physically is, checked immediately before: an entry retargeted since the walk is skipped
      // and read bounded by the limit, as every read is: a file over it, or grown past it, is skipped unread whole
      Try(readBounded(checkedForRead(relativePath, file))).toOption.flatten
        .flatMap(bytes =>
          Try(StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString).toOption
        )
        .map(text => Source.fromString(text).getLines().toVector)
        .foreach { lines =>
          for ((line, lineIndex) <- lines.zipWithIndex if !done) {
            inTime()
            // where the first match starts, if the line matches
            val matchStart =
              WorkspaceRegexSafetyManager.safeFindStart(pattern, line, deadline = Some(deadline)) match {
                case Right(m)                                           => m
                case Left(WorkspaceRegexSafetyManager.TimeLimitReached) => throw timedOut()
                case Left(WorkspaceRegexSafetyManager.WorkLimitReached) => throw timedOut()
                case Left(err) =>
                  inTime() // a match stopped at the deadline ends the search
                  throw new WorkspaceAgentException(
                    s"The search regex '$query' failed on '$relativePath' line ${lineIndex + 1}: $err",
                    "INVALID_ARGUMENT",
                    None
                  )
              }

            matchStart.foreach { start =>
              totalMatches += 1

              if (matches.size < defaultLimits.maxSearchResults) {
                val lineNumber    = lineIndex + 1
                val beforeContext = lines.slice(math.max(0, lineIndex - context), lineIndex).map(clipLine(_)).toList
                val afterContext  = lines.slice(lineIndex + 1, lineIndex + 1 + context).map(clipLine(_)).toList
                val found = SearchMatch(
                  path = relativePath,
                  line = lineNumber,
                  matchText = clipLine(line, start),
                  contextBefore = beforeContext,
                  contextAfter = afterContext
                )
                val size = SearchMatchOverhead + encodedLength(found.path) + encodedLength(found.matchText) +
                  (found.contextBefore ++ found.contextAfter).iterator.map(encodedLength(_) + 3L).sum
                // a match that would take the response past the limit is not added, and the search ends truncated
                if (responseBytes + size > defaultLimits.maxOutputSize) done = true
                else {
                  responseBytes += size
                  matches += found
                }
              }

              // once we've seen one hit past the cap we can stop scanning entirely
              if (totalMatches > defaultLimits.maxSearchResults) {
                done = true
              }
            }
          }
        }
    }

    WorkspaceAgentInterfaceImpl
      .uncoveredRoots(roots, isRecursive, p => isExcluded(rootPath.relativize(p).toString, patterns))
      .foreach { case (root, isDir) =>
        if (!done) {
          if (!isDir) search(root)
          else
            WorkspaceAgentInterfaceImpl.stoppable {
              eachEntry(root, isRecursive, Int.MaxValue, p => isExcluded(rootPath.relativize(p).toString, patterns)) {
                p =>
                  inTime()
                  if (done) throw WorkspaceAgentInterfaceImpl.StopWalk
                  if (
                    withinPolicy(p) && // before anything follows a link it lists
                    Files.isRegularFile(p) &&
                    !isExcluded(rootPath.relativize(p).toString, patterns)
                  ) search(p)
              }
            }
        }
      }

    SearchFilesResponse(
      commandId = "local",
      matches = matches.toList,
      isTruncated = totalMatches > matches.size,
      totalMatches = totalMatches
    )
  }

  /**
   * Windows `cmd.exe` built-in commands that have no standalone `.exe` on PATH.
   * When [[isWindows]] is `true` and the first argv token is one of these, we
   * prepend `Seq("cmd.exe", "/d", "/c")` so the OS can locate the command (`/d`: no AutoRun command from the
   * registry runs first, #1792).
   * `ProcessBuilder` joins the vector into one command line that cmd.exe
   * parses again, quoting an argument only for a space, tab, `"`, `<` or `>`:
   * cmd.exe still splits on `,`, `;` and `=`, and interprets `&`, `|`, `<`,
   * `>`, `^` and `%`. [[ForbiddenArgChars]] and [[CommandPolicy]] refuse those
   * characters in a built-in's arguments (#1715).
   */
  private val WindowsBuiltins: Set[String] = CommandPolicy.WindowsBuiltins

  /** Whether the runner really runs on Windows, whatever `isWindows` says (tests set it on other hosts). */
  private val windowsHost: Boolean = System.getProperty("os.name", "").startsWith("Windows")

  /**
   * The null device every command reads its standard input from (#1728): `NUL` on Windows, `/dev/null` elsewhere.
   * Chosen by the host the runner runs on, not by `isWindows`, which tests set to exercise the Windows checks on
   * another host; on that host `NUL` would name a missing file and the command would fail to start.
   */
  private val nullDevice: java.io.File =
    new java.io.File(if (windowsHost) "NUL" else "/dev/null")

  /**
   * Shell metacharacters that must be rejected in every argument token, even
   * after tokenization.  These characters can still trigger command chaining
   * or redirection when the final argv is handed to `cmd.exe /c` (Windows
   * built-ins) or to a shell that is invoked indirectly.
   *
   *  - `&`, `|`           – command chaining / piping
   *  - `<`, `>`           – I/O redirection
   *  - `^`                – cmd.exe escape / line continuation
   *  - `;`                – command separator (sh) / ignored but confusing (cmd)
   *  - `` ` ``            – shell command substitution (bash/sh)
   *  - `$`                – shell variable expansion (bash/sh)
   *  - `%`                – cmd.exe environment variable expansion (e.g. `%PATH%`)
   */
  private val ForbiddenArgChars: Set[Char] = Set('&', '|', '<', '>', '^', ';', '`', '$', '%')

  /**
   * Check a command and build the process that runs it, using direct argument-vector
   * execution (no shell interpolation).  The first token of the command must appear in
   * `config.allowedCommands` (see [[org.llm4s.shared.WorkspaceSandboxConfig.allowedCommands WorkspaceSandboxConfig.allowedCommands]]);
   * absolute/relative paths to executables are rejected, and the runner looks
   * the program up itself in trusted directories only (see layer 10).
   *
   * Validation layers (applied in order):
   *  1. `SHELL_DISABLED`              – sandbox config prohibits execution
   *  2. `EMPTY_COMMAND`               – tokenized argv is empty
   *  3. `EXECUTABLE_PATH_NOT_ALLOWED` – first token contains `/` or `\`
   *  4. `EXECUTABLE_NOT_ALLOWED`      – first token not in `config.allowedCommands`
   *  5. `FORBIDDEN_CHARACTERS`        – any token contains a character from
   *                                      [[ForbiddenArgChars]] (`&`, `|`, `<`,
   *                                      `>`, `^`, `;`, `` ` ``, `$`, `%`)
   *  6. `PATH_ESCAPE_ATTEMPT`         – the working directory really lies outside
   *                                      the workspace (a symbolic link out of it)
   *  7. `ENVIRONMENT_NOT_ALLOWED`     – `environment` sets a variable other than
   *                                      `LANG`, `LANGUAGE`, `LC_*`, `TZ`, `TERM`,
   *                                      `COLUMNS`, `LINES`, `NO_COLOR`
   *  8. `ARGUMENT_NOT_ALLOWED`        – an option that writes, deletes, runs a
   *                                      program or follows links (`find -exec`,
   *                                      `sort -o`, `git -c`, a git subcommand that
   *                                      is not a read, a second `uniq` operand)
   *  9. `PATH_ESCAPE_ATTEMPT`         – an argument names a location outside the
   *                                      workspace, links followed (on POSIX, an
   *                                      `rm` / `unlink` operand or `mv` source
   *                                      naming a link itself is judged by the
   *                                      directory holding it, #1730); and an `mv`
   *                                      or `cp` of several sources, one of whose
   *                                      paths goes through a name another
   *                                      source's operation changes, is refused
   *                                      with `ARGUMENT_NOT_ALLOWED` (#1776)
   *
   * 10. `EXECUTABLE_NOT_ALLOWED` / `EXECUTABLE_NOT_FOUND` – the program is found
   *                                      only where the runner never starts one
   *                                      from (the workspace, the runner's own
   *                                      working directory, a relative `PATH`
   *                                      entry), or nowhere (#1790)
   * 11. `GIT_CONFIG_NOT_ALLOWED` / `EXECUTION_FAILED` – `git` only: the repository's configuration holds what the
   *                                      runner cannot switch off (an include, a configured hook, a driver name `-c`
   *                                      cannot express), or cannot be listed; otherwise git is started as
   *                                      [[GitSandbox]] describes, so the repository cannot make it run a program (#1721)
   *
   * Layers 7-9 are [[CommandPolicy]], which documents each program's rules (#1715). Layer 10 is [[ProgramResolver]]:
   * the program is started by the absolute path it resolves, never by its bare name, so neither `CreateProcess` (which
   * searches the runner's current directory before the system directory) nor the JDK's `PATH` search (which reads a
   * relative entry from the command's working directory) picks a file an agent wrote. On Windows the first word is
   * matched by its program key: case-insensitively and without a `.exe` / `.com` extension.
   *
   * On Windows, if the first token is a [[WindowsBuiltins]] built-in that has
   * no standalone `.exe`, the system directory's `cmd.exe` (by its absolute path),
   * `/d` (no AutoRun command) and `/c` are prepended to the already-tokenized vector so each argument is
   * still passed as a distinct string (not a raw command string).  The
   * forbidden-character check runs before this routing step, so no dangerous
   * token ever reaches cmd.exe.
   *
   * The command's standard input is the null device (#1728), so a program that reads it ends at once. Its `PATH` keeps
   * only the entries the runner itself would search, or the system directories when none is left
   * ([[ProgramResolver.childPath]]), and on Windows it runs with
   * `NoDefaultCurrentDirectoryInExePath=1`, so a program it starts by name is never one from the workspace (#1792).
   *
   * Both ways a command reaches the runner go through this one function: [[executeCommand]] (the direct path)
   * and the WebSocket protocol's `ExecuteCommandCommand` (`WebSocketCommandExecutor`, #1756), which streams the
   * process's output instead of collecting it. Neither runs a shell over the command string.
   *
   * @return the process to start and the timeout that applies to it, or the refusal, carrying the code above
   */
  private[runner] def prepareCommand(
    command: String,
    workingDirectory: Option[String],
    timeout: Option[FiniteDuration],
    environment: Option[Map[String, String]]
  ): Either[WorkspaceAgentException, PreparedCommand] =
    Try(prepareCommandOrThrow(command, workingDirectory, timeout, environment)).toEither.left.map {
      case refused: WorkspaceAgentException => refused
      case other =>
        new WorkspaceAgentException(
          Option(other.getMessage).getOrElse("Failed to prepare command"),
          "EXECUTION_FAILED",
          None
        )
    }

  private def prepareCommandOrThrow(
    command: String,
    workingDirectory: Option[String],
    timeout: Option[FiniteDuration],
    environment: Option[Map[String, String]]
  ): PreparedCommand = {
    if (!config.shellAllowed) {
      throw new WorkspaceAgentException(
        "Shell execution is disabled by sandbox config (shellAllowed=false)",
        "SHELL_DISABLED",
        None
      )
    }

    // the default, the workspace root, goes through the path policy like any directory given
    // pinned where it physically is: the process starts there, re-checked immediately before (checkWorkingDirectory)
    val workDir = effective(resolvePath(workingDirectory.getOrElse("."))).toFile

    if (!workDir.exists() || !workDir.isDirectory) {
      throw new WorkspaceAgentException(
        s"Working directory does not exist or is not a directory",
        "INVALID_DIRECTORY",
        None
      )
    }

    val env = environment.getOrElse(Map.empty)

    // a timeout of zero or less would start the command only to kill it at once (#3062)
    timeout.filter(_ <= scala.concurrent.duration.Duration.Zero).foreach { t =>
      throw new WorkspaceAgentException(s"timeout must be positive, got $t", "INVALID_ARGUMENT", None)
    }

    // --- Security fix (Issue #787): direct argument-vector execution ----------
    // Tokenize without involving any shell so metacharacters are inert.
    // the tokenizer the shell tool uses too (#3062): any whitespace separates, `""` is an empty argument, and an
    // unclosed quote is refused rather than read to the end
    val argv = org.llm4s.util.process.CommandTokenizer
      .tokenize(command, backslashEscapes = !isWindows)
      .fold(reason => throw new WorkspaceAgentException(reason, "INVALID_ARGUMENT", None), identity)

    if (argv.isEmpty) {
      throw new WorkspaceAgentException(
        "Command string is empty",
        "EMPTY_COMMAND",
        None
      )
    }

    val executable = argv.head

    // Reject any executable that contains a path separator; callers must use
    // a bare name so the OS resolves it through PATH rather than a crafted path.
    if (executable.contains("/") || executable.contains("\\")) {
      throw new WorkspaceAgentException(
        s"Executable paths are not allowed ('$executable'). Use a bare command name.",
        "EXECUTABLE_PATH_NOT_ALLOWED",
        None
      )
    }

    // On Windows, command names are case-insensitive (GIT == git) and may carry `.exe` / `.com` (git.exe == git).
    val execLower = ProgramResolver.programKey(executable, isWindows)

    if (!allowedCommandsNormalized.contains(execLower)) {
      throw new WorkspaceAgentException(
        s"Executable '$executable' is not in the allowed list. " +
          s"Permitted executables: $allowedCommandsString",
        "EXECUTABLE_NOT_ALLOWED",
        None
      )
    }

    // Layer 5: reject any token that carries a shell metacharacter.
    // This is the critical defence for the Windows cmd.exe /c code path:
    // even though each token is a separate argv entry, cmd.exe still
    // interprets &, |, <, >, ^, and ; when it reconstructs the command line.
    argv.find(token => token.exists(ForbiddenArgChars.contains)).foreach { badToken =>
      badToken.find(ForbiddenArgChars.contains) match {
        case Some(badChar) =>
          throw new WorkspaceAgentException(
            s"Argument '$badToken' contains the forbidden character '$badChar'. " +
              s"Shell metacharacters are not allowed for security reasons. " +
              s"Forbidden characters: ${ForbiddenArgChars.toSeq.sorted.mkString("'", "', '", "'")}.",
            "FORBIDDEN_CHARACTERS",
            None
          )
        case None =>
      }
    }

    // Layer 6 (#1715): the working directory is judged by where it really leads, so
    // a symbolic link out of the workspace is refused.
    val realRoot    = Try(rootPath.toRealPath()).getOrElse(rootPath)
    val realWorkDir = Try(workDir.toPath.toRealPath()).getOrElse(workDir.toPath)
    if (!realWorkDir.startsWith(realRoot)) {
      throw new WorkspaceAgentException(
        s"Working directory '${workingDirectory.getOrElse(".")}' leads outside the workspace",
        CommandPolicy.PathEscapeAttempt,
        None
      )
    }
    // Layers 7-9 (#1715): the allowlist names programs, but an allowed program can
    // still write, delete or run another one through its environment
    // (`GIT_EXTERNAL_DIFF`) or its own options (`find -exec`, `git -c`, `sort -o`),
    // or reach outside the workspace through a path argument (`cat /etc/passwd`).
    // CommandPolicy checks them in that order, judging each path argument by where
    // it really leads.
    CommandPolicy
      .refusal(execLower, argv.tail, isWindows, realWorkDir, realRoot, env, Some(workDir.toPath), Some(rootPath))
      .foreach(refused => throw new WorkspaceAgentException(refused.message, refused.code, None))
    // Layer 10 (#1790): start the program by an absolute path found only in trusted directories. A bare name would
    // let CreateProcess run `<name>.exe` from the runner's current directory before the system directory, and the
    // JDK's PATH search read a relative entry from the working directory, inside the workspace.
    val untrustedRoots = Seq(rootPath, realRoot, workDir.toPath)
    def resolved(found: Either[CommandPolicy.Refusal, Path]): String =
      found.fold(refused => throw new WorkspaceAgentException(refused.message, refused.code, None), _.toString)

    // On Windows, built-in commands (echo, dir, type, …) live inside cmd.exe
    // and cannot be launched as standalone processes.  We prepend the system
    // directory's cmd.exe, "/d" (skip the registry's AutoRun command, #1792)
    // and "/c" to the *already-tokenized* vector so each
    // argument is still a separate string, and name the built-in by its key
    // (`echo`, never `echo.exe`, which cmd.exe would look for as a program).
    // ProcessBuilder still joins them into one command line that cmd.exe
    // re-parses, so the characters it would split or interpret were refused
    // above (ForbiddenArgChars and CommandPolicy, #1715).
    val routedThroughCmd = isWindows && WindowsBuiltins.contains(execLower)
    val finalArgv: Seq[String] =
      if (routedThroughCmd)
        Seq(
          resolved(ProgramResolver.resolveSystem("cmd", programSearch, untrustedRoots)),
          "/d",
          "/c",
          execLower
        ) ++ argv.tail
      else
        // a suffix the command wrote (`tool.com`) is the file to run, never `tool.exe` beside it (#3059)
        resolved(ProgramResolver.resolve(withSuffix(executable, execLower), programSearch, untrustedRoots)) +: argv.tail
    // --------------------------------------------------------------------------

    // Use java.lang.ProcessBuilder with the tokenized argv directly – no shell
    // wrapper.  This preserves the destroyForcibly() and waitFor(timeout) APIs
    // introduced in #830 for reliable timeout handling.
    val builder = new java.lang.ProcessBuilder(finalArgv.asJava)
    builder.directory(workDir)
    // Nothing ever writes to the command's standard input, so give it the null device: a program that reads stdin
    // (`cat`, `sort`, `wc`, `grep x` with no file) gets end-of-file at once instead of waiting on an open pipe until
    // the command timeout (#1728).
    builder.redirectInput(java.lang.ProcessBuilder.Redirect.from(nullDevice))
    // the runner's token never reaches a command: with it, a command could drive the runner over loopback (#3046)
    builder.environment().remove(RunnerHandshake.TokenEnvVar): Unit
    // only the variables a program needs to run are inherited (#3064): a secret passed to the runner's container
    // (`docker run -e`) never reaches a command, whatever program the allowlist adds. An operator's
    // `inheritedVariables` add to the list; validation keeps loader variables and the runner's own out of it
    builder.environment().keySet().removeIf { name =>
      !WorkspaceAgentInterfaceImpl.inheritsVariable(name) && !config.inheritedVariables.contains(name)
    }: Unit
    env.foreach { case (k, v) => builder.environment().put(k, v) }
    // The program may start another by name (`#!/usr/bin/env x`, sbt starting java), searching PATH from the
    // workspace: give it only the PATH entries the runner itself would search (#1792). No entry left: the system
    // directories (#1805), since without a PATH sh and bash search a default ending in `.`; only when even those are
    // untrusted, no PATH, since an empty one is read as the current directory.
    ProgramResolver.childPath(programSearch, untrustedRoots) match {
      case Some(path) => builder.environment().put("PATH", path)
      case None       => builder.environment().remove("PATH")
    }
    // On Windows, cmd.exe and CreateProcess search the current directory - the workspace - for a program named
    // without a path before PATH; this stops it, for every command and anything it starts (#1790, #1792)
    if (isWindows) builder.environment().put("NoDefaultCurrentDirectoryInExePath", "1")
    if (execLower == "git") {
      CommandPolicy.confineGit(builder.environment(), realRoot)
      sandboxGit(builder, finalArgv.head, argv.tail, realRoot)
    }

    // Layer 12 (#1983): on Linux the command starts through llm4s-confine, which applies Landlock (and, without
    // networkAllowed, a no-network seccomp filter) to it and everything it starts. Never run unconfined there.
    val scratch = confiner.map { c =>
      if (!Files.isExecutable(c.helper))
        throw new WorkspaceAgentException(
          s"Commands are confined on Linux and the sandbox helper ${c.helper} is missing; the command was not run",
          "SANDBOX_UNAVAILABLE",
          None
        )
      val parent = scratchParent.fold(
        e =>
          throw new WorkspaceAgentException(
            s"Commands are confined on Linux and the runner has no scratch directory for them " +
              s"(${e.getMessage}); the command was not run",
            "SANDBOX_UNAVAILABLE",
            None
          ),
        identity
      )
      val s = CommandScratch(Files.createTempDirectory(parent, "llm4s-cmd-"))
      Try {
        Files.createDirectories(s.tmp)
        val confinedRoot = effective(rootPath) // real: every link resolved, as the grants must be
        val rules = CommandConfinement.systemRules(home, javaHome, confinedRoot, c.sharedTmp) ++
          CommandConfinement.readExecRules(config.readExecPaths, confinedRoot, runnerPrivate) ++
          CommandConfinement.workspaceRules(config, confinedRoot) :+
          CommandConfinement.Rule(CommandConfinement.Grant.ReadWrite, s.tmp.toRealPath())
        builder.command(
          (CommandConfinement.helperArgs(c.helper, s.status, rules, noNetwork = !config.networkAllowed) ++
            builder.command().asScala).asJava
        ): Unit
        builder.environment().put("TMPDIR", s.tmp.toString): Unit
      }.recover { case e => s.delete(); throw e }.get
      s
    }
    // #2008: where the container's cgroup v2 hierarchy is writable, the confined command joins a cgroup of its own
    // before anything of it runs, and the registry kills that cgroup whole (cgroup.kill) when it ends, times out or is
    // cancelled: a daemon (`setsid`) leaves the process group, never the cgroup. Elsewhere, as before.
    // #3379: the sandbox's per-command limits are written to that cgroup before the command joins it. Where they are
    // set and cannot be applied, the command is refused, never run without them
    val limits = CommandLimits.of(config)
    scratch.foreach { s =>
      if (!limits.isEmpty)
        cgroups.fold(Some(_), _.refusal(limits)).foreach { why =>
          s.delete()
          throw new WorkspaceAgentException(
            s"This sandbox gives each command limits of its own (${limits.describe}), and $why; the command was not " +
              "run. Start the container with commandCgroups = true, or remove commandMemoryBytes, commandPidsLimit " +
              "and commandCpus (#3379)",
            "SANDBOX_UNAVAILABLE",
            None
          )
        }
    }
    val cgroup = for {
      s  <- scratch
      cg <- cgroups.toOption
    } yield {
      val made = cg
        .create(limits)
        .fold(
          e => {
            s.delete()
            throw new WorkspaceAgentException(
              s"Commands run in a cgroup of their own here and the runner could not make one (${e.getMessage}); " +
                "the command was not run",
              "SANDBOX_UNAVAILABLE",
              None
            )
          },
          identity
        )
      builder.command((made.joinArgs(s.status) ++ builder.command().asScala).asJava): Unit
      made
    }
    // at most an hour, as defaultCommandTimeout is (#3062): a larger request holds the gate no longer than that
    PreparedCommand(
      builder,
      timeout.getOrElse(config.defaultCommandTimeout).min(WorkspaceAgentInterfaceImpl.MaxCommandTimeout),
      scratch,
      cgroup
    )
  }

  /**
   * Layer 11 (#1721): `git` runs with the environment, `-c` overrides and options of [[GitSandbox]], and every filter
   * and diff driver the repository's configuration defines blanked, so neither a configuration the agent wrote nor
   * one the repository arrived with makes an allowed read command run a program. Refused (`GIT_CONFIG_NOT_ALLOWED`)
   * when the configuration holds what the overrides cannot cover, or `EXECUTION_FAILED` when it cannot be listed.
   */
  private def sandboxGit(builder: java.lang.ProcessBuilder, git: String, args: Seq[String], realRoot: Path): Unit = {
    def failed(why: String): Nothing =
      throw new WorkspaceAgentException(s"git was not run: $why.", "EXECUTION_FAILED", None)

    val empty = GitSandbox.checkedEmptyDirectory(realRoot, commandWritable).fold(failed, identity)
    GitSandbox.environment(builder.environment(), empty)
    // The lister runs unconfined, so on Linux it is the system's git, never the command's from PATH: a confined
    // command may write a PATH directory (the home), and its own git there must never run with the runner's rights.
    def lister: String =
      ProgramResolver.HostRunnerToolDirectories.filterNot(_ => programSearch.windows).fold(git) { dirs =>
        ProgramResolver
          .resolveRunnerTool("git", Seq(rootPath, realRoot), dirs)
          .fold(failed("there is no git in /usr/bin or /bin to list its configuration"))(_.toString)
      }
    val drivers =
      if (!GitSandbox.hasSubcommand(args)) Nil
      else
        GitSandbox
          .listConfiguration(builder, lister, empty, realRoot)
          .fold(failed, identity)
          .pipe(GitSandbox.driverOverrides)
          .fold(refused => throw new WorkspaceAgentException(refused.message, refused.code, None), identity)
    builder.command((git +: GitSandbox.arguments(args, GitSandbox.fixedOverrides(empty, realRoot) ++ drivers)).asJava)
  }

  /**
   * Execute a command in the workspace and collect its output. The command is checked and built by
   * [[prepareCommand]]; a refusal is thrown as a WorkspaceAgentException carrying its code.
   */
  override def executeCommand(
    command: String,
    workingDirectory: Option[String] = None,
    timeout: Option[FiniteDuration] = None,
    environment: Option[Map[String, String]] = None,
    maxOutputBytes: Option[Long] = None
  ): ExecuteCommandResponse = {
    val prepared =
      prepareCommand(command, workingDirectory, timeout, environment).fold(refused => throw refused, identity)
    // the command's scratch directory goes however it ends: refused at the gate, failed, timed out or completed
    val outcome = Try(run(prepared, maxOutputBytes))
    prepared.discard()
    outcome.get
  }

  /** The name to look up: `key`, with the `.exe` or `.com` the command wrote kept on Windows. */
  private def withSuffix(executable: String, key: String): String = {
    val lower = executable.toLowerCase(java.util.Locale.ROOT)
    if (isWindows && Seq(".exe", ".com").exists(ext => lower.length > ext.length && lower.endsWith(ext))) lower
    else key
  }

  /**
   * Waits up to `timeoutMs` for the command to exit; on an interrupt, kills it through the registry, sets the
   * thread's interrupt flag again and fails the call (#3062).
   */
  private def waitOrKill(entry: RunningCommand, timeoutMs: Long): Boolean =
    // scalafix:off DisableSyntax.NoKeywordCatch
    try entry.process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
    catch {
      case _: InterruptedException =>
        Try(entry.process.descendants().toList.asScala).getOrElse(Nil).foreach(entry.tree.add(_): Unit)
        processes.kill(entry, asCancellation = true): Unit
        Thread.currentThread().interrupt()
        throw new WorkspaceAgentException("The command was interrupted, and it was killed", "EXECUTION_FAILED", None)
    }
  // scalafix:on DisableSyntax.NoKeywordCatch

  /** [[executeCommand]] once prepared: started through the registry, its output collected. */
  private def run(prepared: PreparedCommand, maxOutputBytes: Option[Long]): ExecuteCommandResponse = {
    val builder   = prepared.builder
    val timeoutMs = org.llm4s.shared.WireDurations.toWholeMillis(prepared.timeout)
    val limit     = WebSocketCommandExecutor.outputLimit(maxOutputBytes, defaultLimits.maxOutputSize)

    val stdout          = new StringBuilder
    val stderr          = new StringBuilder
    val stdoutTruncated = new java.util.concurrent.atomic.AtomicBoolean(false)
    val stderrTruncated = new java.util.concurrent.atomic.AtomicBoolean(false)
    val startTime       = System.currentTimeMillis()

    // Read in chunks and keep at most `limit` characters, the rest read and discarded: a bound while the output is
    // read, whatever its lines (a line read whole could be any size).
    def capture(
      stream: java.io.InputStream,
      into: StringBuilder,
      truncated: java.util.concurrent.atomic.AtomicBoolean
    ): Thread =
      new Thread(() => {
        // UTF-8, as the WebSocket path decodes (#3062)
        val reader = new java.io.InputStreamReader(stream, StandardCharsets.UTF_8)
        try {
          val buffer   = new Array[Char](8192)
          var captured = 0L // in encoded bytes, as the WebSocket path bounds it
          var n        = reader.read(buffer)
          while (n != -1) {
            val (take, used) = WebSocketCommandExecutor.fitting(buffer, n, math.max(limit - captured, 0L))
            into.synchronized(into.appendAll(buffer, 0, take))
            captured += used
            if (take < n) truncated.set(true)
            n = reader.read(buffer)
          }
        } finally reader.close()
      })

    // started through the registry: it holds a gate permit and stays tracked (killable by shutdown) until it exits
    val entry = processes
      .spawn(DirectOwner, java.util.UUID.randomUUID().toString, builder, cgroup = prepared.cgroup)
      .fold(refused => throw refused, identity)
    val exitCode =
      Try {
        val process = entry.process

        // Read stdout and stderr in background threads to prevent blocking
        val stdoutThread = capture(process.getInputStream, stdout, stdoutTruncated)
        val stderrThread = capture(process.getErrorStream, stderr, stderrTruncated)

        stdoutThread.setDaemon(true)
        stderrThread.setDaemon(true)
        stdoutThread.start()
        stderrThread.start()

        // An interrupt (the caller's thread cancelled) kills the command through the registry and keeps the flag
        // (#3062): it is never left running, holding a gate permit with no timeout watching it.
        val completed = waitOrKill(entry, timeoutMs)

        if (!completed) {
          // its descendants recorded first, while they can still be found: the kill below takes them even if the parent
          // has gone by then
          Try(process.descendants().toList.asScala).getOrElse(Nil).foreach(entry.tree.add(_): Unit)
          process.destroy()
          // Wait up to 2 seconds for graceful termination before escalating
          process.waitFor(2, TimeUnit.SECONDS): Unit
          // then the whole tree, through the registry, whether or not the parent went: a descendant may outlive it
          val gone = processes.kill(entry, asCancellation = false)
          // a timeout is an outcome only once the process is gone: one still alive may yet write, so its outcome
          // is unknown, a failure, never a completed result a replay would return
          if (!gone)
            throw new WorkspaceAgentException(
              s"Command timed out after ${timeoutMs}ms and did not terminate when killed",
              "EXECUTION_FAILED",
              None
            )
          throw new WorkspaceAgentException(
            s"Command execution timed out after ${timeoutMs}ms",
            "TIMEOUT",
            None
          )
        }

        // Wait for output threads to finish capturing; one still reading (a survivor holds its pipe) means the output
        // is incomplete, which the response says (#3062)
        stdoutThread.join(2000)
        stderrThread.join(2000)
        if (stdoutThread.isAlive) stdoutTruncated.set(true)
        if (stderrThread.isAlive) stderrTruncated.set(true)

        // complete only once the registry has released it: what it left running is killed and waited for first
        if (Try(entry.released.get(WebSocketCommandExecutor.ReleaseWait.toMillis, TimeUnit.MILLISECONDS)).isFailure)
          throw new WorkspaceAgentException(
            "A process the command started did not terminate when killed; it may still be running",
            "EXECUTION_FAILED",
            None
          )
        process.exitValue()
      }.recover {
        case e: Exception if !e.isInstanceOf[WorkspaceAgentException] =>
          throw new WorkspaceAgentException(
            s"Failed to execute command: ${e.getMessage}",
            "EXECUTION_FAILED",
            None
          )
      }.get

    // the helper could not confine it (status 125 and its status file): the program never ran
    prepared.scratch.flatMap(_.unavailable(exitCode)).foreach { reason =>
      throw new WorkspaceAgentException(
        s"The command could not be confined, so it was not run: $reason",
        "SANDBOX_UNAVAILABLE",
        None
      )
    }

    val duration          = System.currentTimeMillis() - startTime
    val isStdoutTruncated = stdoutTruncated.get()
    val isStderrTruncated = stderrTruncated.get()

    // a command the OOM killer killed says so (#3379), as a timeout does: exit 137 alone is ambiguous
    val (outOfMemory, oomMarker) = outOfMemoryOf(prepared)
    val fullStderr               = oomMarker + stderr.synchronized(stderr.toString())

    ExecuteCommandResponse(
      commandId = "local",
      stdout = stdout.synchronized(stdout.toString()),
      stderr = fullStderr,
      exitCode = exitCode,
      isOutputTruncated = isStdoutTruncated || isStderrTruncated,
      duration = duration.millis,
      outOfMemory = outOfMemory
    )
  }

  /**
   * Retrieve information about the workspace, including default settings and limits.
   */
  override def getWorkspaceInfo(): GetWorkspaceInfoResponse =
    GetWorkspaceInfoResponse(
      commandId = "local",
      root = rootPath.toString,
      defaultExclusions = defaultExclusions,
      limits = defaultLimits.copy(maxFileSize = maxFileSize),
      // what ContainerisedWorkspace checks when it starts (#3063)
      protocolVersion = WorkspaceProtocol.Version,
      runnerVersion = WorkspaceAgentInterfaceImpl.RunnerVersion
    )
}

/**
 * A command that passed every check of [[WorkspaceAgentInterfaceImpl.prepareCommand]].
 *
 * @param builder the process to start: the command's argument vector (never a shell over the command string), its
 *                working directory, its checked environment and the null device as standard input
 * @param timeout the caller's timeout, else the sandbox's `defaultCommandTimeout`
 * @param scratch the command's own scratch directory when it is confined (Linux); the caller deletes it once the
 *                command has ended or will never start
 * @param cgroup  the command's own cgroup, where commands get one (#2008); the registry removes it once everything in
 *                it has exited, and [[discard]] where it never started
 */
final private[runner] case class PreparedCommand(
  builder: java.lang.ProcessBuilder,
  timeout: FiniteDuration,
  scratch: Option[CommandScratch] = None,
  cgroup: Option[CommandCgroup] = None
) {

  /** Deletes the scratch directory and removes the cgroup if it is empty: once the command has ended or never will. */
  def discard(): Unit = {
    scratch.foreach(_.delete())
    cgroup.foreach(_.remove()): Unit
  }
}

private[runner] object WorkspaceAgentInterfaceImpl {

  /**
   * The response to a command that failed with `e`: a refusal as it was raised; any other failure `Try` caught, an
   * `Error` such as a StackOverflowError among them, as `EXECUTION_FAILED`, so the command still gets its response
   * (#3063), never a silence the client waits out. No stack trace: the response reaches the model (#3926).
   */
  def errorResponse(commandId: String, e: Throwable): WorkspaceAgentErrorResponse = e match {
    case ex: WorkspaceAgentException => WorkspaceAgentErrorResponse(commandId, ex.error, ex.code, ex.details)
    case ex =>
      WorkspaceAgentErrorResponse(
        commandId,
        Option(ex.getMessage).getOrElse("Execution failed"),
        "EXECUTION_FAILED",
        None
      )
  }

  /**
   * The line a command's stderr starts with when the OOM killer killed a process of it (#3379), naming the sandbox's
   * per-command memory limit where it has one; empty otherwise.
   */
  def oomMarker(outOfMemory: Boolean, config: WorkspaceSandboxConfig): String =
    if (!outOfMemory) ""
    else
      config.commandMemoryBytes.fold("[killed: out of memory]\n")(b =>
        s"[killed: out of memory, over the command's memory limit of $b bytes (commandMemoryBytes)]\n"
      )

  /**
   * Exclusion patterns as globs (#3061): `*` any run of characters within a component (none included), `**` any
   * run of components, `?` one character, `[abc]` and `{a,b}` as in shells, everything else literal. A pattern with no
   * `/` (`node_modules`, `*.log`) matches any component of a path, so it excludes that entry wherever it is and
   * everything beneath it; one with a `/` matches the whole path or any leading part of it, and a leading `**`/ also
   * matches nothing. A pattern that is not a glob (an unclosed `[` or `{`) is refused as `INVALID_ARGUMENT`.
   */
  final class ExcludeGlobs private (anyComponent: Seq[java.util.regex.Pattern], prefix: Seq[java.util.regex.Pattern]) {
    def excludes(path: String): Boolean = {
      val parts = path.replace('\\', '/').split('/').toSeq.filter(p => p.nonEmpty && p != ".")
      parts.nonEmpty && (
        parts.exists(c => anyComponent.exists(_.matcher(c).matches())) ||
          (1 to parts.size).exists { n =>
            val lead = parts.take(n).mkString("/")
            prefix.exists(_.matcher(lead).matches())
          }
      )
    }
  }

  /**
   * The first `n` items offered, in the order of `key`, kept in a heap of at most `n`: an item after them is dropped
   * at once, so memory is bounded by `n` however many are offered. Keys are distinct (a listing's paths).
   */
  /**
   * How a committed write reaches storage (#3414): its staged file is forced before it is moved over the target, and
   * its directory after, so the rename is durable too.
   */
  trait Durability {
    def forceFile(channel: java.nio.channels.FileChannel, staged: Path): Unit
    def forceDirectory(dir: Path): Unit
  }

  object Durability {

    /**
     * The platform's: `fsync` of the file, then of the directory. Windows cannot open a directory as a channel (the JDK
     * refuses it, `AccessDeniedException`) and makes a rename durable itself, so there the directory is not synced; and
     * a file system that cannot sync a directory says so ([[unsupported]]). Any other failure is the caller's.
     */
    val Platform: Durability = new Durability {
      private val windows = System.getProperty("os.name", "").startsWith("Windows")
      def forceFile(channel: java.nio.channels.FileChannel, staged: Path): Unit = channel.force(true)
      def forceDirectory(dir: Path): Unit =
        if (!windows)
          Try(
            Using.resource(java.nio.channels.FileChannel.open(dir, java.nio.file.StandardOpenOption.READ))(
              _.force(true)
            )
          ).failed.toOption.filterNot(unsupported).foreach(e => throw e)
    }

    /**
     * Whether `e` says the file system cannot sync a directory at all, rather than that syncing failed: `EINVAL`
     * from `fsync` ("Invalid argument", as some FUSE and network file systems answer), or an unsupported operation.
     */
    def unsupported(e: Throwable): Boolean = e match {
      case _: UnsupportedOperationException => true
      case io: java.io.IOException          => Option(io.getMessage).exists(_.contains("Invalid argument"))
      case _                                => false
    }
  }

  /** Ends a walk early, from inside its visitor: caught by [[stoppable]], never seen by a caller. */
  object StopWalk extends RuntimeException("the walk was stopped") with scala.util.control.NoStackTrace

  /** Runs `walk`, which may end early by throwing [[StopWalk]]; any other failure propagates. */
  def stoppable(walk: => Unit): Unit =
    Try(walk).failed.toOption.filterNot(_ eq StopWalk).foreach(e => throw e)

  /**
   * The roots of a search that no other root covers, in order (#3411): a path named again, or inside a directory
   * another path walks (beneath it when the search is recursive, directly in it when not), is dropped, so no tree is
   * walked twice. Each root is `(path, isDirectory)`, normalized.
   */
  def uncoveredRoots(
    roots: List[(Path, Boolean)],
    recursive: Boolean,
    excluded: Path => Boolean = _ => false
  ): List[(Path, Boolean)] = {
    // the walk from `dir` really visits `root`: nothing on the way, nor `root`, is excluded (the walk skips an
    // excluded directory's whole tree, and an excluded file), and no directory on the way is a link (a walk does not
    // follow one). A root it would not visit is searched in its own right
    // A root that is itself a link to a directory is not reached either: the walk lists the link but never enters it.
    // A link to a file is reached: the walk searches what it leads to
    def reached(dir: Path, root: (Path, Boolean)): Boolean = {
      val steps  = Iterator.iterate(root._1)(_.getParent).takeWhile(p => p != null && p != dir).toList
      val walked = if (root._2) steps else steps.drop(1)
      steps.forall(p => !excluded(p)) && walked.forall(p => !Files.isSymbolicLink(p))
    }
    def covers(dir: (Path, Boolean), root: (Path, Boolean)): Boolean =
      dir._2 && dir._1 != root._1 &&
        (if (recursive) root._1.startsWith(dir._1) else !root._2 && root._1.getParent == dir._1) &&
        reached(dir._1, root)
    val distinct = roots.distinctBy(_._1)
    distinct.filterNot(r => distinct.exists(covers(_, r)))
  }

  final class FirstInOrder[A](n: Int, key: A => String) {
    private val heap = new java.util.PriorityQueue[(String, A)](
      math.max(n, 1),
      Ordering.by[(String, A), String](_._1).reverse
    )

    def offer(item: A): Unit =
      if (n > 0) {
        val k = key(item)
        if (heap.size < n) heap.add(k -> item): Unit
        else if (k < heap.peek._1) { heap.poll(); heap.add(k -> item): Unit }
      }

    /** What is kept, in order. */
    def sorted: List[A] = heap.asScala.toList.sortBy(_._1).map(_._2)
  }

  object ExcludeGlobs {
    private val CacheSize = 64

    // a small LRU under one lock: compiled outside it, so no compile - nor an eviction - ever runs while a map's lock
    // is held (a ConcurrentHashMap cleared from inside computeIfAbsent could deadlock two concurrent misses)
    private val cache = new java.util.LinkedHashMap[List[String], ExcludeGlobs](16, 0.75f, true) {
      override def removeEldestEntry(eldest: java.util.Map.Entry[List[String], ExcludeGlobs]): Boolean =
        size() > CacheSize
    }

    def of(patterns: List[String]): ExcludeGlobs =
      cache.synchronized(Option(cache.get(patterns))).getOrElse {
        val compiled = compile(patterns)
        cache.synchronized(Option(cache.putIfAbsent(patterns, compiled)).getOrElse(compiled))
      }

    /** How many compiled pattern lists the cache holds: at most 64. */
    private[runner] def cached: Int = cache.synchronized(cache.size())

    /** Refuses a pattern that is not a glob, before anything is walked. */
    def validated(patterns: List[String]): Unit = { val _ = of(patterns) }

    private def compile(patterns: List[String]): ExcludeGlobs = {
      val normalised        = patterns.map(_.replace('\\', '/').stripSuffix("/")).filter(_.nonEmpty)
      val (bare, withSlash) = normalised.partition(p => !p.contains('/'))
      val prefixed = withSlash
        .flatMap(p => if (p.startsWith("**/")) Seq(p, p.drop(3)) else Seq(p))
        // `x/**` covers x itself and everything below it, which a leading-part match already gives
        .map(p => if (p.endsWith("/**")) p.dropRight(3) else p)
        .filter(_.nonEmpty)
      new ExcludeGlobs(bare.map(regex), prefixed.map(regex))
    }

    private def regex(glob: String): java.util.regex.Pattern = {
      val out   = new StringBuilder
      var i     = 0
      var depth = 0 // inside `{...}`
      while (i < glob.length) {
        val c = glob.charAt(i)
        c match {
          case '*' if i + 1 < glob.length && glob.charAt(i + 1) == '*' =>
            out.append(".*"); i += 1
          case '*' => out.append("[^/]*")
          case '?' => out.append("[^/]")
          case '[' =>
            val end = glob.indexOf(']', i + 1)
            if (end < 0) refuse(glob, "an unclosed [")
            val body    = glob.substring(i + 1, end)
            val negated = body.startsWith("!") || body.startsWith("^")
            val chars   = (if (negated) body.drop(1) else body).replace("\\", "\\\\").replace("[", "\\[")
            out.append(if (negated) s"[^/$chars]" else s"[$chars]")
            i = end
          case '{'              => depth += 1; out.append("(?:")
          case '}' if depth > 0 => depth -= 1; out.append(")")
          case ',' if depth > 0 => out.append("|")
          case other            => out.append(java.util.regex.Pattern.quote(other.toString))
        }
        i += 1
      }
      if (depth > 0) refuse(glob, "an unclosed {")
      scala.util
        .Try(java.util.regex.Pattern.compile(out.toString))
        .getOrElse(refuse(glob, "a character class the glob syntax does not take"))
    }

    private def refuse(glob: String, why: String): Nothing =
      throw new WorkspaceAgentException(s"Exclude pattern '$glob' is not a glob: it has $why", "INVALID_ARGUMENT", None)
  }

  /**
   * A file's line ending and whether it ends with one (#3060): CRLF when most of its line breaks are, else LF, or a
   * lone CR when that is all it has; so an edit keeps the file's own endings, and a file without a final newline gets
   * none.
   */
  final case class LineLayout(separator: String, finalNewline: Boolean) {
    def render(lines: List[String]): String =
      if (lines.isEmpty) "" else lines.mkString(separator) + (if (finalNewline) separator else "")

    /**
     * The UTF-8 size of `render(lines)`, worked out without building it, or `None` as soon as it passes `max`: an edit
     * is refused before it renders a file over the limit, however its lines share a large string (#3060).
     */
    def renderedSizeUpTo(lines: List[String], max: Long): Option[Long] = {
      val sep   = separator.length.toLong // "\n", "\r\n" or "\r": one byte a character
      var total = 0L
      var rest  = lines
      var first = true
      while (rest.nonEmpty && total <= max) {
        if (!first) total += sep
        total += utf8Length(rest.head, max - total + 1)
        first = false
        rest = rest.tail
      }
      if (lines.nonEmpty && finalNewline) total += sep
      if (total > max) None else Some(total)
    }
  }

  /**
   * How many bytes `s` takes in UTF-8, as `getBytes` encodes it (a lone surrogate as one `?`), counted up to `upTo`:
   * past it, the count stops, so a long string is not measured further than the limit needs.
   */
  def utf8Length(s: String, upTo: Long = Long.MaxValue): Long = {
    var total = 0L
    var i     = 0
    while (i < s.length && total <= upTo) {
      val c = s.charAt(i)
      if (c < 0x80) total += 1
      else if (c < 0x800) total += 2
      else if (Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s.charAt(i + 1))) {
        total += 4
        i += 1
      } else if (Character.isSurrogate(c)) total += 1
      else total += 3
      i += 1
    }
    total
  }

  object LineLayout {
    def of(text: String): LineLayout = {
      val crlf = "\r\n".r.findAllMatchIn(text).size
      val lf   = text.count(_ == '\n') - crlf
      val cr   = text.count(_ == '\r') - crlf
      val separator =
        if (crlf > 0 && crlf >= lf && crlf >= cr) "\r\n" else if (lf == 0 && cr > 0) "\r" else "\n"
      LineLayout(separator, text.endsWith("\n") || text.endsWith("\r"))
    }
  }

  /**
   * The lines of an operation's content (#3060): every line kept, a blank one included, and a final line break ending
   * the last line rather than adding an empty one, so `"a\n\n"` is `a` and a blank line, and `"\n"` one blank line.
   */
  def linesOf(content: String): List[String] = {
    val parts = content.split("\r\n|\n|\r", -1).toList
    if (parts.size > 1 && parts.last.isEmpty) parts.init else parts
  }

  /**
   * The runner's variables a command inherits (#3064), matched without regard to case: where programs, the user and
   * temporary files are, the locale and the time zone, and on Windows the system's own. Everything else (the
   * container's `-e` secrets, the runner's own settings) is dropped; a request's `environment` and the runner's
   * adjustments (`PATH`, `TMPDIR`, git's) are set after.
   */
  val InheritedVariables: Set[String] = Set(
    "PATH",
    "HOME",
    "USER",
    "LOGNAME",
    "LANG",
    "LANGUAGE",
    "TZ",
    "TERM",
    "TMPDIR",
    "TEMP",
    "TMP",
    "JAVA_HOME",
    "SYSTEMROOT",
    "WINDIR",
    "COMSPEC",
    "PATHEXT",
    "SYSTEMDRIVE",
    "USERPROFILE",
    "APPDATA",
    "LOCALAPPDATA",
    "PROGRAMDATA",
    "PROGRAMFILES",
    "PROGRAMFILES(X86)",
    "NUMBER_OF_PROCESSORS",
    "PROCESSOR_ARCHITECTURE",
    "OS",
    // Windows' own guard against running a program from the current directory, which the runner sets itself too
    "NODEFAULTCURRENTDIRECTORYINEXEPATH"
  )

  /** Whether a command inherits the runner's variable `name`: one of [[InheritedVariables]] or a locale `LC_*`. */
  def inheritsVariable(name: String): Boolean = {
    val upper = name.toUpperCase(java.util.Locale.ROOT)
    InheritedVariables.contains(upper) || upper.startsWith("LC_")
  }

  /** This runner's llm4s version, from its jar's manifest; `None` when run from classes. */
  val RunnerVersion: Option[String] =
    Option(classOf[WorkspaceAgentInterfaceImpl].getPackage).flatMap(p => Option(p.getImplementationVersion))

  /** The longest a command runs, whatever its request asks: the bound `defaultCommandTimeout` has (#3062). */
  val MaxCommandTimeout: FiniteDuration = scala.concurrent.duration.Duration(1, TimeUnit.HOURS)

  /** How long a file mutation waits for running commands to end before it is refused as `WORKSPACE_BUSY`. */
  val GateWait: FiniteDuration = WorkspaceSandboxConfig.CommandGateWait

  /** The bytes a search match's JSON takes besides its strings: the keys, punctuation and the line number. */
  val SearchMatchOverhead = 96L

  /**
   * How long one `searchFiles` or `modifyFile` may spend matching, across all its lines and files, before it is
   * refused as `TIMEOUT` (#3051). It holds the file lock and the command gate meanwhile, so this is how long it can
   * keep every other request waiting.
   */
  val MatchTimeLimit: FiniteDuration = 10L.seconds

  /** The most lines of context `searchFiles` returns on each side of a match; a larger `contextLines` is clamped. */
  val MaxContextLines = 20

  /**
   * The most characters of one line `searchFiles` returns: a longer matched line is cut to a window this wide around
   * its first match, a longer context line to its first this many characters.
   */
  val MaxSearchLineChars = 1000

  /**
   * When a regex replacement must end by (a `System.nanoTime` value), and the most characters it may leave.
   * `inTime` throws `timedOut()` past the deadline.
   */
  final class EditLimits(
    val deadline: Long,
    val maxChars: Long,
    timedOut: () => WorkspaceAgentException,
    oversized: () => WorkspaceAgentException
  ) {
    def inTime(): Unit                      = if (System.nanoTime() - deadline > 0L) throw timedOut()
    def timeout(): WorkspaceAgentException  = timedOut()
    def tooLarge(): WorkspaceAgentException = oversized()
  }

  /**
   * `line` cut to at most [[MaxSearchLineChars]] characters, never inside a surrogate pair: from `around - a quarter
   * of the width`, so a match at `around` shows with what leads up to it, or from the start.
   */
  def clipLine(line: String, around: Int = 0): String =
    if (line.length <= MaxSearchLineChars) line
    else {
      def boundary(i: Int): Int =
        if (i > 0 && i < line.length && Character.isLowSurrogate(line.charAt(i)) && line.charAt(i - 1).isHighSurrogate)
          i - 1
        else i
      val start = boundary(math.max(0, math.min(around - MaxSearchLineChars / 4, line.length - MaxSearchLineChars)))
      line.substring(start, boundary(start + MaxSearchLineChars))
    }

  /** The bytes `s` takes in the JSON a response is carried in, as [[WebSocketCommandExecutor.encodedWidth]] counts. */
  def encodedLength(s: String): Long = {
    var total = 0L
    var i     = 0
    while (i < s.length) {
      val cp = s.codePointAt(i)
      total += WebSocketCommandExecutor.encodedWidth(cp)
      i += Character.charCount(cp)
    }
    total
  }

  /**
   * Gives `to` the owner, the group and the ACL of `from`, each where the file system has it and the runner may set
   * it; one it cannot is left as it is. For a replacement written beside a file and moved over it.
   */
  def copyOwnership(from: Path, to: Path, aclTools: Option[(Path, Path)] = None): Unit = {
    import java.nio.file.attribute.PosixFileAttributeView
    // every change to `to` is made without following a link: the staged file is a plain file the runner made, so
    // whatever its name might be made to lead to by a directory swapped meanwhile, no other file is ever changed
    val noFollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
    Try(
      Files
        .getFileAttributeView(to, classOf[java.nio.file.attribute.FileOwnerAttributeView], noFollow)
        .setOwner(Files.getOwner(from))
    ): Unit
    Try {
      val group = Files.readAttributes(from, classOf[java.nio.file.attribute.PosixFileAttributes]).group()
      Files.getFileAttributeView(to, classOf[PosixFileAttributeView], noFollow).setGroup(group)
    }: Unit
    copyExtended(from, to, aclTools)
  }

  /**
   * Gives `to` the ACL and user extended attributes of `from`, each where the platform has it, never following a link
   * at `to`. The part of [[copyOwnership]] the JVM has no directory-relative call for.
   */
  def copyExtended(from: Path, to: Path, aclTools: Option[(Path, Path)]): Unit = {
    import java.nio.file.attribute.AclFileAttributeView
    val noFollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
    // an NFSv4 / Windows ACL, where the platform exposes one as a view
    Try {
      Option(Files.getFileAttributeView(from, classOf[AclFileAttributeView])).foreach { acl =>
        Files.getFileAttributeView(to, classOf[AclFileAttributeView], noFollow).setAcl(acl.getAcl)
      }
    }: Unit
    // user extended attributes, where the file system has them
    Try {
      import java.nio.file.attribute.UserDefinedFileAttributeView
      Option(Files.getFileAttributeView(from, classOf[UserDefinedFileAttributeView])).foreach { source =>
        val target = Files.getFileAttributeView(to, classOf[UserDefinedFileAttributeView], noFollow)
        source.list().forEach { name =>
          val buffer = java.nio.ByteBuffer.allocate(source.size(name))
          source.read(name, buffer)
          buffer.flip()
          target.write(name, buffer): Unit
        }
      }
    }: Unit
    // setfacl follows a link it is given, so it is never given one
    if (!Files.isSymbolicLink(to))
      aclTools.foreach { case (getfacl, setfacl) => copyPosixAcl(from, to, getfacl, setfacl) }
  }

  /**
   * A Linux POSIX ACL lives in an extended attribute (`system.posix_acl_access`) the JVM cannot read, so it is copied
   * with `getfacl` and `setfacl`, run directly (no shell), when they are installed. The whole access ACL is set, a
   * basic one included, so an ACL the replacement inherited from its directory's default never survives.
   */
  private def copyPosixAcl(from: Path, to: Path, getfacl: Path, setfacl: Path): Unit =
    Try {
      val get = ProcessRegistry.startHelper(
        new ProcessBuilder(getfacl.toString, "--absolute-names", "--omit-header", from.toString)
          .redirectErrorStream(false)
      )
      val acl = new String(get.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
      // set whatever it is, a basic one included: the replacement may have inherited a directory's default ACL,
      // which only setting the file's own access ACL removes
      if (get.waitFor() == 0 && acl.trim.nonEmpty) {
        val set = ProcessRegistry.startHelper(new ProcessBuilder(setfacl.toString, "--set-file=-", to.toString))
        Using.resource(set.getOutputStream)(_.write(acl.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
        set.waitFor(): Unit
      }
    }: Unit

  /**
   * `getfacl` and `setfacl`: with `systemDirectories` (on Linux, [[ProgramResolver.HostRunnerToolDirectories]]) from
   * those only, never `PATH`; without, as a command's program is resolved. Never under `untrustedRoots`; `None` on
   * Windows or if missing.
   */
  private[runner] def aclTools(
    search: ProgramSearch,
    untrustedRoots: Seq[Path],
    systemDirectories: Option[Seq[Path]] = ProgramResolver.HostRunnerToolDirectories
  ): Option[(Path, Path)] = {
    def find(tool: String): Option[Path] = systemDirectories.fold(
      ProgramResolver.resolve(tool, search, untrustedRoots).toOption
    )(ProgramResolver.resolveRunnerTool(tool, untrustedRoots, _))
    if (search.windows) None
    else
      for {
        get <- find("getfacl")
        set <- find("setfacl")
      } yield (get, set)
  }
}
