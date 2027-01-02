package org.llm4s.extract

import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.{ COSArray, COSBase, COSName, COSStream }
import org.apache.pdfbox.io.RandomAccessReadBuffer
import org.apache.pdfbox.pdmodel.encryption.{ AccessPermission, StandardProtectionPolicy }
import org.apache.pdfbox.pdmodel.font.PDType0Font
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject
import org.apache.pdfbox.pdmodel.{ PDDocument, PDPage, PDResources }
import org.apache.pdfbox.text.PDFTextStripper
import org.llm4s.error.ProcessingError
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.{ ByteArrayOutputStream, DataOutputStream }
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.util.zip.{ Deflater, DeflaterOutputStream }
import scala.util.Using

/**
 * What a PDF unpacks to is bounded (#4422). PDFBox unpacks most streams of a file into memory and builds objects from
 * them, so a file of a few kilobytes could take gigabytes. Each kind of stream that it does this with has a test here,
 * which also reads the same file with little in the stream, to show that the text is still read by that route.
 */
class TikaPdfUnpackingSpec extends AnyFlatSpec with Matchers {

  private val Flate = "/Filter /FlateDecode"
  private val Font  = "/Font <</F1 <</Type /Font /Subtype /Type1 /BaseFont /Helvetica>>>>"
  private val Hello = "BT /F1 12 Tf 50 700 Td (hello) Tj ET\n"

  private def bytes(text: String): Array[Byte] = text.getBytes(ISO_8859_1)

  private def flate(text: String): Array[Byte] = {
    val packed = new ByteArrayOutputStream()
    Using.resource(new DeflaterOutputStream(packed, new Deflater(Deflater.BEST_COMPRESSION)))(_.write(bytes(text)))
    packed.toByteArray
  }

  /** A PDF written object by object, so that it can hold what no library would write. */
  final private class RawPdf {
    private val out     = new ByteArrayOutputStream()
    private var offsets = Map.empty[Int, Int]
    out.write(bytes("%PDF-1.7\n"))

    def obj(number: Int, body: String): RawPdf = {
      offsets += number -> out.size
      out.write(bytes(s"$number 0 obj\n$body\nendobj\n"))
      this
    }

    def stream(number: Int, entries: String, data: Array[Byte]): RawPdf = {
      offsets += number -> out.size
      out.write(bytes(s"$number 0 obj\n<<$entries /Length ${data.length}>>\nstream\n"))
      out.write(data)
      out.write(bytes("\nendstream\nendobj\n"))
      this
    }

    /** The file, with a plain cross-reference table. */
    def withTable: Array[Byte] = {
      val start = out.size
      val size  = offsets.keys.max + 1
      val free  = "0000000000 65535 f \n"
      val rows  = (1 until size).map(offsets.get(_).fold(free)(offset => f"$offset%010d 00000 n " + "\n"))
      val table =
        s"xref\n0 $size\n$free${rows.mkString}trailer\n<</Size $size /Root 1 0 R>>\nstartxref\n$start\n%%EOF\n"
      out.toByteArray ++ bytes(table)
    }

    /**
     * The file, with a cross-reference stream. `packed` has the objects that are in an object stream, with the number
     * of the stream. `padding` zero bytes follow the entries, or `spare` entries for objects that are not there.
     */
    def withStream(packed: Map[Int, Int] = Map.empty, padding: Int = 0, spare: Int = 0): Array[Byte] = {
      val start   = out.size
      val self    = (offsets.keys ++ packed.keys).max + 1
      val entries = new ByteArrayOutputStream()
      val data    = new DataOutputStream(entries)
      def entry(kind: Int, second: Int, third: Int): Unit = {
        data.writeByte(kind)
        data.writeInt(second)
        data.writeShort(third)
      }
      (0 to self).foreach { number =>
        (offsets + (self -> start)).get(number) match {
          case Some(offset) => entry(1, offset, 0)
          case None         => packed.get(number).fold(entry(0, 0, 65535))(entry(2, _, 0))
        }
      }
      (1 to spare).foreach(_ => entry(0, 0, 65535))
      entries.write(new Array[Byte](padding))
      val size = self + 1 + spare
      stream(self, s"/Type /XRef /W [1 4 2] /Size $size /Root 1 0 R $Flate", flate(entries.toString(ISO_8859_1)))
      out.toByteArray ++ bytes(s"startxref\n$start\n%%EOF\n")
    }
  }

  private def page(contents: String = "4 0 R", resources: String = Font, more: String = ""): String =
    s"<</Type /Page /Parent 2 0 R /MediaBox [0 0 600 800] /Contents $contents /Resources <<$resources>> $more>>"

  /** A PDF of one page, object 3, still without its content. */
  private def onePage(page: String): RawPdf = start.obj(3, page)

  private def start: RawPdf =
    new RawPdf().obj(1, "<</Type /Catalog /Pages 2 0 R>>").obj(2, "<</Type /Pages /Kids [3 0 R] /Count 1>>")

  /** A PDF of one page that draws `content`. */
  private def drawing(content: String): Array[Byte] = onePage(page()).stream(4, Flate, flate(content)).withTable

  /** A PDF of one page that draws `content` and has `forms` to draw, named X0, X1 and so on. */
  private def withForms(content: String, forms: Seq[String], entries: String = ""): Array[Byte] = {
    val named = forms.indices.map(i => s"/X$i ${5 + i} 0 R").mkString("/XObject <<", " ", ">>")
    val pdf   = onePage(page(resources = s"$Font $named")).stream(4, Flate, flate(content))
    forms.zipWithIndex.foreach { case (form, i) =>
      pdf.stream(5 + i, s"/Type /XObject /Subtype /Form /BBox [0 0 600 800] $entries $Flate", flate(form))
    }
    pdf.withTable
  }

  /** A PDF whose font has object 5, packed as `entries` say, for its character map. */
  private def withCharacterMap(entries: String, data: Array[Byte]): Array[Byte] = {
    val font = "/Font <</F1 <</Type /Font /Subtype /Type1 /BaseFont /Helvetica /ToUnicode 5 0 R>>>>"
    onePage(page(resources = font)).stream(4, "", bytes(Hello)).stream(5, entries, data).withTable
  }

  /** A PDF whose page is in an object stream: `more` is in the page, and `after` follows it in the stream. */
  private def inObjectStream(more: String = "", after: String = ""): RawPdf =
    start
      .stream(4, "", bytes(Hello))
      .stream(5, s"/Type /ObjStm /N 1 /First 4 $Flate", flate(s"3 0 ${page(more = more)}$after"))

  // small, so that a file need not be large to pass them
  private val limits = PdfLimits(held = PdfSize(bytes = 20000, tokens = 2000), unpacked = 1000 * 1000)

  private def extract(pdf: Array[Byte]): Result[String] =
    TikaDocumentExtractor.extractPDF(pdf, "x.pdf", maxChars = 100 * 1000, maxGlyphsPerPage = 1000, limits).map(_.trim)

  private def refusal(result: Result[_]): String = result match {
    case Left(error: ProcessingError) =>
      error.operation shouldBe "pdf-unpacks-too-large"
      error.message
    case other => fail(s"expected a refusal, got $other")
  }

  // what holds the padding, the part it counts for, and a PDF with `n` bytes of it
  private def paddedStreams = Seq[(String, String, Int => Array[Byte])](
    ("page content", "what page 1 draws at once", n => drawing(Hello + " " * n)),
    (
      "page content in a list of streams",
      "what page 1 draws at once",
      n =>
        onePage(page(contents = "[4 0 R 5 0 R]"))
          .stream(4, Flate, flate(Hello))
          .stream(5, Flate, flate(" " * n))
          .withTable
    ),
    (
      "page content packed twice",
      "the fonts and resources of page 1",
      n =>
        onePage(page())
          .stream(
            4,
            "/Filter [/ASCIIHexDecode /FlateDecode]",
            bytes(flate(Hello + " " * n).map(b => f"$b%02x").mkString)
          )
          .withTable
    ),
    ("form", "what page 1 draws at once", n => withForms("/X0 Do\n", Seq(Hello + " " * n))),
    (
      "transparency group",
      "what page 1 draws at once",
      n => withForms("/X0 Do\n", Seq(Hello + " " * n), "/Group <</S /Transparency>>")
    ),
    ("character map", "the fonts and resources of page 1", n => withCharacterMap(Flate, flate(" " * n))),
    (
      "font program",
      "the fonts and resources of page 1",
      n =>
        onePage(page(resources = "/Font <</F1 5 0 R>>"))
          .stream(4, "", bytes(Hello))
          .obj(5, "<</Type /Font /Subtype /TrueType /BaseFont /X /FontDescriptor 6 0 R>>")
          .obj(6, "<</Type /FontDescriptor /FontName /X /Flags 32 /FontFile2 7 0 R>>")
          .stream(7, Flate, flate(" " * n))
          .withTable
    ),
    ("object stream", "its structure", n => inObjectStream(after = " " * n).withStream(Map(3 -> 5))),
    (
      "cross-reference stream",
      "its structure",
      n => onePage(page()).stream(4, "", bytes(Hello)).withStream(padding = n)
    )
  )

  paddedStreams.foreach { case (stream, part, pdf) =>
    s"A PDF whose $stream unpacks past the limit" should "be refused (#4422)" in {
      extract(pdf(10)) shouldBe Right("hello")
      val file = pdf(30 * 1000)
      file.length should be < 2000
      refusal(extract(file)) should include(s"'x.pdf' takes over 20000 bytes unpacked for $part")
    }
  }

  // what is made from a token or two each time, the part it counts for, and a PDF with `n` of them
  private def repeatedObjects = Seq[(String, String, Int => Array[Byte])](
    ("operands", "what page 1 draws at once", n => drawing(Hello + "[]" * n + " n\n")),
    ("saved graphics states", "what page 1 draws at once", n => drawing(Hello + "q " * n)),
    ("marked-content sequences left open", "marked content it does not end", n => drawing(Hello + "/a BMC " * n)),
    ("objects in an object stream", "its structure", n => inObjectStream(s"/A [${"[]" * n}]").withStream(Map(3 -> 5))),
    (
      "cross-reference entries",
      "its structure",
      n => onePage(page()).stream(4, "", bytes(Hello)).withStream(spare = n)
    )
  )

  repeatedObjects.foreach { case (made, part, pdf) =>
    s"A PDF with thousands of $made" should "be refused (#4422)" in {
      extract(pdf(10)) shouldBe Right("hello")
      val file = pdf(2500)
      file.length should be < 2000
      refusal(extract(file)) should include(s"'x.pdf' takes over 2000 tokens for $part")
    }
  }

  "A page" should "draw far more than it may hold at once (#4422)" in {
    // 80,000 tokens and 220,000 bytes, of which an operator and its graphics state are held at a time
    extract(drawing("q [] 0 d Q\n" * 20000 + Hello)) shouldBe Right("hello")
  }

  it should "hold what its content does while a form is drawn (#4422)" in {
    // each of three forms holds 900 tokens while it draws the next: none is over 2,000, but three together are
    def form(next: Int)  = s"q Q /X$next ${"[]" * 450} Do\n"
    val (first, nested)  = (form(0), Seq(form(1), form(2), Hello))
    val (oneByOne, flat) = (form(0) + form(1) + form(2), Seq(Hello, " ", " "))
    refusal(extract(withForms(first, nested))) should include("over 2000 tokens for what page 1 draws at once")
    extract(withForms(oneByOne, flat)) shouldBe Right("hello")
  }

  it should "let go the graphics states a form leaves open (#4422)" in {
    // 300 states of 5 tokens each time, dropped with the form that saved them
    extract(withForms("/X0 Do\n" * 10 + Hello, Seq("q " * 300))) shouldBe Right("hello")
    refusal(extract(withForms("/X0 Do\n" + Hello, Seq("q " * 500)))) should include("over 2000 tokens")
  }

  "Marked content" should "be counted until it ends, across pages and forms (#4422)" in {
    def twoPages(content: String) =
      new RawPdf()
        .obj(1, "<</Type /Catalog /Pages 2 0 R>>")
        .obj(2, "<</Type /Pages /Kids [3 0 R 5 0 R] /Count 2>>")
        .obj(3, page())
        .obj(5, page())
        .stream(4, Flate, flate(Hello + content))
        .withTable
    extract(twoPages("/a BMC " * 900)).map(_.split("\\s+").toSeq) shouldBe Right(Seq("hello", "hello"))
    extract(twoPages("/a BMC EMC " * 2500)).map(_.split("\\s+").toSeq) shouldBe Right(Seq("hello", "hello"))
    refusal(extract(twoPages("/a BMC " * 1100))) should include("marked content it does not end")
    refusal(extract(withForms("/X0 Do\n" * 3, Seq("/a BMC " * 900)))) should include("marked content it does not end")
  }

  // each keeps within the limits on memory: what it makes PDFBox hold is let go, over and over
  private def tooLong = "over 1000000 bytes unpacked for all its pages together"

  "A PDF that draws the same content again and again" should "be refused, not read for hours (#4422)" in {
    def listed(times: Int) =
      onePage(page(contents = s"[${"4 0 R " * times} 5 0 R]"))
        .stream(4, Flate, flate("q Q\n"))
        .stream(5, "", bytes(Hello))
    extract(listed(1000).withTable) shouldBe Right("hello")
    refusal(extract(listed(5000).withTable)) should include(tooLong)
    // 40 forms that each draw the next one twice: a trillion drawings of the last, from a file of a few kilobytes
    val file = withForms("/X0 Do\n", (1 to 40).map(next => s"/X$next Do /X$next Do\n") :+ "q Q\n")
    file.length should be < 10 * 1000
    refusal(extract(file)) should include(tooLong)
  }

  /** A PDF of `count` pages that share their content, object 4, each with `resources` of its own. */
  private def pages(count: Int, resources: String): RawPdf = {
    val numbers = 10 until 10 + count
    val pdf = new RawPdf()
      .obj(1, "<</Type /Catalog /Pages 2 0 R>>")
      .obj(2, s"<</Type /Pages /Kids [${numbers.map(n => s"$n 0 R").mkString(" ")}] /Count $count>>")
    numbers.foreach(pdf.obj(_, page(resources = resources)))
    pdf
  }

  "A PDF whose every page unpacks the same font" should "be refused, not read for hours (#4422)" in {
    // the font is written out in each page, so PDFBox makes it anew for each
    val font = "/Font <</F1 <</Type /Font /Subtype /Type1 /BaseFont /Helvetica /ToUnicode 5 0 R>>>>"
    val map  = " " * 15000
    Seq(Flate -> flate(map), "" -> bytes(map)).foreach { case (packing, data) =>
      def pdf(count: Int) = pages(count, font).stream(4, "", bytes(Hello)).stream(5, packing, data).withTable
      extract(pdf(20)).map(_.split("\\s+").toSeq) shouldBe Right(Seq.fill(20)("hello"))
      refusal(extract(pdf(100))) should include(tooLong)
    }
  }

  "A PDF with page after page of as many characters as one may draw" should "be refused, not read for hours (#4422)" in {
    def pdf(count: Int) = pages(count, Font).stream(4, Flate, flate(s"BT /F1 1 Tf (${"a" * 1000}) Tj ET\n")).withTable
    extract(pdf(20)).map(_.count(_ == 'a')) shouldBe Right(20 * 1000)
    refusal(extract(pdf(80))) should include(tooLong)
  }

  "An object stream asked again and again for an object it lacks" should "be refused (#4422)" in {
    // PDFBox parses the whole stream afresh for each of the 100 pages that are not in it
    val missing = 10 until 110
    val pdf = new RawPdf()
      .obj(1, "<</Type /Catalog /Pages 2 0 R>>")
      .obj(2, s"<</Type /Pages /Kids [3 0 R ${missing.map(n => s"$n 0 R").mkString(" ")}] /Count 1>>")
      .obj(3, page())
      .stream(4, "", bytes(Hello))
      .stream(5, s"/Type /ObjStm /N 1 /First 6 $Flate", flate(s"900 0 [${"[]" * 100}]"))
    refusal(extract(pdf.withStream(missing.map(_ -> 5).toMap))) should include("its structure")
  }

  "Object streams" should "count together, though each is unpacked for a page of its own (#4422)" in {
    // the resources of each page are in an object stream of 700 tokens, which the document keeps
    def pdf(count: Int) = {
      val numbers = 10 until 10 + count
      val pdf = new RawPdf()
        .obj(1, "<</Type /Catalog /Pages 2 0 R>>")
        .obj(2, s"<</Type /Pages /Kids [${numbers.map(n => s"$n 0 R").mkString(" ")}] /Count $count>>")
        .stream(4, "", bytes(Hello))
      numbers.foreach { n =>
        pdf.obj(n, s"<</Type /Page /Parent 2 0 R /MediaBox [0 0 600 800] /Contents 4 0 R /Resources ${n + 100} 0 R>>")
        val resources = flate(s"${n + 100} 0 <<$Font /A [${"[]" * 340}]>>")
        pdf.stream(n + 200, s"/Type /ObjStm /N 1 /First 6 $Flate", resources)
      }
      pdf.withStream(numbers.map(n => (n + 100) -> (n + 200)).toMap)
    }
    extract(pdf(2)).map(_.split("\\s+").toSeq) shouldBe Right(Seq("hello", "hello"))
    refusal(extract(pdf(3))) should include("over 2000 tokens for its structure")
  }

  "A stream packed twice" should "count what each of its filters makes (#4422)" in {
    // spaces as hexadecimal, which is twice as long, deflated: three bytes unpacked for each of them
    def pdf(n: Int) = withCharacterMap("/Filter [/FlateDecode /ASCIIHexDecode]", flate("20" * n))
    extract(pdf(6000)) shouldBe Right("hello")
    refusal(extract(pdf(8000))) should include("over 20000 bytes unpacked for the fonts and resources of page 1")
  }

  "A predictor" should "be refused rows of a length that no data could fill (#4422)" in {
    // the parameters alone make PDFBox allocate two rows of 268 million bytes
    val rows = s"$Flate /DecodeParms <</Predictor 12 /Columns 268000000>>"
    refusal(extract(withCharacterMap(rows, flate(" ")))) should include("the fonts and resources of page 1")
    // a row of 3 bytes that are each added to the one above, so that the text is only there once they have been
    val rows3  = s"$Flate /DecodeParms <</Predictor 12 /Columns 3>>"
    val padded = bytes(Hello.padTo((Hello.length + 2) / 3 * 3, ' ')).grouped(3).toSeq
    val above  = Array[Byte](0, 0, 0) +: padded
    val up = padded.zip(above).flatMap { case (row, above) =>
      2.toByte +: row.zip(above).map { case (byte, over) => (byte - over).toByte }
    }
    val packed = flate(new String(up.toArray, ISO_8859_1))
    extract(onePage(page()).stream(4, rows3, packed).withTable) shouldBe Right("hello")
  }

  "A stream packed as an image" should "be left out, not made into the image it claims to be (#4422)" in {
    // 60,000 by 280,000 pixels is 2.1 GB
    val fax = "/Filter /CCITTFaxDecode /DecodeParms <</Columns 60000 /Rows 280000>>"
    extract(withCharacterMap(fax, Array[Byte](0, 1, 2, 3))) shouldBe Right("hello")
    extract(
      onePage(page(contents = "[5 0 R 4 0 R]"))
        .stream(4, Flate, flate(Hello))
        .stream(5, fax, Array[Byte](0, 1))
        .withTable
    ) shouldBe Right("hello")
  }

  "A limit passed where PDFBox reads on after any failure" should "still refuse the PDF (#4422)" in {
    // it looks up the width of a space, which this font has to unpack a glyph for, and goes on without it
    def pdf(n: Int) = {
      val procs = "/CharProcs <</space 6 0 R /a 7 0 R>> /Encoding <</Type /Encoding /Differences [32 /space 97 /a]>>"
      onePage(page(resources = "/Font <</F1 5 0 R>>"))
        .stream(4, "", bytes("BT /F1 12 Tf 50 700 Td (a) Tj ET\n"))
        .obj(5, s"<</Type /Font /Subtype /Type3 /FontBBox [0 0 9 9] /FontMatrix [0.1 0 0 0.1 0 0] $procs>>")
        .stream(6, Flate, flate("5 0 d0\n" + " " * n))
        .stream(7, Flate, flate("5 0 d0\n"))
        .withTable
    }
    extract(pdf(10)) shouldBe Right("a")
    refusal(extract(pdf(30 * 1000))) should include("the fonts and resources of page 1")
  }

  "A PDF whose cross-reference table PDFBox has to rebuild" should "be refused all the same (#4422)" in {
    def damaged(n: Int) = {
      val file = new String(inObjectStream(after = " " * n).withStream(Map(3 -> 5)), ISO_8859_1)
      bytes(file.replaceFirst("startxref\n\\d+", "startxref\n1"))
    }
    extract(damaged(10)) shouldBe Right("hello")
    refusal(extract(damaged(30 * 1000))) should include("its structure")
  }

  "The limits of a real extraction" should "refuse what would take gigabytes, and grow with the file (#4422)" in {
    val padding = 50 * 1000 * 1000
    val files = Seq(
      onePage(page()).stream(4, "", bytes(Hello)).withStream(padding = padding),
      inObjectStream(after = " " * padding).withStream(Map(3 -> 5)),
      withCharacterMap(Flate, flate(" " * padding)),
      drawing(Hello + "[]" * (2 * 1000 * 1000) + " n\n")
    )
    files.foreach { file =>
      file.length should be < 100 * 1000
      TikaDocumentExtractor.extract(file, "x.pdf").left.map(_.message).left.getOrElse("") should include(
        "'x.pdf' takes"
      )
    }
    val (small, large) = (PdfLimits.forFile(1000), PdfLimits.forFile(50L * 1000 * 1000))
    large.held.bytes should be > small.held.bytes + 50L * 1000 * 1000
    large.held.tokens should be > small.held.tokens + 50L * 1000 * 1000
    large.unpacked should be > small.unpacked + 50L * 1000 * 1000
  }

  /** A PDF as PDFBox itself writes one: object streams, embedded fonts, forms, and streams packed in every way. */
  private def ordinary(encrypted: Boolean): Array[Byte] =
    Using.resource(new PDDocument()) { doc =>
      val packings = Seq[COSBase](
        null,
        COSName.FLATE_DECODE,
        COSName.LZW_DECODE,
        COSName.RUN_LENGTH_DECODE,
        new COSArray(java.util.List.of(COSName.FLATE_DECODE)),
        new COSArray(java.util.List.of(COSName.ASCII85_DECODE, COSName.FLATE_DECODE))
      )
      packings.zipWithIndex.foreach { case (packing, i) =>
        def pack(stream: COSStream, data: Array[Byte]): COSStream = {
          Using.resource(stream.createOutputStream(packing))(_.write(data))
          stream
        }
        val font = Using.resource(
          classOf[PDDocument].getResourceAsStream("/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf")
        )(PDType0Font.load(doc, _, false))
        val characterMap = font.getCOSObject.getCOSStream(COSName.TO_UNICODE)
        pack(characterMap, Using.resource(characterMap.createInputStream())(_.readAllBytes()))
        def text(y: Int, text: String) =
          s"BT /F1 12 Tf 50 $y Td <${font.encode(text).map(b => f"$b%02x").mkString}> Tj ET\n"

        val page = new PDPage()
        doc.addPage(page)
        val form = new PDFormXObject(doc)
        form.setBBox(page.getMediaBox)
        val resources = new PDResources()
        resources.put(COSName.getPDFName("F1"), font)
        form.setResources(resources)
        pack(form.getCOSObject, bytes(text(600, s"form $i")))
        resources.put(COSName.getPDFName("X1"), form)
        page.setResources(resources)
        // two streams, with nothing but the break between them to part the form's name from the operator
        val parts   = Seq(text(700, s"Page $i, naïve café") + "/X1", "Do\n" + text(500, "in two"))
        val content = new COSArray()
        parts.foreach(part => content.add(pack(doc.getDocument.createCOSStream(), bytes(part))))
        page.getCOSObject.setItem(COSName.CONTENTS, content)
      }
      saved(doc, encrypted)
    }

  private def saved(doc: PDDocument, encrypted: Boolean): Array[Byte] = {
    if (encrypted) {
      val policy = new StandardProtectionPolicy("owner", "", new AccessPermission())
      policy.setEncryptionKeyLength(256)
      doc.protect(policy)
    }
    val out = new ByteArrayOutputStream()
    doc.save(out)
    out.toByteArray
  }

  /** What PDFBox alone reads from `pdf`. */
  private def byPdfBox(pdf: Array[Byte]): String = Using.resource(Loader.loadPDF(pdf))(new PDFTextStripper().getText(_))

  Seq(false, true).foreach { encrypted =>
    s"An ordinary PDF${if (encrypted) ", encrypted," else ""}" should "read exactly as PDFBox alone reads it (#4422)" in {
      val file     = ordinary(encrypted)
      val expected = byPdfBox(file)
      (0 to 5).foreach(i => expected should (include(s"Page $i, naïve café").and(include(s"form $i"))))
      "in two".r.findAllIn(expected).size shouldBe 6
      TikaDocumentExtractor.extract(file, "x.pdf").map(_.text) shouldBe Right(expected.stripTrailing)
    }
  }

  "An encrypted PDF" should "keep its character maps, packed or not (#4422)" in {
    // the map is all that says h is to be read as j
    val map = "1 begincodespacerange <00> <FF> endcodespacerange 1 beginbfchar <68> <006A> endbfchar\n"
    Seq("" -> bytes(map), Flate -> flate(map)).foreach { case (packing, data) =>
      val file = Using.resource(Loader.loadPDF(withCharacterMap(packing, data)))(saved(_, encrypted = true))
      withClue(s"'$packing': ")(TikaDocumentExtractor.extract(file, "x.pdf").map(_.text) shouldBe Right("jello"))
    }
  }

  "A damaged PDF" should "read exactly as PDFBox alone reads it (#4422)" in {
    // 300 numbered words, which do not all fit in the part of the stream that is left
    val packed = flate((1 to 300).map(i => s"BT /F1 9 Tf 50 ${900 - i} Td (word$i) Tj ET\n").mkString)
    val cut    = packed.take(packed.length / 2)
    val files = Seq(
      onePage(page()).stream(4, Flate, cut).withTable,
      onePage(page(contents = "[4 0 R 5 0 R]")).stream(4, Flate, cut).stream(5, Flate, flate(Hello)).withTable,
      onePage(page(contents = "[4 0 R 5 0 R]"))
        .stream(4, "/Filter /None", cut)
        .stream(5, Flate, flate(Hello))
        .withTable,
      onePage(page(resources = s"$Font /XObject <</X0 5 0 R>>"))
        .stream(4, "", bytes("/X0 Do\n" + Hello))
        .stream(5, s"/Type /XObject /Subtype /Form /BBox [0 0 600 900] $Flate", cut)
        .withTable,
      // packed once, though the filter is listed twice
      onePage(page()).stream(4, "/Filter [/FlateDecode /FlateDecode]", flate(Hello)).withTable
    )
    files.foreach { file =>
      val expected = byPdfBox(file)
      expected should (include("word1").or(include("hello")).and(not).include("word300"))
      TikaDocumentExtractor.extract(file, "x.pdf").map(_.text) shouldBe Right(expected.stripTrailing)
    }
  }

  private def metered(text: String): (MeteredRead, PdfMeter) = {
    val meter = new PdfMeter("a test", PdfSize(Long.MaxValue, Long.MaxValue))
    (new MeteredRead(new RandomAccessReadBuffer(bytes(text)), meter), meter)
  }

  "MeteredRead" should "count a token at each delimiter, and at what follows one or a space (#4422)" in {
    Seq("" -> 0, "  \n" -> 0, "[1 22 333]" -> 5, "<</A .1>>" -> 7, "()(a)" -> 5, "1 0 R" -> 3, "a\u0000b" -> 2)
      .foreach { case (text, tokens) =>
        val (read, meter) = metered(text)
        LazyList.continually(read.read()).takeWhile(_ >= 0).size shouldBe text.length
        withClue(s"'$text': ")(meter.held.tokens shouldBe tokens)
      }
  }

  it should "count a token for each read in bulk, and what is read twice once, unless it is gone back to (#4422)" in {
    val (read, meter) = metered("[1 2] [3 4]")
    (1 to 5).foreach(_ => read.read())
    read.rewind(3)
    (1 to 3).foreach(_ => read.read())
    meter.held.tokens shouldBe 4
    read.read(new Array[Byte](4), 0, 4) shouldBe 4
    meter.held.tokens shouldBe 5
    read.seek(0)
    (1 to 5).foreach(_ => read.read())
    meter.held.tokens shouldBe 9
    read.skip(3)
    read.read() shouldBe ' '
    read.read() shouldBe '4'
    meter.held.tokens shouldBe 10
  }

  it should "count the first token after what it skips, though it starts in the middle of a word (#4422)" in {
    val (read, meter) = metered("[1234]")
    (1 to 2).foreach(_ => read.read())
    meter.held.tokens shouldBe 2
    read.skip(1)
    read.read() shouldBe '3'
    meter.held.tokens shouldBe 3
  }
}
