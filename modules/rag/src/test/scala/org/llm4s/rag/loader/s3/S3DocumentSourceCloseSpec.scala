package org.llm4s.rag.loader.s3

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import software.amazon.awssdk.auth.credentials.{ AwsBasicCredentials, StaticCredentialsProvider }

/**
 * An `S3DocumentSource` releases its client (#3027): `close()` closes it, the copies `withPrefix`, `withExtensions`
 * and `withMetadata` make share it, and a closed source fails its calls as a `Left` rather than build another.
 * No request is sent: the client is never needed.
 */
class S3DocumentSourceCloseSpec extends AnyFlatSpec with Matchers {

  private def source(): S3DocumentSource =
    S3DocumentSource(
      "bucket",
      endpointOverride = Some("http://127.0.0.1:1"),
      credentials = Some(StaticCredentialsProvider.create(AwsBasicCredentials.create("k", "s")))
    )

  private def closedListing(s: S3DocumentSource): Boolean =
    s.listDocuments().toList match {
      case List(Left(error)) => error.message.contains("closed")
      case _                 => false
    }

  "A closed S3DocumentSource" should "list nothing, failing with a Left" in {
    val s = source()
    s.close()
    closedListing(s) shouldBe true
    s.readDocument(org.llm4s.rag.loader.DocumentRef("s3://bucket/a.txt", "a.txt")).isLeft shouldBe true
  }

  it should "close the client its withPrefix, withExtensions and withMetadata copies share" in {
    val s       = source()
    val copies  = Seq(s.withPrefix("docs/"), s.withExtensions(Set("md")), s.withMetadata(Map("k" -> "v")))
    val chained = s.withPrefix("a/").withPrefix("b/")
    copies.head.close()
    closedListing(s) shouldBe true
    (copies ++ Seq(chained)).map(closedListing) shouldBe Seq(true, true, true, true)
  }

  "S3Loader" should "return a loader whose close closes its source" in {
    val loader = org.llm4s.rag.loader.SourceBackedLoader(source())
    loader.close()
    closedListing(loader.source.asInstanceOf[S3DocumentSource]) shouldBe true
  }
}
