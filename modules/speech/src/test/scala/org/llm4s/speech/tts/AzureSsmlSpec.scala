package org.llm4s.speech.tts

import org.llm4s.speech.tts.provider.AzureTTSClient
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.w3c.dom.{ Document, Element }

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import javax.xml.parsers.DocumentBuilderFactory

/** The SSML AzureTTSClient sends is well-formed XML 1.0 whatever the text holds (#3973). */
class AzureSsmlSpec extends AnyFlatSpec with Matchers {

  private def parse(ssml: String): Document =
    DocumentBuilderFactory
      .newInstance()
      .newDocumentBuilder()
      .parse(
        new ByteArrayInputStream(ssml.getBytes(StandardCharsets.UTF_8))
      )

  private def spoken(ssml: String): String = parse(ssml).getDocumentElement.getTextContent

  private def voiceName(ssml: String): String =
    parse(ssml).getElementsByTagName("voice").item(0).asInstanceOf[Element].getAttribute("name")

  "AzureTTSClient.ssml" should "be well-formed XML when the text holds characters XML 1.0 cannot hold" in {
    // The vertical tab Word writes for a manual line break, NUL, ESC, BEL, U+FFFE, U+FFFF and a lone surrogate.
    val text = "one\u000Btwo\u0000three\u001Bfour\u0007five\uFFFEsix\uFFFFseven\uD800eight"
    spoken(AzureTTSClient.ssml(text, "en-US-JennyNeural", TTSOptions())) shouldBe
      "one two three four five six seven eight"
  }

  it should "stay well-formed with such a character inside prosody" in {
    val ssml = AzureTTSClient.ssml("line\u000Bbreak", "en-US-JennyNeural", TTSOptions(speakingRate = Some(1.1)))
    spoken(ssml) shouldBe "line break"
  }

  it should "keep tab, newline, carriage return and a supplementary character such as an emoji" in {
    val text = "a\tb\nc\rd \uD83D\uDE00 e"
    // An XML parser reads a literal CR as LF (end-of-line handling); the character itself is not dropped.
    spoken(AzureTTSClient.ssml(text, "en-US-JennyNeural", TTSOptions())) shouldBe "a\tb\nc\nd \uD83D\uDE00 e"
  }

  it should "still escape markup, so the text reads back as written" in {
    val text = "<b>Tom & Jerry's \"show\"</b>"
    spoken(AzureTTSClient.ssml(text, "en-US-JennyNeural", TTSOptions())) shouldBe text
  }

  it should "keep a voice name with a control character a well-formed attribute" in {
    voiceName(AzureTTSClient.ssml("hi", "en-US-Jenny\u0001Neural", TTSOptions())) shouldBe "en-US-Jenny Neural"
  }
}
