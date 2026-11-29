// scalafix:off DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordFinally
package org.llm4s.rag.loader.s3

import org.llm4s.error.{ NetworkError, ProcessingError }
import org.llm4s.rag.loader.{ DocumentRef, DocumentVersion, RawDocument, SyncableSource }
import org.llm4s.types.Result
import org.llm4s.security.Secret
import org.slf4j.LoggerFactory
import software.amazon.awssdk.auth.credentials.{
  AwsBasicCredentials,
  AwsCredentialsProvider,
  DefaultCredentialsProvider,
  StaticCredentialsProvider
}
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.{
  GetObjectRequest,
  GetObjectResponse,
  HeadObjectRequest,
  ListObjectsV2Request,
  S3Object
}

import java.io.InputStream
import java.net.URI
import scala.jdk.CollectionConverters._
import scala.util.{ Failure, Success, Try }

/**
 * Document source for AWS S3.
 *
 * Reads documents from an S3 bucket with support for:
 * - Prefix filtering (e.g., "docs/", "reports/2024/")
 * - File extension filtering
 * - Automatic change detection via ETags
 * - Pagination for large buckets
 *
 * Authentication uses the AWS credential chain by default:
 * 1. Environment variables (AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY)
 * 2. System properties
 * 3. AWS credentials file (~/.aws/credentials)
 * 4. IAM role (for EC2/Lambda)
 *
 * Usage:
 * {{{
 * val source = S3DocumentSource("my-bucket", prefix = "docs/")
 * val loader = SourceBackedLoader(source)
 * rag.sync(loader)
 * }}}
 *
 * @param bucket S3 bucket name
 * @param prefix Key prefix to filter objects (e.g., "docs/", "reports/")
 * @param region AWS region (default: us-east-1)
 * @param extensions File extensions to include (empty = all files)
 * @param credentials Optional credentials provider (default: AWS credential chain)
 * @param metadata Additional metadata to attach to all documents
 * @param endpointOverride Optional endpoint override (for LocalStack, MinIO, etc.)
 */
final case class S3DocumentSource(
  bucket: String,
  prefix: String = "",
  region: String = "us-east-1",
  extensions: Set[String] = S3DocumentSource.defaultExtensions,
  credentials: Option[AwsCredentialsProvider] = None,
  metadata: Map[String, String] = Map.empty,
  endpointOverride: Option[String] = None
) extends SyncableSource {

  private val logger = LoggerFactory.getLogger(getClass)

  private lazy val client: S3Client = buildClient()

  private def buildClient(): S3Client = {
    val builder = S3Client
      .builder()
      .region(Region.of(region))
      .credentialsProvider(credentials.getOrElse(DefaultCredentialsProvider.builder().build()))

    endpointOverride.foreach { endpoint =>
      builder.endpointOverride(URI.create(endpoint))
      builder.forcePathStyle(true) // Required for LocalStack/MinIO
    }

    builder.build()
  }

  override def listDocuments(): Iterator[Result[DocumentRef]] = listDocumentsWith(client)

  override def readDocument(ref: DocumentRef): Result[RawDocument] = readDocumentWith(client, ref)

  override def readDocumentStream(ref: DocumentRef): Result[InputStream] = readDocumentStreamWith(client, ref)

  override def getVersionInfo(ref: DocumentRef): Result[DocumentVersion] = getVersionInfoWith(client, ref)

  /**
   * This source's behaviour against a caller-supplied client, so tests can exercise listing,
   * paging and failure handling against a fake `S3Client` instead of AWS.
   */
  private[s3] def usingClient(s3: S3Client): SyncableSource = {
    val self = this
    new SyncableSource {
      override def listDocuments(): Iterator[Result[DocumentRef]]            = self.listDocumentsWith(s3)
      override def readDocument(ref: DocumentRef): Result[RawDocument]       = self.readDocumentWith(s3, ref)
      override def readDocumentStream(ref: DocumentRef): Result[InputStream] = self.readDocumentStreamWith(s3, ref)
      override def getVersionInfo(ref: DocumentRef): Result[DocumentVersion] = self.getVersionInfoWith(s3, ref)
      override def description: String                                       = self.description
      override def estimatedCount: Option[Int]                               = self.estimatedCount
    }
  }

  private def listDocumentsWith(s3: S3Client): Iterator[Result[DocumentRef]] = {
    logger.info(s"Listing documents from s3://$bucket/$prefix")

    new S3ObjectIterator(s3, bucket, prefix, extensions)
      .map {
        case Right(s3Object) =>
          val key = s3Object.key()
          val ref = toDocumentRef(s3Object)
          logger.debug(s"Found document: $key")
          Right(ref)
        case Left(err) =>
          Left(err)
      }
  }

  private def readDocumentWith(s3: S3Client, ref: DocumentRef): Result[RawDocument] = {
    logger.debug(s"Reading document: ${ref.path}")
    // an object over the limit is refused from its listed size, before it is read into memory (#3012)
    ref.contentLength.filter(_ > S3DocumentSource.MaxObjectBytes) match {
      case Some(size) =>
        Left(
          ProcessingError(
            "s3",
            s"S3 object ${ref.path} is $size bytes, over the ${S3DocumentSource.MaxObjectBytes}-byte limit: not read"
          )
        )
      case None => readWithinLimit(s3, ref)
    }
  }

  private def readWithinLimit(s3: S3Client, ref: DocumentRef): Result[RawDocument] =
    Try {
      val request = GetObjectRequest
        .builder()
        .bucket(bucket)
        .key(ref.path)
        .build()

      val response: ResponseInputStream[GetObjectResponse] = s3.getObject(request)
      try {
        val bytes = response.readAllBytes()
        RawDocument(ref, bytes)
      } finally response.close()
    } match {
      case Success(doc) =>
        logger.debug(s"Read ${doc.length} bytes from ${ref.path}")
        Right(doc)
      case Failure(ex) =>
        logger.error(s"Failed to read ${ref.path}: ${ex.getMessage}", ex)
        Left(NetworkError(s"Failed to read S3 object ${ref.path}: ${ex.getMessage}", Some(ex), "s3"))
    }

  private def readDocumentStreamWith(s3: S3Client, ref: DocumentRef): Result[InputStream] =
    Try {
      val request = GetObjectRequest
        .builder()
        .bucket(bucket)
        .key(ref.path)
        .build()

      s3.getObject(request): InputStream
    } match {
      case Success(stream) => Right(stream)
      case Failure(ex) =>
        logger.error(s"Failed to open stream for ${ref.path}: ${ex.getMessage}", ex)
        Left(NetworkError(s"Failed to open S3 stream for ${ref.path}: ${ex.getMessage}", Some(ex), "s3"))
    }

  private def getVersionInfoWith(s3: S3Client, ref: DocumentRef): Result[DocumentVersion] =
    ref.toVersion match {
      case Some(version) => Right(version)
      case None          =>
        // If no ETag in ref, we need to fetch object metadata
        // Use headObject instead of getObject to avoid downloading the body
        // and to prevent resource leaks from unclosed streams
        Try {
          val request = HeadObjectRequest
            .builder()
            .bucket(bucket)
            .key(ref.path)
            .build()

          val response = s3.headObject(request)
          DocumentVersion(
            contentHash = response.eTag().replace("\"", ""),
            timestamp = Option(response.lastModified()).map(_.toEpochMilli),
            etag = Some(response.eTag().replace("\"", ""))
          )
        } match {
          case Success(version) => Right(version)
          case Failure(ex) =>
            Left(
              ProcessingError("s3-version", s"Failed to get version info for ${ref.path}: ${ex.getMessage}", Some(ex))
            )
        }
    }

  override def description: String = s"S3(s3://$bucket/$prefix)"

  override def estimatedCount: Option[Int] = None // S3 doesn't provide cheap count

  private def toDocumentRef(s3Object: S3Object): DocumentRef = {
    val key  = s3Object.key()
    val etag = Option(s3Object.eTag()).map(_.replace("\"", ""))

    DocumentRef(
      id = s"s3://$bucket/$key",
      path = key,
      metadata = metadata ++ Map(
        "bucket" -> bucket,
        "region" -> region
      ),
      contentLength = Option(s3Object.size()).map(_.toLong),
      lastModified = Option(s3Object.lastModified()).map(_.toEpochMilli),
      etag = etag
    )
  }

  /**
   * Create a copy with different prefix.
   */
  def withPrefix(newPrefix: String): S3DocumentSource = copy(prefix = newPrefix)

  /**
   * Create a copy with different extensions filter.
   */
  def withExtensions(newExtensions: Set[String]): S3DocumentSource = copy(extensions = newExtensions)

  /**
   * Create a copy with additional metadata.
   */
  def withMetadata(additionalMetadata: Map[String, String]): S3DocumentSource =
    copy(metadata = metadata ++ additionalMetadata)

  /**
   * Create a copy with endpoint override (for LocalStack, MinIO).
   */
  def withEndpoint(endpoint: String): S3DocumentSource = copy(endpointOverride = Some(endpoint))
}

object S3DocumentSource {

  /** The largest object read: the same 256 MiB as a local file (`TikaDocumentExtractor.MaxFileBytes`, #3012). */
  val MaxObjectBytes: Long = org.llm4s.extract.TikaDocumentExtractor.MaxFileBytes

  /**
   * Default file extensions to include: the formats `llm4s-rag` reads with no Tika parser module (#3013). For `.doc`,
   * `.pptx`, `.odt` and the like, add the parser module to your build and the extension to `extensions`
   * (`TikaDocumentExtractor`).
   */
  val defaultExtensions: Set[String] = Set(
    "txt",
    "md",
    "markdown",
    "pdf",
    "docx",
    "json",
    "xml",
    "html",
    "htm",
    "csv",
    "rst"
  )

  /**
   * Create an S3DocumentSource with explicit credentials.
   */
  def withCredentials(
    bucket: String,
    accessKeyId: Secret,
    secretAccessKey: Secret,
    region: String = "us-east-1",
    prefix: String = ""
  ): S3DocumentSource =
    S3DocumentSource(
      bucket = bucket,
      prefix = prefix,
      region = region,
      credentials =
        Some(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKeyId.reveal, secretAccessKey.reveal)))
    )

  /**
   * Create an S3DocumentSource for LocalStack testing.
   */
  def forLocalStack(
    bucket: String,
    prefix: String = "",
    port: Int = 4566
  ): S3DocumentSource =
    S3DocumentSource(
      bucket = bucket,
      prefix = prefix,
      region = "us-east-1",
      endpointOverride = Some(s"http://localhost:$port"),
      credentials = Some(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
    )
}

/**
 * Iterator over S3 objects with automatic pagination.
 *
 * Returns Result[S3Object] rather than throwing. A failed ListObjectsV2 call - on the first
 * page or a later one - or a truncated page with no new token ends the iteration with a single `Left`,
 * after any objects already listed; an empty bucket yields nothing at all. The two must stay distinguishable:
 * a sync that took a failed listing for an empty bucket would delete every indexed document.
 */
private class S3ObjectIterator(
  client: S3Client,
  bucket: String,
  prefix: String,
  extensions: Set[String]
) extends Iterator[Result[S3Object]] {

  private val logger = LoggerFactory.getLogger(getClass)

  private var continuationToken: Option[String]  = None
  private var currentBatch: Iterator[S3Object]   = Iterator.empty
  private var hasMore: Boolean                   = true
  private var pendingError: Option[NetworkError] = None
  private var errorReturned: Boolean             = false

  override def hasNext: Boolean = {
    // A page whose every object is filtered out is not the end: the pages after it may have objects
    while (!currentBatch.hasNext && hasMore) fetchNextBatch()
    currentBatch.hasNext || (pendingError.isDefined && !errorReturned)
  }

  override def next(): Result[S3Object] = {
    if (!hasNext) throw new NoSuchElementException("No more S3 objects")

    // The error follows the objects already listed
    pendingError match {
      case Some(err) if !currentBatch.hasNext =>
        errorReturned = true
        Left(err)
      case _ =>
        Right(currentBatch.next())
    }
  }

  private def fetchNextBatch(): Unit = {
    val requestBuilder = ListObjectsV2Request
      .builder()
      .bucket(bucket)
      .prefix(prefix)
      .maxKeys(1000)

    continuationToken.foreach(requestBuilder.continuationToken)

    Try(client.listObjectsV2(requestBuilder.build())) match {
      case Success(response) =>
        val objects = response
          .contents()
          .asScala
          .iterator
          .filter(obj => !obj.key().endsWith("/")) // Skip directory markers
          .filter(obj => matchesExtension(obj.key()))

        currentBatch = objects
        hasMore = response.isTruncated
        val next = Option(response.nextContinuationToken())
        // Neither the end (what is left unlisted would be deleted) nor a page to ask for (it would be this one again)
        if (hasMore && (next.isEmpty || next == continuationToken))
          fail("the listing is truncated but has no next page", None)
        continuationToken = next

      case Failure(ex) =>
        fail(ex.getMessage, Some(ex))
        currentBatch = Iterator.empty
    }
  }

  /**
   * Ends the listing with an error, returned as a Left after the objects already listed. The caller receives it
   * (SourceBackedLoader turns it into a LoadResult.ListingFailure, which fails RAG.sync), so it is logged briefly;
   * an exception travels as the error's cause.
   */
  private def fail(reason: String, cause: Option[Throwable]): Unit = {
    val message = s"Failed to list S3 objects from s3://$bucket/$prefix: $reason"
    logger.warn(message)
    pendingError = Some(NetworkError(message, cause, "s3"))
    hasMore = false
  }

  private def matchesExtension(key: String): Boolean = {
    if (extensions.isEmpty) return true

    val lastDot = key.lastIndexOf('.')
    if (lastDot < 0) return false

    val ext = key.substring(lastDot + 1).toLowerCase
    extensions.contains(ext)
  }
}
