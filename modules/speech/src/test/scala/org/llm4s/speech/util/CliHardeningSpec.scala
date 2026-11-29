package org.llm4s.speech.util

import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.speech.tts.{ Tacotron2TextToSpeech, TTSOptions }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * The speech CLIs (#3145): exit codes, timeouts, temp files and option-like text. The CLI is a Java single-file
 * program run by the test JVM, so the spec behaves the same on Linux, macOS and Windows.
 */
class CliHardeningSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val javaBin: String = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java"

  private val dir: Path = Files.createTempDirectory("llm4s-cli-spec")

  /**
   * A fake Tacotron2 CLI. `ok` writes a 4-sample WAV to `--out=`; `fail` writes one and exits 3 with a stderr line;
   * `sleep` waits a minute. Every mode records its arguments, one per line, to the file given after the mode.
   */
  private val fake: Path = Files.writeString(
    dir.resolve("FakeTts.java"),
    """import java.nio.file.*; import java.util.*;
      |public class FakeTts {
      |  public static void main(String[] a) throws Exception {
      |    Files.write(Paths.get(a[1]), Arrays.asList(a));
      |    String out = null;
      |    for (String s : a) if (s.startsWith("--out=")) out = s.substring(6);
      |    if (a[0].equals("sleep")) { Thread.sleep(60000); return; }
      |    byte[] h = new byte[44 + 8];
      |    java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN);
      |    b.put("RIFF".getBytes()).putInt(36 + 8).put("WAVE".getBytes()).put("fmt ".getBytes()).putInt(16)
      |     .putShort((short) 1).putShort((short) 1).putInt(16000).putInt(32000).putShort((short) 2).putShort((short) 16)
      |     .put("data".getBytes()).putInt(8);
      |    Files.write(Paths.get(out), h);
      |    if (a[0].equals("fail")) { System.err.println("model weights missing"); System.exit(3); }
      |  }
      |}
      |""".stripMargin,
    StandardCharsets.UTF_8
  )

  private def tts(mode: String, timeout: FiniteDuration = 2.minutes): (Tacotron2TextToSpeech, Path) = {
    val argsFile = Files.createTempFile(dir, "args", ".txt")
    new Tacotron2TextToSpeech(Seq(javaBin, fake.toString, mode, argsFile.toString), timeout) -> argsFile
  }

  private def outPath(argsFile: Path): Path =
    Path.of(Files.readAllLines(argsFile).asScala.find(_.startsWith("--out=")).get.stripPrefix("--out="))

  "Tacotron2TextToSpeech" should "return the CLI's audio and delete its temporary file" in {
    val (engine, argsFile) = tts("ok")
    engine.synthesize("hello").value.data.length shouldBe 8
    Files.exists(outPath(argsFile)) shouldBe false
  }

  it should "report a non-zero exit with its code and stderr, even when audio was written, and delete the file" in {
    val (engine, argsFile) = tts("fail")
    val error              = engine.synthesize("hello").left.value
    error shouldBe a[ProcessingError]
    error.message should include("exited with code 3")
    error.message should include("model weights missing")
    Files.exists(outPath(argsFile)) shouldBe false
  }

  it should "pass text starting with '-' as a value, never as an option" in {
    val (engine, argsFile) = tts("ok")
    engine.synthesize("-v --help", TTSOptions(voice = Some("--x"))).isRight shouldBe true
    val args = Files.readAllLines(argsFile).asScala
    args should contain("--text=-v --help")
    args should contain("--voice=--x")
    args.find(_.startsWith("--out=")).map(a => Path.of(a.stripPrefix("--out=")).isAbsolute) shouldBe Some(true)
  }

  it should "refuse empty text before running the CLI" in {
    val (engine, argsFile) = tts("ok")
    engine.synthesize("   ").left.value shouldBe a[ValidationError]
    Files.size(argsFile) shouldBe 0L
  }

  it should "stop a CLI that outlives its timeout" in {
    val (engine, _) = tts("sleep", 5.seconds)
    val started     = System.nanoTime()
    engine.synthesize("hello").left.value.message should include("did not finish within 5 seconds")
    (System.nanoTime() - started).nanos should be < 50.seconds
  }

  "CommandRuns.run" should "return the exit code and stderr tail, and a missing program as an IOException" in {
    val completed = CommandRuns.run(Seq(javaBin, "--no-such-option"), 1.minute).value
    completed.exitCode should not be 0
    completed.stderrTail should not be empty
    CommandRuns.run(Seq("llm4s-no-such-program-xyz"), 1.minute).left.value shouldBe a[java.io.IOException]
  }
}
