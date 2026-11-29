package org.llm4s.extract

import org.llm4s.error.ProcessingError
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.{ CRC32, ZipEntry, ZipOutputStream }

/**
 * #3013: `llm4s-rag` ships `tika-core` alone, so a format it does not read itself is a typed error naming the format
 * and the parser module to add, and a parser module the application adds is found on the classpath. This module's
 * tests add one, `tika-parser-miscoffice-module` (OpenDocument, EPUB), in Test scope only.
 */
class TikaParserModulesSpec extends AnyFlatSpec with Matchers {

  private val OdtMime  = "application/vnd.oasis.opendocument.text"
  private val PptxMime = "application/vnd.openxmlformats-officedocument.presentationml.presentation"

  /** A minimal OpenDocument text file: the stored `mimetype` entry first, then `content.xml`. */
  private def odt(paragraphs: String*): Array[Byte] = {
    val out      = new ByteArrayOutputStream()
    val zip      = new ZipOutputStream(out)
    val mimetype = OdtMime.getBytes(StandardCharsets.US_ASCII)
    val entry    = new ZipEntry("mimetype")
    val crc      = new CRC32()
    crc.update(mimetype)
    entry.setMethod(ZipEntry.STORED)
    entry.setSize(mimetype.length.toLong)
    entry.setCrc(crc.getValue)
    zip.putNextEntry(entry)
    zip.write(mimetype)
    zip.closeEntry()
    zip.putNextEntry(new ZipEntry("content.xml"))
    val body = paragraphs.map(p => s"<text:p>$p</text:p>").mkString
    zip.write(
      ("""<?xml version="1.0" encoding="UTF-8"?>""" +
        """<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0" """ +
        """xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0" office:version="1.2">""" +
        s"<office:body><office:text>$body</office:text></office:body></office:document-content>")
        .getBytes(StandardCharsets.UTF_8)
    )
    zip.closeEntry()
    zip.close()
    out.toByteArray
  }

  private def operationOf(result: org.llm4s.types.Result[ExtractedDocument]): Option[String] =
    result.left.toOption.collect { case e: ProcessingError => e.operation }

  "TikaDocumentExtractor" should "read a format whose Tika parser module is on the classpath" in {
    TikaDocumentExtractor.hasTikaParser(OdtMime) shouldBe true
    TikaDocumentExtractor.canExtract(OdtMime) shouldBe true

    val doc = TikaDocumentExtractor.extract(odt("Hello from OpenDocument.", "Second paragraph."), "notes.odt")
    doc.map(_.metadata("mimeType")) shouldBe Right(OdtMime)
    val text = doc.map(_.text).getOrElse(fail(s"not extracted: $doc"))
    text should include("Hello from OpenDocument.")
    text should include("Second paragraph.")
  }

  it should "refuse a format no parser on the classpath reads, naming it and the module that adds it" in {
    TikaDocumentExtractor.hasTikaParser(PptxMime) shouldBe false
    TikaDocumentExtractor.canExtract(PptxMime) shouldBe false

    val result =
      TikaDocumentExtractor.extract("not really a deck".getBytes(StandardCharsets.UTF_8), "deck.pptx", Some(PptxMime))
    operationOf(result) shouldBe Some("unsupported-format")
    val message = result.left.toOption.map(_.message).getOrElse("")
    message should include(PptxMime)
    message should include(".pptx")
    message should include("tika-parser-microsoft-module")
  }

  it should "detect an unsupported format from its name and refuse it" in {
    val result = TikaDocumentExtractor.extract("{\\rtf1 hello}".getBytes(StandardCharsets.UTF_8), "letter.rtf")
    operationOf(result) shouldBe Some("unsupported-format")
    result.left.toOption.map(_.message).getOrElse("") should include(".rtf")
  }

  it should "not take an image, audio or video type for a document, whatever parser is present" in {
    TikaDocumentExtractor.canExtract("image/png") shouldBe false
    TikaDocumentExtractor.canExtract("audio/mpeg") shouldBe false
    TikaDocumentExtractor.canExtract("video/mp4") shouldBe false
  }

  it should "report text over the limit as an error rather than cut it short" in {
    TikaDocumentExtractor.withinLimit("abcde", "a.odt", 5) shouldBe Right("abcde")
    TikaDocumentExtractor.withinLimit("abcdef", "a.odt", 5).left.toOption.collect { case e: ProcessingError =>
      e.operation
    } shouldBe Some("extracted-text-too-long")
    TikaDocumentExtractor.MaxExtractedChars shouldBe 50 * 1000 * 1000
  }
}
