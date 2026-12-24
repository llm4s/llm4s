package org.llm4s.rag.loader.s3

import org.llm4s.rag.loader.*
import org.llm4s.rag.loader.testkit.{ ConnectorFixture, SourceConnectorContract }
import org.scalatest.funsuite.AnyFunSuite
import software.amazon.awssdk.awscore.exception.AwsErrorDetails
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.http.AbortableInputStream
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.*

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8

/** A bucket listed in key order, two keys to a page. */
private class FakeBucket extends S3Client {
  var objects: Map[String, String]           = Map.empty
  var readFails: Option[S3Exception.Builder] = None
  var contentLength: Option[Long]            = None
  var truncatedWithoutKeys: Boolean          = false
  override def serviceName(): String         = "s3"
  override def close(): Unit                 = ()

  private def etag(content: String) = s"\"${content.hashCode}\""

  override def listObjectsV2(request: ListObjectsV2Request): ListObjectsV2Response = {
    val after = Option(request.startAfter()).getOrElse("")
    val (page, rest) = objects.toVector.sorted
      .filter { case (key, _) => key.startsWith(request.prefix()) && key > after }
      .splitAt(if (truncatedWithoutKeys) 0 else 2)
    ListObjectsV2Response
      .builder()
      .contents(page.map { case (key, content) =>
        S3Object.builder().key(key).eTag(etag(content)).size(content.length.toLong).build()
      }*)
      .isTruncated(rest.nonEmpty)
      .build()
  }

  override def getObject(request: GetObjectRequest): ResponseInputStream[GetObjectResponse] = {
    readFails.foreach(failure => throw failure.build())
    val content = objects.getOrElse(request.key(), throw NoSuchKeyException.builder().message("no such key").build())
    new ResponseInputStream(
      GetObjectResponse
        .builder()
        .eTag(etag(content))
        .contentLength(contentLength.getOrElse(content.length.toLong))
        .build(),
      AbortableInputStream.create(new ByteArrayInputStream(content.getBytes(UTF_8)))
    )
  }
}

class S3ConnectorContractSpec extends AnyFunSuite with SourceConnectorContract {
  protected def newFixture(): ConnectorFixture = new ConnectorFixture {
    private val bucket = new FakeBucket
    // keys the source does not want, one of them last, so some pages hold fewer documents than keys
    bucket.objects = Map("docs/a.png" -> "image", "docs/doc-3/" -> "", "docs/z.png" -> "image", "other.txt" -> "x")

    def connect(): SourceConnector = S3DocumentSource("b", prefix = "docs/").usingClient(bucket)
    def put(name: String, content: String): String = {
      bucket.objects += s"docs/$name" -> content
      s"s3://b/docs/$name"
    }
    def delete(name: String): Unit = bucket.objects -= s"docs/$name"
  }
}

class S3ConnectorSpec extends AnyFunSuite with org.scalatest.matchers.should.Matchers {

  private val bucket = new FakeBucket
  bucket.objects = Map("a.txt" -> "a", "b.txt" -> "b", "c.txt" -> "c")
  private val source = S3DocumentSource("b")

  private def firstCursor: SyncCursor = source.usingClient(bucket).changes(None) match {
    case Right(ChangesResult.Page(page)) => page.cursor
    case other                           => fail(s"unexpected: $other")
  }

  private def failing(code: String, status: Int): Either[Any, ReadResult] = {
    bucket.readFails = Some(
      S3Exception
        .builder()
        .statusCode(status)
        .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).build())
        .asInstanceOf[S3Exception.Builder]
    )
    try source.usingClient(bucket).read("s3://b/a.txt")
    finally bucket.readFails = None
  }

  test("a cursor of another bucket, prefix or set of extensions is expired: its key would leave objects out") {
    Seq(source.withPrefix("x/"), source.withExtensions(Set("txt")), S3DocumentSource("other")).foreach { other =>
      other.usingClient(bucket).changes(Some(firstCursor)) shouldBe Right(ChangesResult.CursorExpired)
    }
    source
      .withExtensions(source.extensions.map(e => s".${e.toUpperCase}"))
      .usingClient(bucket)
      .changes(Some(firstCursor))
      .map(_.isInstanceOf[ChangesResult.Page]) shouldBe Right(true)
  }

  test("a listing that fails, or is truncated with nothing to go on from, is an error and never the last page") {
    bucket.truncatedWithoutKeys = true
    try source.usingClient(bucket).changes(None).isLeft shouldBe true
    finally bucket.truncatedWithoutKeys = false
  }

  test("only AccessDenied is NoAccess: a bad credential is a 403 too, and says nothing about the document") {
    failing("AccessDenied", 403) shouldBe Right(ReadResult.NoAccess)
    failing("InvalidAccessKeyId", 403).isLeft shouldBe true
    failing("NoSuchBucket", 404).isLeft shouldBe true
    failing("SlowDown", 503).isLeft shouldBe true
  }

  test("an id of another source, or an object over the size limit, is an error, not Gone") {
    source.usingClient(bucket).read("s3://other/a.txt").isLeft shouldBe true
    source.withPrefix("docs/").usingClient(bucket).read("s3://b/a.txt").isLeft shouldBe true
    bucket.contentLength = Some(S3DocumentSource.MaxObjectBytes + 1)
    try source.usingClient(bucket).read("s3://b/a.txt").left.toOption.get.message should include("over the")
    finally bucket.contentLength = None
  }
}
