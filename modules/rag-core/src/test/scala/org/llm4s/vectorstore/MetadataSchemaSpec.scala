package org.llm4s.vectorstore

import org.llm4s.error.ValidationError
import org.llm4s.vectorstore.MetadataFilter._
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.time.Instant

/** What a `MetadataSchema` accepts, and what it says about a filter it refuses (#4284). */
class MetadataSchemaSpec extends AnyWordSpec with Matchers {

  private val time = Instant.parse("2026-12-26T07:26:49Z")

  private val schema = MetadataSchema(
    MetadataField.text("lang", "The language of the page", allowed = Set("en", "es")),
    MetadataField.text("title"),
    MetadataField.number("price"),
    MetadataField.integer("priority"),
    MetadataField.time("lastModified", "When the source last changed"),
    MetadataField.textList("tags", allowed = Set("scala", "python")),
    MetadataField.text("owner").withFilterable(false)
  )

  private val filterable = "'lang', 'title', 'price', 'priority', 'lastModified', 'tags'"

  private def violations(filter: MetadataFilter, schema: MetadataSchema = schema): Seq[String] =
    schema.validate(filter) match {
      case Left(error: ValidationError) =>
        error.field shouldBe "filter"
        error.violations
      case other => fail(s"expected a ValidationError, got $other")
    }

  private def accepts(filter: MetadataFilter): Unit = {
    schema.validate(filter) shouldBe Right(filter)
    ()
  }

  "MetadataSchema.validate" should {
    "accept the operators of a field's type, unchanged, and no other" in {
      val operators: Seq[(String, String => MetadataFilter)] = Seq(
        "Equals"         -> (Equals(_, "x")),
        "In"             -> (In(_, Set("x"))),
        "Contains"       -> (Contains(_, "x")),
        "Gt"             -> (Gt(_, 1)),
        "Gte"            -> (Gte(_, 1)),
        "Lt"             -> (Lt(_, 1)),
        "Lte"            -> (Lte(_, 1)),
        "CompareInteger" -> (CompareInteger(_, Comparison.Gt, 1L)),
        "CompareTime"    -> (CompareTime(_, Comparison.Gt, time)),
        "ContainsAny"    -> (ContainsAny(_, Set("x"))),
        "ContainsAll"    -> (ContainsAll(_, Set("x"))),
        "HasKey"         -> (HasKey(_))
      )
      val types = Seq(
        (MetadataField.text("f"), "text", Seq("Equals", "In", "Contains", "HasKey")),
        (MetadataField.number("f"), "a number", Seq("Gt", "Gte", "Lt", "Lte", "HasKey")),
        (MetadataField.integer("f"), "an integer", Seq("CompareInteger", "HasKey")),
        (MetadataField.time("f"), "a time", Seq("CompareTime", "HasKey")),
        (MetadataField.textList("f"), "a list of text", Seq("ContainsAny", "ContainsAll", "HasKey"))
      )
      for {
        (field, holds, supported) <- types
        (name, operator)          <- operators
      } {
        val filter = operator("f")
        withClue(s"$name on ${field.fieldType}: ") {
          if (supported.contains(name)) MetadataSchema(field).validate(filter) shouldBe Right(filter)
          else
            violations(filter, MetadataSchema(field)) shouldBe Seq(
              s"'f' holds $holds, so $name does not apply; use ${supported.init.mkString(", ")} or HasKey"
            )
        }
      }
    }

    "accept All, whatever is declared" in {
      accepts(All)
      MetadataSchema().validate(All) shouldBe Right(All)
    }

    "name the filterable fields for an unknown one" in {
      violations(Equals("language", "en")) shouldBe Seq(
        s"unknown field 'language'; the filterable fields are $filterable"
      )
      violations(HasKey("x"), MetadataSchema()) shouldBe Seq("unknown field 'x'; the schema has no filterable field")
    }

    "take a field's name as written" in {
      val odd = MetadataSchema(MetadataField.text("a.b c"))
      odd.validate(Equals("a.b c", "x")) shouldBe Right(Equals("a.b c", "x"))
      violations(Equals("A.b c", "x"), odd) shouldBe Seq("unknown field 'A.b c'; the filterable fields are 'a.b c'")
    }

    "refuse every filter on a field that is not filterable" in {
      Seq(Equals("owner", "x"), HasKey("owner"), Gt("owner", 1)).foreach { filter =>
        violations(filter) shouldBe Seq(s"'owner' is not filterable; the filterable fields are $filterable")
      }
    }

    "name the allowed values for one that is not" in {
      violations(Equals("lang", "fr")) shouldBe Seq("'lang' does not take 'fr'; its allowed values are 'en', 'es'")
      violations(In("lang", Set("en", "pt", "fr"))) shouldBe
        Seq("'lang' does not take 'fr', 'pt'; its allowed values are 'en', 'es'")
      violations(ContainsAny("tags", Set("Scala"))) shouldBe
        Seq("'tags' does not take 'Scala'; its allowed values are 'python', 'scala'")
      violations(ContainsAll("tags", Set("scala", "rust"))) shouldBe
        Seq("'tags' does not take 'rust'; its allowed values are 'python', 'scala'")
    }

    "accept allowed values, no value, any value of a field without a list, and part of a value" in {
      accepts(Equals("lang", "en"))
      accepts(In("lang", Set("en", "es")))
      accepts(In("lang", Set.empty))
      accepts(ContainsAny("tags", Set.empty))
      accepts(ContainsAll("tags", Set("scala", "python")))
      accepts(Equals("title", "anything"))
      accepts(Contains("lang", "n"))
    }

    "accept the filters that the shorter forms build" in {
      accepts(MetadataFilter.between("price", 1, 5))
      accepts(MetadataFilter.between("lastModified", time, time))
      accepts(MetadataFilter.after("lastModified", time).and(MetadataFilter.before("lastModified", time)))
    }

    "check inside And, Or and Not, and report every mistake once, in order" in {
      val valid = Equals("lang", "en").and(!Gt("price", 1).or(ContainsAny("tags", Set("scala"))))
      accepts(valid)
      violations(valid.and(!Equals("x", "1")).or(Gt("lang", 1).and(Equals("lang", "fr"))).or(HasKey("x"))) shouldBe Seq(
        s"unknown field 'x'; the filterable fields are $filterable",
        "'lang' holds text, so Gt does not apply; use Equals, In, Contains or HasKey",
        "'lang' does not take 'fr'; its allowed values are 'en', 'es'"
      )
    }

    "refuse every filter when a name is declared twice" in {
      val twice = MetadataSchema(MetadataField.text("a"), MetadataField.integer("b"), MetadataField.integer("a"))
      twice.validate(HasKey("b")) match {
        case Left(error: ValidationError) =>
          error.field shouldBe "schema"
          error.violations shouldBe Seq("'a' is declared more than once")
        case other => fail(s"expected a ValidationError, got $other")
      }
    }

    "leave a filter to select what it did" in {
      val store = SQLiteVectorStore.inMemory().fold(e => fail(e.formatted), identity)
      try {
        val records = Seq("a" -> "3", "b" -> "10", "c" -> "x").map { case (id, v) =>
          VectorRecord(id, Array(1f, 0f), None, Map("priority" -> v))
        }
        val found = for {
          _      <- store.upsertBatch(records)
          filter <- schema.validate(CompareInteger("priority", Comparison.Gte, 5))
          some   <- store.list(limit = 10, filter = Some(filter))
        } yield some.map(_.id)
        found shouldBe Right(Seq("b"))
      } finally store.close()
    }
  }

  "MetadataField" should {
    "keep what it was declared with" in {
      schema.fields.map(_.name) shouldBe Seq("lang", "title", "price", "priority", "lastModified", "tags", "owner")
      val lang = schema.fields.head
      (lang.fieldType, lang.description, lang.allowed, lang.filterable) shouldBe
        ((MetadataType.Text, "The language of the page", Set("en", "es"), true))
      MetadataField.integer("n").withDescription("A count").description shouldBe "A count"
      MetadataField.integer("n") shouldBe MetadataField.integer("n")
    }
  }
}
