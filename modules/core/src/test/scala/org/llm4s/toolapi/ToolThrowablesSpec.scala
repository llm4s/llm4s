package org.llm4s.toolapi

import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ Executors, TimeUnit }
import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.concurrent.duration._
import scala.util.{ Failure, Success }

/**
 * A tool that throws a `LinkageError` or a `StackOverflowError` is a failed call, from [[ToolRegistry]] and from
 * every [[ToolExecutor]] path; another error of the JVM is thrown or fails the future, and no path waits for ever
 * or reports it as a timeout (#4691).
 */
class ToolThrowablesSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  import ToolThrowablesSpec._

  private val pool                          = Executors.newFixedThreadPool(4)
  implicit private val ec: ExecutionContext = ExecutionContext.fromExecutorService(pool)

  /** How long a test waits for a future that must complete: far less than a hang, far more than a call. */
  private val Bound = 20.seconds

  /** A timeout long enough that a call returning before it did not time out. */
  private val timed = ToolExecutionConfig.default.withTimeout(60.seconds)

  private val configs = Seq("untimed" -> ToolExecutionConfig.default, "timed" -> timed)

  private def request(name: String) = ToolCallRequest(name, ujson.Obj())

  /** `result` is the failure of the tool `name`, caused by a throwable of class `T`. */
  private def failedWith[T <: Throwable](name: String, result: Either[ToolCallError, ujson.Value])(implicit
    tag: scala.reflect.ClassTag[T]
  ): Unit = result match {
    case Left(ToolCallError.ExecutionError(`name`, cause)) => cause shouldBe a[T]
    case other                                             => fail(s"expected the ExecutionError of $name, got $other")
  }

  /** A future failed with the tool's `OutOfMemoryError`, which a `Promise` boxes in an `ExecutionException`. */
  private def jvmError(value: Option[scala.util.Try[?]]): Unit = value match {
    case Some(Failure(boxed: java.util.concurrent.ExecutionException)) =>
      boxed.getCause shouldBe an[OutOfMemoryError]
      boxed.getCause.getMessage shouldBe "simulated"
    case other => fail(s"expected the future to fail with the tool's OutOfMemoryError, got $other")
  }

  /** `body`, which must end within [[Bound]]: run on its own thread, so that a hang fails the test. */
  private def within[A](label: String)(body: => A): A = {
    val started = System.nanoTime()
    val result  = Await.result(Future(body)(ExecutionContext.global), Bound)
    withClue(s"$label took too long: ")((System.nanoTime() - started).nanos should be < (Bound / 2))
    result
  }

  "ToolRegistry.execute" should "return a tool's StackOverflowError and LinkageError as its failure" in {
    failedWith[StackOverflowError]("recurse", registry.execute(request("recurse")))
    failedWith[NoClassDefFoundError]("missing", registry.execute(request("missing")))
    registry.execute(request("ok")) shouldBe Right(ujson.Str("fine"))
  }

  it should "still throw an error of the JVM itself" in {
    intercept[OutOfMemoryError](registry.execute(request("oom"))).getMessage shouldBe "simulated"
  }

  "ToolExecutor.execute" should "return a StackOverflowError or LinkageError as the call's failure, timed or not" in {
    for ((label, config) <- configs) withClue(s"$label: ") {
      failedWith[StackOverflowError](
        "recurse",
        within(label)(ToolExecutor.execute(registry, request("recurse"), config))
      )
      failedWith[NoClassDefFoundError](
        "missing",
        within(label)(ToolExecutor.execute(registry, request("missing"), config))
      )
      // a registry that throws itself, not through ToolRegistry.run
      failedWith[StackOverflowError]("any", within(label)(ToolExecutor.execute(throwing, request("any"), config)))
    }
  }

  it should "throw an error of the JVM on the caller's thread at once, never as a timeout" in {
    for ((label, config) <- configs) withClue(s"$label: ") {
      // allCatch, not Try, which would let the OutOfMemoryError through
      val thrown = within(label)(
        scala.util.control.Exception.allCatch.withTry(ToolExecutor.execute(registry, request("oom"), config))
      )
      thrown match {
        case Failure(error: OutOfMemoryError) => error.getMessage shouldBe "simulated"
        case other                            => fail(s"expected the tool's OutOfMemoryError, got $other")
      }
    }
  }

  it should "not retry a tool that overflowed its stack" in {
    val calls = new java.util.concurrent.atomic.AtomicInteger
    val counting = ToolRegistry
      .of(Seq(tool("recurse") { () =>
        calls.incrementAndGet(); deep(Int.MaxValue)
      }))
      .toOption
      .get
    val policy = ToolRetryPolicy(maxAttempts = 3, baseDelay = 1.milli).toOption.get
    failedWith[StackOverflowError](
      "recurse",
      ToolExecutor.execute(counting, request("recurse"), ToolExecutionConfig.default.withRetryPolicy(policy))
    )
    calls.get shouldBe 1
  }

  "ToolExecutor.executeAsync" should "complete with a StackOverflowError or LinkageError as the call's failure" in {
    for ((label, config) <- configs) withClue(s"$label: ") {
      failedWith[StackOverflowError](
        "recurse",
        Await.result(ToolExecutor.executeAsync(registry, request("recurse"), config), Bound)
      )
      failedWith[NoClassDefFoundError](
        "missing",
        Await.result(ToolExecutor.executeAsync(registry, request("missing"), config), Bound)
      )
    }
  }

  it should "fail, never hang, on an error of the JVM" in {
    for ((label, config) <- configs) withClue(s"$label: ") {
      val attempt = ToolExecutor.executeAsync(registry, request("oom"), config)
      Await.ready(attempt, Bound)
      jvmError(attempt.value)
    }
  }

  "ToolExecutor.executeAll" should "return every call's result when one overflows and one has a missing class" in {
    val strategies = Seq(
      ToolExecutionStrategy.Sequential,
      ToolExecutionStrategy.Parallel,
      ToolExecutionStrategy.parallelWithLimit(2).toOption.get
    )
    for {
      strategy        <- strategies
      (label, config) <- configs
    } withClue(s"$strategy, $label: ") {
      val all     = ToolExecutor.executeAll(registry, Seq("recurse", "ok", "missing").map(request), strategy, config)
      val results = Await.result(all, Bound)
      failedWith[StackOverflowError]("recurse", results(0))
      results(1) shouldBe Right(ujson.Str("fine"))
      failedWith[NoClassDefFoundError]("missing", results(2))
    }
  }

  it should "fail, never hang, when a call meets an error of the JVM" in {
    for (strategy <- Seq(ToolExecutionStrategy.Sequential, ToolExecutionStrategy.Parallel))
      withClue(s"$strategy: ") {
        val all = ToolExecutor.executeAll(registry, Seq("ok", "oom").map(request), strategy)
        jvmError(Await.ready(all, Bound).value)
      }
  }

  "ToolThrowables.failedTool" should "count a tool's own failures, and leave cancellations and the JVM's errors out" in {
    ToolThrowables.failedTool(new StackOverflowError) shouldBe true
    ToolThrowables.failedTool(new NoSuchMethodError("m")) shouldBe true
    ToolThrowables.failedTool(new IllegalStateException("s")) shouldBe true
    ToolThrowables.failedTool(new InterruptedException) shouldBe false
    ToolThrowables.failedTool(new OutOfMemoryError) shouldBe false
    ToolThrowables.failedTool(new InternalError) shouldBe false
    ToolThrowables.attempt(throw new StackOverflowError) shouldBe a[Failure[?]]
    ToolThrowables.attempt(1) shouldBe Success(1)
  }

  override def afterAll(): Unit = {
    pool.shutdownNow(): Unit
    pool.awaitTermination(5, TimeUnit.SECONDS): Unit
    super.afterAll()
  }
}

object ToolThrowablesSpec {

  /** Recurses `n` levels: with `Int.MaxValue`, past any stack. */
  def deep(n: Int): Int = if (n == 0) 0 else 1 + deep(n - 1)

  def tool(name: String)(run: () => Any): ToolFunction[String] =
    ToolBuilder[String](name, s"The $name tool", Schema.`object`[Map[String, Any]]("No parameters"))
      .withHandler(_ => Right(run().toString))
      .build()
      .toOption
      .get

  /** A tool per throwable, and one that works. */
  val registry: ToolRegistry = ToolRegistry
    .of(
      Seq(
        tool("recurse")(() => deep(Int.MaxValue)),
        tool("missing")(() => throw new NoClassDefFoundError("com/example/Missing")),
        tool("oom")(() => throw new OutOfMemoryError("simulated")),
        tool("ok")(() => "fine")
      )
    )
    .toOption
    .get

  /** A registry that overflows its stack itself, as a hand-written one may. */
  val throwing: ToolRegistry = new ToolRegistry {
    def tools: Seq[ToolFunction[_]]                                           = Seq.empty
    def execute(request: ToolCallRequest): Either[ToolCallError, ujson.Value] = Right(ujson.Num(deep(Int.MaxValue)))
  }
}
