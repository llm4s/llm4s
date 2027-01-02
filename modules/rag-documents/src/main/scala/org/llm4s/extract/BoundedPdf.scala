package org.llm4s.extract

import org.apache.pdfbox.cos.{
  COSArray,
  COSBase,
  COSDictionary,
  COSDocument,
  COSInputStream,
  COSName,
  COSObjectKey,
  COSStream,
  ICOSParser
}
import org.apache.pdfbox.filter.{ DecodeOptions, DecodeResult, Filter, FilterFactory, FlateFilterDecoderStream }
import org.apache.pdfbox.io.{
  IOUtils,
  NonSeekableRandomAccessReadInputStream,
  RandomAccessRead,
  RandomAccessReadBuffer,
  RandomAccessReadView
}
import org.apache.pdfbox.pdfparser.PDFParser
import org.apache.pdfbox.pdmodel.graphics.form.{ PDFormXObject, PDTransparencyGroup }
import org.apache.pdfbox.pdmodel.{ PDPage, PDResources }

import java.io.{ ByteArrayInputStream, FilterOutputStream, IOException, InputStream, OutputStream, SequenceInputStream }
import scala.jdk.CollectionConverters._
import scala.util.Try

/**
 * What PDFBox holds in memory for a PDF, or may: the bytes it unpacks, and the tokens it parses. Both count, because a
 * token of one or two bytes, such as `[]` or `.1`, becomes objects of up to about 90 bytes: a few megabytes of
 * unpacked text can hold gigabytes of them.
 */
final private[extract] case class PdfSize(bytes: Long, tokens: Long)

private[extract] object PdfSize {
  val Zero: PdfSize = PdfSize(0, 0)
}

/**
 * The most a PDF may take to read (#4422): `held`, by each part of it that PDFBox keeps in memory, and `unpacked`, the
 * bytes that it unpacks in all, each time that it does, which take time even when they are not kept.
 */
final private[extract] case class PdfLimits(held: PdfSize, unpacked: Long)

private[extract] object PdfLimits {

  /**
   * The limits for a PDF of `fileSize` bytes. Each is a base that leaves a small file free to be packed as tightly as
   * it likes, and a multiple of the file's size, so that a large document may unpack to a large one. Text, fonts and
   * objects deflate 2 to 5 times as a rule, and a file made of links, which are the most objects for the fewest bytes,
   * has about 1.3 tokens for each byte. A letterhead is drawn again on every page, so what is unpacked in all has far
   * more room: for a small file it is about ten seconds' worth.
   */
  def forFile(fileSize: Long): PdfLimits =
    PdfLimits(
      held = PdfSize(bytes = 32L * 1024 * 1024 + 10 * fileSize, tokens = 1000L * 1000 + 2 * fileSize),
      unpacked = 256L * 1024 * 1024 + 200 * fileSize
    )
}

/**
 * Counts what `part` of a PDF takes, its bytes towards the `whole` as well, and fails the read that would take either
 * past its limit, once `onRefusal` is told.
 */
final private[extract] class PdfMeter(
  part: String,
  limit: PdfSize,
  whole: Option[PdfMeter] = None,
  onRefusal: PdfMeter.TooMuch => Unit = _ => ()
) {
  private var bytes  = 0L
  private var tokens = 0L

  def addBytes(count: Long): Unit = {
    bytes += count
    if (bytes > limit.bytes) refuse(s"over ${limit.bytes} bytes unpacked for $part")
    whole.foreach(_.addBytes(count))
  }

  def addToken(): Unit = {
    tokens += 1
    if (tokens > limit.tokens) refuse(s"over ${limit.tokens} tokens for $part")
  }

  /** What is held now, to go back [[to]] once what is read from here on has been let go. */
  def held: PdfSize = PdfSize(bytes, tokens)

  def to(held: PdfSize): Unit = {
    bytes = held.bytes
    tokens = held.tokens
  }

  private def refuse(reason: String): Nothing = {
    val refusal = new PdfMeter.TooMuch(reason)
    onRefusal(refusal)
    throw refusal
  }
}

private[extract] object PdfMeter {

  /**
   * A PDF passed a limit. Control flow, as [[BoundedText.Full]]. Not an `IOException`, which is what PDFBox takes for
   * a damaged stream: it would leave the stream out and read on, and the text would be short without a word.
   */
  final class TooMuch(val reason: String) extends RuntimeException(reason, null, false, false)
}

/**
 * The limits on one PDF as it is read (#4422). What a file makes PDFBox hold is counted in parts, each for as long as
 * PDFBox holds it, and each with the same limit.
 */
final private[extract] class PdfMeters(limits: PdfLimits) {
  private var refused: Option[PdfMeter.TooMuch] = None

  /**
   * All that the PDF unpacks, each time that it does, and so about how long it takes to read. A page that names one
   * stream thousands of times, or forms that each draw another twice, would otherwise keep a thread busy for days from
   * a file of a few kilobytes.
   */
  val whole: PdfMeter =
    new PdfMeter("all its pages together", PdfSize(limits.unpacked, Long.MaxValue), onRefusal = refuse)

  /** The cross-reference table and the objects of object streams, which are kept until the document is closed. */
  val structure: PdfMeter = meter("its structure")

  /** Marked content begun and not ended, which the text stripper keeps from one page to the next. */
  val marked: PdfMeter = meter("marked content it does not end")

  private var resources = structure
  private var drawing   = structure

  /** What is unpacked now: the file's structure, or else the fonts and character maps of a page, let go with it. */
  def unpacking: PdfMeter = resources

  /**
   * What a page's content holds at once: the operands read since its last operator, and the graphics states it has
   * saved. Content is unpacked as it is read, so a page may draw far more than this.
   */
  def content: PdfMeter = drawing

  def forPage[A](number: Int)(read: => A): A = {
    drawing = meter(s"what page $number draws at once")
    counting(meter(s"the fonts and resources of page $number"))(read)
  }

  def forStructure[A](read: => A): A = counting(structure)(read)

  /** Why the PDF was refused, once it has been: PDFBox can go on after any exception, as when it measures a space. */
  def refusal: Option[PdfMeter.TooMuch] = refused

  private def refuse(refusal: PdfMeter.TooMuch): Unit = refused = Some(refusal)

  private def meter(part: String): PdfMeter = new PdfMeter(part, limits.held, Some(whole), refuse)

  private def counting[A](meter: PdfMeter)(read: => A): A = {
    val before = resources
    resources = meter
    val result = Try(read)
    resources = before
    result.get
  }
}

/**
 * A `PDFParser` whose document counts what its streams unpack to (#4422). A `COSDocument` makes every stream of its
 * PDF, the cross-reference streams included, which PDFBox unpacks before it returns the document: so none is missed.
 */
final private[extract] class BoundedPdfParser(content: Array[Byte], meters: PdfMeters)
    extends PDFParser(new RandomAccessReadBuffer(content)) {

  document = new BoundedCosDocument(this, meters)

  /** The objects of an object stream are kept with the document, even when a page is what first asks for one. */
  override protected def parseObjectStreamObject(objectStream: Long, key: COSObjectKey): COSBase =
    meters.forStructure(super.parseObjectStreamObject(objectStream, key))
}

final private class BoundedCosDocument(parser: ICOSParser, meters: PdfMeters)
    extends COSDocument(IOUtils.createMemoryOnlyStreamCache(), parser) {

  override def createCOSStream(dictionary: COSDictionary, start: Long, length: Long): COSStream = {
    val stream = new BoundedCosStream(parser.createRandomAccessReadView(start, length), meters)
    dictionary.forEach((key, value) => stream.setItem(key, value))
    stream.setKey(dictionary.getKey)
    stream
  }
}

/** A stream of the file, which counts what it unpacks to and what is parsed from that. */
final private class BoundedCosStream(data: RandomAccessReadView, meters: PdfMeters) extends COSStream(null, data) {

  override def createView(): RandomAccessRead = {
    val meter = meters.unpacking
    new MeteredRead(unpacked(DecodeOptions.DEFAULT, meter).getOrElse(super.createView()), meter)
  }

  override def createInputStream(options: DecodeOptions): COSInputStream =
    unpacked(options, meters.unpacking).fold(super.createInputStream(options)) { bytes =>
      // only a COSStream can make a COSInputStream: here one with no filter, over the unpacked bytes
      new COSStream(null, new RandomAccessReadView(bytes, 0, bytes.length)).createInputStream()
    }

  /** What the filters make of the data. None without a filter: the data is then read as it is, and counted so. */
  private def unpacked(options: DecodeOptions, meter: PdfMeter): Option[RandomAccessRead] =
    filters match {
      case Nil =>
        meter.addBytes(data.length)
        None
      case filters =>
        // PDFBox leaves out a filter listed twice, but could not tell two that are each wrapped
        val metered = filters.distinct.map(filter => new MeteredFilter(filter, meter): Filter)
        Some(Filter.decode(createRawInputStream(), metered.asJava, this, options, null))
    }

  private def filters: List[Filter] = getFilters match {
    case name: COSName   => List(filter(name))
    case names: COSArray => names.asScala.toList.map(filter)
    case _               => Nil
  }

  /**
   * The filter named `name`. An image codec is not one here: it makes an image as large as its data or parameters say
   * it is, whatever they hold, and text extraction draws no image. A stream packed with one is left out, as PDFBox
   * leaves out a stream with a filter it does not know.
   */
  private def filter(name: COSBase): Filter = name match {
    case codec: COSName if BoundedCosStream.ImageCodecs(codec) =>
      throw new IOException(s"${codec.getName} is for images")
    case known: COSName => FilterFactory.INSTANCE.getFilter(known)
    case other          => throw new IOException(s"Forbidden type in filter array: $other")
  }
}

private object BoundedCosStream {
  private val ImageCodecs: Set[COSName] = Set(
    COSName.DCT_DECODE,
    COSName.DCT_DECODE_ABBREVIATION,
    COSName.CCITTFAX_DECODE,
    COSName.CCITTFAX_DECODE_ABBREVIATION,
    COSName.JPX_DECODE,
    COSName.JBIG2_DECODE
  )
}

/** `filter`, with the bytes it makes counted as it makes them. */
final private class MeteredFilter(filter: Filter, meter: PdfMeter) extends Filter {

  override def decode(encoded: InputStream, decoded: OutputStream, stream: COSDictionary, index: Int): DecodeResult = {
    meter.addBytes(predictorRows(getDecodeParams(stream, index)))
    val counted = new FilterOutputStream(decoded) {
      override def write(byte: Int): Unit = {
        meter.addBytes(1)
        out.write(byte)
      }
      override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = {
        meter.addBytes(length)
        out.write(bytes, offset, length)
      }
    }
    filter.decode(encoded, counted, stream, index)
  }

  /** The two rows a predictor keeps, as long as the parameters say, whatever the data: worked out as PDFBox does. */
  private def predictorRows(parameters: COSDictionary): Long =
    if (parameters.getInt(COSName.PREDICTOR) <= 1) 0L
    else {
      val bits = math.min(parameters.getInt(COSName.COLORS, 1), 32) * parameters.getInt(COSName.BITS_PER_COMPONENT, 8)
      2L * math.max(0, (parameters.getInt(COSName.COLUMNS, 1) * bits + 7) / 8)
    }

  override protected def encode(input: InputStream, encoded: OutputStream, parameters: COSDictionary): Unit =
    throw new UnsupportedOperationException("a PDF is only read here")
}

/**
 * `in`, with the tokens read from it counted, and its bytes too when `countBytes`. A token starts at a delimiter, or
 * at what follows one or a space; text in a string or a comment is counted as if it were outside, so the count is never
 * too low. A parser that reads in bulk, as the one for cross-reference entries does, takes a token with each read. What
 * a parser steps back over is not counted again.
 */
final private class MeteredRead(in: RandomAccessRead, meter: PdfMeter, countBytes: Boolean = false)
    extends RandomAccessRead {
  private var position = 0L
  private var counted  = 0L   // all before here has been
  private var apart    = true // the last byte counted ended a token

  override def read(): Int = {
    val byte = in.read()
    if (byte >= 0) {
      if (position >= counted) {
        counted = position + 1
        if (countBytes) meter.addBytes(1)
        val delimiter = MeteredRead.isDelimiter(byte)
        val space     = MeteredRead.isSpace(byte)
        if (delimiter || (apart && !space)) meter.addToken()
        apart = delimiter || space
      }
      position += 1
    }
    byte
  }

  override def read(bytes: Array[Byte], offset: Int, length: Int): Int = {
    val count = in.read(bytes, offset, length)
    if (count > 0) {
      position += count
      if (position > counted) {
        meter.addToken()
        if (countBytes) meter.addBytes(position - counted)
        counted = position
      }
    }
    count
  }

  override def rewind(count: Int): Unit = {
    in.rewind(count)
    position -= count
  }

  override def skip(count: Int): Unit = {
    in.skip(count)
    position += count
    apart = true
  }

  /** A parser that goes back to a place, rather than stepping back, makes its objects again. */
  override def seek(to: Long): Unit = {
    in.seek(to)
    position = to
    counted = math.min(counted, to)
    apart = true
  }

  override def getPosition(): Long                                         = in.getPosition()
  override def length(): Long                                              = in.length()
  override def peek(): Int                                                 = in.peek()
  override def available(): Int                                            = in.available()
  override def isEOF(): Boolean                                            = in.isEOF()
  override def isClosed(): Boolean                                         = in.isClosed()
  override def createView(start: Long, length: Long): RandomAccessReadView = in.createView(start, length)
  override def close(): Unit                                               = in.close()
}

private object MeteredRead {
  private def isSpace(byte: Int): Boolean = byte match {
    case ' ' | '\n' | '\r' | '\t' | '\f' | 0 => true
    case _                                   => false
  }

  private def isDelimiter(byte: Int): Boolean = byte match {
    case '[' | ']' | '(' | ')' | '<' | '>' | '/' | '%' | '{' | '}' => true
    case _                                                         => false
  }
}

/**
 * The content of a page, a form or a transparency group, unpacked as it is read (#4422). PDFBox does so only for a
 * page with one content stream whose filter is Flate, and unpacks any other into memory first.
 */
private[extract] object PdfContent {

  def ofPage(page: PDPage, meters: PdfMeters): PDPage = new PDPage(page.getCOSObject) {
    // those of the page itself, which share the document's cache of fonts
    override def getResources: PDResources = page.getResources
    override def getContentsForStreamParsing: RandomAccessRead =
      read(
        getCOSObject.getDictionaryObject(COSName.CONTENTS) match {
          case stream: COSStream => Seq(stream)
          case streams: COSArray =>
            (0 until streams.size).map(streams.getObject).collect { case part: COSStream => part }
          case _ => Nil
        },
        meters
      )
  }

  def ofForm(form: PDFormXObject, meters: PdfMeters): PDFormXObject = new PDFormXObject(form.getCOSObject) {
    override def getResources: PDResources                     = form.getResources
    override def getContentsForStreamParsing: RandomAccessRead = read(Seq(getCOSObject), meters)
  }

  def ofGroup(group: PDTransparencyGroup, meters: PdfMeters): PDTransparencyGroup =
    new PDTransparencyGroup(group.getCOSObject, null) {
      override def getResources: PDResources                     = group.getResources
      override def getContentsForStreamParsing: RandomAccessRead = read(Seq(getCOSObject), meters)
    }

  /** `streams` as one, a line break after each, as PDFBox joins them: each is opened when the one before it ends. */
  private def read(streams: Seq[COSStream], meters: PdfMeters): RandomAccessRead = {
    val parts = streams.iterator.flatMap { stream =>
      Iterator(open(stream, meters), new ByteArrayInputStream(Array[Byte]('\n')))
    }
    val whole = new NonSeekableRandomAccessReadInputStream(new SequenceInputStream(parts.asJavaEnumeration))
    new MeteredRead(whole, meters.content, countBytes = true)
  }

  // what opening a stream counts for, as it takes about the time of reading this many bytes: a form drawn again and
  // again may be a short one
  private val OpeningBytes = 256

  /** `stream` unpacked. One that cannot be is left out, as PDFBox leaves it out. */
  private def open(stream: COSStream, meters: PdfMeters): InputStream =
    Try {
      meters.whole.addBytes(OpeningBytes)
      stream.getFilters match {
        case null                     => stream.createRawInputStream()
        case _ if isFlateOnly(stream) => new FlateFilterDecoderStream(stream.createRawInputStream())
        case _                        => stream.createInputStream()
      }
    }.recover { case _: IOException => InputStream.nullInputStream() }.get

  private def isFlateOnly(stream: COSStream): Boolean = {
    val filter = stream.getFilters match {
      case one: COSArray if one.size == 1 => one.get(0)
      case other                          => other
    }
    (filter == COSName.FLATE_DECODE || filter == COSName.FLATE_DECODE_ABBREVIATION) &&
    !stream.containsKey(COSName.DECODE_PARMS) && !stream.containsKey(COSName.DP)
  }
}
