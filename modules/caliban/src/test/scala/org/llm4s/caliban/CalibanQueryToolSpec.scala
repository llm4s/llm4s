package org.llm4s.caliban

import org.llm4s.caliban.Fixtures.{ LibraryApi, slowApi }
import org.llm4s.error.ValidationError
import org.llm4s.toolapi.ToolCallError
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.DurationInt

class CalibanQueryToolSpec extends AnyFlatSpec with Matchers with EitherValues {

  "CalibanTools.queryTool" should "execute valid queries with variables, aliases, fragments, and operationName" in {
    val lib  = new LibraryApi()
    val tool = CalibanTools.queryTool(lib.api).value

    tool.name shouldBe CalibanTools.DefaultQueryToolName

    val simple = tool
      .execute(ujson.Obj("query" -> """query { bookCount }"""))
      .value
    simple("bookCount").num.toInt shouldBe 3

    val withVars = tool
      .execute(
        ujson.Obj(
          "query" ->
            """query OneBook($id: String!) {
              |  selected: book(id: $id) { ...BookSummary }
              |}
              |fragment BookSummary on Book { id title year }""".stripMargin,
          "variables"     -> ujson.Obj("id" -> "b2"),
          "operationName" -> "OneBook"
        )
      )
      .value
    withVars("selected")("title").str shouldBe "Programming in Scala"
    withVars("selected")("year").num.toInt shouldBe 2021
  }

  it should "refuse mutations without opt-in and allow them with opt-in" in {
    val lib      = new LibraryApi()
    val readOnly = CalibanTools.queryTool(lib.api).value

    val mutationDoc =
      """mutation {
        |  addBook(title: "ZIO in Action", year: 2024, rating: 4.8, inStock: true, genre: TECHNICAL, authorName: "John") {
        |    id
        |    title
        |  }
        |}""".stripMargin

    val denied = readOnly.execute(ujson.Obj("query" -> mutationDoc)).left.value
    denied shouldBe a[ToolCallError.HandlerError]
    denied.asInstanceOf[ToolCallError.HandlerError].message should include("Mutations are disabled")
    lib.mutationCalls.get() shouldBe 0
    lib.resolverCalls.get() shouldBe 0

    val readWrite = CalibanTools.queryTool(lib.api, CalibanOptions.default.withAllowMutations(true)).value
    val allowed   = readWrite.execute(ujson.Obj("query" -> mutationDoc)).value
    allowed("addBook")("title").str shouldBe "ZIO in Action"
    lib.mutationCalls.get() shouldBe 1
  }

  it should "always refuse subscriptions" in {
    val lib  = new LibraryApi(withSubscriptions = true)
    val tool = CalibanTools.queryTool(lib.api, CalibanOptions.default.withAllowMutations(true)).value

    val denied = tool.execute(ujson.Obj("query" -> "subscription { bookAdded }")).left.value
    denied shouldBe a[ToolCallError.HandlerError]
    denied.asInstanceOf[ToolCallError.HandlerError].message should include("Subscriptions are not supported")
  }

  it should "refuse queries that exceed maxDepth before running any resolver" in {
    val lib  = new LibraryApi()
    val tool = CalibanTools.queryTool(lib.api, CalibanOptions.default.withMaxDepth(2)).value

    val deepQuery =
      """query {
        |  books {
        |    author {
        |      books {
        |        title
        |      }
        |    }
        |  }
        |}""".stripMargin

    val refused = tool.execute(ujson.Obj("query" -> deepQuery)).left.value
    refused shouldBe a[ToolCallError.HandlerError]
    val message = refused.asInstanceOf[ToolCallError.HandlerError].message
    message should include("too deep")
    message should include("2")
    lib.resolverCalls.get() shouldBe 0
  }

  it should "refuse queries that exceed maxCost (field count and @GQLCost multiplier) before running any resolver" in {
    val lib = new LibraryApi()

    // Field-count cost: 3+ fields exceeds maxCost = 2.0
    val tight = CalibanTools.queryTool(lib.api, CalibanOptions.default.withMaxCost(2.0)).value
    val tooManyFields =
      """query {
        |  books {
        |    id
        |    title
        |  }
        |}""".stripMargin
    val refusedFields = tight.execute(ujson.Obj("query" -> tooManyFields)).left.value
    refusedFields shouldBe a[ToolCallError.HandlerError]
    refusedFields.asInstanceOf[ToolCallError.HandlerError].message should include("costs too much")
    lib.resolverCalls.get() shouldBe 0

    // @GQLCost(10.0, multipliers = List("limit")) with limit = 10 -> cost = 100.0 > 50.0
    val costLimited = CalibanTools.queryTool(lib.api, CalibanOptions.default.withMaxCost(50.0)).value
    val expensive   = costLimited.execute(ujson.Obj("query" -> "query { expensiveReport(limit: 10) }")).left.value
    expensive shouldBe a[ToolCallError.HandlerError]
    expensive.asInstanceOf[ToolCallError.HandlerError].message should include("costs too much")
    lib.resolverCalls.get() shouldBe 0

    // Smaller limit fits within budget
    val cheap = costLimited.execute(ujson.Obj("query" -> "query { expensiveReport(limit: 2) }")).value
    cheap("expensiveReport").arr.size shouldBe 2
    lib.resolverCalls.get() shouldBe 1
  }

  it should "refuse invalid fields, syntax errors, blank queries, and wrong argument/variable types" in {
    val lib  = new LibraryApi()
    val tool = CalibanTools.queryTool(lib.api).value

    val badField = tool.execute(ujson.Obj("query" -> "query { doesNotExist }")).left.value
    badField shouldBe a[ToolCallError.HandlerError]
    badField.asInstanceOf[ToolCallError.HandlerError].message should include("doesNotExist")

    val badSyntax = tool.execute(ujson.Obj("query" -> "query { book(")).left.value
    badSyntax shouldBe a[ToolCallError.HandlerError]

    val blank = tool.execute(ujson.Obj("query" -> "   ")).left.value
    blank shouldBe a[ToolCallError.HandlerError]
    blank.asInstanceOf[ToolCallError.HandlerError].message should include("must not be empty")

    val missingQuery = tool.execute(ujson.Obj()).left.value
    missingQuery shouldBe a[ToolCallError.HandlerError]
    missingQuery.asInstanceOf[ToolCallError.HandlerError].message should include("'query' is required")

    val badVars = tool.execute(ujson.Obj("query" -> "query { bookCount }", "variables" -> "nope")).left.value
    badVars shouldBe a[ToolCallError.HandlerError]
    badVars.asInstanceOf[ToolCallError.HandlerError].message should include("JSON object")

    val wrongVarType = tool
      .execute(
        ujson.Obj(
          "query"     -> "query($id: String!) { book(id: $id) { title } }",
          "variables" -> ujson.Obj("id" -> 42)
        )
      )
      .left
      .value
    wrongVarType shouldBe a[ToolCallError.HandlerError]

    val badOpName = tool.execute(ujson.Obj("query" -> "query { bookCount }", "operationName" -> 7)).left.value
    badOpName shouldBe a[ToolCallError.HandlerError]
    badOpName.asInstanceOf[ToolCallError.HandlerError].message should include("must be a string")

    val badArgType = tool.execute(ujson.Obj("query" -> """query { book(id: 123) { title } }""")).left.value
    badArgType shouldBe a[ToolCallError.HandlerError]

    lib.resolverCalls.get() shouldBe 0
  }

  it should "report throwing resolvers and timeouts as tool errors" in {
    val lib  = new LibraryApi()
    val tool = CalibanTools.queryTool(lib.api).value

    val thrown = tool.execute(ujson.Obj("query" -> "query { throwingField }")).left.value
    thrown shouldBe a[ToolCallError.HandlerError]
    thrown.asInstanceOf[ToolCallError.HandlerError].message should include("database connection lost")

    val slowTool = CalibanTools.queryTool(slowApi, CalibanOptions.default.withTimeout(50.millis)).value
    val timedOut = slowTool.execute(ujson.Obj("query" -> "query { slow }")).left.value
    timedOut shouldBe a[ToolCallError.HandlerError]
    timedOut.asInstanceOf[ToolCallError.HandlerError].message should include("timeout")
  }

  it should "validate tool name and options when constructing queryTool" in {
    val lib = new LibraryApi()
    CalibanTools.queryTool(lib.api, name = "bad name!").left.value shouldBe a[ValidationError]
    CalibanTools.queryTool(lib.api, CalibanOptions.default.withMaxDepth(0)).left.value shouldBe a[ValidationError]
  }
}
