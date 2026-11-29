package org.llm4s.toolapi.builtin.filesystem

import org.llm4s.toolapi.{ SafeParameterExtractor, ToolHandlerError }
import org.scalatest.{ BeforeAndAfterEach, EitherValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import scala.jdk.CollectionConverters._
import scala.util.{ Try, Using }

/**
 * #3056: `read_file` reads at most its limit, from the checked file, and refuses `max_lines < 1`; `file_info`
 * describes the resolved location. #3065: `start_line` pages a file larger than the limit.
 */
class ReadFileBoundsSpec extends AnyFlatSpec with Matchers with EitherValues with BeforeAndAfterEach {

  private var dir: Path = scala.compiletime.uninitialized

  override def beforeEach(): Unit = {
    super.beforeEach()
    dir = Files.createTempDirectory("llm4s-read-bounds-").toRealPath()
  }

  override def afterEach(): Unit = {
    Using.resource(Files.walk(dir))(_.iterator().asScala.toList.reverse.foreach(p => Files.deleteIfExists(p)))
    super.afterEach()
  }

  private def config(maxFileSize: Long = 1024 * 1024, follow: Boolean = false) =
    FileConfig(
      maxFileSize = maxFileSize,
      allowedPaths = Some(Seq(dir.toString)),
      blockedPaths = Seq.empty,
      followSymlinks = follow
    )

  private def read(config: FileConfig, params: (String, ujson.Value)*): Either[ToolHandlerError, ReadFileResult] =
    ReadFileTool
      .createSafe(config)
      .fold(e => fail(e.formatted), _.handler(SafeParameterExtractor(ujson.Obj.from(params))))

  private def info(config: FileConfig, path: Path): Either[ToolHandlerError, FileInfoResult] =
    FileInfoTool
      .createSafe(config)
      .fold(e => fail(e.formatted), _.handler(SafeParameterExtractor(ujson.Obj("path" -> path.toString))))

  private def lines(n: Int): String = (1 to n).map(i => s"line $i").mkString("\n")

  private def symlink(link: Path, target: Path): Path =
    Try(Files.createSymbolicLink(link, target)).getOrElse(cancel("symbolic links are not available"))

  "LineScan" should "split lines as Files.readAllLines does" in {
    val text = "a\r\nb\rc\n\nd\n"
    val file = Files.writeString(dir.resolve("mixed.txt"), text)
    val scan = ReadFileTool.LineScan
      .scan(
        new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)),
        StandardCharsets.UTF_8,
        1,
        None,
        1000,
        true
      )
    scan.content shouldBe Files.readAllLines(file).asScala.toSeq
    scan.lines shouldBe 5
    scan.truncated shouldBe false
  }

  it should "refuse more bytes than the limit when the whole file is read, whatever size was reported (#3056)" in {
    val bytes = ("x" * 100).getBytes(StandardCharsets.UTF_8)
    val scan  = ReadFileTool.LineScan.scan(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8, 1, None, 10, true)
    scan.tooLarge shouldBe true
  }

  "read_file" should "refuse max_lines and start_line below 1 (#3056)" in {
    val file = Files.writeString(dir.resolve("a.txt"), lines(3))
    read(config(), "path" -> file.toString, "max_lines" -> 0).left.value.message should include("at least 1")
    read(config(), "path" -> file.toString, "start_line" -> 0).left.value.message should include("at least 1")
  }

  it should "read a page of lines from start_line (#3065)" in {
    val file   = Files.writeString(dir.resolve("a.txt"), lines(10))
    val result = read(config(), "path" -> file.toString, "start_line" -> 4, "max_lines" -> 2).value
    result.content shouldBe "line 4\nline 5"
    result.lines shouldBe 10
    result.truncated shouldBe true
  }

  it should "read to the end from start_line (#3065)" in {
    val file   = Files.writeString(dir.resolve("a.txt"), lines(5))
    val result = read(config(), "path" -> file.toString, "start_line" -> 4).value
    result.content shouldBe "line 4\nline 5"
    result.truncated shouldBe false
  }

  it should "refuse a start_line past the end of the file (#3065)" in {
    val file = Files.writeString(dir.resolve("a.txt"), lines(3))
    read(config(), "path" -> file.toString, "start_line" -> 9).left.value.message should include("past the end")
  }

  it should "read a page of a file larger than maxFileSize, and refuse the whole file (#3065)" in {
    val file = Files.writeString(dir.resolve("big.txt"), lines(2000))
    val cfg  = config(maxFileSize = 1024)

    read(cfg, "path" -> file.toString).left.value.message should include("too large")
    val page = read(cfg, "path" -> file.toString, "start_line" -> 1500, "max_lines" -> 3).value
    page.content shouldBe "line 1500\nline 1501\nline 1502"
    page.truncated shouldBe true
  }

  it should "cut a page at maxFileSize characters (#3065)" in {
    val file = Files.writeString(dir.resolve("long.txt"), "y" * 5000)
    val page = read(config(maxFileSize = 100), "path" -> file.toString, "max_lines" -> 1).value
    page.content.length shouldBe 100
    page.truncated shouldBe true
  }

  it should "say a file is not valid in the encoding rather than only fail (#3056)" in {
    val file = Files.write(dir.resolve("bin.dat"), Array[Byte](0xc3.toByte, 0x28))
    read(config(), "path" -> file.toString).left.value.message should include("not valid UTF-8")
  }

  it should "say why a linked file is refused when links are not followed (#3056)" in {
    val target = Files.writeString(dir.resolve("t.txt"), "t")
    val link   = symlink(dir.resolve("l.txt"), target)
    read(config(), "path" -> link.toString).left.value.message should include("symbolic link")
    read(config(follow = true), "path" -> link.toString).value.content shouldBe "t"
  }

  "file_info" should "describe a link itself when links are not followed, and say it is one (#3056)" in {
    val target = Files.writeString(dir.resolve("t.txt"), "content")
    val link   = symlink(dir.resolve("l.txt"), target)

    val unfollowed = info(config(), link).value
    unfollowed.exists shouldBe true
    unfollowed.isSymlink shouldBe true
    unfollowed.isFile shouldBe false
    unfollowed.isReadable shouldBe false

    val followed = info(config(follow = true), link).value
    followed.isSymlink shouldBe true
    followed.isFile shouldBe true
    followed.size shouldBe 7L
    followed.isReadable shouldBe true
  }

  it should "report a missing path, and one under a regular file, as not existing" in {
    val file = Files.writeString(dir.resolve("f.txt"), "f")
    info(config(), dir.resolve("missing")).value.exists shouldBe false
    info(config(), file.resolve("under")).value.exists shouldBe false
  }

  "read_file with start_line" should "bound a file of empty lines by maxFileSize too (#3056)" in {
    val file = Files.write(dir.resolve("newlines.txt"), Array.fill[Byte](200000)('\n'.toByte))
    val page = read(config(maxFileSize = 1000), "path" -> file.toString, "start_line" -> 1).value
    page.content.length should be <= 1000
    page.lines should be < 2000
    page.truncated shouldBe true
  }

  it should "keep a last line without a terminator at exactly the limit (#3056)" in {
    val bare       = Files.writeString(dir.resolve("bare.txt"), "abc")
    val bareResult = read(config(maxFileSize = 3), "path" -> bare.toString).value
    bareResult.content shouldBe "abc"
    bareResult.lines shouldBe 1
    val paged = read(config(maxFileSize = 3), "path" -> bare.toString, "start_line" -> 1).value
    paged.content shouldBe "abc"
    paged.truncated shouldBe false
    val terminated = Files.writeString(dir.resolve("terminated.txt"), "ab\n")
    val termResult = read(config(maxFileSize = 3), "path" -> terminated.toString).value
    termResult.content shouldBe "ab"
    termResult.lines shouldBe 1
  }

  it should "never cut a page inside a surrogate pair (#3056)" in {
    val file = Files.writeString(dir.resolve("emoji.txt"), "😀😀")
    val page = read(config(maxFileSize = 3), "path" -> file.toString, "max_lines" -> 1).value
    page.content shouldBe "😀"
    page.truncated shouldBe true
    page.content.exists(Character.isSurrogate) shouldBe true
    Character.isHighSurrogate(page.content.last) shouldBe false
  }

  it should "read with max_lines = Int.MaxValue, whatever start_line (#3056)" in {
    val file = Files.writeString(dir.resolve("small.txt"), lines(3))
    read(config(), "path" -> file.toString, "max_lines" -> Int.MaxValue).value.content shouldBe lines(3)
    read(config(), "path" -> file.toString, "start_line" -> 2, "max_lines" -> Int.MaxValue).value.content shouldBe
      "line 2\nline 3"
  }
}
