package org.llm4s.agent.harness

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * [[Skill]]'s setters each rebuild the record positionally (#3903), and `name` and `description` are both `String`s, so
 * a swapped argument would compile. Every field of the starting skill is set, and each setter gets a value no other
 * field holds, so a setter that writes the wrong field, or keeps the old value, fails.
 */
class SkillRecordSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val path      = VPath("/skills/pdf-forms/SKILL.md").value
  private val otherPath = VPath("/skills/csv-tools/SKILL.md").value
  private val tools     = Vector("read_file", "write_file")
  private val metadata  = Map("author" -> "llm4s", "version" -> "1")

  private def skill(
    name: String = "pdf-forms",
    description: String = "Fill in PDF forms",
    path: VPath = path,
    allowedTools: Vector[String] = tools,
    license: Option[String] = Some("Apache-2.0"),
    metadata: Map[String, String] = metadata
  ): Skill = Skill(name, description, path, allowedTools, license, metadata)

  private val full = skill()

  "Skill.apply" should "default to no allowed tools, no licence and no metadata" in {
    val bare = Skill("pdf-forms", "Fill in PDF forms", path)
    bare.allowedTools shouldBe Vector.empty
    bare.license shouldBe None
    bare.metadata shouldBe Map.empty
    bare shouldBe skill(allowedTools = Vector.empty, license = None, metadata = Map.empty)
  }

  "Each setter" should "change its own field and nothing else" in {
    full.withName("csv-tools") shouldBe skill(name = "csv-tools")
    full.withDescription("Summarise CSV files") shouldBe skill(description = "Summarise CSV files")
    full.withPath(otherPath) shouldBe skill(path = otherPath)
    full.withAllowedTools(Vector("execute")) shouldBe skill(allowedTools = Vector("execute"))
    full.withLicense("MIT") shouldBe skill(license = Some("MIT"))
    full.withMetadata(Map("owner" -> "docs")) shouldBe skill(metadata = Map("owner" -> "docs"))
  }

  "withLicense" should "equal its Option overload with Some, and clear the licence with None" in {
    full.withLicense("MIT") shouldBe full.withLicense(Some("MIT"))
    full.withLicense(None) shouldBe skill(license = None)
  }

  "The setters" should "chain to the skill apply builds from the same fields" in {
    Skill("pdf-forms", "Fill in PDF forms", path)
      .withAllowedTools(tools)
      .withLicense("Apache-2.0")
      .withMetadata(metadata) shouldBe full
  }

  "The constructor and copy" should "stay private" in {
    assertDoesNotCompile("new Skill(\"n\", \"d\", path, Vector.empty, None, Map.empty)")
    assertDoesNotCompile("full.copy(name = \"other\")")
  }
}
