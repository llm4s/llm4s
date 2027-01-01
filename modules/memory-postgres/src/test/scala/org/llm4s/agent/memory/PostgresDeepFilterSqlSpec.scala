package org.llm4s.agent.memory

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** A chain of 10,000 filters, as `MemoryFilter.any` builds, narrows to SQL without overflowing the stack (#4685). */
class PostgresDeepFilterSqlSpec extends AnyFlatSpec with Matchers {

  "PostgresMemoryStore.narrowing" should "translate a chain of 10,000 entities on a 1 MB stack" in {
    val chain = MemoryFilter.any((0 until 10000).map(i => MemoryFilter.ByEntity(EntityId(s"e$i")))*)
    @volatile var out: Either[Throwable, FilterSupport.Narrowing] = Left(new IllegalStateException("did not run"))
    val worker = new Thread(
      null,
      () =>
        out =
          try Right(PostgresMemoryStore.narrowing(chain))
          catch { case e: Throwable => Left(e) },
      "deep-memory-filter",
      1L << 20
    )
    worker.start()
    worker.join()
    val narrowing = out.fold(e => fail(s"threw $e"), identity)
    narrowing.params.size should be >= 10000
    narrowing.needsMatches shouldBe false
  }
}
