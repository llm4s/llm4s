package org.llm4s.mcp

import org.llm4s.toolapi._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

/**
 * `outputSchema` on both sides (#3406): the server lists the schema a tool declares and annotations from its
 * `ToolHints`; the client exposes the schema and checks each result's `structuredContent` against it.
 */
class MCPOutputSchemaSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val weatherSchema = ujson.Obj(
    "type"       -> "object",
    "properties" -> ujson.Obj("celsius" -> ujson.Obj("type" -> "number"), "city" -> ujson.Obj("type" -> "string")),
    "required"   -> ujson.Arr("celsius", "city")
  )

  private val noArgs = Schema.`object`[Map[String, Any]]("No parameters")

  private def returning(name: String, value: ujson.Value): ToolFunction[_] =
    ToolBuilder[ujson.Value](name, s"$name tool", noArgs)
      .withHandler(_ => Right(value))
      .build()
      .fold(e => fail(e.formatted), identity)

  private var server: MCPServer = _
  private var url: String       = _

  override def beforeAll(): Unit = {
    val served = Seq(
      returning("weather", ujson.Obj("celsius" -> 21.5, "city" -> "Oslo")),
      returning("broken", ujson.Obj("celsius" -> "warm")),
      returning("text", ujson.Str("not structured")),
      returning("plain", ujson.Obj("anything" -> true))
    )
    val registry = new ToolRegistry with ToolHintSource {
      override def tools: Seq[ToolFunction[_]] = served
      override def execute(request: ToolCallRequest): Either[ToolCallError, ujson.Value] =
        served
          .find(_.name == request.functionName)
          .fold[Either[ToolCallError, ujson.Value]](
            Left(ToolCallError.UnknownFunction(request.functionName, Nil))
          )(ToolRegistry.run(_, request))
      override def toolHints(name: String): Option[ToolHints] =
        if (name == "weather") Some(ToolHints(readOnly = true, openWorld = false)) else None
    }
    val schemas = Map("weather" -> weatherSchema, "broken" -> weatherSchema, "text" -> weatherSchema)
    server =
      MCPServer.fromRegistry(MCPServerOptions(0, "/mcp", "SchemaServer", "1.0.0"), registry, outputSchemas = schemas)
    server.start().fold(e => throw e, _ => ())
    url = s"http://127.0.0.1:${server.boundPort}/mcp"
  }

  override def afterAll(): Unit = if (server != null) server.stop()

  private def withClient[A](f: MCPClientImpl => A): A = {
    val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("schema", url, 10.seconds, trustAnnotations = true))
    try f(client)
    finally client.close()
  }

  private def tool(client: MCPClientImpl, name: String): ToolFunction[_] =
    client.getTools().fold(e => fail(e.formatted), _.find(_.name == name).getOrElse(fail(s"no $name")))

  "MCPServer" should "list the outputSchema a tool declares, and none for a tool that declares none" in {
    val listed = withClient { client =>
      client.getTools().isRight shouldBe true
      client.getToolOutputSchemas()
    }
    listed.get("weather") shouldBe Some(weatherSchema)
    listed.contains("plain") shouldBe false
  }

  it should "list annotations stating the ToolHints a registry reports" in {
    val hints = withClient { client =>
      client.getTools().isRight shouldBe true
      client.getToolHints()
    }
    hints.get("weather") shouldBe Some(ToolHints(readOnly = true, openWorld = false))
    hints.get("plain") shouldBe Some(ToolHints.default)
  }

  "MCPClientImpl" should "return a structured result that matches the tool's outputSchema" in {
    withClient(c => tool(c, "weather").execute(ujson.Obj())) shouldBe Right(
      ujson.Obj("celsius" -> 21.5, "city" -> "Oslo")
    )
  }

  it should "fail a result whose structuredContent does not match, naming the problems" in {
    val result  = withClient(c => tool(c, "broken").execute(ujson.Obj()))
    val message = result.left.map(_.message).swap.getOrElse(fail(s"expected a failure, got $result"))
    message should include("does not match the tool's outputSchema")
    message should include("$.celsius: expected number, got string")
    message should include("missing required property 'city'")
  }

  it should "fail a result with no structuredContent when the tool declares an outputSchema" in {
    val result = withClient(c => tool(c, "text").execute(ujson.Obj()))
    result.left.map(_.message).swap.getOrElse("") should include("returned no structuredContent")
  }

  it should "not check a tool that declares no outputSchema" in {
    withClient(c => tool(c, "plain").execute(ujson.Obj())) shouldBe Right(ujson.Obj("anything" -> true))
  }

  "MCPToolRegistry.outputSchema" should "report a tool's schema by the name the registry offers it under" in {
    val registry = new MCPToolRegistry(
      Seq(MCPServerConfig.streamableHTTP("schema", url, 10.seconds).withToolPrefix("s_")),
      Seq.empty,
      5.minutes,
      initializeOnStartup = false
    )
    try {
      registry.outputSchema("s_weather") shouldBe Some(weatherSchema)
      registry.outputSchema("s_plain") shouldBe None
      registry.outputSchema("weather") shouldBe None
    } finally registry.close()
  }

  // ---- the validator

  private def check(value: ujson.Value, schema: ujson.Value) = MCPOutputSchema.validate(value, schema)

  "MCPOutputSchema" should "accept a value that satisfies every rule it checks" in {
    val schema = ujson.read(
      """{"type":"object","properties":{"tags":{"type":"array","items":{"type":"string"},"minItems":1},
        |"n":{"type":"integer","minimum":0,"maximum":10},"kind":{"enum":["a","b"]},"opt":{"type":["string","null"]}},
        |"required":["tags","n"],"additionalProperties":false}""".stripMargin
    )
    check(ujson.read("""{"tags":["x"],"n":3,"kind":"a","opt":null}"""), schema) shouldBe Right(())
  }

  it should "report each rule a value breaks, with its path" in {
    val schema = ujson.read(
      """{"type":"object","properties":{"tags":{"type":"array","items":{"type":"string"}},"n":{"type":"integer"}},
        |"additionalProperties":false}""".stripMargin
    )
    check(ujson.read("""{"tags":["x",1],"n":1.5,"extra":true}"""), schema) shouldBe Left(
      List(
        "$.tags[1]: expected string, got number",
        "$.n: expected integer, got number",
        "$: property 'extra' is not allowed"
      )
    )
  }

  it should "check anyOf, oneOf and allOf" in {
    val anyOf = ujson.read("""{"anyOf":[{"type":"string"},{"type":"number"}]}""")
    check(ujson.Str("x"), anyOf) shouldBe Right(())
    check(ujson.True, anyOf).isLeft shouldBe true
    val oneOf = ujson.read("""{"oneOf":[{"type":"number"},{"type":"integer"}]}""")
    check(ujson.Num(1), oneOf).isLeft shouldBe true // both match
    check(ujson.Num(1.5), oneOf) shouldBe Right(())
    check(ujson.Num(5), ujson.read("""{"allOf":[{"minimum":1},{"maximum":3}]}""")).isLeft shouldBe true
  }

  it should "ignore keywords it does not check, and a schema that is not an object" in {
    check(ujson.Str("x"), ujson.read("""{"$ref":"#/defs/a","format":"email"}""")) shouldBe Right(())
    check(ujson.Str("x"), ujson.True) shouldBe Right(())
  }

  it should "not reject a oneOf whose branches it cannot check, such as $ref alternatives" in {
    val schema = ujson.read(
      """{"$defs":{"a":{"type":"object","required":["a"]},"b":{"type":"object","required":["b"]}},
        |"oneOf":[{"$ref":"#/$defs/a"},{"$ref":"#/$defs/b"}]}""".stripMargin
    )
    check(ujson.read("""{"a":1}"""), schema) shouldBe Right(())
    // two branches it checks fully still make a value matching both a failure
    check(ujson.Num(1), ujson.read("""{"oneOf":[{"type":"number"},{"minimum":0}]}""")).isLeft shouldBe true
    // and a value no branch can match still fails, unchecked branches or not
    check(
      ujson.Str("x"),
      ujson.read("""{"oneOf":[{"type":"number"},{"type":"integer","$ref":"#/x"}]}""")
    ).isLeft shouldBe true
  }

  it should "count a oneOf branch with a format, which it does not check, as a possible match only (#3406)" in {
    val when = """{"oneOf":[{"type":"string","format":"date"},{"type":"string","format":"date-time"}]}"""
    check(ujson.Str("2026-12-23"), ujson.read(when)) shouldBe Right(())
    // at any depth
    val nested = ujson.read(
      """{"oneOf":[{"type":"object","properties":{"at":{"type":"string","format":"date"}}},
        |{"type":"object","properties":{"at":{"type":"string","format":"date-time"}}}]}""".stripMargin
    )
    check(ujson.read("""{"at":"2026-12-23"}"""), nested) shouldBe Right(())
    // the rules it does check still refuse a value no branch can match
    check(ujson.Num(1), ujson.read(when)).isLeft shouldBe true
  }

  it should "check a boolean items schema, so a oneOf of array shapes is decided" in {
    val schema = ujson.read("""{"oneOf":[{"type":"array","items":false},{"type":"array","minItems":1}]}""")
    check(ujson.read("[1]"), schema) shouldBe Right(())
    check(ujson.read("[]"), schema) shouldBe Right(())
  }

  it should "apply items only after the positions prefixItems covers" in {
    val schema = ujson.read("""{"type":"array","prefixItems":[{"type":"string"}],"items":false}""")
    check(ujson.read("""["x"]"""), schema) shouldBe Right(())
    check(ujson.read("""["x", 1]"""), schema).isLeft shouldBe true
  }

  it should "exclude patternProperties keys from additionalProperties, and check them against their pattern's schema" in {
    val schema =
      ujson.read("""{"type":"object","patternProperties":{"^x":{"type":"number"}},"additionalProperties":false}""")
    check(ujson.read("""{"x":1,"x2":2}"""), schema) shouldBe Right(())
    check(ujson.read("""{"x":"no"}"""), schema) shouldBe Left(List("$.x: expected number, got string"))
    check(ujson.read("""{"y":1}"""), schema) shouldBe Left(List("$: property 'y' is not allowed"))
    // a pattern Java cannot read could cover any key: no key is rejected as additional
    val unreadable = ujson.read("""{"patternProperties":{"(?<":{}},"additionalProperties":false}""")
    check(ujson.read("""{"y":1}"""), unreadable) shouldBe Right(())
  }

  it should "accept, not refuse, a value the step budget did not let it finish checking" in {
    val schema = ujson.read(
      """{"oneOf":[{"type":"array","items":{"type":"string"}},{"type":"array","items":{"type":"number"}}]}"""
    )
    // the first branch uses up the budget; the second would otherwise "match" unchecked, making two
    check(ujson.Arr.from(Seq.fill(100000)(ujson.Str("s"))), schema) shouldBe Right(())
  }

  it should "stay bounded on a hostile, deeply nested schema" in {
    def nested(depth: Int): ujson.Value =
      if (depth == 0) ujson.Obj("type" -> "string")
      else {
        val inner = nested(depth - 1) // shared, so the schema is small and its paths are 2^depth
        ujson.Obj("anyOf" -> ujson.Arr(inner, inner))
      }
    // without the step budget this would visit 2^40 schema nodes
    noException should be thrownBy check(ujson.Num(1), nested(40))
  }
}
