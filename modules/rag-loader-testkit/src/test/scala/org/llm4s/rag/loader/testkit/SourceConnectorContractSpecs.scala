package org.llm4s.rag.loader.testkit

import org.llm4s.rag.loader.DocumentChange
import org.scalatest.{ Args, Reporter }
import org.scalatest.events.{ Event, TestFailed }
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

class InMemorySourceContractSpec extends AnyFunSuite with SourceConnectorContract {
  protected def newFixture(): ConnectorFixture = new InMemorySource()
}

/** Going back when a round starts repeats changes, and does no harm. */
class OverlappingSourceContractSpec extends AnyFunSuite with SourceConnectorContract {
  protected def newFixture(): ConnectorFixture = new InMemorySource(overlap = 3)
}

/** A source that says nothing of deletions, and says so. */
class SilentDeletionsContractSpec extends AnyFunSuite with SourceConnectorContract {
  protected def newFixture(): ConnectorFixture = new HidesDeletions { override def reportsDeletions: Boolean = false }
}

class HidesDeletions extends InMemorySource {
  override protected def change(id: String): Option[DocumentChange] =
    super.change(id).collect { case present: DocumentChange.Present => present }
}

/** The contract fails a connector that loses something, so that passing it means something. */
class SourceConnectorContractSpec extends AnyFunSuite with Matchers {

  private def failures(fixture: () => ConnectorFixture): Set[String] = {
    val failed = scala.collection.mutable.Set.empty[String]
    val suite = new AnyFunSuite with SourceConnectorContract {
      protected def newFixture(): ConnectorFixture = fixture()
    }
    suite.run(
      None,
      Args(new Reporter {
        def apply(event: Event): Unit = event match {
          case e: TestFailed => failed.synchronized(failed += e.testName.stripPrefix("SourceConnectorContract: ")): Unit
          case _             => ()
        }
      })
    )
    failed.toSet
  }

  test("a sound connector fails nothing") {
    failures(() => new InMemorySource()) shouldBe empty
  }

  test("a deletion the connector hides without saying so is caught") {
    failures(() => new HidesDeletions) should contain(
      "stopping after any page misses no change and no deletion of a later round"
    )
  }

  test("a change made during a full round that no later round reports is caught") {
    // skips the entries written while the full round ran
    val fixture = () =>
      new InMemorySource() {
        override protected def startOfFullRound: Int = super.startOfFullRound + 6
      }
    failures(fixture) should contain("a change made while a round runs is reported by that round or the next")
  }

  test("a fixture that does not page is refused") {
    failures(() => new InMemorySource(pageSize = 100)) should contain(
      "a sync with no cursor is a full listing of every document, with its version"
    )
  }
}
