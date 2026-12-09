package org.llm4s.rag.loader.internal

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.{ Charset, StandardCharsets }

class TextDecodingSpec extends AnyFlatSpec with Matchers {

  private def octets(values: Int*): Array[Byte] = values.map(_.toByte).toArray

  private val utf8Bom    = octets(0xef, 0xbb, 0xbf)
  private val utf16BeBom = octets(0xfe, 0xff)
  private val utf16LeBom = octets(0xff, 0xfe)

  private val sample = "hé€"

  /** An HTML page declaring windows-1252, whose body ends in `café` written in windows-1252. */
  private def windows1252Page(prefix: String = "<html><head>"): Array[Byte] =
    s"""$prefix<meta charset="windows-1252"></head><body>caf""".getBytes(StandardCharsets.ISO_8859_1) ++ octets(0xe9)

  "decode" should "read a UTF-16 big-endian byte-order mark and drop it" in {
    TextDecoding.decode(utf16BeBom ++ sample.getBytes(StandardCharsets.UTF_16BE), "text/plain") shouldBe sample
  }

  it should "read a UTF-16 little-endian byte-order mark and drop it" in {
    TextDecoding.decode(utf16LeBom ++ sample.getBytes(StandardCharsets.UTF_16LE), "text/plain") shouldBe sample
  }

  it should "let a byte-order mark win over a Content-Type that names another charset" in {
    val latin1 = "text/plain; charset=ISO-8859-1"
    TextDecoding.decode(utf8Bom ++ sample.getBytes(StandardCharsets.UTF_8), latin1) shouldBe sample
    TextDecoding.decode(utf16BeBom ++ sample.getBytes(StandardCharsets.UTF_16BE), latin1) shouldBe sample
    TextDecoding.decode(utf16LeBom ++ sample.getBytes(StandardCharsets.UTF_16LE), latin1) shouldBe sample
  }

  it should "let a Content-Type charset win over a <meta charset>" in {
    val page = """<html><head><meta charset="windows-1252"></head><body>café""".getBytes(StandardCharsets.UTF_8)
    TextDecoding.decode(page, "text/html; charset=UTF-8") should endWith("café")
  }

  it should "fall back to the <meta charset> when the Content-Type names an unknown charset" in {
    TextDecoding.decode(windows1252Page(), "text/html; charset=klingon") should endWith("café")
  }

  it should "fall back to UTF-8 when the Content-Type names an unknown charset and there is no <meta charset>" in {
    TextDecoding.decode("café".getBytes(StandardCharsets.UTF_8), "text/plain; charset=klingon") shouldBe "café"
  }

  it should "decode a body in the charset of a quoted Content-Type parameter" in {
    TextDecoding.decode("日本".getBytes("Shift_JIS"), "text/plain; charset=\"Shift_JIS\"") shouldBe "日本"
  }

  it should "treat application/xhtml+xml as HTML and read its <meta charset>" in {
    TextDecoding.decode(windows1252Page(), "application/xhtml+xml") should endWith("café")
  }

  it should "sniff an HTML document when the Content-Type is empty or null" in {
    TextDecoding.decode(windows1252Page("<!DOCTYPE html><html><head>"), null) should endWith("café")
    TextDecoding.decode(windows1252Page(), "") should endWith("café")
    TextDecoding.decode("café".getBytes(StandardCharsets.UTF_8), null) shouldBe "café"
  }

  it should "read a <meta charset> only within the first 2048 bytes" in {
    val tag     = "<meta charset=windows-1252"
    val opening = "<html><head>"
    // the charset name ends on byte 2048, so the whole declaration is inside the window
    val inside = (opening + " " * (2048 - opening.length - tag.length) + tag + "></head><body>caf")
      .getBytes(StandardCharsets.ISO_8859_1) ++ octets(0xe9)
    TextDecoding.decode(inside, "text/html") should endWith("café")

    val beyond = windows1252Page(opening + " " * 2048)
    TextDecoding.decode(beyond, "text/html") should endWith("caf\uFFFD")
  }

  it should "decode an empty body as the empty string on every branch" in {
    TextDecoding.decode(Array.emptyByteArray, "text/plain") shouldBe ""
    TextDecoding.decode(Array.emptyByteArray, "text/plain; charset=ISO-8859-1") shouldBe ""
    TextDecoding.decode(Array.emptyByteArray, "text/html") shouldBe ""
    TextDecoding.decode(Array.emptyByteArray, "") shouldBe ""
    TextDecoding.decode(Array.emptyByteArray, null) shouldBe ""
    TextDecoding.decode(utf8Bom, "text/plain") shouldBe ""
    TextDecoding.decode(utf16BeBom, "text/plain") shouldBe ""
    TextDecoding.decode(utf16LeBom, "text/plain") shouldBe ""
  }

  "charsetOf" should "return the charset a Content-Type names" in {
    TextDecoding.charsetOf("text/html; charset=UTF-8") shouldBe Some(StandardCharsets.UTF_8)
    TextDecoding.charsetOf("text/html; CHARSET=iso-8859-1") shouldBe Some(StandardCharsets.ISO_8859_1)
    TextDecoding.charsetOf("text/plain; charset=\"Shift_JIS\"") shouldBe Some(Charset.forName("Shift_JIS"))
  }

  it should "return None for no charset parameter, an unknown charset or a null Content-Type" in {
    TextDecoding.charsetOf("text/html") shouldBe None
    TextDecoding.charsetOf("text/plain; charset=klingon") shouldBe None
    TextDecoding.charsetOf(null) shouldBe None
  }
}
