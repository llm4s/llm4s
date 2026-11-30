package org.llm4s.agent.harness

import org.llm4s.llmconnect.model.ToolCallId
import org.llm4s.toolapi.IdempotencyKey
import org.llm4s.testutil.TestTimeLimit

import org.llm4s.agent.graph.GraphTestSupport.testRunContext
import org.llm4s.agent.graph.HarnessTestSupport.stateOf
import org.llm4s.agent.graph.{ ReplaySupport, StateUpdate }
import org.llm4s.agent.graph.tool.{ Glob, ToolContext }
import org.llm4s.error.ValidationError
import org.llm4s.types.Result
import org.scalatest.{ BeforeAndAfterEach, EitherValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ Files, Path }
import java.util.UUID
import java.util.concurrent.{ CountDownLatch, Executors, TimeUnit }
import scala.jdk.CollectionConverters._

class HostFileBackendSpec
    extends AnyFlatSpec
    with TestTimeLimit
    with Matchers
    with EitherValues
    with org.scalatest.OptionValues
    with BeforeAndAfterEach {

  private var dir: Path                = _
  private var locks: Path              = _
  private var backend: HostFileBackend = _

  /** Links and POSIX permissions need a POSIX file system: Windows reports no link count. */
  private val posix = java.nio.file.FileSystems.getDefault.supportedFileAttributeViews.contains("unix")

  /**
   * Whether this machine's temporary volume makes 8.3 short names (a Windows runner may), which `open`
   * refuses whatever is vouched for. The cases then open with the probe stubbed, so everything else still
   * runs on that platform; the refusal itself is the injected-probe cases'.
   */
  private lazy val shortNames: Boolean = {
    val probed = Files.createTempDirectory("llm4s-host-probe")
    val found  = HostFileBackend.probeAliases(probed).exists(_.nonEmpty)
    Files.deleteIfExists(probed)
    found
  }

  private def defaultProbe: Path => Result[Vector[String]] =
    if (shortNames) _ => Right(Vector.empty) else HostFileBackend.probeAliases

  override def beforeEach(): Unit = {
    dir = Files.createTempDirectory("llm4s-host-backend")
    locks = Files.createTempDirectory("llm4s-host-locks")
    backend = null
    reopen().left.foreach(e => fail(e.message))
  }

  /** Children and threads a case started, stopped after it whether it passed or not. */
  private val cleanups = scala.collection.mutable.ListBuffer.empty[() => Unit]

  override def afterEach(): Unit =
    Option(backend).foreach(_.close())
    cleanups.foreach(c => scala.util.Try(c()))
    cleanups.clear()
    Seq(dir, locks).foreach(d =>
      Files.walk(d).iterator().asScala.toVector.reverse.foreach(q => scala.util.Try(Files.deleteIfExists(q)))
    )

  /**
   * Closes the case's backend and opens `dir` again as given, which becomes the case's backend when it
   * opens. Windows reports no hard-link counts, so there the case vouches for its temporary root unless it
   * says otherwise.
   */
  private def reopen(
    maxFileBytes: Long = HostFileBackend.DefaultMaxFileBytes,
    maxScanEntries: Int = HostFileBackend.DefaultMaxScanEntries,
    allowUncheckedIdentity: Boolean = !posix,
    probe: Path => Result[Vector[String]] = defaultProbe,
    countsLinks: Path => Boolean = HostFileBackend.reportsLinkCounts,
    fileSystemId: Path => String = HostFileBackend.fileSystemIdOf,
    mountsBeneath: Path => Result[Vector[Path]] = HostFileBackend.mountPointsBeneath,
    openDirectory: Path => java.nio.file.DirectoryStream[Path] = Files.newDirectoryStream(_),
    canonical: Path => Path = _.toRealPath(),
    move: (Path, Path) => Unit = (temp, target) =>
      Files.move(
        temp,
        target,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
        java.nio.file.StandardCopyOption.REPLACE_EXISTING
      ): Unit,
    contendedReplace: Path => Boolean = HostFileBackend.refusesReplacingOpenFiles,
    maxSearchBytes: Long = HostFileBackend.DefaultMaxSearchBytes
  ): Result[HostFileBackend] = {
    Option(backend).foreach(_.close())
    val opened = HostFileBackend.openWith(
      dir,
      locks,
      maxFileBytes,
      maxScanEntries,
      allowUncheckedIdentity,
      probe,
      countsLinks,
      fileSystemId,
      mountsBeneath,
      openDirectory,
      canonical,
      move,
      contendedReplace,
      maxSearchBytes = maxSearchBytes
    )
    opened.foreach(b => backend = b)
    opened
  }

  /** Opens `root` over the case's lock directory, as another backend of this JVM would. */
  private def another(root: Path): Result[HostFileBackend] =
    HostFileBackend.openWith(root, locks, allowUncheckedIdentity = !posix, probe = defaultProbe)

  /** A child JVM opening `root` over the case's lock directory; destroyed after the case. */
  private def child(root: Path): (Process, String) = {
    val javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString
    val process = new ProcessBuilder(
      javaBin,
      "-cp",
      sys.props
        .get("llm4s.test.classpathFile") // sbt 2's forked tests run in a worker: the build writes the classpath (#3191)
        .map(f => _root_.java.nio.file.Files.readString(_root_.java.nio.file.Paths.get(f)).trim)
        .getOrElse(System.getProperty("java.class.path")),
      "org.llm4s.agent.harness.HoldRoot",
      root.toString,
      locks.toString,
      if (shortNames) "unprobed" else "probed"
    )
      .redirectErrorStream(true)
      .start()
    cleanups += (() => process.destroyForcibly(): Unit)
    val first = new java.io.BufferedReader(new java.io.InputStreamReader(process.getInputStream)).readLine()
    (process, first)
  }

  /** Lets a child holding a root close its backend and exit. */
  private def release(process: Process): Unit = {
    process.getOutputStream.close()
    process.waitFor(30, TimeUnit.SECONDS) shouldBe true
  }

  /** A single daemon thread, shut down after the case. */
  private def worker(): java.util.concurrent.ExecutorService = {
    val pool = Executors.newSingleThreadExecutor { r =>
      val t = new Thread(r); t.setDaemon(true); t
    }
    cleanups += (() => pool.shutdownNow(): Unit)
    pool
  }

  private def p(s: String): VPath = VPath(s).value

  /** A fresh tool call: its own key, so its own effects. */
  private def call(): FileContext =
    FileContext(ToolContext(testRunContext(), ToolCallId("c"), IdempotencyKey(UUID.randomUUID().toString), stateOf()))

  private def onDisk(rel: String): String = new String(Files.readAllBytes(dir.resolve(rel)), UTF_8)

  private def written[A](r: Result[(A, StateUpdate)]): A = {
    val (a, update) = r.value
    update.isEmpty shouldBe true
    a
  }

  private def mode(rel: String): String =
    java.nio.file.attribute.PosixFilePermissions.toString(
      Files.getPosixFilePermissions(dir.resolve(rel), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    )

  private def inUse[A](r: Result[A]): HostRootInUse.Conflict =
    r.left.value match {
      case refused: HostRootInUse => refused.conflict
      case other                  => fail(s"expected HostRootInUse, got $other")
    }

  private def closedRefusal[A](r: Result[A]) =
    r.left.value match {
      case refused: BackendRefused => refused.message should include("closed")
      case other                   => fail(s"expected a refusal, got $other")
    }

  "HostFileBackend.open" should "resolve the root to its real path and refuse a missing or non-directory root" in {
    backend.root shouldBe dir.toRealPath()
    backend.replaySupport shouldBe ReplaySupport.Verifiable
    HostFileBackend.open(dir.resolve("missing"), locks).left.value shouldBe a[ValidationError]
    Files.writeString(dir.resolve("f"), "x")
    HostFileBackend.open(dir.resolve("f"), locks).left.value shouldBe a[ValidationError]
    reopen(maxFileBytes = 0).left.value shouldBe a[ValidationError]
    reopen(maxScanEntries = 0).left.value shouldBe a[ValidationError]
  }

  // ---- the single-writer lock

  "The root lock" should "refuse a second open of the same root, in this JVM, until the first is closed" in {
    inUse(another(dir)) shouldBe HostRootInUse.Conflict.SameRoot
    backend.close()
    val again = another(dir).value
    inUse(reopen()) shouldBe HostRootInUse.Conflict.SameRoot
    again.close()
    reopen().isRight shouldBe true
  }

  it should "refuse a root inside an open one, and one containing an open one" in {
    val sub = Files.createDirectories(dir.resolve("sub/deeper"))
    inUse(another(sub)) shouldBe HostRootInUse.Conflict.WithinOpenRoot
    another(sub).left.value.message should include(dir.toRealPath().toString)
    backend.close()
    val inner = another(sub).value
    inUse(reopen()) shouldBe HostRootInUse.Conflict.ContainsOpenRoot
    inner.close()
    reopen().isRight shouldBe true
  }

  it should "let siblings open together, and keep a shared ancestor locked while either is open" in {
    backend.close()
    val a = another(Files.createDirectories(dir.resolve("a"))).value
    val b = another(Files.createDirectories(dir.resolve("b"))).value
    inUse(reopen()) shouldBe HostRootInUse.Conflict.ContainsOpenRoot
    a.close()
    inUse(reopen()) shouldBe HostRootInUse.Conflict.ContainsOpenRoot
    b.close()
    reopen().isRight shouldBe true
  }

  it should "know a root by what it is, not the path it was given: a symbolic link to it is the same root" in {
    assume(posix)
    val link = Files.createTempDirectory("llm4s-host-link").resolve("to-root")
    cleanups += (() => { Files.deleteIfExists(link); Files.deleteIfExists(link.getParent): Unit })
    Files.createSymbolicLink(link, dir)
    inUse(another(link)) shouldBe HostRootInUse.Conflict.SameRoot
    Files.createDirectories(dir.resolve("sub"))
    inUse(another(link.resolve("sub"))) shouldBe HostRootInUse.Conflict.WithinOpenRoot
  }

  it should "refuse a lock directory inside the root, and allow a root inside the lock directory" in {
    backend.close()
    HostFileBackend.open(dir, dir.resolve(".locks")).left.value.message should include("inside the root")
    HostFileBackend.open(dir, dir).left.value.message should include("inside the root")
    val ws    = Files.createDirectories(dir.resolve("ws"))
    val below = HostFileBackend.openWith(ws, dir, allowUncheckedIdentity = !posix, probe = defaultProbe).value
    // the lock files are in the lock directory itself, not in the root beneath it
    below.ls(VPath.root, 10, call()).value.items shouldBe empty
    below.close()
  }

  it should "refuse a lock directory inside the root before creating it, leaving the held root untouched" in {
    // the case's backend holds `dir`; an open naming a lock directory inside it creates nothing there
    HostFileBackend.open(dir, dir.resolve(".locks/deeper")).left.value.message should include("inside the root")
    Files.list(dir).iterator().asScala.toVector shouldBe empty
    if (posix) {
      // through a link whose target is the root: the nearest existing ancestor is the root itself
      val outside = Files.createTempDirectory("llm4s-host-link")
      cleanups += (() => { Files.deleteIfExists(outside.resolve("to-root")); Files.deleteIfExists(outside): Unit })
      Files.createSymbolicLink(outside.resolve("to-root"), dir)
      HostFileBackend.open(dir, outside.resolve("to-root/locks")).left.value.message should include("inside the root")
      Files.list(dir).iterator().asScala.toVector shouldBe empty
    }
  }

  it should "never write its lock files into the root" in {
    written(backend.write(p("/a.txt"), "x", call()))
    Files.list(dir).iterator().asScala.map(_.getFileName.toString).toVector shouldBe Vector("a.txt")
    Files.list(locks).iterator().asScala.map(_.getFileName.toString).filter(_.endsWith(".lock")) should not be empty
  }

  it should "refuse, in another process, an open of the same, an enclosing or an inner root" in {
    val sub              = Files.createDirectories(dir.resolve("sub"))
    val (same, sameSays) = child(dir)
    sameSays should startWith("refused")
    sameSays should include("has it open")
    val (inner, innerSays) = child(sub)
    innerSays should startWith("refused")
    innerSays should include("inside")
    backend.close()
    val (outer, outerSays) = child(dir)
    outerSays shouldBe "open"
    release(outer)
    Seq(same, inner).foreach(_.waitFor(30, TimeUnit.SECONDS) shouldBe true)
  }

  it should "refuse here a root another process holds, or one inside or around it, until that process lets go" in {
    backend.close()
    val sub                  = Files.createDirectories(dir.resolve("sub"))
    val (holder, holderSays) = child(sub)
    holderSays shouldBe "open"
    inUse(another(sub)) shouldBe HostRootInUse.Conflict.SameRoot
    inUse(another(dir)) shouldBe HostRootInUse.Conflict.ContainsOpenRoot
    Files.createDirectories(sub.resolve("deeper"))
    inUse(another(sub.resolve("deeper"))) shouldBe HostRootInUse.Conflict.WithinOpenRoot
    release(holder)
    reopen().isRight shouldBe true
  }

  it should "keep holding its locks when another backend of this JVM closes, or an open of this JVM is refused" in {
    // on POSIX, closing any channel of a lock file drops every lock the process holds on it; the backend
    // shares one channel per file, so neither a sibling's close nor a refused open releases another's lock
    backend.close()
    val a = another(Files.createDirectories(dir.resolve("a"))).value
    val b = another(Files.createDirectories(dir.resolve("b"))).value
    a.close()
    inUse(another(dir.resolve("b"))) shouldBe HostRootInUse.Conflict.SameRoot
    val (around, aroundSays) = child(dir)
    aroundSays should startWith("refused")
    val (same, sameSays) = child(dir.resolve("b"))
    sameSays should startWith("refused")
    b.close()
    Seq(around, same).foreach(_.waitFor(30, TimeUnit.SECONDS) shouldBe true)
    reopen().isRight shouldBe true
  }

  it should "refuse an open whose root was replaced between taking its lock and recording it" in {
    assume(posix)
    backend.close()
    val aside = Files.createTempDirectory("llm4s-host-aside").resolve("old")
    cleanups += (() =>
      Files.walk(aside.getParent).iterator().asScala.toVector.reverse.foreach(q => Files.deleteIfExists(q)): Unit
    )
    // the probe runs once the lock is held: the directory is swapped for another at the same path there
    val swapped = reopen(probe = root => {
      Files.move(root, aside)
      Files.createDirectory(root)
      Right(Vector.empty)
    })
    swapped.left.value.message should include("replaced")
    // the lock it took on the old directory is released, and the new one opens
    reopen().isRight shouldBe true
  }

  it should "touch nothing in a root swapped at any step before its lock is held and revalidated" in {
    assume(posix)
    backend.close()
    val aside = Files.createTempDirectory("llm4s-host-aside").resolve("old")
    cleanups += (() =>
      Files.walk(aside.getParent).iterator().asScala.toVector.reverse.foreach(q => Files.deleteIfExists(q)): Unit
    )
    for (point <- Seq("identified", "lockDirectory", "locked")) {
      // the directory at the root's path is swapped for a new one at `point`
      val opened = HostFileBackend.openWith(
        dir,
        locks,
        allowUncheckedIdentity = !posix,
        // a probe that leaves its mark, so a probe of the replacement would show
        probe = root => { Files.writeString(root.resolve("probed"), ""); Right(Vector.empty) },
        pause = at =>
          if (at == point) {
            Files.move(dir, aside)
            Files.createDirectory(dir)
          }
      )
      withClue(s"swapped at $point: ") {
        opened.left.value.message should include("replaced")
        Files.list(dir).iterator().asScala.toVector shouldBe empty
      }
      // put the original back; nothing of the refused open holds either directory
      Files.delete(dir)
      Files.move(aside, dir)
      another(dir).value.close()
    }
  }

  it should "release its lock if a check after it refuses the open" in {
    backend.close()
    reopen(probe = _ => Right(Vector("8.3 short names"))).isLeft shouldBe true
    reopen().isRight shouldBe true
  }

  // ---- close

  "close" should "refuse every operation that starts after it, and be idempotent" in {
    written(backend.write(p("/a.txt"), "x", call()))
    backend.close()
    backend.close()
    closedRefusal(backend.read(p("/a.txt"), 0, 1, call()))
    closedRefusal(backend.ls(VPath.root, 10, call()))
    closedRefusal(backend.write(p("/b.txt"), "y", call()))
    closedRefusal(backend.edit(p("/a.txt"), "x", "y", replaceAll = false, call()))
    closedRefusal(backend.delete(p("/a.txt"), call()))
    closedRefusal(backend.glob(Glob("*"), VPath.root, 10, call()))
    closedRefusal(backend.grep("x", VPath.root, None, 10, call()))
    onDisk("a.txt") shouldBe "x"
  }

  it should "return at once, keeping the root locked until an operation already running has finished" in {
    written(backend.write(p("/a.txt"), "x\n", call()))
    val entered = new CountDownLatch(1)
    val proceed = new CountDownLatch(1)
    val running = backend
    val search = worker().submit(() =>
      running.search(
        VPath.root,
        java.util.regex.Pattern.compile("x"),
        _ => { entered.countDown(); proceed.await(30, TimeUnit.SECONDS); true },
        10,
        call()
      )
    )
    entered.await(30, TimeUnit.SECONDS) shouldBe true
    running.close() // returns: it never waits
    closedRefusal(running.read(p("/a.txt"), 0, 1, call()))
    inUse(another(dir)) shouldBe HostRootInUse.Conflict.SameRoot
    proceed.countDown()
    search.get(30, TimeUnit.SECONDS).value.items.map(_.path) shouldBe Vector(p("/a.txt"))
    another(dir).value.close()
  }

  it should "keep a mutation already running whole: it lands, and the root is free only after" in {
    val entered         = new CountDownLatch(1)
    val proceed         = new CountDownLatch(1)
    @volatile var armed = false
    // the hold is inside the write, at its first mount check, once it is admitted
    val running = reopen(mountsBeneath = _ => {
      if (armed) { armed = false; entered.countDown(); proceed.await(30, TimeUnit.SECONDS) }
      Right(Vector.empty)
    }).value
    armed = true
    val write = worker().submit(() => running.write(p("/a.txt"), "y", call()))
    entered.await(30, TimeUnit.SECONDS) shouldBe true
    running.close()
    inUse(another(dir)) shouldBe HostRootInUse.Conflict.SameRoot
    proceed.countDown()
    written(write.get(30, TimeUnit.SECONDS)).created shouldBe true
    onDisk("a.txt") shouldBe "y"
    another(dir).value.close()
  }

  it should "not deadlock when called from inside one of the backend's own operations" in {
    Files.writeString(dir.resolve("a.txt"), "x\n")
    val running = backend
    val found   = running.find(VPath.root, _ => { running.close(); true }, 10, call())
    found.value.items shouldBe Vector(p("/a.txt"))
    closedRefusal(running.read(p("/a.txt"), 0, 1, call()))
    another(dir).value.close()
  }

  "HostFileBackend" should "lock every mutation of one backend under one key, below the file backends' lock root" in {
    val keys = Seq("/a", "/A", "/b/c").map(s => backend.locks(p(s)))
    keys.distinct should have size 1
    FileBackend.withinLockRoot(keys.head.head) shouldBe true
  }

  "HostFileBackend" should "write (creating parents), read, edit and delete, as external effects" in {
    written(backend.write(p("/src/a.txt"), "one\ntwo\n", call())) shouldBe FileWritten(created = true, 8)
    onDisk("src/a.txt") shouldBe "one\ntwo\n"
    written(backend.write(p("/src/a.txt"), "one\ntwo\n", call())).created shouldBe false
    backend.read(p("/src/a.txt"), 1, 10, call()).value shouldBe FileLines(Vector("two"), 1, 2)
    written(backend.edit(p("/src/a.txt"), "two", "2", replaceAll = false, call())) shouldBe FileEdited(1)
    onDisk("src/a.txt") shouldBe "one\n2\n"
    written(backend.delete(p("/src/a.txt"), call())) shouldBe FileDeleted(wasDirectory = false)
    Files.exists(dir.resolve("src/a.txt")) shouldBe false
    written(backend.delete(p("/src"), call())) shouldBe FileDeleted(wasDirectory = true)
  }

  it should "leave no parent directory behind when the write that created it is refused" in {
    assume(posix)
    // Parents that fit the platform's path limit, a target name that fits it too, and the effect's
    // temporary file (48 characters) that does not: the parents are created, then the write is refused.
    // The limit is found by growing a chain of directories until mkdir refuses.
    val seg     = "n" * 200
    val real    = dir.toRealPath()
    var deepest = real
    while (scala.util.Try(Files.createDirectory(deepest.resolve(seg))).isSuccess) deepest = deepest.resolve(seg)
    val fits = (1 to 255)
      .takeWhile { k =>
        val probe = deepest.resolve("m" * k)
        scala.util.Try(Files.createDirectory(probe)).isSuccess && { Files.delete(probe); true }
      }
      .lastOption
      .getOrElse(0)
    assume(fits >= 3 && real.relativize(deepest).getNameCount >= 2)
    // root/a is as long as deepest; root/a/b leaves room for "/f" and not for the temporary file
    val root = deepest.getParent
    backend.close()
    val near = HostFileBackend.openWith(root, locks, allowUncheckedIdentity = !posix, probe = defaultProbe).value
    cleanups += (() => near.close())
    val (upper, lower) = ("a" * 200, "b" * (fits - 2))
    near.write(p(s"/$upper/$lower/f"), "x", call()).left.value shouldBe a[BackendRefused]
    Files.exists(root.resolve(upper)) shouldBe false
    // a parent that was already there stays
    Files.createDirectory(root.resolve(upper))
    near.write(p(s"/$upper/$lower/f"), "x", call()).left.value shouldBe a[BackendRefused]
    Files.list(root.resolve(upper)).iterator().asScala.toVector shouldBe empty
  }

  it should "count as its own only the parents it created, never one another writer made meanwhile" in {
    val (a, b, c) = (dir.resolve("a"), dir.resolve("a/b"), dir.resolve("a/b/c"))
    // `b` appears between the snapshot and its creation, as another writer's; `c` then fails
    val (made, outcome) = HostFileBackend.createParents(
      Vector(a, b, c),
      d =>
        if (d == b) { Files.createDirectory(b); throw new java.nio.file.FileAlreadyExistsException(b.toString) }
        else if (d == c) throw new java.nio.file.AccessDeniedException(c.toString)
        else Files.createDirectory(d): Unit
    )
    made shouldBe Vector(a)
    outcome.isFailure shouldBe true
  }

  it should "write a file whose name is near the file system's limit" in {
    val long = "n" * 250
    written(backend.write(p(s"/$long"), "x", call())).created shouldBe true
    written(backend.edit(p(s"/$long"), "x", "y", replaceAll = false, call())) shouldBe FileEdited(1)
    onDisk(long) shouldBe "y"
  }

  it should "hide and refuse a file named as a lock file, as a lock directory bind-mounted inside the root would show" in {
    // a lock directory mounted from inside the root passes open's identity check (§4.40); its files never
    // reach a tool, so none can be deleted while held
    val lockDir = Files.createDirectories(dir.resolve("locks"))
    val name    = HostFileBackend.digestOf("key:some-directory") + ".lock"
    Files.writeString(lockDir.resolve(name), "")
    backend.ls(p("/locks"), 10, call()).value.items shouldBe empty
    backend.glob(Glob("**"), VPath.root, 10, call()).value.items shouldBe empty
    backend.read(p(s"/locks/$name"), 0, 1, call()).left.value.message should include("lock files")
    backend.delete(p(s"/locks/${name.toUpperCase}"), call()).left.value.message should include("lock files")
    backend.write(p(s"/locks/$name"), "x", call()).left.value.message should include("lock files")
    backend.delete(p("/locks"), call()).left.value.message should include("not empty")
    Files.exists(lockDir.resolve(name)) shouldBe true
  }

  it should "refuse a path named as its temporary files, which no listing would show" in {
    val tmp = s".llm4s-${UUID.randomUUID()}.tmp"
    backend.write(p(s"/$tmp"), "x", call()).left.value.message should include("temporary files")
    backend.write(p(s"/$tmp/inner.txt"), "x", call()).left.value.message should include("temporary files")
    Files.exists(dir.resolve(tmp)) shouldBe false
    // a case alias of a temporary name is one too, as a case-insensitive file system would resolve it
    backend.read(p(s"/${tmp.toUpperCase}"), 0, 1, call()).left.value.message should include("temporary files")
    backend.delete(p(s"/${tmp.toUpperCase}"), call()).left.value.message should include("temporary files")
  }

  it should "leave no temporary file behind, and never list one" in {
    written(backend.write(p("/a.txt"), "x", call()))
    Files.list(dir).iterator().asScala.map(_.getFileName.toString).toVector.sorted shouldBe Vector("a.txt")
    Files.writeString(dir.resolve(s".llm4s-${UUID.randomUUID()}.tmp"), "torn")
    backend.ls(VPath.root, 10, call()).value.items.map(_.path) shouldBe Vector(p("/a.txt"))
    backend.glob(Glob("**"), VPath.root, 10, call()).value.items shouldBe Vector(p("/a.txt"))
  }

  it should "sweep at open the temporary files a killed write left, and nothing else" in {
    val tmp = s".llm4s-${UUID.randomUUID()}.tmp"
    Files.createDirectories(dir.resolve("sub/deeper"))
    Files.writeString(dir.resolve(tmp), "torn")
    Files.writeString(dir.resolve(s"sub/deeper/$tmp"), "torn")
    Files.writeString(dir.resolve(".llm4s-notes.tmp"), "a user's file")
    Files.writeString(dir.resolve("sub/deeper/keep.txt"), "kept")
    reopen().left.foreach(e => fail(e.message))
    Files.exists(dir.resolve(tmp)) shouldBe false
    Files.exists(dir.resolve(s"sub/deeper/$tmp")) shouldBe false
    Files.exists(dir.resolve(".llm4s-notes.tmp")) shouldBe true
    onDisk("sub/deeper/keep.txt") shouldBe "kept"
    // the directory a crash left holding only a temporary file can be deleted once it is swept
    Files.createDirectories(dir.resolve("only"))
    Files.writeString(dir.resolve(s"only/$tmp"), "torn")
    reopen().left.foreach(e => fail(e.message))
    backend.ls(p("/only"), 10, call()).value.items shouldBe empty
    backend.delete(p("/only"), call()).isRight shouldBe true
    Files.exists(dir.resolve("only")) shouldBe false
  }

  it should "say a directory holds entries it does not show, when they are what keeps it from being deleted" in {
    assume(posix)
    Files.createDirectories(dir.resolve("d"))
    Files.createSymbolicLink(dir.resolve("d/link"), dir.resolve("d"))
    backend.ls(p("/d"), 10, call()).value.items shouldBe empty
    val message = backend.delete(p("/d"), call()).left.value.message
    message should include("not empty")
    message should include("does not show")
  }

  it should "never show or touch an excluded path, and refuse changes beneath a read-only one (#3273)" in {
    Files.createDirectories(dir.resolve(".git/hooks"))
    Files.writeString(dir.resolve(".git/hooks/pre-commit"), "original")
    Files.writeString(dir.resolve(".env"), "TOKEN=secret")
    Files.writeString(dir.resolve("src.txt"), "code")
    Option(backend).foreach(_.close())
    val guarded = HostFileBackend
      .openWith(
        dir,
        locks,
        allowUncheckedIdentity = !posix,
        probe = defaultProbe,
        excluded = Seq(p("/.env")),
        readOnly = Seq(p("/.git"))
      )
      .left
      .map(e => fail(e.message))
      .merge
    backend = guarded
    guarded.read(p("/.env"), 0, 10, call()).left.value.message should include("excluded")
    guarded.read(p("/.ENV"), 0, 10, call()).left.value.message should include("excluded")
    guarded.write(p("/.env"), "x", call()).left.value.message should include("excluded")
    guarded.ls(VPath.root, 10, call()).value.items.map(_.path) shouldBe Vector(p("/.git"), p("/src.txt"))
    guarded.grep("secret", VPath.root, None, 10, call()).value.items shouldBe empty
    guarded.read(p("/.git/hooks/pre-commit"), 0, 10, call()).value.lines shouldBe Vector("original")
    guarded.write(p("/.git/hooks/pre-commit"), "evil", call()).left.value.message should include("read-only")
    guarded.edit(p("/.git/hooks/pre-commit"), "original", "evil", replaceAll = false, call()).left.value.message should
      include("read-only")
    guarded.delete(p("/.git/hooks/pre-commit"), call()).left.value.message should include("read-only")
    onDisk(".git/hooks/pre-commit") shouldBe "original"
    written(guarded.write(p("/src.txt"), "changed", call()))
  }

  it should "refuse every symbolic link, inside the root or out, at any component" in {
    assume(posix)
    val outside = Files.createTempDirectory("llm4s-outside")
    Files.writeString(outside.resolve("secret.txt"), "secret")
    Files.createDirectories(dir.resolve("real"))
    Files.writeString(dir.resolve("real/inside.txt"), "inside")
    Files.createSymbolicLink(dir.resolve("out"), outside)
    Files.createSymbolicLink(dir.resolve("alias"), dir.resolve("real"))
    Files.createSymbolicLink(dir.resolve("file-link.txt"), dir.resolve("real/inside.txt"))

    backend.read(p("/out/secret.txt"), 0, 10, call()).left.value.message should include("symbolic link")
    backend.write(p("/out/new.txt"), "x", call()).left.value.message should include("symbolic link")
    backend.read(p("/alias/inside.txt"), 0, 10, call()).left.value.message should include("symbolic link")
    backend.edit(p("/file-link.txt"), "inside", "x", replaceAll = false, call()).left.value.message should include(
      "symbolic link"
    )
    backend.delete(p("/file-link.txt"), call()).left.value.message should include("symbolic link")
    Files.exists(outside.resolve("new.txt")) shouldBe false
    onDisk("real/inside.txt") shouldBe "inside"

    backend.ls(VPath.root, 10, call()).value.items.map(_.path) shouldBe Vector(p("/real"))
    backend.glob(Glob("**"), VPath.root, 10, call()).value.items shouldBe Vector(p("/real/inside.txt"))
    backend.grep("secret|inside", VPath.root, None, 10, call()).value.items.map(_.path) shouldBe Vector(
      p("/real/inside.txt")
    )
    Files.delete(outside.resolve("secret.txt"))
    Files.delete(outside)
  }

  it should "refuse a write beneath a file or over a directory, and a delete of a non-empty directory" in {
    written(backend.write(p("/d/a.txt"), "x", call()))
    backend.write(p("/d/a.txt/b"), "x", call()).left.value.message should include("beneath a file")
    backend.write(p("/d"), "x", call()).left.value.message should include("is a directory")
    backend.delete(p("/d"), call()).left.value.message should include("not empty")
    backend.delete(VPath.root, call()).left.value shouldBe a[BackendRefused]
    backend.delete(p("/nope"), call()).left.value.message should include("not found")
  }

  it should "refuse a host file with NUL in it as binary, as a write would, and skip it in grep" in {
    Files.write(dir.resolve("nul.txt"), "a\u0000b\nfind me".getBytes(UTF_8))
    backend.read(p("/nul.txt"), 0, 10, call()).left.value.message should include("binary")
    backend.edit(p("/nul.txt"), "a", "c", replaceAll = false, call()).left.value.message should include("binary")
    backend.grep("find", VPath.root, None, 10, call()).value.items shouldBe empty
  }

  it should "refuse binary content and a file that is not UTF-8, and skip it in grep" in {
    backend.write(p("/bin"), "a\u0000b", call()).left.value.message should include("binary")
    Files.write(dir.resolve("latin1.txt"), Array[Byte](0x63, 0xe9.toByte, 0x0a))
    backend.read(p("/latin1.txt"), 0, 10, call()).left.value.message should include("not UTF-8")
    backend.edit(p("/latin1.txt"), "c", "d", replaceAll = false, call()).left.value.message should include("not UTF-8")
    backend.grep("c", VPath.root, None, 10, call()).value.items shouldBe empty
  }

  it should "bound files by maxFileBytes and walks by maxScanEntries" in {
    val small = reopen(maxFileBytes = 4, maxScanEntries = 3).value
    small.write(p("/big"), "12345", call()).left.value.message should include("larger than the limit of 4")
    written(small.write(p("/ok"), "1234", call()))
    small.edit(p("/ok"), "1", "11", replaceAll = false, call()).left.value.message should include(
      "larger than the limit"
    )
    Files.writeString(dir.resolve("huge"), "1234567")
    small.read(p("/huge"), 0, 1, call()).left.value.message should include("larger than the limit")
    small.grep("1", VPath.root, None, 10, call()).value.items.map(_.path) shouldBe Vector(p("/ok"))
    (1 to 5).foreach(i => Files.writeString(dir.resolve(s"f$i"), "x"))
    small.glob(Glob("*"), VPath.root, 100, call()).value.truncated shouldBe true
    small.ls(VPath.root, 100, call()).value.truncated shouldBe true
    reopen().value.glob(Glob("*"), VPath.root, 100, call()).value.truncated shouldBe false
  }

  it should "stop a grep before the next file once it has read maxSearchBytes, the listing truncated (#3371)" in {
    Seq("a" -> "hit-------", "b" -> "----------", "c" -> "hit-------").foreach { case (name, content) =>
      Files.writeString(dir.resolve(name), content)
    }
    def grep(maxSearchBytes: Long, include: Option[Glob] = None): Listing[GrepMatch] =
      reopen(maxSearchBytes = maxSearchBytes).value.grep("hit", VPath.root, include, 10, call()).value
    // ten bytes a file: the budget is checked before each file, so a call reads at most one file past it
    val all = Listing(Vector(GrepMatch(p("/a"), 1, "hit-------"), GrepMatch(p("/c"), 1, "hit-------")), false)
    Seq(21L, 30L, HostFileBackend.DefaultMaxSearchBytes).foreach(budget => withClue(budget)(grep(budget) shouldBe all))
    Seq(1L, 10L, 15L, 20L).foreach { budget =>
      withClue(budget)(grep(budget) shouldBe Listing(Vector(GrepMatch(p("/a"), 1, "hit-------")), true))
    }
    // a file include refuses is never read, so it costs nothing
    grep(10, Some(Glob("c"))) shouldBe Listing(Vector(GrepMatch(p("/c"), 1, "hit-------")), false)
  }

  it should "count a file grep skips as over maxFileBytes against maxSearchBytes" in {
    Files.writeString(dir.resolve("a"), "hit" * 10)
    Files.writeString(dir.resolve("b"), "hit")
    def grep(maxSearchBytes: Long): Listing[GrepMatch] =
      reopen(maxFileBytes = 10, maxSearchBytes = maxSearchBytes).value.grep("hit", VPath.root, None, 10, call()).value
    grep(11) shouldBe Listing(Vector.empty[GrepMatch], true)
    grep(14) shouldBe Listing(Vector(GrepMatch(p("/b"), 1, "hit")), false)
  }

  it should "refuse a maxSearchBytes that is not positive" in {
    reopen(maxSearchBytes = 0).left.value shouldBe a[ValidationError]
    reopen(maxSearchBytes = -1).left.value shouldBe a[ValidationError]
  }

  it should "list a directory over the scan bound as empty and truncated, and one within it in order" in {
    Seq("f", "e", "d", "c", "b").foreach(n => Files.writeString(dir.resolve(n), n))
    // five entries: over a bound of 4, so no part of the directory, which would depend on the stream's order
    val capped = reopen(maxScanEntries = 4).value
    capped.ls(VPath.root, 10, call()).value shouldBe Listing(Vector.empty[FileInfo], truncated = true)
    capped.glob(Glob("*"), VPath.root, 10, call()).value shouldBe Listing(Vector.empty[VPath], truncated = true)
    // within the bound: the whole directory in name order, cut at the limit
    val whole = reopen(maxScanEntries = 5).value
    whole.ls(VPath.root, 2, call()).value shouldBe Listing(
      Vector("/b", "/c").map(n => whole.ls(VPath.root, 10, call()).value.items.find(_.path.value == n).get),
      truncated = true
    )
    whole.glob(Glob("*"), VPath.root, 10, call()).value shouldBe Listing(
      Vector("/b", "/c", "/d", "/e", "/f").map(p),
      truncated = false
    )
  }

  it should "count every entry it reads against the scan bound, listed or not" in {
    assume(posix)
    Seq("c", "b").foreach(n => Files.writeString(dir.resolve(n), n))
    // a temporary file would be swept at open (#3267): a third link stands in for it
    Seq("a1", "a2", "a3").foreach(n => Files.createSymbolicLink(dir.resolve(n), dir.resolve("b")))
    // five entries, two listable: a link costs a read like any other entry
    reopen(maxScanEntries = 4).value.ls(VPath.root, 10, call()).value.truncated shouldBe true
    reopen(maxScanEntries = 5).value.ls(VPath.root, 10, call()).value shouldBe Listing(
      backend.ls(VPath.root, 10, call()).value.items,
      truncated = false
    )
    backend.ls(VPath.root, 10, call()).value.items.map(_.path) shouldBe Vector(p("/b"), p("/c"))
  }

  /** `Files.newDirectoryStream`, counting the entries every stream it opens hands out. */
  private def countingDirectories(
    pulled: java.util.concurrent.atomic.AtomicLong
  ): Path => java.nio.file.DirectoryStream[Path] =
    d =>
      new java.nio.file.DirectoryStream[Path] {
        private val inner = Files.newDirectoryStream(d)
        def iterator(): java.util.Iterator[Path] = {
          val it = inner.iterator()
          new java.util.Iterator[Path] {
            def hasNext: Boolean = it.hasNext
            def next(): Path     = { pulled.incrementAndGet(); it.next() }
          }
        }
        def close(): Unit = inner.close()
      }

  it should "stop reading a directory at the scan bound, however large it is" in {
    (1 to 200).foreach(i => Files.writeString(dir.resolve(f"f$i%03d"), "x\n"))
    val pulled = new java.util.concurrent.atomic.AtomicLong()
    val capped = reopen(maxScanEntries = 10, openDirectory = countingDirectories(pulled)).value
    pulled.set(0)
    capped.ls(VPath.root, 5, call()).value.truncated shouldBe true
    pulled.get should be <= 11L
    pulled.set(0)
    capped.glob(Glob("**"), VPath.root, 1000, call()).value.truncated shouldBe true
    pulled.get should be <= 11L
    pulled.set(0)
    capped.grep("x", VPath.root, None, 1000, call()).value.truncated shouldBe true
    pulled.get should be <= 11L
  }

  it should "cut a walk at the first directory its budget cannot read whole: a prefix, the same every time" in {
    Seq("a/1", "a/2", "b/1", "b/2", "b/3", "c").foreach(rel => written(backend.write(p(s"/$rel"), "x", call())))
    val pulled = new java.util.concurrent.atomic.AtomicLong()
    // the root's 3 entries and a's 2 fit a budget of 6; b's 3 do not, so the walk stops before b and c
    val capped = reopen(maxScanEntries = 6, openDirectory = countingDirectories(pulled)).value
    pulled.set(0)
    val first = capped.glob(Glob("**"), VPath.root, 100, call()).value
    first shouldBe Listing(Vector(p("/a/1"), p("/a/2")), truncated = true)
    pulled.get should be <= 7L
    capped.glob(Glob("**"), VPath.root, 100, call()).value shouldBe first
    capped.grep("x", VPath.root, None, 100, call()).value.items.map(_.path) shouldBe Vector(p("/a/1"), p("/a/2"))
    // a budget that reads everything is not truncated
    reopen(maxScanEntries = 9).value.glob(Glob("**"), VPath.root, 100, call()).value shouldBe Listing(
      Vector("/a/1", "/a/2", "/b/1", "/b/2", "/b/3", "/c").map(p),
      truncated = false
    )
  }

  "HostFileBackend.readAtMost" should "read at most one byte past the cap, however large the file" in {
    var taken = 0L
    val big = new java.nio.channels.ReadableByteChannel:
      private var open    = true
      def isOpen: Boolean = open
      def close(): Unit   = open = false
      def read(dst: java.nio.ByteBuffer): Int =
        val n = dst.remaining
        dst.position(dst.position + n)
        taken += n
        n
    HostFileBackend.readAtMost(big, 4) shouldBe None
    taken shouldBe 5L
    taken = 0
    val small = java.nio.channels.Channels.newChannel(new java.io.ByteArrayInputStream("1234".getBytes(UTF_8)))
    HostFileBackend.readAtMost(small, 4).map(new String(_, UTF_8)) shouldBe Some("1234")
    // a cap that the read window cannot overflow: the largest allowed, over a small channel
    val tiny = java.nio.channels.Channels.newChannel(new java.io.ByteArrayInputStream("ab".getBytes(UTF_8)))
    HostFileBackend.readAtMost(tiny, Long.MaxValue).map(new String(_, UTF_8)) shouldBe Some("ab")
    reopen(maxFileBytes = Long.MaxValue).left.value.message should include("at most")
  }

  it should "bound what it reads, not a size checked before reading" in {
    val small = reopen(maxFileBytes = 4).value
    Files.writeString(dir.resolve("exact"), "1234")
    Files.writeString(dir.resolve("over"), "12345")
    small.read(p("/exact"), 0, 1, call()).value.lines shouldBe Vector("1234")
    small.read(p("/over"), 0, 1, call()).left.value.message should include("larger than the limit")
    small.grep("1", VPath.root, None, 10, call()).value.items.map(_.path) shouldBe Vector(p("/exact"))
  }

  it should "take Int.MaxValue as a limit and as its scan bound, without overflow" in {
    val unbounded = reopen(maxScanEntries = Int.MaxValue).value
    Seq("a/x", "b").foreach(rel => written(unbounded.write(p(s"/$rel"), "one\ntwo", call())))
    unbounded.glob(Glob("**"), VPath.root, Int.MaxValue, call()).value shouldBe Listing(
      Vector(p("/a/x"), p("/b")),
      false
    )
    unbounded.ls(VPath.root, Int.MaxValue, call()).value.items.map(_.path) shouldBe Vector(p("/a"), p("/b"))
    unbounded.read(p("/b"), 1, Int.MaxValue, call()).value shouldBe FileLines(Vector("two"), 1, 2)
  }

  it should "end a search interrupted while reading a file as cancelled, not as an empty success" in {
    Files.writeString(dir.resolve("only.txt"), "needle")
    Thread.currentThread().interrupt()
    val result = backend.grep("needle", p("/only.txt"), None, 10, call())
    Thread.interrupted() shouldBe true
    result.left.value shouldBe a[org.llm4s.error.CancelledError]
  }

  it should "walk in the order of the paths it returns, a directory's entries after a sibling that sorts before '/'" in {
    Seq("a/x", "a-foo", "a.b", "b").foreach(rel => written(backend.write(p(s"/$rel"), "z", call())))
    backend.glob(Glob("**"), VPath.root, 10, call()).value.items shouldBe
      Vector("/a-foo", "/a.b", "/a/x", "/b").map(p).sorted
    backend.glob(Glob("**"), VPath.root, 1, call()).value.items shouldBe Vector(p("/a-foo"))
    backend.grep("z", VPath.root, None, 10, call()).value.items.map(_.path) shouldBe Vector(
      "/a-foo",
      "/a.b",
      "/a/x",
      "/b"
    ).map(p)
  }

  it should "list and walk only regular files and directories, a FIFO not counting" in {
    assume(posix)
    val fifo = dir.resolve("a-fifo")
    assume(new ProcessBuilder("mkfifo", fifo.toString).start().waitFor() == 0)
    Files.writeString(dir.resolve("b.txt"), "b")
    // the FIFO is read, and charged, but never listed
    val capped = reopen(maxScanEntries = 2).value
    capped.ls(VPath.root, 10, call()).value.items.map(_.path) shouldBe Vector(p("/b.txt"))
    capped.glob(Glob("*"), VPath.root, 10, call()).value.items shouldBe Vector(p("/b.txt"))
  }

  it should "hide a name that does not round-trip, and count it against the scan bound like any entry" in {
    assume(posix)
    // two raw names that are not UTF-8 and render alike (U+FFFD then `a`), beside a real file of that rendering
    val made = new ProcessBuilder("sh", "-c", "touch \"$(printf '\\377a')\" \"$(printf '\\376a')\"")
      .directory(dir.toFile)
      .start()
      .waitFor()
    // a file system that refuses names that are not UTF-8 (APFS) has nothing of this to test
    assume(made == 0 && Files.list(dir).count() == 2L)
    val rendered = "\uFFFDa"
    Files.writeString(dir.resolve(rendered), "needle\n")
    val listed = backend.ls(VPath.root, 10, call()).value
    listed shouldBe Listing(Vector(listed.items.head), truncated = false)
    listed.items.head.path shouldBe p(s"/$rendered")
    backend.glob(Glob("**"), VPath.root, 10, call()).value.items shouldBe Vector(p(s"/$rendered"))
    backend.grep("needle", VPath.root, None, 10, call()).value.items.map(_.path) shouldBe Vector(p(s"/$rendered"))
    backend.read(p(s"/$rendered"), 0, 1, call()).value.lines shouldBe Vector("needle")
    // three entries read, one listable: a bound of 2 cannot read the directory whole
    reopen(maxScanEntries = 2).value.ls(VPath.root, 10, call()).value.truncated shouldBe true
  }

  it should "drop a name it cannot list before it counts against the limit" in {
    assume(posix)
    Files.writeString(dir.resolve("a\nbad"), "x")
    Files.writeString(dir.resolve("z"), "z")
    backend.ls(VPath.root, 1, call()).value shouldBe Listing(
      backend.ls(VPath.root, 10, call()).value.items,
      truncated = false
    )
    backend.ls(VPath.root, 1, call()).value.items.map(_.path) shouldBe Vector(p("/z"))
  }

  it should "walk in sorted order, so a cut-off result is deterministic" in {
    Seq("c", "a/z", "a/b", "b").foreach(rel => written(backend.write(p(s"/$rel"), rel, call())))
    backend.glob(Glob("**"), VPath.root, 10, call()).value.items.map(_.value) shouldBe Vector(
      "/a/b",
      "/a/z",
      "/b",
      "/c"
    )
    backend.glob(Glob("**"), VPath.root, 2, call()).value shouldBe Listing(
      Vector(p("/a/b"), p("/a/z")),
      truncated = true
    )
  }

  "A replayed edit whose first attempt landed" should "return its first result, not \"`old` was not found\"" in {
    written(backend.write(p("/a.txt"), "x y", call()))
    val same = call().tool.get // the call, run again with a context of its own each time
    written(backend.edit(p("/a.txt"), "x", "z", replaceAll = false, FileContext(same))) shouldBe FileEdited(1)
    written(backend.edit(p("/a.txt"), "x", "z", replaceAll = false, FileContext(same))) shouldBe FileEdited(1)
    onDisk("a.txt") shouldBe "z y"
  }

  "Two mutations of one path in one call" should "each be an effect of its own, and each replay as itself" in {
    val run  = testRunContext()
    val key  = IdempotencyKey(UUID.randomUUID().toString)
    def ctx  = FileContext(ToolContext(run, ToolCallId("c"), key, stateOf()))
    val once = ctx
    written(backend.write(p("/x"), "first", once)) shouldBe FileWritten(created = true, 5)
    written(backend.write(p("/x"), "second", once)) shouldBe FileWritten(created = false, 6)
    onDisk("x") shouldBe "second"
    // the call run again, with a context of its own: both effects replay, in order, and nothing is rewritten
    Files.writeString(dir.resolve("x"), "second")
    val again = ctx
    written(backend.write(p("/x"), "first", again)) shouldBe FileWritten(created = true, 5)
    written(backend.write(p("/x"), "second", again)) shouldBe FileWritten(created = false, 6)
    onDisk("x") shouldBe "second"
  }

  "A completed write replayed after its target became a link" should "return its recorded outcome" in {
    assume(posix)
    val same = call().tool.get
    written(backend.write(p("/a.txt"), "first", FileContext(same))) shouldBe FileWritten(created = true, 5)
    Files.delete(dir.resolve("a.txt"))
    Files.writeString(dir.resolve("b.txt"), "b")
    Files.createSymbolicLink(dir.resolve("a.txt"), dir.resolve("b.txt"))
    written(backend.write(p("/a.txt"), "first", FileContext(same))) shouldBe FileWritten(created = true, 5)
  }

  "A replayed write" should "not write again over a later writer's content" in {
    val same = call().tool.get
    written(backend.write(p("/a.txt"), "first", FileContext(same)))
    Files.writeString(dir.resolve("a.txt"), "someone else")
    written(backend.write(p("/a.txt"), "first", FileContext(same))) shouldBe FileWritten(created = true, 5)
    onDisk("a.txt") shouldBe "someone else"
  }

  it should "refuse a file with other hard links, inside the root or out, and never list one" in {
    assume(posix)
    val outside = Files.createTempDirectory("llm4s-outside")
    Files.writeString(outside.resolve("secret.txt"), "secret")
    Files.createLink(dir.resolve("out.txt"), outside.resolve("secret.txt"))
    Files.writeString(dir.resolve("a.txt"), "a")
    Files.createLink(dir.resolve("b.txt"), dir.resolve("a.txt"))
    backend.read(p("/out.txt"), 0, 10, call()).left.value.message should include("hard links")
    backend.write(p("/out.txt"), "x", call()).left.value.message should include("hard links")
    backend.edit(p("/b.txt"), "a", "x", replaceAll = false, call()).left.value.message should include("hard links")
    backend.delete(p("/a.txt"), call()).left.value.message should include("hard links")
    new String(Files.readAllBytes(outside.resolve("secret.txt")), UTF_8) shouldBe "secret"
    backend.ls(VPath.root, 10, call()).value.items shouldBe empty
    backend.grep("secret|a", VPath.root, None, 10, call()).value.items shouldBe empty
    Files.delete(dir.resolve("out.txt"))
    Files.delete(outside.resolve("secret.txt"))
    Files.delete(outside)
  }

  "HostFileBackend.probeAliasesWith" should "refuse the probe when a lookup fails, rather than count it as no alias" in {
    val probe =
      HostFileBackend.probeAliasesWith(
        dir,
        "ABC123",
        _ => throw new java.io.IOException("lookup failed"),
        (_, _) => false
      )
    probe.left.value.message should include("cannot be probed")
    Files.list(dir).iterator().asScala.map(_.getFileName.toString).filter(_.endsWith(".probe")).toList shouldBe empty
  }

  "HostFileBackend.probeAliasesWith" should "refuse to guess when another entry already has the probe's short-name prefix" in {
    val taken = dir.resolve("ABC123~1.PRO")
    val probe = HostFileBackend.probeAliasesWith(dir, "ABC123", p => p == taken, (_, _) => false)
    probe.left.value.message should include("ABC123")
  }

  it should "report an alias found at any of ~1 to ~4, and leave no probe file" in {
    val probe =
      HostFileBackend.probeAliasesWith(dir, "ABC123", p => p.getFileName.toString == "ABC123~3.PRO", (_, _) => true)
    probe.value should have size 1
    Files.list(dir).iterator().asScala.toVector shouldBe empty
  }

  "HostFileBackend.open" should "refuse a file system whose probe finds aliasing it cannot see" in {
    val aliasing = reopen(probe = _ => Right(Vector("8.3 short names")))
    aliasing.left.value.message should (include("8.3 short names").and(include("StoreFileBackend")))
  }

  it should "refuse a file system that reports no link counts, unless the caller vouches for it (no probe of links)" in {
    val noLinks = reopen(probe = _ => Right(Vector.empty), countsLinks = _ => false, allowUncheckedIdentity = false)
    noLinks.left.value.message should include("hard-link counts")
    val vouched = reopen(probe = _ => Right(Vector.empty), countsLinks = _ => false, allowUncheckedIdentity = true)
    vouched.isRight shouldBe true
    vouched.value.close()
  }

  it should "refuse a root it cannot probe, unless the caller vouches for its file system" in {
    val unprobed = (_: Path) => Left(ValidationError("root", "cannot be probed"))
    reopen(probe = unprobed, countsLinks = _ => true, allowUncheckedIdentity = false).left.value.message should include(
      "cannot be probed"
    )
    reopen(probe = unprobed, allowUncheckedIdentity = true).isRight shouldBe true
  }

  it should "probe a local file system and find nothing, leaving no probe file" in {
    assume(!shortNames)
    HostFileBackend.probeAliases(dir).value shouldBe empty
    Files.list(dir).iterator().asScala.toVector shouldBe empty
  }

  "HostFileBackend" should "hide and reserve the file a failed alias check left behind" in {
    val left = s"ABC123-llm4s-probe-${UUID.randomUUID()}.probe"
    Files.writeString(dir.resolve(left), "")
    backend.ls(VPath.root, 10, call()).value.items shouldBe empty
    backend.read(p(s"/$left"), 0, 1, call()).left.value.message should include("temporary files")
  }

  it should "refuse a name the host cannot hold, for the model to correct, never as a failure" in {
    // only Windows refuses these characters in a name; POSIX takes them. Windows reads `a:b` as a path on
    // drive A, which the resolution refuses as outside the root; the others are not paths at all
    assume(!posix)
    for (name <- Seq("a:b", "a*b", "a?b", "a\"b", "a<b", "a>b", "a|b")) {
      def invalid[A](r: Result[A]) =
        r.left.value match {
          case refused: BackendRefused =>
            refused.message should (include("not a valid file name").or(include("outside the root")))
          case other => fail(s"expected a refusal for $name, got $other")
        }
      invalid(backend.write(p(s"/$name"), "x", call()))
      invalid(backend.read(p(s"/$name"), 0, 1, call()))
      invalid(backend.ls(p(s"/$name"), 10, call()))
      invalid(backend.delete(p(s"/d/$name"), call()))
    }
    Files.list(dir).iterator().asScala.toVector shouldBe empty
  }

  it should "refuse an entry named by a name that is not its own, as an 8.3 short name made before is" in {
    // the volume names `PROGRA~1` as `Program Files`, as one that made short names before they were turned
    // off still does: the injected lookup stands in for that, so the case runs on any file system
    Files.createDirectories(dir.resolve("Program Files"))
    Files.createDirectories(dir.resolve("PROGRA~1"))
    Files.writeString(dir.resolve("Program Files/a.txt"), "x\n")
    Files.writeString(dir.resolve("PROGRA~1/a.txt"), "x\n")
    val real = dir.toRealPath()
    reopen(canonical = q => {
      val rel = real.relativize(q).toString.replace('\\', '/')
      if (rel == "PROGRA~1" || rel.startsWith("PROGRA~1/")) real.resolve("Program Files" + rel.drop(8))
      else q.toRealPath()
    }).value
    def alias[A](r: Result[A]) = r.left.value.message should include("not its own")
    alias(backend.read(p("/PROGRA~1/a.txt"), 0, 1, call()))
    alias(backend.write(p("/PROGRA~1/b.txt"), "y", call()))
    alias(backend.edit(p("/PROGRA~1/a.txt"), "x", "y", replaceAll = false, call()))
    alias(backend.delete(p("/PROGRA~1/a.txt"), call()))
    alias(backend.ls(p("/PROGRA~1"), 10, call()))
    alias(backend.glob(Glob("*"), p("/PROGRA~1"), 10, call()))
    Files.exists(dir.resolve("PROGRA~1/b.txt")) shouldBe false
    // its own name is the file's name
    backend.read(p("/Program Files/a.txt"), 0, 1, call()).value.lines shouldBe Vector("x")
  }

  // #3236: a permission rule matches a path's spelling, so a case or normalisation alias of a name would reach a file
  // the rule for its own name denies. On a case-insensitive volume (APFS, NTFS) the alias resolves to the file; on a
  // case-sensitive one both names are made and the injected lookup maps the alias, as such a volume would.
  it should "refuse an existing entry named by a case or Unicode-normalisation alias of its own name (#3236)" in {
    val nfc = "caf\u00e9"
    val nfd = java.text.Normalizer.normalize(nfc, java.text.Normalizer.Form.NFD)
    Files.writeString(dir.resolve("AGENTS.md"), "x\n")
    Files.createDirectories(dir.resolve("secrets"))
    Files.writeString(dir.resolve("secrets/key.pem"), "k\n")
    Files.writeString(dir.resolve(nfc), "c\n")
    // the aliases, made only where the volume keeps them apart
    if (!Files.exists(dir.resolve("agents.md"))) Files.writeString(dir.resolve("agents.md"), "x\n")
    if (!Files.exists(dir.resolve("SECRETS"))) {
      Files.createDirectories(dir.resolve("SECRETS"))
      Files.writeString(dir.resolve("SECRETS/key.pem"), "k\n")
    }
    if (!Files.exists(dir.resolve(nfd))) Files.writeString(dir.resolve(nfd), "c\n")
    val real = dir.toRealPath()
    reopen(canonical = q => {
      val rel = real.relativize(q).toString.replace('\\', '/')
      if (rel == "agents.md") real.resolve("AGENTS.md")
      else if (rel == "SECRETS" || rel.startsWith("SECRETS/")) real.resolve("secrets" + rel.drop(7))
      else if (rel == nfd) real.resolve(nfc)
      else q.toRealPath()
    }).value
    def alias[A](r: Result[A]) = r.left.value.message should include("not its own")
    alias(backend.read(p("/agents.md"), 0, 1, call()))
    alias(backend.edit(p("/agents.md"), "x", "y", replaceAll = false, call()))
    alias(backend.write(p("/agents.md"), "y", call()))
    alias(backend.delete(p("/agents.md"), call()))
    alias(backend.read(p("/SECRETS/key.pem"), 0, 1, call()))
    alias(backend.write(p("/SECRETS/new.pem"), "n", call()))
    alias(backend.ls(p("/SECRETS"), 10, call()))
    alias(backend.glob(Glob("*"), p("/SECRETS"), 10, call()))
    alias(backend.read(p(s"/$nfd"), 0, 1, call()))
    onDisk("AGENTS.md") shouldBe "x\n"
    // each name as the volume spells it still reaches its file
    backend.read(p("/AGENTS.md"), 0, 1, call()).value.lines shouldBe Vector("x")
    backend.read(p("/secrets/key.pem"), 0, 1, call()).value.lines shouldBe Vector("k")
    backend.read(p(s"/$nfc"), 0, 1, call()).value.lines shouldBe Vector("c")
  }

  it should "refuse a real 8.3 short name of an existing file, where the volume makes them" in {
    assume(!posix && shortNames)
    Files.writeString(dir.resolve("ABCDEFGHIJKL.txt"), "x\n")
    assume(Files.exists(dir.resolve("ABCDEF~1.TXT")))
    backend.read(p("/ABCDEF~1.TXT"), 0, 1, call()).left.value.message should include("not its own")
    backend.write(p("/ABCDEF~1.TXT"), "y", call()).left.value.message should include("not its own")
    onDisk("ABCDEFGHIJKL.txt") shouldBe "x\n"
    backend.read(p("/ABCDEFGHIJKL.txt"), 0, 1, call()).value.lines shouldBe Vector("x")
    backend.ls(VPath.root, 10, call()).value.items.map(_.path) shouldBe Vector(p("/ABCDEFGHIJKL.txt"))
  }

  it should "refuse a name ending in a dot or a space, which Windows reads as another" in {
    backend.write(p("/a."), "x", call()).left.value.message should include("ending in a dot or a space")
    backend.write(p("/d /a.txt"), "x", call()).left.value.message should include("ending in a dot or a space")
  }

  it should "replace or delete a file over maxFileBytes, though it cannot read or edit one" in {
    val small = reopen(maxFileBytes = 4).value
    Files.writeString(dir.resolve("big"), "123456789")
    Files.writeString(dir.resolve("big2"), "123456789")
    small.read(p("/big"), 0, 1, call()).left.value.message should include("larger than the limit")
    small.edit(p("/big"), "1", "2", replaceAll = false, call()).left.value.message should include(
      "larger than the limit"
    )
    written(small.write(p("/big"), "ok", call())) shouldBe FileWritten(created = false, 2)
    onDisk("big") shouldBe "ok"
    written(small.delete(p("/big2"), call())) shouldBe FileDeleted(wasDirectory = false)
    Files.exists(dir.resolve("big2")) shouldBe false
  }

  /**
   * A move over the target as Windows makes it while another handle has the target open: `refusals` times
   * an `AccessDeniedException` (after `meanwhile`, a concurrent change), then the real move. Counts calls.
   */
  private def contendedMove(
    refusals: Int,
    meanwhile: Path => Unit = _ => (),
    refusal: Path => Exception = t => new java.nio.file.AccessDeniedException(t.toString)
  ): (java.util.concurrent.atomic.AtomicInteger, (Path, Path) => Unit) = {
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val move = (temp: Path, target: Path) =>
      if (calls.incrementAndGet() <= refusals) {
        meanwhile(target)
        throw refusal(target)
      } else
        Files.move(
          temp,
          target,
          java.nio.file.StandardCopyOption.ATOMIC_MOVE,
          java.nio.file.StandardCopyOption.REPLACE_EXISTING
        ): Unit
    (calls, move)
  }

  private def temporaries(): Vector[String] =
    Files.list(dir).iterator().asScala.map(_.getFileName.toString).filter(_.startsWith(".llm4s-")).toVector

  "A replace Windows refuses while the target is open" should "be retried, and apply once the target is free" in {
    Files.writeString(dir.resolve("f.txt"), "one\n")
    val (calls, move) = contendedMove(refusals = 2)
    reopen(move = move, contendedReplace = _ => true).value
    written(backend.edit(p("/f.txt"), "one", "two", replaceAll = false, call())) shouldBe FileEdited(1)
    onDisk("f.txt") shouldBe "two\n"
    calls.get shouldBe 3
    temporaries() shouldBe empty
  }

  it should "be refused as a lost race, EffectReplayRefused, when the target changed under it" in {
    Files.writeString(dir.resolve("f.txt"), "one\n")
    val (calls, move) = contendedMove(refusals = 1, meanwhile = t => Files.writeString(t, "theirs\n"): Unit)
    reopen(move = move, contendedReplace = _ => true).value
    val error = backend.edit(p("/f.txt"), "one", "two", replaceAll = false, call()).left.value
    error shouldBe a[org.llm4s.agent.graph.GraphError.EffectReplayRefused]
    error.message should include("changed while it was being replaced")
    onDisk("f.txt") shouldBe "theirs\n"
    calls.get shouldBe 1
    temporaries() shouldBe empty
  }

  it should "treat a sharing violation as contention too" in {
    Files.writeString(dir.resolve("f.txt"), "one\n")
    val sharing = (t: Path) =>
      new java.nio.file.FileSystemException(
        t.toString,
        null,
        "The process cannot access the file because it is being used by another process"
      )
    val (calls, move) = contendedMove(refusals = 1, refusal = sharing)
    reopen(move = move, contendedReplace = _ => true).value
    written(backend.write(p("/f.txt"), "two\n", call())) shouldBe FileWritten(created = false, 4)
    onDisk("f.txt") shouldBe "two\n"
    calls.get shouldBe 2
  }

  it should "stay a permission denial, BackendRefused, when the target is unchanged and the refusal persists" in {
    Files.writeString(dir.resolve("f.txt"), "one\n")
    val (calls, move) = contendedMove(refusals = Int.MaxValue)
    reopen(move = move, contendedReplace = _ => true).value
    val error = backend.edit(p("/f.txt"), "one", "two", replaceAll = false, call()).left.value
    error shouldBe a[BackendRefused]
    error.message should include("permission denied")
    onDisk("f.txt") shouldBe "one\n"
    calls.get shouldBe HostFileBackend.ReplaceAttempts
    temporaries() shouldBe empty
  }

  it should "stay a permission denial at once when the target is not writable" in {
    val f = Files.writeString(dir.resolve("f.txt"), "one\n")
    f.toFile.setWritable(false) shouldBe true
    cleanups += (() => f.toFile.setWritable(true): Unit)
    assume(!Files.isWritable(f), "this user can write a read-only file (root?)")
    val (calls, move) = contendedMove(refusals = Int.MaxValue)
    reopen(move = move, contendedReplace = _ => true).value
    val error = backend.edit(p("/f.txt"), "one", "two", replaceAll = false, call()).left.value
    error shouldBe a[BackendRefused]
    onDisk("f.txt") shouldBe "one\n"
    // POSIX reaches the move and refuses its denial without a retry; Windows refuses a read-only target
    // (its DOS flag) before any move
    if (posix) {
      error.message should include("permission denied")
      calls.get shouldBe 1
    } else calls.get should be <= 1
  }

  it should "not retry a failure that is not contention" in {
    Files.writeString(dir.resolve("f.txt"), "one\n")
    val full =
      (t: Path) => new java.nio.file.FileSystemException(t.toString, null, "There is not enough space on the disk")
    val (calls, move) = contendedMove(refusals = Int.MaxValue, refusal = full)
    reopen(move = move, contendedReplace = _ => true).value
    backend.write(p("/f.txt"), "two\n", call()).left.value.message should include("not enough space")
    calls.get shouldBe 1
  }

  it should "end its wait as a cancellation when the thread is interrupted" in {
    Files.writeString(dir.resolve("f.txt"), "one\n")
    val (_, move) = contendedMove(refusals = Int.MaxValue, meanwhile = _ => Thread.currentThread().interrupt())
    reopen(move = move, contendedReplace = _ => true).value
    val error = backend.write(p("/f.txt"), "two\n", call()).left.value
    Thread.interrupted() shouldBe true
    error shouldBe a[org.llm4s.error.CancelledError]
    onDisk("f.txt") shouldBe "one\n"
    temporaries() shouldBe empty
  }

  it should "be refused as before where the host replaces open files (POSIX): no re-check, no retry" in {
    Files.writeString(dir.resolve("f.txt"), "one\n")
    val (calls, move) = contendedMove(refusals = 1, meanwhile = t => Files.writeString(t, "theirs\n"): Unit)
    reopen(move = move, contendedReplace = _ => false).value
    val error = backend.edit(p("/f.txt"), "one", "two", replaceAll = false, call()).left.value
    error shouldBe a[BackendRefused]
    error.message should include("permission denied")
    calls.get shouldBe 1
  }

  it should "be expected only where the file system has no POSIX view" in {
    HostFileBackend.refusesReplacingOpenFiles(dir) shouldBe
      !dir.getFileSystem.supportedFileAttributeViews.contains("posix")
  }

  "Concurrent edits of one file from different threads" should "never lose one: each applies or is refused" in {
    written(backend.write(p("/log.txt"), "end", call()))
    val n     = 24
    val pool  = Executors.newFixedThreadPool(n)
    val start = new CountDownLatch(1)
    val done = (1 to n).map { i =>
      pool.submit { () =>
        start.await()
        i -> backend.edit(p("/log.txt"), "end", s"$i\nend", replaceAll = false, call())
      }
    }
    start.countDown()
    val results = done.map(_.get(30, TimeUnit.SECONDS))
    pool.shutdown()
    // a refusal is the compare-and-set seeing another edit land since its plan: never a silent loss
    results
      .collect { case (_, Left(e)) => e }
      .foreach(_ shouldBe a[org.llm4s.agent.graph.GraphError.EffectReplayRefused])
    val applied = results.collect { case (i, Right(_)) => i.toString }.toSet
    applied should not be empty
    onDisk("log.txt").split("\n").toSet shouldBe (applied + "end")
  }

  it should "keep a replaced file's permissions on a write and an edit: 0600 stays private, 0755 executable" in {
    assume(posix)
    for (perms <- Seq("rw-------", "rwxr-xr-x")) {
      val rel = s"keep-$perms.txt"
      Files.writeString(dir.resolve(rel), "one\n")
      Files.setPosixFilePermissions(dir.resolve(rel), java.nio.file.attribute.PosixFilePermissions.fromString(perms))
      written(backend.write(p(s"/$rel"), "two\n", call()))
      mode(rel) shouldBe perms
      written(backend.edit(p(s"/$rel"), "two", "three", replaceAll = false, call()))
      mode(rel) shouldBe perms
      onDisk(rel) shouldBe "three\n"
    }
  }

  it should "give a new file what any file created in its directory gets" in {
    assume(posix)
    Files.createFile(dir.resolve("plain.txt"))
    written(backend.write(p("/new.txt"), "x", call()))
    mode("new.txt") shouldBe mode("plain.txt")
  }

  it should "refuse to replace a file whose setuid bit a replacement would drop, changing nothing" in {
    assume(posix)
    Files.writeString(dir.resolve("tool"), "#!/bin/sh\n")
    new ProcessBuilder("chmod", "4755", dir.resolve("tool").toString).start().waitFor() shouldBe 0
    val refusal = backend.write(p("/tool"), "replaced", call()).left.value
    refusal shouldBe a[BackendRefused]
    refusal.message should include("setuid")
    onDisk("tool") shouldBe "#!/bin/sh\n"
    Files.list(dir).iterator().asScala.map(_.getFileName.toString).filter(_.endsWith(".tmp")).toList shouldBe empty
  }

  it should "refuse an edit whose result would pass the limit before building it" in {
    Files.writeString(dir.resolve("big.txt"), "a" * 100000)
    // 100 000 occurrences each grown by 99 999 characters: about 10^10, which no JVM here could allocate
    val refusal =
      backend.edit(p("/big.txt"), "a", "b" * 100000, replaceAll = true, call()).left.value
    refusal shouldBe a[BackendRefused]
    refusal.message should include("larger than the limit")
    onDisk("big.txt") shouldBe "a" * 100000
  }

  it should "refuse a mutation the host file system denies, for the model to see, never as a failure" in {
    assume(posix)
    val locked = Files.createDirectories(dir.resolve("locked"))
    Files.writeString(locked.resolve("a.txt"), "x")
    Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"))
    cleanups += (() =>
      Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x")): Unit
    )
    assume(!Files.isWritable(locked)) // a superuser writes it anyway
    def deniedRefusal[A](r: Result[A]) =
      r.left.value match {
        case refused: BackendRefused => refused.message should include("permission denied")
        case other                   => fail(s"expected a refusal, got $other")
      }
    deniedRefusal(backend.write(p("/locked/new.txt"), "y", call()))
    deniedRefusal(backend.write(p("/locked/deeper/new.txt"), "y", call()))
    deniedRefusal(backend.edit(p("/locked/a.txt"), "x", "y", replaceAll = false, call()))
    deniedRefusal(backend.delete(p("/locked/a.txt"), call()))
    onDisk("locked/a.txt") shouldBe "x"
  }

  it should "take a target whose attributes cannot be read for a refusal, never for an absent file" in {
    assume(posix)
    val locked = Files.createDirectories(dir.resolve("locked"))
    Files.writeString(locked.resolve("a.txt"), "x")
    // without search permission on its directory, the file's attributes cannot be read: it is not absent
    Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
    cleanups += (() =>
      Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")): Unit
    )
    assume(scala.util.Try(Files.readAttributes(locked.resolve("a.txt"), "size")).isFailure) // a superuser reads it
    def denied[A](r: Result[A]) =
      r.left.value match {
        case refused: BackendRefused =>
          refused.kind should not be BackendRefused.Kind.NotFound
          refused.message should include("permission denied")
        case other => fail(s"expected a refusal, got $other")
      }
    denied(backend.read(p("/locked/a.txt"), 0, 1, call()))
    denied(backend.write(p("/locked/a.txt"), "y", call()))
    denied(backend.delete(p("/locked/a.txt"), call()))
  }

  it should "refuse to replace a file whose attributes Windows denies, rather than replace it as new" in {
    assume(!posix)
    val f = dir.resolve("protected.txt")
    Files.writeString(f, "x")
    val view = Files.getFileAttributeView(f, classOf[java.nio.file.attribute.AclFileAttributeView])
    assume(view != null)
    val me = view.getOwner
    val deny = java.nio.file.attribute.AclEntry
      .newBuilder()
      .setType(java.nio.file.attribute.AclEntryType.DENY)
      .setPrincipal(me)
      .setPermissions(java.nio.file.attribute.AclEntryPermission.READ_ATTRIBUTES)
      .build()
    val before = view.getAcl
    view.setAcl((deny +: before.asScala.toVector).asJava)
    cleanups += (() => view.setAcl(before))
    assume(scala.util.Try(Files.readAttributes(f, "size")).isFailure)
    backend.write(p("/protected.txt"), "y", call()).left.value shouldBe a[BackendRefused]
    view.setAcl(before)
    onDisk("protected.txt") shouldBe "x"
  }

  it should "refuse a search over a file it cannot read, rather than skip it, while still skipping binary" in {
    assume(posix)
    Files.writeString(dir.resolve("open.txt"), "needle\n")
    Files.write(dir.resolve("bin.dat"), Array[Byte](0, 1, 2))
    backend.grep("needle", VPath.root, None, 10, call()).value.items.map(_.path) shouldBe Vector(p("/open.txt"))
    Files.writeString(dir.resolve("locked.txt"), "needle\n")
    Files.setPosixFilePermissions(
      dir.resolve("locked.txt"),
      java.nio.file.attribute.PosixFilePermissions.fromString("---------")
    )
    cleanups += (() =>
      Files.setPosixFilePermissions(
        dir.resolve("locked.txt"),
        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")
      ): Unit
    )
    assume(!Files.isReadable(dir.resolve("locked.txt"))) // a superuser reads it anyway
    val refusal = backend.grep("needle", VPath.root, None, 10, call()).left.value
    refusal shouldBe a[BackendRefused]
    refusal.message should include("permission denied")
  }

  "A file system mounted inside the root" should "never be entered: refused by path, and left out of listings and walks" in {
    Files.createDirectories(dir.resolve("mnt"))
    Files.writeString(dir.resolve("mnt/f.txt"), "needle\n")
    Files.writeString(dir.resolve("top.txt"), "needle\n")
    backend.close()
    val real = dir.toRealPath()
    // the injected identity puts `mnt` and everything under it on another file system
    reopen(fileSystemId = q => if q.startsWith(real.resolve("mnt")) then "other" else "root").value
    backend.read(p("/mnt/f.txt"), 0, 1, call()).left.value.message should include("mounted inside the root")
    backend.write(p("/mnt/g.txt"), "x", call()).left.value.message should include("mounted inside the root")
    backend.ls(p("/mnt"), 10, call()).left.value.message should include("mounted inside the root")
    backend.ls(VPath.root, 10, call()).value.items.map(_.path) shouldBe Vector(p("/top.txt"))
    backend.grep("needle", VPath.root, None, 10, call()).value.items.map(_.path) shouldBe Vector(p("/top.txt"))
    backend.glob(Glob("**"), VPath.root, 10, call()).value.items shouldBe Vector(p("/top.txt"))
    Files.exists(dir.resolve("mnt/g.txt")) shouldBe false
  }

  it should "be found by the mount table too, as a bind mount of the root's own file system has its device" in {
    val root = Path.of("/w/root")
    val lines = Iterator(
      "22 1 8:1 / / rw - ext4 /dev/sda1 rw",
      "40 22 8:1 /w/root /w/root rw - ext4 /dev/sda1 rw",
      "41 40 8:1 /data /w/root/sub\\040dir rw - ext4 /dev/sda1 rw",
      "42 22 8:1 /data /w/rootless rw - ext4 /dev/sda1 rw"
    )
    HostFileBackend.mountPointsIn(lines, root) shouldBe Vector(Path.of("/w/root/sub dir"))
  }

  it should "refuse a root with a mount beneath it at open, and a mutation once one appears after open" in {
    backend.close()
    val sub = dir.toRealPath().resolve("sub")
    reopen(mountsBeneath = _ => Right(Vector(sub))).left.value.message should include(
      "mounted beneath it"
    )
    @volatile var mounted = Vector.empty[Path]
    reopen(mountsBeneath = _ => Right(mounted)).value
    written(backend.write(p("/a.txt"), "x", call()))
    mounted = Vector(sub)
    backend.write(p("/a.txt"), "y", call()).left.value.message should include("mounted beneath it")
    onDisk("a.txt") shouldBe "x"
  }

  it should "refuse a root whose mount table cannot be read, unless identity checks are waived" in {
    backend.close()
    val unreadable: Path => org.llm4s.types.Result[Vector[Path]] =
      _ => Left(ValidationError("root", "the mount table cannot be read"))
    reopen(
      mountsBeneath = unreadable,
      countsLinks = _ => true,
      allowUncheckedIdentity = false
    ).left.value.message should include("mount table")
    reopen(mountsBeneath = unreadable, allowUncheckedIdentity = true).value
    written(backend.write(p("/a.txt"), "x", call()))
    // a mount found is never waived
    backend.close()
    val found: Path => org.llm4s.types.Result[Vector[Path]] = r => Right(Vector(r.resolve("m")))
    reopen(mountsBeneath = found, allowUncheckedIdentity = true).left.value.message should
      include("mounted beneath it")
    reopen().value
  }

  "A replaced file's DOS flags" should "be kept beside its POSIX permissions, where the file system has both" in {
    val f = dir.resolve("hidden.txt")
    Files.writeString(f, "x")
    val dos = Option(Files.getFileAttributeView(f, classOf[java.nio.file.attribute.DosFileAttributeView]))
    assume(dos.isDefined && scala.util.Try(dos.get.setHidden(true)).isSuccess)
    written(backend.write(p("/hidden.txt"), "y", call()))
    Files.readAttributes(f, classOf[java.nio.file.attribute.DosFileAttributes]).isHidden shouldBe true
  }

  "A root replaced after open" should "be refused, by a mount over it or a directory moved into its place" in {
    assume(posix)
    written(backend.write(p("/a.txt"), "x", call()))
    // a directory moved into its place: same path, another file key
    val aside = Files.createTempDirectory("llm4s-host-aside").resolve("old")
    cleanups += (() =>
      Files.walk(aside.getParent).iterator().asScala.toVector.reverse.foreach(q => Files.deleteIfExists(q)): Unit
    )
    Files.move(dir, aside)
    Files.createDirectories(dir)
    backend.write(p("/b.txt"), "y", call()).left.value.message should include("was replaced")
    backend.read(p("/a.txt"), 0, 1, call()).left.value.message should include("was replaced")
    Files.exists(dir.resolve("b.txt")) shouldBe false
    backend.close()
    Files.delete(dir)
    Files.move(aside, dir)
    // a mount over it: the same directory, now reported on another file system
    @volatile var mounted = false
    reopen(fileSystemId = _ => if (mounted) "over" else "root").value
    written(backend.write(p("/a.txt"), "z", call()))
    mounted = true
    backend.write(p("/c.txt"), "w", call()).left.value.message should include("was replaced")
  }

  "A mount found when a write's effect runs" should "refuse it before any parent directory is created" in {
    backend.close()
    val calls = new java.util.concurrent.atomic.AtomicInteger()
    // the first look is open's: nothing; every later one, the effect's: a mount has appeared
    reopen(
      mountsBeneath = r => Right(if (calls.getAndIncrement() == 0) Vector.empty else Vector(r.resolve("m")))
    ).value
    backend.write(p("/new/deep/f.txt"), "x", call()).left.value.message should include("mounted beneath it")
    Files.exists(dir.resolve("new")) shouldBe false
  }

  "A mount appearing beneath the root after open" should "refuse reads, listings and walks as well as mutations" in {
    Files.writeString(dir.resolve("a.txt"), "x\n")
    backend.close()
    @volatile var mounted = false
    reopen(mountsBeneath = r => Right(if (mounted) Vector(r.resolve("m")) else Vector.empty)).value
    backend.read(p("/a.txt"), 0, 1, call()).value.lines shouldBe Vector("x")
    mounted = true
    backend.read(p("/a.txt"), 0, 1, call()).left.value.message should include("mounted beneath it")
    backend.ls(VPath.root, 10, call()).left.value.message should include("mounted beneath it")
    backend.glob(Glob("**"), VPath.root, 10, call()).left.value.message should include("mounted beneath it")
    backend.grep("x", VPath.root, None, 10, call()).left.value.message should include("mounted beneath it")
  }
}
