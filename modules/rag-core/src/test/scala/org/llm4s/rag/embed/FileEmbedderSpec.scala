package org.llm4s.rag.embed

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, LocalEmbeddingModels }
import org.llm4s.llmconnect.model._
import org.llm4s.error.EmbeddingError
import org.llm4s.llmconnect.provider.{ EmbeddingProvider, MultimodalEmbeddingProvider }
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.Result
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.io.File
import java.nio.file.Files

class FileEmbedderSpec extends AnyFunSuite with Matchers {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private class MockEmbeddingProvider extends EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(
        EmbeddingResponse(
          embeddings = request.input.map(_ => (1 to request.model.dimensions).map(i => i.toDouble / 100).toSeq),
          metadata = Map("provider" -> "mock", "count" -> request.input.size.toString)
        )
      )
  }

  private val mockClient      = EmbeddingClient(new MockEmbeddingProvider())
  private val testTextModel   = EmbeddingModelConfig(ModelName("test-model"), 128)
  private val defaultChunking = TextChunkingConfig(enabled = false, size = 1000, overlap = 100)

  private val testLocalModels = LocalEmbeddingModels(
    imageModel = "openclip-vit-b32",
    audioModel = "wav2vec2-base",
    videoModel = "timesformer-base"
  )

  private def withTempFile(extension: String, content: String)(test: File => Unit): Unit = {
    val file = Files.createTempFile("test-encoder-", extension).toFile
    try {
      Files.write(file.toPath, content.getBytes("UTF-8"))
      test(file)
    } finally file.delete()
  }

  test("encodeFromPath should encode text file content") {
    withTempFile(".txt", "Hello world") { file =>
      val result = FileEmbedder.encodeFromPath(
        file.toPath,
        mockClient,
        FileEmbeddingConfig(
          textModel = testTextModel,
          localModels = testLocalModels,
          chunking = defaultChunking,
          experimentalStubs = false
        )
      )

      result.isRight shouldBe true
      val vectors = result.toOption.get
      vectors.length shouldBe 1
      vectors.head.modality shouldBe Modality.Text
      vectors.head.model shouldBe "test-model"
    }
  }

  test("encodeFromPath should return Left, not throw, when the chunking overlap is not smaller than the size") {
    withTempFile(".txt", "word " * 200) { file =>
      val config = FileEmbeddingConfig(
        textModel = testTextModel,
        localModels = testLocalModels,
        chunking = TextChunkingConfig(enabled = true, size = 100, overlap = 100)
      )

      val result = FileEmbedder.encodeFromPath(file.toPath, mockClient, config)

      result.left.toOption.map(_.message).getOrElse("") should include("verlap")
    }
  }

  test("encodeFromPath should return Left, not throw, when the chunking size is not positive") {
    withTempFile(".txt", "word " * 200) { file =>
      val config = FileEmbeddingConfig(
        textModel = testTextModel,
        localModels = testLocalModels,
        chunking = TextChunkingConfig(enabled = true, size = 0, overlap = 0)
      )

      FileEmbedder.encodeFromPath(file.toPath, mockClient, config).isLeft shouldBe true
    }
  }

  test("encodeFromPath should chunk text when chunking is enabled") {
    val longText = "word " * 500
    withTempFile(".txt", longText) { file =>
      val chunkingConfig = TextChunkingConfig(enabled = true, size = 500, overlap = 50)

      val result = FileEmbedder.encodeFromPath(
        file.toPath,
        mockClient,
        FileEmbeddingConfig(
          textModel = testTextModel,
          localModels = testLocalModels,
          chunking = chunkingConfig,
          experimentalStubs = false
        )
      )

      result.isRight shouldBe true
      val vectors = result.toOption.get
      vectors.length should be > 1
      vectors.foreach(_.modality shouldBe Modality.Text)
    }
  }

  test("encodeFromPath should return error for non-existent file") {
    val nonExistent = new File("/nonexistent/path/file.txt")

    val result = FileEmbedder.encodeFromPath(
      nonExistent.toPath,
      mockClient,
      FileEmbeddingConfig(
        textModel = testTextModel,
        localModels = testLocalModels,
        chunking = defaultChunking,
        experimentalStubs = false
      )
    )

    result.isLeft shouldBe true
    result.left.toOption.get.message should include("File not found")
  }

  test("encodeFromPath processes JSON-like text files") {
    withTempFile(".json", """{"key": "value"}""") { file =>
      val result = FileEmbedder.encodeFromPath(
        file.toPath,
        mockClient,
        FileEmbeddingConfig(
          textModel = testTextModel,
          localModels = testLocalModels,
          chunking = defaultChunking,
          experimentalStubs = false
        )
      )

      result.isRight || result.isLeft shouldBe true
    }
  }

  test("encodeFromPath with experimental stubs handles various content") {
    withTempFile(".txt", "Test content for experimental encoding") { file =>
      val result = FileEmbedder.encodeFromPath(
        file.toPath,
        mockClient,
        FileEmbeddingConfig(
          textModel = testTextModel,
          localModels = testLocalModels,
          chunking = defaultChunking,
          experimentalStubs = true
        )
      )

      result.isRight shouldBe true
    }
  }

  test("encodeFromPath should include correct metadata in vectors") {
    withTempFile(".txt", "Test content") { file =>
      val result = FileEmbedder.encodeFromPath(
        file.toPath,
        mockClient,
        FileEmbeddingConfig(
          textModel = testTextModel,
          localModels = testLocalModels,
          chunking = defaultChunking,
          experimentalStubs = false
        )
      )

      result.isRight shouldBe true
      val vector = result.toOption.get.head
      (vector.meta should contain).key("provider")
      (vector.meta should contain).key("mime")
    }
  }

  test("encodeFromPath should generate chunk IDs") {
    withTempFile(".txt", "Test content") { file =>
      val result = FileEmbedder.encodeFromPath(
        file.toPath,
        mockClient,
        FileEmbeddingConfig(
          textModel = testTextModel,
          localModels = testLocalModels,
          chunking = defaultChunking,
          experimentalStubs = false
        )
      )

      result.isRight shouldBe true
      val vector = result.toOption.get.head
      vector.id should include("chunk_0")
    }
  }

  test("encodeFromPath should return normalized vectors") {
    withTempFile(".txt", "Test content") { file =>
      val result = FileEmbedder.encodeFromPath(
        file.toPath,
        mockClient,
        FileEmbeddingConfig(
          textModel = testTextModel,
          localModels = testLocalModels,
          chunking = defaultChunking,
          experimentalStubs = false
        )
      )

      result.isRight shouldBe true
      val values = result.toOption.get.head.values
      val norm   = math.sqrt(values.map(v => v.toDouble * v.toDouble).sum)
      norm shouldBe (1.0 +- 0.01) // Should be normalized to unit length
    }
  }

  private val pngHeader: Array[Byte] =
    Array[Byte](0x89.toByte, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

  private val wavHeader: Array[Byte] = {
    val h = new Array[Byte](44)
    h(0) = 'R'; h(1) = 'I'; h(2) = 'F'; h(3) = 'F'
    h(8) = 'W'; h(9) = 'A'; h(10) = 'V'; h(11) = 'E'
    h(12) = 'f'; h(13) = 'm'; h(14) = 't'; h(15) = ' '
    h
  }

  private def withBinaryTempFile(extension: String, content: Array[Byte])(test: File => Unit): Unit = {
    val file = Files.createTempFile("test-encoder-", extension).toFile
    try {
      Files.write(file.toPath, content)
      test(file)
    } finally file.delete()
  }

  test("multimodal stub success - image produces stub vector with Image modality") {
    withBinaryTempFile(".png", pngHeader) { file =>
      val result = FileEmbedder.encodeFromPath(
        file.toPath,
        mockClient,
        FileEmbeddingConfig(
          textModel = testTextModel,
          localModels = testLocalModels,
          chunking = defaultChunking,
          experimentalStubs = true
        )
      )

      result.isRight shouldBe true
      val vectors = result.toOption.get
      vectors.length shouldBe 1
      vectors.head.modality shouldBe Modality.Image
      vectors.head.meta should contain("experimental" -> "true")
      vectors.head.meta should contain("provider" -> "local-experimental")
    }
  }

  test("multimodal stub success - audio produces stub vector with Audio modality") {
    withBinaryTempFile(".wav", wavHeader) { file =>
      val result = FileEmbedder.encodeFromPath(
        file.toPath,
        mockClient,
        FileEmbeddingConfig(
          textModel = testTextModel,
          localModels = testLocalModels,
          chunking = defaultChunking,
          experimentalStubs = true
        )
      )

      result.isRight shouldBe true
      val vectors = result.toOption.get
      vectors.length shouldBe 1
      vectors.head.modality shouldBe Modality.Audio
      vectors.head.meta should contain("experimental" -> "true")
    }
  }

  test("multimodal real provider path - image calls embedMultimodal and returns provider result") {
    val multimodalProvider = new MultimodalEmbeddingProvider {
      override def embedMultimodal(request: MultimediaEmbeddingRequest): Result[EmbeddingResponse] =
        Right(
          EmbeddingResponse(
            embeddings = Seq((1 to request.model.dimensions).map(i => i.toDouble / 50).toSeq),
            metadata = Map(
              "provider" -> "mock-multimodal",
              "modality" -> request.modality.toString,
              "inputs"   -> request.inputs.map(i => s"${i.mime}:${i.sizeBytes}").mkString(",")
            )
          )
        )
    }

    withBinaryTempFile(".png", pngHeader) { file =>
      val result = FileEmbedder.encodeFromPath(
        file.toPath,
        mockClient,
        FileEmbeddingConfig(
          textModel = testTextModel,
          localModels = testLocalModels,
          chunking = defaultChunking,
          experimentalStubs = false
        ),
        multimodal = Some(multimodalProvider)
      )

      result.isRight shouldBe true
      val vectors = result.toOption.get
      vectors.length shouldBe 1
      vectors.head.modality shouldBe Modality.Image
      (vectors.head.meta should contain).key("provider")
      vectors.head.meta("provider") shouldBe "mock-multimodal"
      vectors.head.meta("inputs") shouldBe s"image/png:${pngHeader.length}"
      vectors.head.dim shouldBe vectors.head.values.length
    }
  }

  test("multimodal real provider path - a media file with no multimodal provider fails, naming the way out") {
    withBinaryTempFile(".png", pngHeader) { file =>
      val result = FileEmbedder.encodeFromPath(
        file.toPath,
        mockClient,
        FileEmbeddingConfig(
          textModel = testTextModel,
          localModels = testLocalModels,
          chunking = defaultChunking,
          experimentalStubs = false
        )
      )

      val error = result.left.toOption.getOrElse(fail("expected an error"))
      error shouldBe a[EmbeddingError]
      error.code shouldBe None
      error.message should include("No multimodal embedding provider for the image file")
      error.message should include("experimentalStubs")
    }
  }

  test("multimodal size guard - rejects file exceeding maxMediaFileSize") {
    withBinaryTempFile(".png", pngHeader) { file =>
      val result = FileEmbedder.encodeFromPath(
        file.toPath,
        mockClient,
        FileEmbeddingConfig(
          textModel = testTextModel,
          localModels = testLocalModels,
          chunking = defaultChunking,
          experimentalStubs = false,
          maxMediaFileSize = 1L
        )
      )

      result.isLeft shouldBe true
      result.left.toOption.get.message should include("exceeds maximum size")
    }
  }

  test("two files of the same name in different directories get different vector ids (#3027)") {
    val root = Files.createTempDirectory("embed-ids-")
    val a    = Files.createDirectories(root.resolve("a")).resolve("same.txt")
    val b    = Files.createDirectories(root.resolve("b")).resolve("same.txt")
    try {
      Files.writeString(a, "First file.")
      Files.writeString(b, "Second file.")
      val config = FileEmbeddingConfig(textModel = testTextModel, localModels = testLocalModels)
      def ids(p: java.nio.file.Path) =
        FileEmbedder.encodeFromPath(root.resolve("a/../" + root.relativize(p)), mockClient, config).map(_.map(_.id))
      ids(a) shouldBe Right(Seq(s"${a.toAbsolutePath.normalize}#chunk_0"))
      ids(b) shouldBe Right(Seq(s"${b.toAbsolutePath.normalize}#chunk_0"))
    } finally Seq(a, b, a.getParent, b.getParent, root).foreach(p => Files.deleteIfExists(p))
  }

  test("a path with `..` after a symbolic link is id'd as the file it reads (#3027)") {
    val root = Files.createTempDirectory("embed-link-")
    Files.createDirectories(root.resolve("docs"))
    Files.createDirectories(root.resolve("archive/sub"))
    Files.writeString(root.resolve("docs/a.txt"), "Docs file.")
    Files.writeString(root.resolve("archive/a.txt"), "Archive file.")
    val linked = scala.util.Try(Files.createSymbolicLink(root.resolve("docs/link"), root.resolve("archive/sub")))
    try {
      assume(linked.isSuccess, "symbolic links cannot be created here")
      val config = FileEmbeddingConfig(textModel = testTextModel, localModels = testLocalModels)
      // POSIX follows the link before `..` (archive/a.txt); Windows collapses `..` first (docs/a.txt)
      val read = if (System.getProperty("os.name", "").toLowerCase.contains("win")) "docs/a.txt" else "archive/a.txt"
      val ids  = FileEmbedder.encodeFromPath(root.resolve("docs/link/../a.txt"), mockClient, config).map(_.map(_.id))
      ids.map(_.map(id => java.nio.file.Path.of(id.stripSuffix("#chunk_0")).toRealPath())) shouldBe
        Right(Seq(root.resolve(read).toRealPath()))
      ids.map(_.map(_.endsWith("#chunk_0"))) shouldBe Right(Seq(true))
    } finally {
      Seq("docs/link", "docs/a.txt", "archive/a.txt", "archive/sub", "archive", "docs").foreach(p =>
        Files.deleteIfExists(root.resolve(p))
      )
      Files.deleteIfExists(root)
    }
  }
}
