package org.llm4s.vectorstore.elasticsearch

import org.llm4s.vectorstore.MetadataFilter
import org.llm4s.vectorstore.MetadataFilter.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** A long chain of `Or` is rendered and written without overflowing a 1 MB stack (#4682). */
class DeepFilterQuerySpec extends AnyFlatSpec with Matchers {

  private val chain: MetadataFilter = (0 until 10000).map(i => Equals("docId", s"d$i"): MetadataFilter).reduce(Or(_, _))

  private def onSmallStack(body: => Any): Option[Throwable] = {
    @volatile var error: Option[Throwable] = Some(new IllegalStateException("did not run"))
    val worker = new Thread(
      null,
      () =>
        error =
          try { body; None }
          catch { case e: Throwable => Some(e) },
      "deep-filter",
      1L << 20
    )
    worker.start()
    worker.join()
    error
  }

  "The Elasticsearch queries, which OpenSearch's reuse," should "render a long chain of Or, every condition in it" in {
    onSmallStack {
      val written = ujson.write(ElasticsearchQueries.query(Some(chain)))
      // one term per condition, the last one included
      "\"term\"".r.findAllIn(written).size shouldBe 10000
      "d9999".r.findAllIn(written).size shouldBe 1
      ujson.write(ElasticsearchQueries.knnSearch(Array(1f, 0f), 5, 10, Some(chain))) should include("d5000")
    } shouldBe None
  }
}
