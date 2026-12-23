// scalafix:off DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordFinally
package org.llm4s.rag.embed

import org.llm4s.error.EmbeddingError
import org.llm4s.extract.TikaDocumentExtractor
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, LocalEmbeddingModels }
import org.llm4s.llmconnect.model._
import org.llm4s.llmconnect.provider.MultimodalEmbeddingProvider
import org.llm4s.llmconnect.utils.{ ChunkingUtils, ModelSelector }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.io.{ BufferedInputStream, ByteArrayOutputStream, File }
import java.nio.file.{ Files, Path }
import scala.util.Try

/**
 * Controls how extracted text is split before embedding.
 *
 * @param enabled When `false`, the full extracted text is embedded as a single unit.
 * @param size    Target chunk size in characters.
 * @param overlap Number of characters shared between adjacent chunks, to preserve
 *                context at chunk boundaries.
 */
final case class TextChunkingConfig(enabled: Boolean, size: Int, overlap: Int)

object TextChunkingConfig {

  /** Embed the whole extracted text as a single unit. */
  val disabled: TextChunkingConfig = TextChunkingConfig(enabled = false, size = 0, overlap = 0)
}

/**
 * Everything [[FileEmbedder]] needs beyond the file itself and the client that embeds it.
 *
 * Grouping these means a caller configures the embedder once rather than repeating five
 * arguments - including a stubs toggle that is a deployment decision, not a call-site one -
 * at every call.
 *
 * @param textModel         Model configuration (name + dimensions) used for text-like files.
 * @param localModels       Model configurations for the image, audio and video modalities.
 * @param chunking          Text chunking settings; if enabled, extracted text is split before embedding.
 * @param experimentalStubs When `false`, image/audio/video files are read and forwarded to the
 *                          `MultimodalEmbeddingProvider` given to `encodeFromPath`. When `true`,
 *                          deterministic stub vectors are returned instead.
 * @param maxMediaFileSize  Maximum allowed media file size in bytes. Files exceeding this limit
 *                          are rejected with an error. Defaults to 50 MB.
 */
final case class FileEmbeddingConfig(
  textModel: EmbeddingModelConfig,
  localModels: LocalEmbeddingModels,
  chunking: TextChunkingConfig = TextChunkingConfig.disabled,
  experimentalStubs: Boolean = false,
  maxMediaFileSize: Long = FileEmbedder.DEFAULT_MAX_MEDIA_FILE_SIZE
)

/**
 * FileEmbedder handles extracting content from various file types and passing
 * it to the appropriate embedding models.
 *
 * Encodes files of arbitrary MIME types into embedding vector sequences.
 *
 * MIME type is detected automatically via Apache Tika. Dispatch then
 * depends on the media type:
 *
 *  - **Text-like files** (plain text, HTML, PDF, source code, …): text is
 *    extracted by [[org.llm4s.extract.TikaDocumentExtractor]], optionally chunked,
 *    then embedded via the supplied `EmbeddingClient`. Real embeddings are always
 *    produced.
 *
 *  - **Image / Audio / Video**: behaviour depends on `config.experimentalStubs`.
 *    When `false`, the file bytes are read (bounded by `config.maxMediaFileSize`)
 *    and forwarded to the `MultimodalEmbeddingProvider` passed to
 *    `encodeFromPath`; without one the call fails. When `true`, a deterministic L2-normalised stub vector is
 *    returned instead; the vector is seeded from the file name, size, and
 *    last-modified time, so the same file always produces the same stub
 *    vector.
 *
 * == Stub dimensions ==
 *
 * Stub vectors are capped at `MAX_STUB_DIMENSION` (8 192) regardless of
 * the configured model dimension, to prevent OOM errors during testing.
 *
 * == Modality disambiguation ==
 *
 * Each modality (image, audio, video) uses a different XOR seed constant
 * when generating stub vectors, so stubs for the same file differ across
 * modalities.
 */
object FileEmbedder {
  private val logger = LoggerFactory.getLogger(getClass)

  private val MAX_STUB_DIMENSION = 8192

  val DEFAULT_MAX_MEDIA_FILE_SIZE: Long = 50L * 1024 * 1024

  private val READ_BUFFER_SIZE = 8192

  private val AudioSeedXor = 0x9e3779b97f4a7c15L
  private val VideoSeedXor = 0xc2b2ae3d27d4eb4fL

  /**
   * Encodes the file at `path` into one or more embedding vectors.
   *
   * @param path   Path to the file to encode; must exist and be a regular file.
   * @param client Embedding client used for text files.
   * @param config Model, chunking and media settings; see [[FileEmbeddingConfig]].
   * @param multimodal Embeds image, audio and video files when `config.experimentalStubs` is `false`. No
   *               provider llm4s ships is one: implement
   *               [[org.llm4s.llmconnect.provider.MultimodalEmbeddingProvider]] over a multimodal endpoint.
   * @return `Right(vectors)` — one vector per text chunk, or one vector per non-text file. Each vector's id
   *         starts with the file's absolute, normalised path (`/data/docs/a.txt#chunk_0`).
   *         `Left(EmbeddingError)` when the file does not exist, the MIME type is unsupported,
   *         the media file exceeds `config.maxMediaFileSize`, or a media file is given with neither a
   *         `multimodal` provider nor `config.experimentalStubs`; `Left(ValidationError)` when text chunking is
   *         enabled with a non-positive `size` or an `overlap` that is not smaller than `size`.
   */
  def encodeFromPath(
    path: Path,
    client: EmbeddingClient,
    config: FileEmbeddingConfig,
    multimodal: Option[MultimodalEmbeddingProvider] = None
  ): Result[Seq[EmbeddingVector]] = {
    val f = path.toFile
    if (!f.exists() || !f.isFile) return Left(EmbeddingError(None, s"File not found: $path", ProviderId("extractor")))

    val mime = TikaDocumentExtractor.detectMimeType(f)
    logger.debug(s"[FileEmbedder] MIME detected: $mime")

    if (TikaDocumentExtractor.canExtract(mime)) encodeTextFile(f, mime, client, config)
    else if (mime.startsWith("image/")) encodeMediaFile(f, mime, Modality.Image, multimodal, config, seedXor = 0L)
    else if (mime.startsWith("audio/")) encodeMediaFile(f, mime, Modality.Audio, multimodal, config, AudioSeedXor)
    else if (mime.startsWith("video/")) encodeMediaFile(f, mime, Modality.Video, multimodal, config, VideoSeedXor)
    else Left(EmbeddingError(None, s"Unsupported MIME for encoding: $mime", ProviderId("encoder")))
  }

  private def encodeTextFile(
    file: File,
    mime: String,
    client: EmbeddingClient,
    config: FileEmbeddingConfig
  ): Result[Seq[EmbeddingVector]] =
    // the exact file: a name ending in whitespace is not trimmed (#3027)
    TikaDocumentExtractor.extractFromFile(file) match {
      case Left(e) => Left(EmbeddingError(None, e.message, ProviderId("extractor")))
      case Right(document) =>
        val chunking = config.chunking
        val chunked: Result[Seq[String]] =
          if (chunking.enabled) {
            logger.debug(s"[FileEmbedder] Chunking text: size=${chunking.size} overlap=${chunking.overlap}")
            // `size` and `overlap` come from the caller's configuration: an unusable pair is a Left, not a throw.
            ChunkingUtils.chunkTextValidated(document.text, chunking.size, chunking.overlap)
          } else Right(Seq(document.text))

        chunked.flatMap(inputs => embedChunks(file, mime, client, config, inputs))
    }

  private def embedChunks(
    file: File,
    mime: String,
    client: EmbeddingClient,
    config: FileEmbeddingConfig,
    inputs: Seq[String]
  ): Result[Seq[EmbeddingVector]] = {
    val textModel = config.textModel
    // in requests within the default bounds, as the pipeline sends them (#3001)
    EmbeddingBatching.default
      .embedAll(inputs) { batch =>
        client
          .embed(EmbeddingRequest(input = batch, model = textModel))
          .map(resp => resp.embeddings.map(_ -> resp.metadata.getOrElse("provider", "unknown")))
      }((error, _, _) => error)
      .map { embeddings =>
        embeddings.zipWithIndex.map { case ((vec, provider), i) =>
          EmbeddingVector(
            id = s"${idOf(file)}#chunk_$i",
            modality = Modality.Text,
            model = textModel.name.asString,
            values = l2(vec),
            meta = Map(
              "provider" -> provider,
              "mime"     -> mime,
              "count"    -> inputs.size.toString
            )
          )
        }
      }
  }

  private def encodeMediaFile(
    file: File,
    mime: String,
    modality: Modality,
    multimodal: Option[MultimodalEmbeddingProvider],
    config: FileEmbeddingConfig,
    seedXor: Long
  ): Result[Seq[EmbeddingVector]] = {
    val modelResult = ModelSelector.selectModel(modality, config.localModels)

    if (config.experimentalStubs) {
      modelResult.map { model =>
        val dim     = model.dimensions
        val safeDim = math.min(dim, MAX_STUB_DIMENSION)
        val seed    = stableSeed(file) ^ seedXor
        val raw     = fillDeterministic(safeDim, seed)
        Seq(
          EmbeddingVector(
            id = idOf(file),
            modality = modality,
            model = model.name.asString,
            values = l2(raw),
            meta = Map("mime" -> mime, "experimental" -> "true", "provider" -> "local-experimental")
          )
        )
      }
    } else {
      val maxMediaFileSize = config.maxMediaFileSize
      val sizeMB           = maxMediaFileSize / (1024 * 1024)
      if (file.length() > maxMediaFileSize) {
        Left(
          EmbeddingError(
            None,
            s"Media file exceeds maximum size of ${sizeMB}MB: ${file.getName}",
            ProviderId("encoder")
          )
        )
      } else {
        for {
          provider <- multimodal.toRight(
            EmbeddingError(
              None,
              s"No multimodal embedding provider for the ${modality.toString.toLowerCase(java.util.Locale.ROOT)} file ${file.getName}: " +
                "pass one to encodeFromPath, or set experimentalStubs",
              ProviderId("encoder")
            )
          )
          model <- modelResult
          bytes <- readBounded(file, maxMediaFileSize)
          vectors <- {
            val req = MultimediaEmbeddingRequest(
              inputs = Seq(RawMediaInput(bytes, mime)),
              model = model,
              modality = modality,
              meta = Map("mime" -> mime, "file" -> file.getName)
            )
            provider.embedMultimodal(req).map { resp =>
              val prefix = modality.toString.toLowerCase(java.util.Locale.ROOT)
              resp.embeddings.zipWithIndex.map { case (vec, i) =>
                EmbeddingVector(
                  id = s"${idOf(file)}#${prefix}_$i",
                  modality = modality,
                  model = model.name.asString,
                  values = l2(vec),
                  meta = resp.metadata ++ Map("mime" -> mime)
                )
              }
            }
          }
        } yield vectors
      }
    }
  }

  private def readBounded(file: File, limit: Long): Result[Array[Byte]] =
    Try {
      val is  = new BufferedInputStream(Files.newInputStream(file.toPath))
      val out = new ByteArrayOutputStream(math.min(file.length(), limit).toInt)
      try {
        val buf       = new Array[Byte](READ_BUFFER_SIZE)
        var totalRead = 0L
        var n         = is.read(buf)
        while (n != -1) {
          totalRead += n
          if (totalRead > limit)
            throw new IllegalArgumentException(s"File exceeds ${limit / (1024 * 1024)}MB limit during read")
          out.write(buf, 0, n)
          n = is.read(buf)
        }
        out.toByteArray
      } finally is.close()
    }.toEither.left.map(e => EmbeddingError(None, s"Failed to read media file: ${e.getMessage}", ProviderId("encoder")))

  /**
   * The id of a file's vectors: its absolute path as `FileLoader` gives a document's id (a `..` resolved on disk), so two files of
   * the same name in different directories never collide (#3027). Vector ids are this followed by `#chunk_<i>` for
   * text, `#<modality>_<i>` for media, and nothing for a stub.
   */
  private def idOf(file: File): String = org.llm4s.rag.loader.FileLoader.idOf(file.toPath)

  private def l2(v: Seq[Double]): Seq[Double] = {
    val n = math.sqrt(v.foldLeft(0.0)((s, x) => s + x * x))
    if (n <= 1e-6) v else v.map(_ / n)
  }

  /** Stable file-based seed for deterministic stub vectors. */
  private def stableSeed(file: File): Long = {
    val s1 = file.getName.hashCode.toLong
    val s2 = file.length()
    val s3 = file.lastModified()
    var x  = s1 ^ (s2 << 1) ^ (s3 << 3)
    x ^= (x >>> 33); x *= 0xff51afd7ed558ccdL
    x ^= (x >>> 33); x *= 0xc4ceb9fe1a85ec53L
    x ^ (x >>> 33)
  }

  /** Pseudo-random, but deterministic for a given seed; values in [-0.5, 0.5]. */
  private def fillDeterministic(dim: Int, seed: Long): Seq[Double] = {
    var z   = seed
    val out = Array.ofDim[Double](dim)
    var i   = 0
    while (i < dim) {
      z ^= (z << 13); z ^= (z >>> 7); z ^= (z << 17) // xorshift
      out(i) = ((z & 0xffffff).toInt % 1001) / 1000.0 - 0.5
      i += 1
    }
    out.toVector
  }
}
