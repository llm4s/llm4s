package org.llm4s.schema.zioschema.guide

import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ Conversation, UserMessage }
import org.llm4s.schema.SchemaOf
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.toolapi.{ ToolCallError, ToolFunction }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path, Paths }

/**
 * The code of the "Types with a zio-schema Schema" section of `docs/guide/structured-output.md`, compiled and run.
 *
 * The section's `scala` block must appear in this file word for word (the first spec below checks it, ignoring
 * whitespace and the imports this file has at its top), its `json` block must be the properties of the schema that is
 * sent, and its `sbt` block must name this module's artifact. `StructuredOutputGuideSpec` in core checks the rest of
 * the page.
 */
@org.llm4s.tags.DocsSpec
class ZioSchemaGuideSpec extends AnyFlatSpec with Matchers {

  object Section {
    import org.llm4s.schema.{ completeStructuredOf, Tool }
    import org.llm4s.schema.zioschema.given
    import zio.schema.{ DeriveSchema, Schema }
    import zio.schema.annotation.{ description, validate }
    import zio.schema.validation.Validation

    @description("A product review")
    case class Review(
      @description("Short headline") @validate(Validation.minLength(1) && Validation.maxLength(80)) title: String,
      @description("Stars") @validate(Validation.between(1, 5)) rating: Int,
      @description("Topics") tags: List[String]
    )
    object Review { given Schema[Review] = DeriveSchema.gen }

    def review(client: LLMClient, conversation: Conversation): Result[Review] =
      client.completeStructuredOf[Review](conversation)

    val publish: Result[ToolFunction[String]] =
      Tool.of[Review, String]("publish_review", "Publishes a review")(r => Right(s"Published ${r.title}"))

    def schema: ujson.Value = SchemaOf[Review].toJsonSchema()
  }

  // ---- The section, read from the repository

  private val root: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(dir => Files.exists(dir.resolve("docs/guide/structured-output.md")))
      .getOrElse(fail("docs/guide/structured-output.md was not found in this directory or above it"))

  private val section = {
    val full  = Files.readString(root.resolve("docs/guide/structured-output.md"))
    val start = full.indexOf("\n## 11. Types with a zio-schema Schema\n")
    val end   = full.indexOf("\n## ", start + 1)
    if (start < 0 || end < 0) fail("docs/guide/structured-output.md has no section 11 before another")
    full.substring(start, end)
  }

  private val thisSource =
    Files.readString(
      root.resolve("modules/zio-schema/src/test/scala/org/llm4s/schema/zioschema/guide/ZioSchemaGuideSpec.scala")
    )

  private def blocks(language: String): List[String] =
    ("(?s)```" + language + "\n(.*?)```").r.findAllMatchIn(section).map(_.group(1)).toList

  private def squash(text: String): String = text.replaceAll("\\s+", " ").trim

  private val conversation = Conversation(Seq(UserMessage("Review the kettle.")))

  "The section's Scala block" should "appear in this spec word for word" in {
    val scalaBlocks = blocks("scala")
    scalaBlocks should have size 1
    val (imports, code) = scalaBlocks.head.linesIterator.toList.partition(_.startsWith("import "))
    squash(thisSource) should include(squash(code.mkString("\n")))
    imports.filter(line => line.contains("zio") || line.contains("org.llm4s.schema.")).foreach { line =>
      thisSource should include(line)
    }
  }

  it should "be matched by an sbt block that names the artifact the build publishes" in {
    blocks("sbt").map(squash) shouldBe List(
      """libraryDependencies += "org.llm4s" %% "llm4s-zio-schema" % "{{ site.data.project.latest_release }}""""
    )
  }

  "The section's schema" should "be the properties sent for Review" in {
    val printed = blocks("json")
    printed should have size 1
    ujson.write(Section.schema("properties")) shouldBe ujson.write(ujson.read(printed.head))
  }

  "The review of the section" should "decode a reply in bounds and refuse one out of bounds, naming the bound" in {
    val ok = ScriptedLLMClient.always(Reply.text("""{"title":"Good","rating":5,"tags":["kettle"]}"""))
    Section.review(ok, conversation).map(_.rating) shouldBe Right(5)
    val tooHigh = ScriptedLLMClient.always(Reply.text("""{"title":"Good","rating":7,"tags":["kettle"]}"""))
    Section.review(tooHigh, conversation).left.map(_.message) match {
      case Left(message) => message should include("$['rating']: 7 must be at least 1 and at most 5")
      case other         => fail(s"expected a Left, got $other")
    }
    section.replaceAll("\\s+", " ") should include("`$['rating']: 7 must be at least 1 and at most 5`")
  }

  "The tool of the section" should "run in bounds and report the field out of bounds" in {
    val tool = Section.publish.fold(e => fail(e.message), identity)
    val good = ujson.Obj("title" -> "Good", "rating" -> 5, "tags" -> ujson.Arr("kettle"))
    tool.execute(good) shouldBe Right(ujson.Str("Published Good"))
    tool.execute(ujson.Obj("title" -> "Good", "rating" -> 0, "tags" -> ujson.Arr())) match {
      case Left(error @ ToolCallError.InvalidArguments("publish_review", List(_))) =>
        error.message should include("rating")
      case other => fail(s"expected the tool's error, got $other")
    }
  }
}
