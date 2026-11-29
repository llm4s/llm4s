package org.llm4s.agent.harness

import org.llm4s.agent.graph.StateUpdate
import org.llm4s.agent.graph.tool.{ AgentTool, ToolContent, ToolOutcome }
import org.llm4s.error.ValidationError

/**
 * Keeps `execute` from changing the standing files - the instruction files and skill sources whose writes and
 * deletes the harness's permission rules ask approval for - without that approval (#3327). The rules see only the
 * file tools; a command run in a sandbox whose file system is the one the standing files are read from (`echo ... >
 * AGENTS.md`) would otherwise change them unasked, and what they hold is the system prompt from the next run.
 *
 * Before each command it reads the exact text of the standing files through `backend` ([[FileBackend.readText]]) -
 * each instruction file, and every file under each skill source. It fails closed: the command is refused, before it
 * runs, when they cannot be read exactly, number more than [[MaxFiles]], or include one of more than [[MaxLines]]
 * lines - the guard could not put them back.
 *
 * After the command it lists the standing files again, by name only and without a bound, and compares each file it
 * read before with what is there now. Any difference - a file changed, deleted, grown past the bounds or no longer
 * readable - is rolled back from the first read: every file that was there is written back exactly as it was, and
 * every file the command created is deleted, unread, however many there are. The model is told so beside the
 * command's output: changing a standing file needs a file tool, which asks first. The command's own outcome is kept -
 * a command that failed still failed, and a fatal one still ends the run, its restore logged - so a restore never
 * makes a failure a success. A listing refused for any reason but absence fails closed: files it could not see could
 * not be put back. A command that throws - interrupted on cancellation or a tool timeout, or failing any other way -
 * has its changes compared and put back too, with the interrupt flag cleared meanwhile and set again after, before
 * the throwable goes on; a restore that cannot complete is `Fatal` in its place. The rollback is then checked by
 * reading the files once more; a rollback that failed, or left them different, fails the run
 * ([[org.llm4s.agent.graph.tool.ToolOutcome.Fatal ToolOutcome.Fatal]]), since the next run would read them as its
 * instructions.
 *
 * The guard takes no lock on the standing files while the command runs: an approved file-tool write of one at the
 * same moment, from another call of the same run, could be put back with the command's change. Where `execute`
 * cannot reach the standing files - the preset's own `StateFileBackend` is not the sandbox's file system - the two
 * reads agree and nothing is written.
 */
private[harness] object StandingFilesGuard:

  private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

  /** The most standing files it guards around one command. */
  val MaxFiles: Int = 500

  /** The most lines of one standing file it guards. */
  val MaxLines: Int = 20000

  /** The most listings it takes to remove the files a command created, when a backend cuts each short. */
  private val MaxRounds: Int = 1000

  /** Why the standing files cannot be guarded around a command, or were not put back after one. */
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
            // compared and put back however the command ended, with the thread's interrupt flag cleared meanwhile, so
            // the backend's own I/O is not cut short by the interrupt that ended the command
            def checked(outcome: ToolOutcome): ToolOutcome = uninterrupted {
              differences(backend, paths, sources, before, ctx) match
                case Right(diff) if diff.isEmpty => outcome
                case found                       => rolledBack(backend, paths, sources, before, found, ctx, outcome)
            }
            // a command that throws - an interrupt on cancellation or a tool timeout, or any other throwable - has its
            // changes put back before the throwable goes on; a restore that fails is Fatal in its place
            val outcome =
              try Right(tool.execute(args, context))
              catch case thrown: Throwable if !thrown.isInstanceOf[VirtualMachineError] => Left(thrown)
            outcome match
              case Right(done) => checked(done)
              case Left(thrown) =>
                val endedWith: org.llm4s.error.LLMError =
                  org.llm4s.error.ProcessingError("execute", s"the command ended with ${thrown.getClass.getName}")
                val ended = ToolOutcome.Fatal(endedWith)
                // only a restore that failed answers in place of the throwable; one that needed nothing, or put the
                // files back (logged by `rolledBack`), lets it go on - an interrupt still reaches the caller as one,
                // its flag set again, since a thrown InterruptedException arrives with it cleared
                checked(ended) match
                  case failed @ ToolOutcome.Fatal(error) if error != endedWith => failed
                  case _ =>
                    if thrown.isInstanceOf[InterruptedException] && !Thread.currentThread().isInterrupted then
                      Thread.currentThread().interrupt()
                    throw thrown
      }

  /**
   * `body` run with the current thread's interrupt flag cleared, and set again after, however `body` ends: an
   * interrupted command's rollback is not itself interrupted, and the interrupt still reaches the caller.
   */
  private def uninterrupted[A](body: => A): A =
    val interrupted = Thread.interrupted()
    // scalafix:off DisableSyntax.NoKeywordFinally
    try body
    finally if interrupted then Thread.currentThread().interrupt()
    // scalafix:on DisableSyntax.NoKeywordFinally

  /**
   * The paths of the standing files now there, by name: each instruction file its directory lists, and every file
   * under each skill source, without a bound and without reading them, so a command that made too many is cleaned up.
   * A backend may still cut a listing short; [[Listed.complete]] says whether it did.
   */
  private def listed(
    backend: FileBackend,
    paths: Vector[VPath],
    sources: Vector[VPath],
    ctx: FileContext
  ): Either[Unguardable, Listed] =
    def instruction(path: VPath): Either[Unguardable, Listed] =
      path.parent.fold[Either[Unguardable, Listed]](Right(Listed(Set.empty, complete = true)))(dir =>
        backend.ls(dir, Int.MaxValue, ctx) match
          case Right(listing) =>
            val file = listing.items.find(i => i.path == path && !i.isDirectory).map(_.path)
            // a listing cut short before the file could still hold it
            Right(Listed(file.toSet, complete = file.isDefined || !listing.truncated))
          case Left(gone) if absent(gone) => Right(Listed(Set.empty, complete = true)) // no directory, so no file
          case Left(other)                => Left(Unguardable(other.message))
      )
    def under(source: VPath): Either[Unguardable, Listed] =
      backend.find(source, _ => true, Int.MaxValue, ctx) match
        case Right(listing)             => Right(Listed(listing.items.toSet, complete = !listing.truncated))
        case Left(gone) if absent(gone) => Right(Listed(Set.empty, complete = true)) // a missing source holds nothing
        case Left(other)                => Left(Unguardable(other.message))
    traverse(paths)(instruction)
      .flatMap(a => traverse(sources)(under).map(a ++ _))
      .map(all => Listed(all.flatMap(_.paths).toSet, all.forall(_.complete)))

  /**
   * Whether a listing's refusal says there is nothing there: the directory does not exist, or is a file. Any other
   * refusal - a directory that cannot be listed, say - fails closed, since files in it could not be seen.
   */
  private def absent(error: org.llm4s.error.LLMError): Boolean = error match
    case refused: BackendRefused =>
      refused.kind == BackendRefused.Kind.NotFound || refused.kind == BackendRefused.Kind.NotADirectory
    case _ => false

  /** The standing files a listing found, and whether it found them all. */
  final private case class Listed(paths: Set[VPath], complete: Boolean)

  /** [[listed]], refused when a backend cut it short. */
  private def names(
    backend: FileBackend,
    paths: Vector[VPath],
    sources: Vector[VPath],
    ctx: FileContext
  ): Either[Unguardable, Set[VPath]] =
    listed(backend, paths, sources, ctx).flatMap(l =>
      Either.cond(l.complete, l.paths, Unguardable("the standing files could not be listed in full"))
    )

  /** The exact text of each standing file, within the bounds: what a command's changes are put back to. */
  private def snapshot(
    backend: FileBackend,
    paths: Vector[VPath],
    sources: Vector[VPath],
    ctx: FileContext
  ): Either[Unguardable, Map[VPath, String]] =
    names(backend, paths, sources, ctx).flatMap { all =>
      if all.size > MaxFiles then Left(Unguardable(s"more than $MaxFiles standing files"))
      else
        traverse(all.toVector.sorted)(path =>
          exact(backend, path, ctx).flatMap(text =>
            if Text.lines(text).size > MaxLines then Left(Unguardable(s"${path.value} has more than $MaxLines lines"))
            else Right(path -> text)
          )
        ).map(_.toMap)
    }

  private def exact(backend: FileBackend, path: VPath, ctx: FileContext): Either[Unguardable, String] =
    backend.readText(path, ctx).left.map(e => Unguardable(e.message))

  /**
   * What differs from `before` now: each file read before whose text is not the same - changed, deleted, or no
   * longer readable - with why, and each file there now that was not before.
   */
  private def differences(
    backend: FileBackend,
    paths: Vector[VPath],
    sources: Vector[VPath],
    before: Map[VPath, String],
    ctx: FileContext
  ): Either[Unguardable, Changes] =
    names(backend, paths, sources, ctx).map { now =>
      val changed = before.toVector.sortBy(_._1).flatMap { (path, text) =>
        if !now.contains(path) then Some(path -> "deleted")
        else
          backend.readText(path, ctx) match
            case Right(same) if same == text => None
            case Right(_)                    => Some(path -> "changed")
            case Left(e)                     => Some(path -> s"no longer readable (${e.message})")
      }
      Changes(changed, now.diff(before.keySet).toVector.sorted)
    }

  /** The standing files a command changed (with how) and the ones it created. */
  final private case class Changes(changed: Vector[(VPath, String)], created: Vector[VPath]):
    def isEmpty: Boolean = changed.isEmpty && created.isEmpty

  /**
   * The standing files rolled back to `before` after a command changed them (`found`), or could not be listed after
   * it: every file in `before` written back and every other file under the guarded roots deleted, then checked by
   * reading them once more. The command's outcome is returned with a note saying so; a rollback that failed, or left
   * the files different, fails the run.
   */
  private def rolledBack(
    backend: FileBackend,
    paths: Vector[VPath],
    sources: Vector[VPath],
    before: Map[VPath, String],
    found: Either[Unguardable, Changes],
    ctx: FileContext,
    outcome: ToolOutcome
  ): ToolOutcome =
    // what the command did, as reported; when the files could not be listed, everything is put back
    val rewrite = found.fold(_ => before.keySet.toVector.sorted, _.changed.map(_._1))
    val written =
      rewrite.map(p => backend.write(p, before(p), ctx).map(_._2).left.map(e => s"${p.value}: ${e.message}"))
    // deleted by name, unread: a file the command made is removed whatever it holds, and a listing cut short is
    // taken again once what it found is gone, until one is complete
    def removing(round: Int, done: Vector[Either[String, StateUpdate]]): Vector[Either[String, StateUpdate]] =
      listed(backend, paths, sources, ctx) match
        case Left(u) =>
          done :+ Left(s"the standing files could not be listed to remove the ones the command made: ${u.reason}")
        case Right(now) =>
          val extra = now.paths.diff(before.keySet).toVector.sorted
          val gone  = extra.map(p => backend.delete(p, ctx).map(_._2).left.map(e => s"${p.value}: ${e.message}"))
          if now.complete || gone.exists(_.isLeft) || extra.isEmpty then done ++ gone
          else if round >= MaxRounds then done ++ gone :+ Left("the standing files could not be listed in full")
          else removing(round + 1, done ++ gone)
    val deleted = removing(1, Vector.empty)
    val failed  = (written ++ deleted).collect { case Left(e) => e }
    val update  = (written ++ deleted).collect { case Right(u) => u }.foldLeft(StateUpdate.empty)(_.combine(_))
    val checked = differences(backend, paths, sources, before, ctx)
    val left = checked match
      case Right(diff) if diff.isEmpty => None
      case Right(diff) =>
        Some(
          (diff.changed.map((p, how) => s"${p.value} ${how}") ++ diff.created.map(p => s"${p.value} created"))
            .mkString(", ")
        )
      case Left(u) => Some(u.reason)
    val report = found match
      case Right(diff) =>
        (diff.changed.map((p, how) => s"${p.value} (${how})") ++ diff.created.map(p => s"${p.value} (created)"))
          .mkString(", ")
      case Left(u) => s"they could not be listed after it (${u.reason}), so all were put back"
    if failed.nonEmpty || left.isDefined then
      val why = (failed ++ left.map(l => s"still different: $l")).mkString("; ")
      ToolOutcome.Fatal(
        ValidationError(
          "standing files",
          s"The command changed standing files ($report), which need approval to change, and putting them back " +
            s"failed: $why. They are read as the agent's instructions, so the run stops here."
        )
      )
    else
      val restored = rewrite.size + deleted.size
      val note =
        s"The command changed standing files ($report), which need approval to change: they were put back " +
          s"($restored ${if restored == 1 then "file" else "files"} restored). Use a file tool to change them, which " +
          "asks first."
      // the command's own outcome is kept: a restore never makes a failed command a success
      outcome match
        case ToolOutcome.Success(result) =>
          ToolOutcome.Success(
            result.withContent(ToolContent.Json(ujson.Str(s"$note\n${contentText(result.content)}"))).addUpdate(update)
          )
        case ToolOutcome.Error(message) => ToolOutcome.Error(s"$note\n$message")
        case other                      =>
          // a fatal outcome ends the run as it is; the restore is logged, as the model will not see it
          logger.warn(note)
          other

  private def traverse[A, B](items: Vector[A])(f: A => Either[Unguardable, B]): Either[Unguardable, Vector[B]] =
    items.foldLeft[Either[Unguardable, Vector[B]]](Right(Vector.empty))((acc, a) =>
      acc.flatMap(bs => f(a).map(bs :+ _))
    )

  private def contentText(content: ToolContent): String = content match
    case ToolContent.Json(ujson.Str(text)) => text
    case ToolContent.Json(other)           => ujson.write(other)
    case other                             => other.toString
