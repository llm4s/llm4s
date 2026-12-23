package org.llm4s.http

import org.llm4s.http.MultipartPart.{ Content, FilePart, TextField }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Paths
import scala.concurrent.duration.*

/**
 * The setters of [[MultipartPart]] and [[HttpClientOptions]] (#3902): each is checked against `apply` with only its
 * field changed. Byte content compares by reference as a case-class field, so one array is shared where parts are
 * compared whole, and contents are compared with `toSeq`.
 */
class HttpOptionTypesSpec extends AnyFlatSpec with Matchers {

  private val audio = Paths.get("audio.wav")
  private val other = Paths.get("other.wav")
  private val bytes = "{\"a\":1}".getBytes(UTF_8)

  "TextField's setters" should "change their own field and nothing else" in {
    val field = TextField("model", "whisper-1")
    field.withName("language") shouldBe TextField("language", "whisper-1")
    field.withValue("gpt-4o-transcribe") shouldBe TextField("model", "gpt-4o-transcribe")
  }

  "FilePart.apply and ofBytes" should "default the content type to application/octet-stream" in {
    FilePart.DefaultContentType shouldBe "application/octet-stream"
    FilePart("file", audio, "audio.wav").contentType shouldBe FilePart.DefaultContentType
    FilePart.ofBytes("file", bytes, "data.json").contentType shouldBe FilePart.DefaultContentType
  }

  "FilePart's setters" should "change their own field and nothing else" in {
    val part = FilePart("file", audio, "audio.wav", "audio/wav")
    part.withName("upload") shouldBe FilePart("upload", audio, "audio.wav", "audio/wav")
    part.withFilename("speech.wav") shouldBe FilePart("file", audio, "speech.wav", "audio/wav")
    part.withContentType("audio/x-wav") shouldBe FilePart("file", audio, "audio.wav", "audio/x-wav")
    part.withPath(other) shouldBe FilePart("file", other, "audio.wav", "audio/wav")
    part.withContent(Content.File(other)) shouldBe FilePart("file", other, "audio.wav", "audio/wav")
    part.withBytes(bytes) shouldBe FilePart.ofBytes("file", bytes, "audio.wav", "audio/wav")
  }

  "withPath and withBytes" should "switch the content's kind, whichever kind the part had" in {
    val onDisk   = FilePart("file", audio, "audio.wav")
    val inMemory = onDisk.withBytes(bytes)
    inMemory.content match {
      case b: Content.Bytes => b.bytes.toSeq shouldBe bytes.toSeq
      case other            => fail(s"expected bytes, got $other")
    }
    inMemory.withPath(other).content shouldBe Content.File(other)
    val replaced = "{\"b\":2}".getBytes(UTF_8)
    inMemory.withBytes(replaced).content match {
      case b: Content.Bytes => b.bytes.toSeq shouldBe replaced.toSeq
      case other            => fail(s"expected bytes, got $other")
    }
    (inMemory.name, inMemory.filename, inMemory.contentType) shouldBe ((
      onDisk.name,
      onDisk.filename,
      onDisk.contentType
    ))
  }

  "HttpClientOptions.default" should "equal HttpClientOptions(), with the default network and no connect timeout" in {
    HttpClientOptions.default shouldBe HttpClientOptions()
    HttpClientOptions.default.network shouldBe HttpNetworkSettings.default
    HttpClientOptions.default.connectTimeout shouldBe None
  }

  "HttpClientOptions' setters" should "change their own field and nothing else" in {
    val proxied = HttpNetworkSettings(proxy = Some(HttpProxy("proxy.internal", 3128)))
    val options = HttpClientOptions.default
    options.withNetwork(proxied) shouldBe HttpClientOptions(network = proxied)
    options.withConnectTimeout(5.seconds) shouldBe HttpClientOptions(connectTimeout = Some(5.seconds))
    options.withConnectTimeout(5.seconds) shouldBe options.withConnectTimeout(Some(5.seconds))
    options.withConnectTimeout(5.seconds).withNetwork(proxied) shouldBe HttpClientOptions(proxied, Some(5.seconds))
  }

  "withConnectTimeout(None)" should "clear the connect timeout and keep the network" in {
    val proxied = HttpNetworkSettings(proxy = Some(HttpProxy("proxy.internal", 3128)))
    HttpClientOptions(proxied, Some(5.seconds)).withConnectTimeout(None) shouldBe HttpClientOptions(network = proxied)
  }

  "The constructors and copy" should "stay private" in {
    assertDoesNotCompile("new TextField(\"a\", \"b\")")
    assertDoesNotCompile("TextField(\"a\", \"b\").copy(value = \"c\")")
    assertDoesNotCompile("new FilePart(\"file\", Content.File(audio), \"a.wav\", \"audio/wav\")")
    assertDoesNotCompile("FilePart(\"file\", audio, \"a.wav\").copy(filename = \"b.wav\")")
    assertDoesNotCompile("new HttpClientOptions(HttpNetworkSettings.default, None)")
    assertDoesNotCompile("HttpClientOptions.default.copy(connectTimeout = None)")
  }
}
