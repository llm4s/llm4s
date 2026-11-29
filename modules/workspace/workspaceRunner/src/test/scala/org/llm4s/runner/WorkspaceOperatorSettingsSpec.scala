package org.llm4s.runner

import org.llm4s.shared._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files
import java.util.concurrent.{ CompletableFuture, TimeUnit }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/**
 * The sandbox settings an operator adds (#3064): `inheritedVariables`, `readExecPaths` and `maxConcurrentCommands`,
 * and the runner's description of its protocol (#3063).
 */
class WorkspaceOperatorSettingsSpec extends AnyFlatSpec with TestTimeLimit with Matchers {

  private val isWindowsHost = System.getProperty("os.name").startsWith("Windows")

  /** A process that runs until [[die]]. */
  final private class HeldProcess extends Process {
    private val exit                                             = new CompletableFuture[Process]()
    def die(): Unit                                              = exit.complete(this): Unit
    override def getOutputStream: java.io.OutputStream           = java.io.OutputStream.nullOutputStream()
    override def getInputStream: java.io.InputStream             = java.io.InputStream.nullInputStream()
    override def getErrorStream: java.io.InputStream             = java.io.InputStream.nullInputStream()
    override def waitFor(): Int                                  = { exit.get(); 0 }
    override def waitFor(timeout: Long, unit: TimeUnit): Boolean = exit.isDone
    override def exitValue(): Int                     = if (exit.isDone) 0 else throw new IllegalThreadStateException()
    override def destroy(): Unit                      = die()
    override def destroyForcibly(): Process           = { die(); this }
    override def isAlive: Boolean                     = !exit.isDone
    override def onExit(): CompletableFuture[Process] = exit
  }

  private def eventually(cond: => Boolean): Boolean = {
    val deadline = System.nanoTime() + 10.seconds.toNanos
    while (!cond && System.nanoTime() < deadline) Thread.sleep(20)
    cond
  }

  "maxConcurrentCommands" should "refuse one command more than the cap WORKSPACE_BUSY, and admit it once one ends" in {
    val processes = new java.util.concurrent.ConcurrentLinkedQueue[HeldProcess]()
    val registry = new ProcessRegistry(
      200.millis,
      _ => { val p = new HeldProcess; processes.add(p); p },
      200.millis,
      maxConcurrent = Some(2)
    )
    val owner             = new Object
    def spawn(id: String) = registry.spawn(owner, id, new java.lang.ProcessBuilder("true"))
    spawn("a").isRight shouldBe true
    spawn("b").isRight shouldBe true
    val refused = spawn("c").swap.getOrElse(fail("a third command started"))
    refused.code shouldBe "WORKSPACE_BUSY"
    refused.error should include("maxConcurrentCommands")
    processes.peek().die()
    withClue(s"tracked: ${registry.all.map(_.commandId)}") {
      eventually(registry.all.size == 1) shouldBe true
    }
    val d = spawn("d")
    withClue(d.toString)(d.isRight shouldBe true)
    processes.asScala.foreach(_.die())
    eventually(registry.all.isEmpty) shouldBe true
  }

  it should "give a slot back when its command is interrupted waiting at the gate, so the next one still runs" in {
    val registry = new ProcessRegistry(10.seconds, _ => new HeldProcess, 200.millis, maxConcurrent = Some(1))
    val owner    = new Object
    // a file operation holds the whole gate, so a command takes the slot and then waits for a gate permit
    val holding = new java.util.concurrent.CountDownLatch(1)
    val release = new java.util.concurrent.CountDownLatch(1)
    val fileOp  = new Thread(() => registry.exclusive(10.seconds.toNanos) { holding.countDown(); release.await() })
    fileOp.start()
    holding.await(10, TimeUnit.SECONDS) shouldBe true
    // its interrupt escapes spawn, as before the cap: the thread ends with it
    val waiter = new Thread(() => registry.spawn(owner, "w", new java.lang.ProcessBuilder("true")): Unit)
    waiter.setUncaughtExceptionHandler((_, _) => ())
    waiter.start()
    eventually(waiter.getState == Thread.State.TIMED_WAITING) shouldBe true
    waiter.interrupt()
    waiter.join(10000)
    waiter.isAlive shouldBe false
    release.countDown()
    fileOp.join(10000)
    // the interrupted waiter's slot came back: the cap of 1 admits the next command
    val next = registry.spawn(owner, "next", new java.lang.ProcessBuilder("true"))
    withClue(next.toString)(next.isRight shouldBe true)
    registry.killAll()
  }

  it should "be no cap when unset" in {
    val registry = new ProcessRegistry(200.millis, _ => new HeldProcess, 200.millis)
    val owner    = new Object
    (1 to 20).map(i => registry.spawn(owner, s"c$i", new java.lang.ProcessBuilder("true"))).forall(_.isRight) shouldBe
      true
    registry.killAll()
  }

  "inheritedVariables" should "pass the named runner variables to a command, and no others" in {
    // a variable this JVM has that commands would not inherit by default
    val extra = new java.lang.ProcessBuilder().environment().asScala.keys.toSeq.sorted.find { n =>
      !WorkspaceAgentInterfaceImpl.inheritsVariable(n) && n.matches("[A-Za-z_][A-Za-z0-9_]*") &&
      !n.toUpperCase.startsWith("LD_") && !n.toUpperCase.startsWith("DYLD_") && !n.toUpperCase.startsWith("LLM4S_")
    }
    assume(extra.isDefined, "this JVM's environment has no variable outside the fixed list")
    val name = extra.get
    def env(config: WorkspaceSandboxConfig) =
      new WorkspaceAgentInterfaceImpl(
        Files.createTempDirectory("operator-env").toString,
        isWindowsHost,
        Some(config),
        confiner = None
      ).prepareCommand("ls", None, None, None)
        .fold(e => fail(e.error), identity)
        .builder
        .environment()
        .asScala
    env(WorkspaceSandboxConfig.Permissive).keySet should not contain name
    env(WorkspaceSandboxConfig.Permissive.copy(inheritedVariables = Set(name))).keySet should contain(name)
  }

  "WorkspaceSandboxConfig.validate" should "hold the operator settings to their bounds" in {
    val base                          = WorkspaceSandboxConfig.Permissive
    def ok(c: WorkspaceSandboxConfig) = WorkspaceSandboxConfig.validate(c)
    ok(base.copy(readExecPaths = List("/nix", "/snap/bin"))) shouldBe Right(())
    ok(base.copy(readExecPaths = List("nix"))).isLeft shouldBe true
    ok(base.copy(readExecPaths = List("/"))).isLeft shouldBe true
    ok(base.copy(readExecPaths = List("//"))).isLeft shouldBe true
    ok(base.copy(readExecPaths = List("/nix/../etc"))).isLeft shouldBe true
    ok(base.copy(inheritedVariables = Set("SBT_OPTS", "COURSIER_CACHE"))) shouldBe Right(())
    ok(base.copy(inheritedVariables = Set("LD_PRELOAD"))).isLeft shouldBe true
    ok(base.copy(inheritedVariables = Set("dyld_insert_libraries"))).isLeft shouldBe true
    ok(base.copy(inheritedVariables = Set(RunnerHandshake.TokenEnvVar))).isLeft shouldBe true
    ok(base.copy(inheritedVariables = Set("A=B"))).isLeft shouldBe true
    ok(base.copy(maxConcurrentCommands = Some(4))) shouldBe Right(())
    ok(base.copy(maxConcurrentCommands = Some(0))).isLeft shouldBe true
  }

  "readExecRules" should "grant read and execute only, and never over the workspace or the runner's own directories" in {
    val top     = Files.createTempDirectory("read-exec").toRealPath()
    val tools   = Files.createDirectories(top.resolve("tools"))
    val ws      = Files.createDirectories(top.resolve("ws"))
    val priv    = Files.createDirectories(top.resolve("private/tmp"))
    val missing = top.resolve("missing")
    val rules = CommandConfinement.readExecRules(
      List(
        tools.toString,
        tools.toString,
        ws.toString,
        top.toString,
        priv.toString,
        top.resolve("private").toString,
        missing.toString
      ),
      ws,
      List(priv)
    )
    rules shouldBe List(CommandConfinement.Rule(CommandConfinement.Grant.ReadExec, tools))
    CommandConfinement.readExecRules(List(Files.createDirectories(ws.resolve("sub")).toString), ws, Nil) shouldBe Nil
  }

  "getWorkspaceInfo" should "name the protocol version this runner speaks (#3063)" in {
    val info = new WorkspaceAgentInterfaceImpl(Files.createTempDirectory("info").toString, isWindowsHost)
      .getWorkspaceInfo()
    info.protocolVersion shouldBe WorkspaceProtocol.Version
    info.runnerVersion shouldBe WorkspaceAgentInterfaceImpl.RunnerVersion
  }
}
