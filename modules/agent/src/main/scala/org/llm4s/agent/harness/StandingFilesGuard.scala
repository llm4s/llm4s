package org.llm4s.agent.harness

import org.llm4s.agent.graph.StateUpdate
import org.llm4s.agent.graph.tool.{ AgentTool, ToolContent, ToolOutcome, ToolSuccess }
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import java.nio.charset.StandardCharsets

/**
 * Keeps `execute` from changing the standing files - the instruction files and skill sources whose writes and
 * deletes the harness's permission rules ask approval for - without that approval (#3327). The rules see only the
 * file tools; a command run in a sandbox whose file system is the one the standing files are read from (`echo ... >
 * AGENTS.md`) would otherwise change them unasked, and what they hold is the system prompt from the next run.
 *
 * Before each command it reads the standing files through `backend` - each instruction file, and every file under
 * each skill source - and reads them again after it. When they differ, the files the command changed or deleted are
 * written back exactly as they were and the ones it created are deleted, and the model is told so beside the
 * command's output: changing a standing file needs a file tool, which asks first.
 *
 * A backend gives a file's lines, not its bytes, so the text written back is rebuilt from the lines with the line
 * ending and final newline that give the file's size in bytes. It fails closed: a command is refused, before it runs,
 * when the standing files cannot be read, number more than [[MaxFiles]], or include one of more than [[MaxLines]]
 * lines or one whose mixed line endings keep its bytes from being rebuilt - the guard could not put them back.
 *
 * The guard takes no lock on the standing files while the command runs: an approved file-tool write of one at the
 * same moment, from another call of the same run, could be put back with the command's change. Where `execute`
 * cannot reach the standing files - the preset's own `StateFileBackend` is not the sandbox's file system - the two
 * reads agree and nothing is written.
 */
private[harness] object StandingFilesGuard:

  /** The most standing files it guards around one command. */
  val MaxFiles: Int = 500

  /** The most lines of one standing file it guards. */
  val MaxLines: Int = 20000

  /** A standing file as read: its lines and size, for comparing, and its exact text, for writing it back. */
  final private case class Seen(lines: Vector[String], size: Long, exact: Option[String])

  /** Why the standing files cannot be guarded around a command. */
  final private case class Unguardable(reason: String)

  /** `tool` (the `execute` tool), guarding the instruction files at `paths` and the files under `sources`. */
  def apply[A](tool: AgentTool[A], backend: FileBackend, paths: Vector[VPath], sources: Vector[VPath]): AgentTool[A] =
    if paths.isEmpty && sources.isEmpty then tool
    else
      AgentTool(tool.spec, tool.writes ++ backend.writes) { (args, context) =>
        val ctx = FileContext(context)
        snapshot(backend, paths, sources, ctx) match
          case Left(Unguardable(reason)) =>
            ToolOutcome.Error(
              "The command was not run: the standing files (instructions and skills) cannot be guarded around it, " +
                s"so a change to them could not be put back: $reason"
            )
          case Right(before) =>
            val outcome = tool.execute(args, context)
            snapshot(backend, paths, sources, ctx) match
              case Left(Unguardable(reason)) =>
                ToolOutcome.Error(s"The standing files could not be checked after the command: $reason")
              case Right(after) if same(before, after) => outcome
              case Right(after)                        => reverted(backend, before, after, ctx, outcome)
      }

  private def unchanged(a: Seen, b: Seen): Boolean = a.lines == b.lines && a.size == b.size

  private def same(a: Map[VPath, Seen], b: Map[VPath, Seen]): Boolean =
    a.keySet == b.keySet && a.forall((p, s) => b.get(p).exists(unchanged(s, _)))

  private def snapshot(
    backend: FileBackend,
    paths: Vector[VPath],
    sources: Vector[VPath],
    ctx: FileContext
  ): Either[Unguardable, Map[VPath, Seen]] =
    val underSources = sources.foldLeft[Either[Unguardable, Vector[VPath]]](Right(Vector.empty)) { (acc, source) =>
      acc.flatMap(found =>
        backend.find(source, _ => true, MaxFiles + 1, ctx) match
          case Right(listing) if listing.truncated || listing.items.size > MaxFiles =>
            Left(Unguardable(s"more than $MaxFiles files under ${source.value}"))
          case Right(listing)          => Right(found ++ listing.items)
          case Left(_: BackendRefused) => Right(found) // a source that does not exist holds nothing
          case Left(other)             => Left(Unguardable(other.message))
      )
    }
    underSources
      .flatMap { files =>
        val all = (paths ++ files).distinct
        if all.size > MaxFiles then Left(Unguardable(s"more than $MaxFiles standing files"))
        else
          all.foldLeft[Either[Unguardable, Map[VPath, Seen]]](Right(Map.empty)) { (acc, path) =>
            acc.flatMap(seen =>
              backend.read(path, 0, MaxLines + 1, ctx) match
                case Right(read) if read.totalLines > MaxLines =>
                  Left(Unguardable(s"${path.value} has more than $MaxLines lines"))
                case Right(read) =>
                  sizeOf(backend, path, ctx).map(size =>
                    seen.updated(path, Seen(read.lines, size, rebuilt(read.lines, size)))
                  )
                case Left(_: BackendRefused) => Right(seen) // absent, or not a file: nothing to keep
                case Left(other)             => Left(Unguardable(other.message))
            )
          }
      }
      .flatMap { seen =>
        // a file that could not be put back exactly is not guardable: refused before the command, not after
        seen.collectFirst { case (p, s) if s.exact.isEmpty => p } match
          case Some(p) => Left(Unguardable(s"${p.value} has mixed line endings, so it could not be put back exactly"))
          case None    => Right(seen)
      }

  /** The file's size in bytes, from its directory's listing. */
  private def sizeOf(backend: FileBackend, path: VPath, ctx: FileContext): Either[Unguardable, Long] =
    path.parent.fold[Either[Unguardable, Long]](Left(Unguardable(s"${path.value} has no directory"))) { dir =>
      backend.ls(dir, Int.MaxValue, ctx) match
        case Right(listing) =>
          listing.items.find(_.path == path).map(_.size).toRight(Unguardable(s"${path.value} is not listed"))
        case Left(e) => Left(Unguardable(e.message))
    }

  /**
   * The file's exact text from its lines and size: the line ending (LF, CRLF or CR) and final newline whose UTF-8
   * bytes come to `size`. `None` when none does - mixed endings - so the file cannot be put back exactly.
   */
  private def rebuilt(lines: Vector[String], size: Long): Option[String] =
    val candidates =
      for
        separator <- Vector("\n", "\r\n", "\r")
        last      <- Vector(true, false)
      yield lines.mkString(separator) + (if last && lines.nonEmpty then separator else "")
    candidates.find(_.getBytes(StandardCharsets.UTF_8).length.toLong == size)

  /** The standing files put back as `before` had them, and the command's outcome with a note saying so. */
  private def reverted(
    backend: FileBackend,
    before: Map[VPath, Seen],
    after: Map[VPath, Seen],
    ctx: FileContext,
    outcome: ToolOutcome
  ): ToolOutcome =
    val changed = before.filter((p, seen) => !after.get(p).exists(unchanged(seen, _))).toVector
    val created = after.keySet.diff(before.keySet).toVector
    val undo = changed.map { (p, seen) =>
      seen.exact.fold[Result[StateUpdate]](Left(ValidationError("path", s"${p.value} cannot be rebuilt")))(text =>
        backend.write(p, text, ctx).map(_._2)
      )
    } ++ created.map(p => backend.delete(p, ctx).map(_._2))
    val failed  = undo.collect { case Left(e) => e.message }
    val update  = undo.collect { case Right(u) => u }.foldLeft(StateUpdate.empty)(_.combine(_))
    val touched = (changed.map(_._1) ++ created).map(_.value).sorted.mkString(", ")
    val note =
      if failed.isEmpty then
        s"The command changed standing files ($touched), which need approval to change: they were put back. Use a " +
          "file tool to change them, which asks first."
      else
        s"The command changed standing files ($touched), which need approval to change, and putting them back failed: " +
          failed.mkString("; ")
    val output = outcome match
      case ToolOutcome.Success(result) => contentText(result.content)
      case ToolOutcome.Error(message)  => message
      case _                           => ""
    if failed.nonEmpty then ToolOutcome.Error(s"$note\n$output")
    else ToolOutcome.Success(ToolSuccess(ToolContent.Json(ujson.Str(s"$note\n$output")), update))

  private def contentText(content: ToolContent): String = content match
    case ToolContent.Json(ujson.Str(text)) => text
    case ToolContent.Json(other)           => ujson.write(other)
    case other                             => other.toString
