package org.llm4s.vectorstore.elasticsearch

import org.llm4s.error.ConfigurationError
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The boundaries of the checks both search configs share; the common failures are in ElasticsearchConfigSpec. */
class SearchConfigChecksSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val products = Seq("Elasticsearch", "OpenSearch")

  private def refused(result: Result[Unit]): String =
    result.left.value match {
      case e: ConfigurationError => e.message
      case other                 => fail(s"expected a ConfigurationError, got $other")
    }

  "SearchConfigChecks.checkBaseUrl" should "allow credentials over http only to a real loopback address" in {
    products.foreach { product =>
      SearchConfigChecks.checkBaseUrl(product, "http://127.255.255.255:9200", hasCredentials = true) shouldBe Right(())
      SearchConfigChecks.checkBaseUrl(product, "http://LOCALHOST:9200", hasCredentials = true) shouldBe Right(())
      refused(SearchConfigChecks.checkBaseUrl(product, "http://127.0.0.0255:9200", hasCredentials = true)) should
        include("must be https")
      // java.net.URI gives no host for 127.0.0.256, so it is refused before the loopback check.
      refused(SearchConfigChecks.checkBaseUrl(product, "http://127.0.0.256:9200", hasCredentials = true)) should
        include("must be an absolute URL with a host")
      refused(SearchConfigChecks.checkBaseUrl(product, "http://127.example.com:9200", hasCredentials = true)) should
        include("must be https")
    }
  }

  it should "refuse a fragment, not only a query" in {
    products.foreach { product =>
      refused(SearchConfigChecks.checkBaseUrl(product, "https://es.example.com#x", hasCredentials = false)) shouldBe
        s"The $product baseUrl must not have a query or a fragment"
    }
  }

  "SearchConfigChecks.checkIndex" should "count the 255 allowed bytes in UTF-8, not in characters" in {
    products.foreach { product =>
      SearchConfigChecks.checkIndex(product, "a" * 255) shouldBe Right(())
      SearchConfigChecks.checkIndex(product, "é" * 127 + "a") shouldBe Right(())
      refused(SearchConfigChecks.checkIndex(product, "é" * 128)) should include("is longer than 255 bytes")
    }
  }

  it should "refuse a name that starts with -, _ or +, and the name ." in {
    products.foreach { product =>
      Seq("-docs", "_docs", "+docs").foreach { name =>
        refused(SearchConfigChecks.checkIndex(product, name)) shouldBe
          s"The $product index name '$name' must not start with -, _ or +"
      }
      refused(SearchConfigChecks.checkIndex(product, ".")) shouldBe s"The $product index name '.' is reserved"
    }
  }

  it should "accept a . inside a name and a - or _ after its first character" in {
    products.foreach { product =>
      Seq("docs.v2", "my-docs", "my_docs").foreach { name =>
        SearchConfigChecks.checkIndex(product, name) shouldBe Right(())
      }
    }
  }

  "SearchConfigChecks.checkRange" should "accept an unset value and both ends of the range" in {
    SearchConfigChecks.checkRange("k", None, 100) shouldBe Right(())
    SearchConfigChecks.checkRange("k", Some(1), 100) shouldBe Right(())
    SearchConfigChecks.checkRange("k", Some(100), 100) shouldBe Right(())
  }

  it should "refuse a value just outside the range, naming the setting" in {
    refused(SearchConfigChecks.checkRange("k", Some(0), 100)) shouldBe "k must be between 1 and 100, got 0"
    refused(SearchConfigChecks.checkRange("dimensions", Some(4097), 4096)) shouldBe
      "dimensions must be between 1 and 4096, got 4097"
  }
}
