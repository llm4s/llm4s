package org.llm4s.extract

import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.{ COSDictionary, COSName }
import org.apache.pdfbox.pdmodel.font.{ PDType1Font, Standard14Fonts }
import org.apache.pdfbox.pdmodel.{ PDDocument, PDPage, PDResources }
import org.llm4s.error.ProcessingError
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.zip.{ Deflater, DeflaterOutputStream }
import scala.util.Using

/**
 * PDF extraction keeps its memory bounded (#4422): a page drawing one string again and again, a few kilobytes of file,
 * used to cost gigabytes, because PDFBox holds an object for every character of a page.
 */
class TikaPdfLimitsSpec extends AnyFlatSpec with Matchers {

  /**
   * A PDF of `pages` pages, each drawing `perPage` copies of `run` (a string of letters) in Helvetica, its content
   * stream compressed as a real file's is, so the file stays small however much it draws.
   */
  private def pdf(pages: Int, perPage: Int, run: String = "a" * 200): Array[Byte] =
    this.pages(Seq.fill(pages)(run), perPage)

  /** A PDF with a page for each of `runs`, drawing it `perPage` times. */
  private def pages(runs: Seq[String], perPage: Int = 1): Array[Byte] = {
    val doc = new PDDocument()
    try {
      val font = new PDType1Font(Standard14Fonts.FontName.HELVETICA)
      runs.foreach { run =>
        val page      = new PDPage()
        val resources = new PDResources()
        resources.put(COSName.getPDFName("F1"), font)
        page.setResources(resources)
        val stream = doc.getDocument.createCOSStream()
        val out    = new DeflaterOutputStream(stream.createRawOutputStream(), new Deflater(Deflater.BEST_COMPRESSION))
        out.write("BT /F1 1 Tf 0 0 Td\n".getBytes(US_ASCII))
        val line = s"($run) Tj\n".getBytes(US_ASCII)
        (1 to perPage).foreach(_ => out.write(line))
        out.write("ET\n".getBytes(US_ASCII))
        out.close()
        stream.setItem(COSName.FILTER, COSName.FLATE_DECODE)
        page.getCOSObject.setItem(COSName.CONTENTS, stream)
        doc.addPage(page)
      }
      val bytes = new ByteArrayOutputStream()
      doc.save(bytes)
      bytes.toByteArray
    } finally doc.close()
  }

  /**
   * One page drawing the letter `a` `repeats` times, each inside marked content whose `/ActualText` is `actualText`:
   * the stripper gives each glyph that whole string, so a short file yields `repeats` copies of it.
   */
  private def actualText(actualText: String, repeats: Int): Array[Byte] = {
    val doc = new PDDocument()
    try {
      val page      = new PDPage()
      val resources = new PDResources()
      resources.put(COSName.getPDFName("F1"), new PDType1Font(Standard14Fonts.FontName.HELVETICA))
      val property = new COSDictionary()
      property.setString(COSName.getPDFName("ActualText"), actualText)
      val properties = new COSDictionary()
      properties.setItem(COSName.getPDFName("P0"), property)
      resources.getCOSObject.setItem(COSName.PROPERTIES, properties)
      page.setResources(resources)
      val stream = doc.getDocument.createCOSStream()
      val out    = new DeflaterOutputStream(stream.createRawOutputStream(), new Deflater(Deflater.BEST_COMPRESSION))
      out.write("BT /F1 1 Tf 0 0 Td\n".getBytes(US_ASCII))
      (1 to repeats).foreach(_ => out.write("/Span /P0 BDC (a) Tj EMC\n".getBytes(US_ASCII)))
      out.write("ET\n".getBytes(US_ASCII))
      out.close()
      stream.setItem(COSName.FILTER, COSName.FLATE_DECODE)
      page.getCOSObject.setItem(COSName.CONTENTS, stream)
      doc.addPage(page)
      val bytes = new ByteArrayOutputStream()
      doc.save(bytes)
      bytes.toByteArray
    } finally doc.close()
  }

  private def failure(result: Result[_]): ProcessingError = result match {
    case Left(error: ProcessingError) => error
    case other                        => fail(s"expected a ProcessingError, got $other")
  }

  "A PDF page drawing more than MaxPdfGlyphsPerPage characters" should "be refused, not read into memory (#4422)" in {
    // 320,000 characters on one page, from a file of a few kilobytes
    val bytes = pdf(pages = 1, perPage = 1600)
    bytes.length should be < 10 * 1024

    val error = failure(TikaDocumentExtractor.extract(bytes, "dense.pdf"))
    error.operation shouldBe "pdf-page-too-dense"
    error.message should include("'dense.pdf' page 1")
    error.message should include(TikaDocumentExtractor.MaxPdfGlyphsPerPage.toString)
  }

  it should "name the page that passes the limit" in {
    val error =
      failure(TikaDocumentExtractor.extractPDF(denseThird, "doc.pdf", maxChars = 10000, maxGlyphsPerPage = 50))
    error.operation shouldBe "pdf-page-too-dense"
    error.message should include("page 3")
  }

  // pages 1 and 2 draw 40 characters, page 3 draws 60
  private lazy val denseThird: Array[Byte] = pages(Seq("a" * 40, "a" * 40, "a" * 60))

  "The page limit" should "let a page with exactly that many characters through, and count each page afresh" in {
    TikaDocumentExtractor
      .extractPDF(pdf(pages = 1, perPage = 1, run = "a" * 50), "f.pdf", 10000, 50)
      .map(_.trim) shouldBe
      Right("a" * 50)
    failure(
      TikaDocumentExtractor.extractPDF(pdf(pages = 1, perPage = 1, run = "a" * 51), "f.pdf", 10000, 50)
    ).operation shouldBe
      "pdf-page-too-dense"
    // three pages of 40: 120 in all, but at most 40 on any page
    val text = TikaDocumentExtractor.extractPDF(pdf(pages = 3, perPage = 1, run = "a" * 40), "f.pdf", 10000, 50)
    text.map(_.count(_ == 'a')) shouldBe Right(120)
  }

  "The text limit" should "refuse a PDF whose text passes it, page by page, rather than cut it short (#4422)" in {
    // each page writes 40 letters and a line break: two pages fit in 100 characters, three do not
    TikaDocumentExtractor
      .extractPDF(pdf(pages = 2, perPage = 1, run = "a" * 40), "t.pdf", 100, 1000)
      .map(
        _.count(_ == 'a')
      ) shouldBe Right(80)
    val error =
      failure(TikaDocumentExtractor.extractPDF(pdf(pages = 3, perPage = 1, run = "a" * 40), "t.pdf", 100, 1000))
    error.operation shouldBe "extracted-text-too-long"
    error.message should include("'t.pdf' has over 100 characters")
  }

  "A PDF whose glyphs carry a long /ActualText" should "be refused by the text it yields, not its glyph count (#4422)" in {
    // 20 glyphs, well under the page limit, each carrying 100 characters
    val bytes = actualText("b" * 100, repeats = 20)
    val error = failure(TikaDocumentExtractor.extractPDF(bytes, "actual.pdf", maxChars = 1000, maxGlyphsPerPage = 1000))
    error.operation shouldBe "extracted-text-too-long"
    // within the limit the glyphs read as their ActualText
    TikaDocumentExtractor
      .extractPDF(actualText("b" * 10, repeats = 5), "actual.pdf", 1000, 1000)
      .map(
        _.count(_ == 'b')
      ) shouldBe Right(50)
  }

  it should "stop while the page is read, before the page's text is written (#4422)" in {
    // a writer with no limit: only the stripper's own count can stop it, before it keeps the next glyph
    val meters = new PdfMeters(PdfLimits.forFile(0))
    Using.resource(Loader.loadPDF(actualText("b" * 100, repeats = 20))) { doc =>
      an[BoundedText.Full] should be thrownBy
        new BoundedTextStripper(maxGlyphsPerPage = 1000, maxChars = 500, meters)
          .writeText(doc, new java.io.StringWriter)
    }
  }

  it should "be refused by the text of one page, before the whole document's limit (#4422)" in {
    // at most 10 glyphs a page, so at most 200 characters: 3 glyphs carry 300, well within the document's 10,000
    val error = failure(TikaDocumentExtractor.extractPDF(actualText("b" * 100, repeats = 3), "actual.pdf", 10000, 10))
    error.operation shouldBe "pdf-page-too-dense"
    error.message should include("page 1 has over 200 characters of text")
    TikaDocumentExtractor
      .extractPDF(actualText("b" * 100, repeats = 2), "actual.pdf", 10000, 10)
      .map(_.count(_ == 'b')) shouldBe Right(200)
  }

  "BoundedText" should "keep text up to its limit and fail the write that would pass it" in {
    val text = new BoundedText(5)
    text.write("abc")
    text.write(Array('d', 'e'), 0, 2)
    text.toString shouldBe "abcde"
    an[BoundedText.Full] should be thrownBy text.write("f")
    an[BoundedText.Full] should be thrownBy text.write(Array('f'), 0, 1)
    text.toString shouldBe "abcde"
    // an offset into the string writes only its part
    val part = new BoundedText(3)
    part.write("xxabcxx", 2, 3)
    part.toString shouldBe "abc"
  }
}
