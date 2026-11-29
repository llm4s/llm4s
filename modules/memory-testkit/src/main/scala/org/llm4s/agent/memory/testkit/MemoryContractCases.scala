package org.llm4s.agent.memory.testkit

import org.llm4s.annotation.Experimental
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable
import scala.util.{ Failure, Success, Try }

/**
 * How [[MemoryStoreContract]] and [[TransactionalMemoryStoreContract]] register their cases, and the two ways a store's
 * spec says that a case does not hold for it yet:
 *
 *  - [[knownFailures]]: a case the store fails today because of a known defect, named with the issue that tracks it.
 *    The case still runs, as ScalaTest's `pendingUntilFixed`: it is reported pending while it fails and fails once it
 *    passes, so the change that fixes the defect also removes the entry.
 *  - [[unsupported]]: a case the store cannot run at all, with the reason. It is cancelled.
 *
 * A name in either map that matches no case fails the suite, so a renamed case cannot silently stop being excused.
 * The name of a case is the text after `should`, as the suite's output shows it.
 */
@Experimental
trait MemoryContractCases extends AnyFlatSpecLike with Matchers with EitherValues with OptionValues {

  /** Cases this store is known to fail, by case name, each with the issue that tracks it. */
  protected def knownFailures: Map[String, String] = Map.empty

  /** Cases this store cannot run, by case name, each with the reason. */
  protected def unsupported: Map[String, String] = Map.empty

  private val caseNames = mutable.LinkedHashSet.empty[String]

  /** Registers one contract case under the current `behavior.of` subject. */
  protected def contractCase(name: String)(body: => Any): Unit = {
    require(caseNames.add(name), s"duplicate contract case: $name")
    it should name in {
      unsupported.get(name).foreach(reason => cancel(s"unsupported by this store: $reason"))
      knownFailures.get(name) match {
        case Some(issue) =>
          info(s"known failure: $issue")
          pendingUntilFixed { body; () }
        case None => body
      }
    }
  }

  /** Registered after the cases, by the contract: every excused name is a case. */
  protected def registerConsistencyCheck(contractName: String): Unit =
    it should s"name only cases of $contractName as known failures or unsupported" in {
      (knownFailures.keySet ++ unsupported.keySet).diff(caseNames.toSet) shouldBe empty
    }

  /** The value of `result`, failing the case with the error, or with the exception if the call threw. */
  protected def ok[A](result: => Result[A]): A =
    Try(result) match {
      case Success(Right(a)) => a
      case Success(Left(e))  => fail(s"expected Right, got Left: ${e.formatted}")
      case Failure(t)        => fail(s"the call threw instead of returning a Result: $t")
    }
}

/** Helpers for the specs that run the contracts. */
@Experimental
object MemoryContractCases {

  /** `body`, then `release`, even if `body` throws; `body`'s throw, if any, is rethrown. */
  def after[A](release: => Unit)(body: => A): A = {
    val result = Try(body)
    release
    result.get
  }
}
