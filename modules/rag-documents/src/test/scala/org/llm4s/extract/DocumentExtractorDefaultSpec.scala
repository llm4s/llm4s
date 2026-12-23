package org.llm4s.extract

import org.llm4s.rag.loader.FileLoader
import org.scalatest.EitherValues._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayOutputStream
import java.net.{ URL, URLClassLoader }
import java.nio.file.Files

/** With `llm4s-rag-documents` on the classpath the loaders read what Tika, POI and PDFBox do (#4300). */
class DocumentExtractorDefaultSpec extends AnyFlatSpec with Matchers {

  "DocumentExtractor.default" should "be the Tika extractor" in {
    DocumentExtractor.default shouldBe TikaDocumentExtractor
  }

  it should "skip an entry that cannot be loaded, not throw" in {
    val dir     = Files.createTempDirectory("services")
    val service = dir.resolve("META-INF/services/org.llm4s.extract.DocumentExtractorProvider")
    Files.createDirectories(service.getParent)
    Files.writeString(service, "org.llm4s.extract.NoSuchProvider\n")
    val parent = new ClassLoader(getClass.getClassLoader) {
      override def getResources(name: String): java.util.Enumeration[URL] = java.util.Collections.emptyEnumeration()
    }
    scala.util.Using.resource(new URLClassLoader(Array(dir.toUri.toURL), parent)) { loader =>
      DocumentExtractor.discover(loader) shouldBe None
      // the entries after it still count
      Files.writeString(
        service,
        "org.llm4s.extract.NoSuchProvider\norg.llm4s.extract.TikaDocumentExtractorProvider\n"
      )
      DocumentExtractor.discover(loader) shouldBe Some(TikaDocumentExtractor)
    }
    DocumentExtractor.discover(parent) shouldBe None
  }

  "MediaExtractor" should "treat a WAV file saved as .bin as audio, because Tika reads its content" in {
    val file = Files.createTempFile("sound", ".bin")
    Files.write(file, "RIFF\u0024\u0000\u0000\u0000WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))
    TikaDocumentExtractor.detectMimeType(file.toFile) should startWith("audio/")
    MediaExtractor.extractAny(file.toString).left.value match {
      case e: org.llm4s.error.ProcessingError => e.operation shouldBe "audio-extraction"
      case other                              => fail(other.toString)
    }
  }

  "FileLoader" should "read a DOCX file" in {
    val file = Files.createTempFile("report", ".docx")
    scala.util.Using.resource(new org.apache.poi.xwpf.usermodel.XWPFDocument()) { doc =>
      doc.createParagraph().createRun().setText("Quarterly report")
      scala.util.Using.resource(Files.newOutputStream(file))(doc.write)
    }
    FileLoader(file).load().toList.flatMap(_.toOption).map(_.content) shouldBe List("Quarterly report")
  }

  "TikaDocumentExtractor" should "read a DOCX table's text, and an HTML file's text rather than its markup" in {
    val out = new ByteArrayOutputStream()
    scala.util.Using.resource(new org.apache.poi.xwpf.usermodel.XWPFDocument()) { doc =>
      doc.createParagraph().createRun().setText("Body text")
      val table = doc.createTable(1, 2)
      table.getRow(0).getCell(0).setText("cell one")
      table.getRow(0).getCell(1).setText("cell two")
      doc.write(out)
    }
    val docx = TikaDocumentExtractor.extract(out.toByteArray, "t.docx").value.text
    docx should include("Body text")
    docx should include("cell one")
    docx should include("cell two")
    docx shouldBe docx.stripTrailing // derived text ends at its last character, as every format's does

    val htmlText = TikaDocumentExtractor
      .extract("<html><body><script>var x=1</script><p>Visible</p></body></html>".getBytes, "p.html", Some("text/html"))
      .value
      .text
    htmlText should include("Visible")
    (htmlText should not).include("var x")
  }
}
