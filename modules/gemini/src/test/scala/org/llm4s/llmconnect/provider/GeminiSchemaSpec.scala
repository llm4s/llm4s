package org.llm4s.llmconnect.provider

import org.llm4s.toolapi.{ ObjectSchema, Schema, SchemaDefinition, ToolBuilder, ToolFunction }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * Which field of a request a schema is sent in: Google's `Schema` message where it can hold the schema, else JSON
 * Schema. The refusals named here are the live API's own: "Unknown name \"exclusiveMinimum\" at
 * 'tools[0].function_declarations[0].parameters...': Cannot find field", a 400 for the whole request.
 */
class GeminiSchemaSpec extends AnyWordSpec with Matchers {

  import GeminiSchema.Api

  private def tool(schema: SchemaDefinition[Map[String, Any]]): ToolFunction[_] =
    ToolBuilder[String]("t", "A tool", schema)
      .withHandler(_ => Right("ok"))
      .build()
      .fold(e => fail(e.message), identity)

  private def argument(schema: SchemaDefinition[_]): ObjectSchema[Map[String, Any]] =
    Schema.`object`[Map[String, Any]]("Input").withRequiredField("x", schema)

  private def declare(schema: SchemaDefinition[_], api: Api): ujson.Obj =
    GeminiSchema.functionDeclaration(tool(argument(schema)), api)

  private def raw(json: String): SchemaDefinition[_] = Schema.raw(ujson.read(json).obj)

  private val unheld: Seq[(String, SchemaDefinition[_])] = Seq(
    "an exclusive bound"      -> Schema.number("n").withExclusiveMinimum(0.0),
    "a multipleOf"            -> Schema.integer("i").withMultipleOf(5),
    "uniqueItems"             -> Schema.array("a", Schema.string("s")).withUniqueItems(),
    "two types and null"      -> raw("""{"type":["string","integer","null"]}"""),
    "a const"                 -> raw("""{"const":"a"}"""),
    "an enum of integers"     -> raw("""{"type":"integer","enum":[1,2]}"""),
    "a $ref"                  -> raw("""{"$ref":"#/$defs/a"}"""),
    "patternProperties"       -> raw("""{"type":"object","patternProperties":{"a":{"type":"string"}}}"""),
    "one nested in an array"  -> Schema.array("a", Schema.integer("i").withMultipleOf(5)),
    "one nested in an object" -> argument(Schema.integer("i").withMultipleOf(5)),
    "one nested in a union" -> Schema.anyOf[Any]("u", Schema.string("s"), Schema.number("n").withExclusiveMaximum(1.0)),
    "an items that is no schema" -> raw("""{"type":"array","items":[{"type":"string"}]}""")
  )

  "functionDeclaration" should {
    for {
      api            <- Api.values.toSeq
      (what, schema) <- unheld
    } s"send $what as JSON Schema, whole, on $api" in {
      val declared = declare(schema, api)
      declared.obj.keySet should contain theSameElementsAs Seq("name", "description", "parametersJsonSchema")
      declared("parametersJsonSchema") shouldBe argument(schema).toJsonSchema(false)
    }

    "send a schema the Schema message holds in parameters, without additionalProperties" in
      Api.values.foreach { api =>
        val schema = argument(
          Schema
            .`object`[Any]("nested")
            .withRequiredField("s", Schema.string("s").withEnum(Seq("a")).withMinLength(1).withPattern("a+"))
            .withOptionalField("n", Schema.number("n").withMinimum(0.0).withMaximum(1.0))
            .withOptionalField("a", Schema.array("a", Schema.boolean("b")).withMinItems(1).withMaxItems(3))
            .withOptionalField("u", Schema.anyOf[Any]("u", Schema.string("s"), Schema.integer("i")))
        )
        val declared = GeminiSchema.functionDeclaration(tool(schema), api)
        declared.obj.keySet should contain theSameElementsAs Seq("name", "description", "parameters")
        (declared.render() should not).include("additionalProperties")
        declared("parameters")("properties")("x")("properties").obj.keySet should contain theSameElementsAs
          Seq("s", "n", "a", "u")
      }

    "send a nullable argument with the Schema message's nullable, at every level" in
      Api.values.foreach { api =>
        val nullable = Schema.nullable(Schema.string("s").withEnum(Seq("a", "b")))
        val expected = ujson.Obj(
          "type"        -> "string",
          "description" -> "s",
          "enum"        -> ujson.Arr("a", "b"),
          "nullable"    -> true
        )
        declare(nullable, api)("parameters")("properties")("x") shouldBe expected
        declare(Schema.array("a", nullable), api)("parameters")("properties")("x")("items") shouldBe expected
        declare(argument(nullable), api)("parameters")("properties")("x")("properties")("x") shouldBe expected
        declare(Schema.anyOf[Any]("u", nullable), api)("parameters")("properties")("x")("anyOf")(0) shouldBe expected
      }

    "take a property named like a keyword for a property" in {
      val declared = GeminiSchema.functionDeclaration(
        tool(
          Schema
            .`object`[Map[String, Any]]("Input")
            .withRequiredField("multipleOf", Schema.string("s"))
            .withRequiredField("additionalProperties", Schema.string("s"))
        ),
        Api.Gemini
      )
      declared("parameters")("properties").obj.keySet should contain theSameElementsAs
        Seq("multipleOf", "additionalProperties")
    }

    "leave the tool's own schema as it is" in {
      val json = ujson.read("""{"type":"object","properties":{},"additionalProperties":false}""")
      val own  = tool(Schema.raw(json.obj).asInstanceOf[SchemaDefinition[Map[String, Any]]])
      GeminiSchema.functionDeclaration(own, Api.Gemini)
      own.schema.toJsonSchema(false) shouldBe json
    }
  }

  "an explicit null alternative" should {
    val union = raw("""{"anyOf":[{"type":"string"},{"type":"null"}]}""")

    "stay in parameters on the Gemini API, whose types include null" in {
      declare(union, Api.Gemini).obj.keySet should contain("parameters")
    }

    "be JSON Schema on Vertex AI, whose types do not" in {
      declare(union, Api.Vertex).obj.keySet should contain("parametersJsonSchema")
    }
  }

  "responseSchema" should {
    for {
      api     <- Api.values.toSeq
      keyword <- Seq("_", "min__items")
    } s"send a schema with the unknown keyword '$keyword' as JSON Schema on $api" in {
      val schema = ujson.Obj("type" -> "array", "items" -> ujson.Obj("type" -> "string"), keyword -> 1)

      GeminiSchema.responseSchema(schema, api) shouldBe ("responseJsonSchema" -> schema)
    }

    // what completeStructured asks for: OpenAI's strict form, closed objects, an optional field required but nullable
    val person = Schema
      .`object`[Any]("A person")
      .withRequiredField("name", Schema.string("n"))
      .withOptionalField("age", Schema.integer("a"))
      .toJsonSchema(strict = true)

    def expected(closed: Boolean): ujson.Obj = {
      val schema = ujson.copy(person).obj
      if (!closed) schema.remove("additionalProperties")
      schema("properties")("age") = ujson.Obj("type" -> "integer", "description" -> "a", "nullable" -> true)
      schema
    }

    "leave additionalProperties: false out on the Gemini API, whose Schema has no such field" in {
      GeminiSchema.responseSchema(person, Api.Gemini) shouldBe ("responseSchema" -> expected(closed = false))
    }

    "keep it on Vertex AI, whose Schema has one" in {
      GeminiSchema.responseSchema(person, Api.Vertex) shouldBe ("responseSchema" -> expected(closed = true))
    }

    "send a map, whose additionalProperties is a schema, as JSON Schema on the Gemini API" in {
      val map = ujson.read("""{"type":"object","additionalProperties":{"type":"string"}}""")
      GeminiSchema.responseSchema(map, Api.Gemini) shouldBe ("responseJsonSchema" -> map)
      GeminiSchema.responseSchema(map, Api.Vertex) shouldBe ("responseSchema"     -> map)
    }

    "send what the Schema message cannot hold as JSON Schema, whole, on both" in {
      val bounded = argument(Schema.integer("i").withMultipleOf(5)).toJsonSchema(strict = true)
      Api.values.foreach(api => GeminiSchema.responseSchema(bounded, api) shouldBe ("responseJsonSchema" -> bounded))
    }
  }

  "a schema written in Google's own form" should {
    "stay in responseSchema on Vertex AI when it uses ref and defs, whose entries are checked too" in {
      val schema = ujson.read(
        """{"type":"OBJECT","properties":{"pet":{"ref":"#/defs/Pet"}},
          |"defs":{"Pet":{"type":"OBJECT","properties":{"name":{"type":["STRING","null"]}}}}}""".stripMargin
      )
      val (field, sent) = GeminiSchema.responseSchema(schema, Api.Vertex)
      field shouldBe "responseSchema"
      sent("defs")("Pet")("properties")("name") shouldBe ujson.Obj("type" -> "STRING", "nullable" -> true)
      sent("properties")("pet") shouldBe ujson.Obj("ref" -> "#/defs/Pet")

      val unheldDef = ujson.read("""{"type":"OBJECT","defs":{"Pet":{"type":"OBJECT","const":"a"}}}""")
      GeminiSchema.responseSchema(unheldDef, Api.Vertex)._1 shouldBe "responseJsonSchema"
      // the Gemini API's Schema has no ref or defs
      GeminiSchema.responseSchema(schema, Api.Gemini)._1 shouldBe "responseJsonSchema"
    }

    "stay in responseSchema when its fields are spelled as the proto names them" in
      Api.values.foreach { api =>
        val schema = ujson.read(
          """{"type":"object","properties":{"a":{"type":"array","items":{"type":"string"},"min_items":1}},
            |"property_ordering":["a"],"any_of":[{"type":"object","max_properties":2}]}""".stripMargin
        )
        withClue(api.toString)(GeminiSchema.responseSchema(schema, api)._1 shouldBe "responseSchema")
      }

    "be sent as it was, not thrown on, when it is malformed" in
      Api.values.foreach { api =>
        val schema = ujson.read("""{"type":"object","properties":[],"anyOf":{}}""")
        withClue(api.toString)(GeminiSchema.responseSchema(schema, api) shouldBe ("responseJsonSchema" -> schema))
      }
  }
}
