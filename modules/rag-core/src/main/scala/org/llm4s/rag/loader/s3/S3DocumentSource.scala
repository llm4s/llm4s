// scalafix:off DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordFinally
package org.llm4s.rag.loader.s3

import org.llm4s.error.{ NetworkError, ProcessingError }
import org.llm4s.rag.loader.{
  ChangePage,
  ChangesResult,
  DocumentChange,
  DocumentRef,
  DocumentVersion,
  Listing,
  RawDocument,
  ReadResult,
  Readers,
  SourceConnector,
  SyncCursor,
  SyncableSource
}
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
  NoSuchKeyException,
  S3Exception,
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
 * '''The client.''' The source builds its `S3Client` on first use and keeps it; `close()` releases it (#3027).
 * `withPrefix`, `withExtensions` and `withMetadata` share their source's client rather than build another, so closing
 * any of them closes it for all; `withEndpoint` (another endpoint) and the case class's own `copy` build their own.
 * Closing a `SourceBackedLoader` over the source closes it too. A closed source builds no new client: listing or
 * reading through it fails.
 *
 * '''As a connector (#4290).''' `changes` lists the bucket a page at a time, without content, and `read` reads one object by its
 * id. S3 reports no changes, so every round is a full listing: compare versions to find what changed, and what a
 * complete round did not list is gone. The cursor is the last key listed and does not expire, but another bucket, prefix,
 * endpoint or set of extensions ends it. Each document is reported `Readers.Unrestricted`: object ACLs and bucket policies
 * are not read. It needs a listing in key order, which S3 Express directory buckets do not give.
 *
 * @param bucket S3 bucket name
 * @param prefix Key prefix to filter objects (e.g., "docs/", "reports/")
 * @param region AWS region (default: us-east-1)
 * @param extensions File extensions to include, matched ignoring case (empty = all files)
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
) extends SyncableSource
    with SourceConnector {

  private val logger = LoggerFactory.getLogger(getClass)

  // Shared with the copies withPrefix, withExtensions and withMetadata make, which use the same client (#3027)
  @volatile private var clientCell: S3DocumentSource.ClientCell = new S3DocumentSource.ClientCell(() => buildClient())

  private def client: S3Client = clientCell.get()

  /** Closes the S3 client, if one was built: this source's and the copies' that share it. */
  override def close(): Unit = clientCell.close()

  /** `other`, using this source's client rather than one of its own. */
  private def sharingClient(other: S3DocumentSource): S3DocumentSource = {
    other.clientCell = clientCell
    other
  }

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

  override def listDocuments(): Iterator[Result[DocumentRef]] =
    // a client that cannot be built, or a closed source, is a listing failure, not an exception
    withClient(_ => ()).fold(err => Iterator(Left(err)), _ => listDocumentsWith(client))

  override def readDocument(ref: DocumentRef): Result[RawDocument] = withClient(readDocumentWith(_, ref)).flatten

  override def readDocumentStream(ref: DocumentRef): Result[InputStream] =
    withClient(readDocumentStreamWith(_, ref)).flatten

  override def getVersionInfo(ref: DocumentRef): Result[DocumentVersion] =
    withClient(getVersionInfoWith(_, ref)).flatten

  override def changes(cursor: Option[SyncCursor]): Result[ChangesResult] =
    withClient(changesWith(_, cursor)).flatten

  override def read(id: String): Result[ReadResult] = withClient(readByIdWith(_, id)).flatten

  /** `f` over the client, or the reason there is none (the source is closed, or the client could not be built). */
  private def withClient[A](f: S3Client => A): Result[A] =
    Try(client) match {
      case Success(s3) => Right(f(s3))
      case Failure(ex) =>
        Left(NetworkError(s"No S3 client for s3://$bucket/$prefix: ${ex.getMessage}", Some(ex), "s3"))
    }

  /**
   * This source's behaviour against a caller-supplied client, so tests can exercise listing,
   * paging and failure handling against a fake `S3Client` instead of AWS.
   */
  private[s3] def usingClient(s3: S3Client): SyncableSource with SourceConnector = {
    val self = this
    new SyncableSource with SourceConnector {
      override def changes(cursor: Option[SyncCursor]): Result[ChangesResult] = self.changesWith(s3, cursor)
      override def read(id: String): Result[ReadResult]                       = self.readByIdWith(s3, id)
      override def listDocuments(): Iterator[Result[DocumentRef]]             = self.listDocumentsWith(s3)
      override def readDocument(ref: DocumentRef): Result[RawDocument]        = self.readDocumentWith(s3, ref)
      override def readDocumentStream(ref: DocumentRef): Result[InputStream]  = self.readDocumentStreamWith(s3, ref)
      override def getVersionInfo(ref: DocumentRef): Result[DocumentVersion]  = self.getVersionInfoWith(s3, ref)
      override def description: String                                        = self.description
      override def estimatedCount: Option[Int]                                = self.estimatedCount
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

  /** What a cursor belongs to: the same key in another listing would leave objects out, and so have them removed. */
  private lazy val listingId: String =
    org.llm4s.util.Hex.sha256(
      (Seq(bucket, prefix, endpointOverride.getOrElse("")) ++ extensions.map(S3ObjectIterator.normalized).toSeq.sorted)
        .mkString("\n")
    )

  /** `listingId:key`: the round goes on after `key`, or, with no key, a new one starts. */
  private def changesWith(s3: S3Client, cursor: Option[SyncCursor]): Result[ChangesResult] =
    cursor.map(_.value) match {
      case None                                          => pageAfter(s3, "")
      case Some(text) if text.startsWith(s"$listingId:") => pageAfter(s3, text.drop(listingId.length + 1))
      case Some(_)                                       => Right(ChangesResult.CursorExpired)
    }

  private def pageAfter(s3: S3Client, after: String): Result[ChangesResult] = {
    val request = ListObjectsV2Request.builder().bucket(bucket).prefix(prefix).maxKeys(1000)
    if (after.nonEmpty) request.startAfter(after)
    Try {
      val response = s3.listObjectsV2(request.build())
      (response.contents().asScala.toVector, response.isTruncated.booleanValue)
    } match {
      case Failure(ex) =>
        Left(NetworkError(s"Failed to list S3 objects from s3://$bucket/$prefix: ${ex.getMessage}", Some(ex), "s3"))
      case Success((objects, true)) if objects.lastOption.forall(_.key() == after) =>
        Left(
          NetworkError(
            s"Failed to list S3 objects from s3://$bucket/$prefix: truncated, with no key to go on from",
            None,
            "s3"
          )
        )
      case Success((objects, truncated)) =>
        val changes = objects
          .filter(S3ObjectIterator.wanted(_, extensions))
          .map(obj => DocumentChange.Present(toDocumentRef(obj), Readers.Unrestricted))
        val next = if (truncated) objects.last.key() else ""
        Right(ChangesResult.Page(ChangePage(changes, SyncCursor(s"$listingId:$next"), Listing.Full, truncated)))
    }
  }

  private def readByIdWith(s3: S3Client, id: String): Result[ReadResult] = {
    val root = s"s3://$bucket/"
    if (!id.startsWith(root + prefix))
      Left(ProcessingError("s3", s"$id is not a document of $description"))
    else {
      val key = id.drop(root.length)
      Try(s3.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build())) match {
        case Failure(_: NoSuchKeyException) => Right(ReadResult.Gone)
        // the code, not the 403: a wrong or expired key is a 403 too, and says nothing about the document
        case Failure(ex: S3Exception) if Option(ex.awsErrorDetails()).exists(_.errorCode() == "AccessDenied") =>
          Right(ReadResult.NoAccess)
        case Failure(ex) => Left(readFailure(key, ex))
        case Success(response) =>
          val head = response.response()
          val ref = documentRef(
            key,
            Option(head.eTag()),
            Option(head.contentLength()).map(_.toLong),
            Option(head.lastModified()).map(_.toEpochMilli)
          )
          tooLarge(ref) match {
            case Some(error) =>
              response.abort() // closing it would read the rest of the object first
              Left(error)
            case None =>
              Try(
                try response.readAllBytes()
                finally response.close()
              ).toEither.left
                .map(readFailure(key, _))
                .map(bytes => ReadResult.Found(RawDocument(ref, bytes)))
          }
      }
    }
  }

  private def readFailure(key: String, ex: Throwable): NetworkError =
    NetworkError(s"Failed to read S3 object $key: ${ex.getMessage}", Some(ex), "s3")

  private def tooLarge(ref: DocumentRef): Option[ProcessingError] =
    ref.contentLength.filter(_ > S3DocumentSource.MaxObjectBytes).map { size =>
      ProcessingError(
        "s3",
        s"S3 object ${ref.path} is $size bytes, over the ${S3DocumentSource.MaxObjectBytes}-byte limit: not read"
      )
    }

  private def readDocumentWith(s3: S3Client, ref: DocumentRef): Result[RawDocument] = {
    logger.debug(s"Reading document: ${ref.path}")
    // an object over the limit is refused from its listed size, before it is read into memory (#3012)
    tooLarge(ref).toLeft(ref).flatMap(readWithinLimit(s3, _))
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
        Left(readFailure(ref.path, ex))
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

  private def toDocumentRef(s3Object: S3Object): DocumentRef =
    documentRef(
      s3Object.key(),
      Option(s3Object.eTag()),
      Option(s3Object.size()).map(_.toLong),
      Option(s3Object.lastModified()).map(_.toEpochMilli)
    )

  private def documentRef(key: String, etag: Option[String], size: Option[Long], modified: Option[Long]): DocumentRef =
    DocumentRef(
      id = s"s3://$bucket/$key",
      path = key,
      metadata = metadata ++ Map(
        "bucket" -> bucket,
        "region" -> region
      ),
      contentLength = size,
      lastModified = modified,
      etag = etag.map(_.replace("\"", ""))
    )

  /**
   * Create a copy with different prefix.
   */
  def withPrefix(newPrefix: String): S3DocumentSource = sharingClient(copy(prefix = newPrefix))

  /**
   * Create a copy with different extensions filter.
   */
  def withExtensions(newExtensions: Set[String]): S3DocumentSource = sharingClient(copy(extensions = newExtensions))

  /**
   * Create a copy with additional metadata.
   */
  def withMetadata(additionalMetadata: Map[String, String]): S3DocumentSource =
    sharingClient(copy(metadata = metadata ++ additionalMetadata))

  /**
   * Create a copy with endpoint override (for LocalStack, MinIO). It builds a client of its own, for that endpoint.
   */
  def withEndpoint(endpoint: String): S3DocumentSource = copy(endpointOverride = Some(endpoint))
}

object S3DocumentSource {

  /**
   * An S3 client built on first use and closed at most once; after `close()` it builds none, so a closed source
   * fails its calls rather than leak a new client.
   */
  final private class ClientCell(build: () => S3Client) {
    private var client: Option[S3Client] = None
    private var closed                   = false

    def get(): S3Client = synchronized {
      if (closed) throw new IllegalStateException("S3DocumentSource is closed")
      client.getOrElse {
        val built = build()
        client = Some(built)
        built
      }
    }

    def close(): Unit = synchronized {
      closed = true
      client.foreach(_.close())
      client = None
    }
  }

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
          .filter(S3ObjectIterator.wanted(_, extensions))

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
}

private object S3ObjectIterator {

  /** Whether `obj` is a document to list: not a directory marker, and of one of `extensions` (empty = any). */
  def wanted(obj: S3Object, extensions: Set[String]): Boolean =
    !obj.key().endsWith("/") && matchesExtension(obj.key(), extensions)

  // matched ignoring case on both sides: withExtensions(Set("PDF")) matches report.pdf (#3027)
  def normalized(extension: String): String = extension.stripPrefix(".").toLowerCase(java.util.Locale.ROOT)

  private def matchesExtension(key: String, extensions: Set[String]): Boolean = {
    val lastDot = key.lastIndexOf('.')
    extensions.isEmpty ||
    (lastDot >= 0 && extensions.exists(normalized(_) == key.substring(lastDot + 1).toLowerCase(java.util.Locale.ROOT)))
  }
}
