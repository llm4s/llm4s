package org.llm4s.extract

import org.llm4s.error.ProcessingError
import org.scalatest.EitherValues._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets.{ ISO_8859_1, UTF_16, UTF_8 }
import java.nio.file.Files

/** What `llm4s-rag-core` reads without `llm4s-rag-documents` (#4300). */
class TextDocumentExtractorSpec extends AnyFlatSpec with Matchers {

  private val extractor = DocumentExtractor.default

  private def mime(name: String, content: Array[Byte]) = extractor.detectMimeType(content, name)

  "DocumentExtractor.default" should "be the text extractor when llm4s-rag-documents is absent" in {
    extractor shouldBe TextDocumentExtractor
  }

  it should "read text as written, HTML as its text, JSON and XML" in {
    extractor.extract("# Title\n".getBytes(UTF_8), "a.md").value.text shouldBe "# Title\n"
    extractor.extract("{\"a\": 1}".getBytes(UTF_8), "a.json").value.text shouldBe "{\"a\": 1}"
    extractor.extract("<a>b</a>".getBytes(UTF_8), "a.xml").value.format shouldBe DocumentFormat.XML
    val html = "<html><body><script>var x = 1</script><p>Visible</p></body></html>"
    extractor.extract(html.getBytes(UTF_8), "a.html").value.text shouldBe "Visible"
    extractor.extract(html.getBytes(UTF_8), "page").value.text shouldBe "Visible"
  }

  it should "detect the content after a UTF-8 byte-order mark" in {
    def bom(text: String) = Array(0xef, 0xbb, 0xbf).map(_.toByte) ++ text.getBytes(UTF_8)
    Seq(
      "<!DOCTYPE html><html><body><p>Visible</p></body></html>",
      "<html><body><script>x()</script><p>Visible</p></body></html>"
    ).foreach { page =>
      mime("page", bom(page)) shouldBe "text/html"
      extractor.extract(bom(page), "page").value.text shouldBe "Visible"
    }
    mime("page", bom("%PDF-1.7")) shouldBe "application/pdf"
    mime("page", bom("plain words")) shouldBe "text/plain"
  }

  it should "read a text file whose extension it does not know, in UTF-8, Latin-1 or UTF-16" in {
    Seq("build.sbt", "run.sh", "Main.java", "conf.yaml", "LICENSE", "").foreach { name =>
      withClue(name)(mime(name, "val a = 1\n".getBytes(UTF_8)) shouldBe "text/plain")
    }
    mime("notes.log", "d\u00e9j\u00e0 vu".getBytes(ISO_8859_1)) shouldBe "text/plain"
    mime("notes.log", "text".getBytes(UTF_16)) shouldBe "text/plain"
  }

  it should "refuse a PDF, a Word file or other binary with an error that names the module to add" in {
    val zip = Array[Byte]('P', 'K', 3, 4, 0, 0)
    Seq(
      "a.pdf"  -> "%PDF-1.7".getBytes(UTF_8),
      "a.txt"  -> "%PDF-1.7".getBytes(UTF_8),             // by its content, whatever its name
      "a.docx" -> zip,
      "a.rtf"  -> "{\\rtf1\\ansi Hello}".getBytes(UTF_8), // printable, but markup
      "a.ps"   -> "%!PS-Adobe-3.0\n".getBytes(UTF_8),
      "a.odt"  -> zip
    ).foreach { case (name, content) =>
      withClue(name) {
        extractor.extract(content, name).left.value match {
          case e: ProcessingError =>
            e.operation shouldBe "unsupported-format"
            e.message should include("llm4s-rag-documents")
          case other => fail(other.toString)
        }
      }
    }
    extractor.canExtract("application/pdf") shouldBe false
  }

  it should "detect an image as one, and a file on disk by its content" in {
    mime("a.png", Array[Byte](0x89.toByte, 'P', 'N', 'G')) shouldBe "image/png"
    val file = Files.createTempFile("report", ".bin")
    Files.writeString(file, "%PDF-1.7")
    extractor.detectMimeType(file.toFile) shouldBe "application/pdf"
    extractor.detectMimeType(file.resolveSibling("no-such-file").toFile) shouldBe "application/octet-stream"
  }

  it should "read a MIME type that has parameters or capital letters" in {
    Seq(
      "application/json; charset=utf-8",
      "Application/JSON",
      "application/xml;charset=UTF-8",
      "Text/HTML",
      "application/xhtml+xml"
    ).foreach { t =>
      withClue(t) {
        extractor.canExtract(t) shouldBe true
        extractor.extract("<p>x</p>".getBytes(UTF_8), "a", Some(t)).isRight shouldBe true
      }
    }
    val html = extractor.extract("<p>x</p>".getBytes(UTF_8), "a", Some("Text/HTML; charset=utf-8")).value
    html.text shouldBe "x"
    html.format shouldBe DocumentFormat.HTML
    // the charset of the type as it came still decodes the bytes
    extractor
      .extract("\u00e9".getBytes(ISO_8859_1), "a", Some("Text/Plain; charset=ISO-8859-1"))
      .value
      .text shouldBe "\u00e9"
  }
}
