package org.llm4s.caliban

import org.llm4s.caliban.Fixtures.{ LibraryApi, recursiveInputApi, recursiveOnlyApi, slowApi }
import org.llm4s.error.ValidationError
import org.llm4s.toolapi.ToolCallError
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.DurationInt

class CalibanFieldToolsSpec extends AnyFlatSpec with Matchers with EitherValues {

  "CalibanTools.registry" should "derive parameter schemas from Caliban introspection" in {
    val lib = new LibraryApi()
    val reg = CalibanTools
      .registry(
        lib.api,
        CalibanTools.query("get_book", "book"),
        CalibanTools.query("search_books", "searchBooks"),
        CalibanTools.query("echo_genre", "echoGenre"),
        CalibanTools.query("join_tags", "joinTags"),
        CalibanTools.query("format_label", "formatLabel")
      )
      .value

    val getBookSchema = reg.tool("get_book").get.schema.toJsonSchema(strict = false)
    getBookSchema("properties")("id")("type").str shouldBe "string"
    getBookSchema("properties")("id")("description").str shouldBe "The book identifier"
    getBookSchema("required").arr.map(_.str) shouldBe Seq("id")

    val strictSchema = reg.tool("search_books").get.schema.toJsonSchema(strict = true)
    strictSchema("properties")("filter")("type").arr.map(_.str) should contain theSameElementsAs Seq("object", "null")
    strictSchema("properties")("limit")("type").arr.map(_.str) should contain theSameElementsAs Seq("integer", "null")

    val filterProps = strictSchema("properties")("filter")("properties")
    (filterProps("genre")("enum").arr.toSeq should contain).allOf(
      ujson.Str("FICTION"),
      ujson.Str("SCIFI"),
      ujson.Str("TECHNICAL"),
      ujson.Null
    )

    val enumSchema = reg.tool("echo_genre").get.schema.toJsonSchema(strict = false)
    (enumSchema("properties")("genre")("enum").arr.map(_.str) should contain).allOf("FICTION", "SCIFI", "TECHNICAL")

    val tagsSchema = reg.tool("join_tags").get.schema.toJsonSchema(strict = false)
    tagsSchema("properties")("tags")("type").str shouldBe "array"
    tagsSchema("properties")("tags")("items")("type").str shouldBe "string"

    val defaultSchema = reg.tool("format_label").get.schema.toJsonSchema(strict = false)
    defaultSchema("properties")("prefix")("description").str should include("default:")
    defaultSchema("required").arr shouldBe empty
  }

  it should "execute query field tools for scalar, object, list, enum, and default-argument fields" in {
    val lib = new LibraryApi()
    val reg = CalibanTools
      .registry(
        lib.api,
        CalibanTools.query("get_book", "book"),
        CalibanTools.query("book_count", "bookCount"),
        CalibanTools.query("search_books", "searchBooks"),
        CalibanTools.query("echo_genre", "echoGenre"),
        CalibanTools.query("join_tags", "joinTags"),
        CalibanTools.query("format_label", "formatLabel")
      )
      .value

    val book = reg.tool("get_book").get.execute(ujson.Obj("id" -> "b1")).value
    book("title").str shouldBe "Notes on the Analytical Engine"
    book("year").num.toInt shouldBe 1843
    book("author")("name").str shouldBe "Ada Lovelace"

    val count = reg.tool("book_count").get.execute(ujson.Obj()).value
    count.num.toInt shouldBe 3

    val countNull = reg.tool("book_count").get.execute(ujson.Null).value
    countNull.num.toInt shouldBe 3

    val found = reg
      .tool("search_books")
      .get
      .execute(ujson.Obj("filter" -> ujson.Obj("genre" -> "SCIFI", "minYear" -> 1960), "limit" -> 5))
      .value
    found.arr.map(_("id").str) shouldBe Seq("b3")

    val genre = reg.tool("echo_genre").get.execute(ujson.Obj("genre" -> "FICTION")).value
    genre.str shouldBe "FICTION"

    val joined = reg.tool("join_tags").get.execute(ujson.Obj("tags" -> ujson.Arr("scala", "graphql"))).value
    joined.str shouldBe "scala,graphql"

    val defaultFormatted = reg.tool("format_label").get.execute(ujson.Obj()).value
    defaultFormatted.str should include(":")
  }

  it should "support an explicit selection set and custom description" in {
    val lib = new LibraryApi()
    val tool = CalibanTools
      .query("get_book", "book")
      .withSelection("id title author { name }")
      .withDescription("Custom book lookup")
    val reg = CalibanTools.registry(lib.api, tool).value

    reg.tool("get_book").get.description shouldBe "Custom book lookup"
    val res = reg.tool("get_book").get.execute(ujson.Obj("id" -> "b2")).value
    res.obj.keySet shouldBe Set("id", "title", "author")
    res("author")("name").str shouldBe "Martin Odersky"
  }

  it should "refuse mutations without opt-in and allow them with opt-in" in {
    val lib        = new LibraryApi()
    val addTool    = CalibanTools.mutation("add_book", "addBook")
    val deleteTool = CalibanTools.mutation("delete_book", "deleteBook")
    val getTool    = CalibanTools.query("get_book", "book")

    val denied = CalibanTools.registry(lib.api, getTool, addTool)
    denied.left.value shouldBe a[ValidationError]
    denied.left.value.message should include("mutations are disabled")

    CalibanTools.requiringApproval(getTool, addTool, deleteTool) shouldBe Set("add_book", "delete_book")

    val allowed = CalibanTools
      .registry(lib.api, CalibanOptions.default.withAllowMutations(true), getTool, addTool, deleteTool)
      .value

    val added = allowed
      .tool("add_book")
      .get
      .execute(
        ujson.Obj(
          "title"      -> "Functional Programming in Scala",
          "year"       -> 2023,
          "rating"     -> 4.9,
          "inStock"    -> true,
          "genre"      -> "TECHNICAL",
          "authorName" -> "Michael Pilquist"
        )
      )
      .value
    added("title").str shouldBe "Functional Programming in Scala"
    lib.mutationCalls.get() shouldBe 1

    val deleted = allowed.tool("delete_book").get.execute(ujson.Obj("id" -> added("id").str)).value
    deleted.bool shouldBe true
    lib.mutationCalls.get() shouldBe 2
  }

  it should "fail build validation for empty selection, bad names, duplicates, missing fields, and bad selections" in {
    val lib      = new LibraryApi()
    val noMutApi = new LibraryApi(withMutations = false)

    // Empty selection
    CalibanTools.registry(lib.api).left.value.message should include("at least one field tool")

    // Invalid tool name
    CalibanTools.registry(lib.api, CalibanTools.query("bad name!", "book")).left.value.message should include(
      "must match"
    )

    // Duplicate tool names
    CalibanTools
      .registry(lib.api, CalibanTools.query("dup", "book"), CalibanTools.query("dup", "books"))
      .left
      .value
      .message should include("used by more than one tool")

    // Unknown field on Query
    CalibanTools.registry(lib.api, CalibanTools.query("missing", "noSuchField")).left.value.message should include(
      "does not exist on Query"
    )

    // Query pointing to a mutation field
    CalibanTools.registry(lib.api, CalibanTools.query("wrong_op", "addBook")).left.value.message should include(
      "does not exist on Query"
    )

    // Mutation when API has no Mutation root
    CalibanTools
      .registry(noMutApi.api, CalibanOptions.default.withAllowMutations(true), CalibanTools.mutation("add", "addBook"))
      .left
      .value
      .message should include("no Mutation type")

    // Blank selection
    CalibanTools
      .registry(lib.api, CalibanTools.query("get_book", "book").withSelection("   "))
      .left
      .value
      .message should include("must not be empty")

    // Invalid field inside selection
    CalibanTools
      .registry(lib.api, CalibanTools.query("get_book", "book").withSelection("id bogusField"))
      .left
      .value
      .message should include("bogusField")

    // Selection on a scalar return type
    CalibanTools
      .registry(lib.api, CalibanTools.query("book_count", "bookCount").withSelection("id"))
      .left
      .value
      .message should include("does not take a selection set")

    // Recursive input object
    CalibanTools.registry(recursiveInputApi, CalibanTools.query("walk")).left.value.message should include(
      "recursive input type"
    )

    // Object with no scalar leaves inside maxSelectionDepth
    CalibanTools.registry(recursiveOnlyApi, CalibanTools.query("loop")).left.value.message should include(
      "no selectable scalar fields"
    )

    // Invalid options
    CalibanTools
      .registry(lib.api, CalibanOptions.default.withMaxDepth(0), CalibanTools.query("book"))
      .left
      .value
      .message should include("maxDepth")
    CalibanTools
      .registry(lib.api, CalibanOptions.default.withMaxCost(-1.0), CalibanTools.query("book"))
      .left
      .value
      .message should include("maxCost")
    CalibanTools
      .registry(lib.api, CalibanOptions.default.withMaxSelectionDepth(0), CalibanTools.query("book"))
      .left
      .value
      .message should include("maxSelectionDepth")
    CalibanTools
      .registry(lib.api, CalibanOptions.default.withMaxOutputChars(0), CalibanTools.query("book"))
      .left
      .value
      .message should include("maxOutputChars")
    CalibanTools
      .registry(lib.api, CalibanOptions.default.withTimeout(0.seconds), CalibanTools.query("book"))
      .left
      .value
      .message should include("timeout")
  }

  it should "refuse arguments of the wrong type, missing required arguments, and unknown arguments before calling resolvers" in {
    val lib = new LibraryApi()
    val reg = CalibanTools
      .registry(
        lib.api,
        CalibanTools.query("get_book", "book"),
        CalibanTools.query("search_books", "searchBooks"),
        CalibanTools.query("echo_genre", "echoGenre"),
        CalibanTools.query("join_tags", "joinTags")
      )
      .value

    // Missing required arg
    val missing = reg.tool("get_book").get.execute(ujson.Obj()).left.value
    missing shouldBe a[ToolCallError.HandlerError]
    missing.asInstanceOf[ToolCallError.HandlerError].message should include("'id' is required")

    // Wrong scalar type (number for String)
    val wrongStr = reg.tool("get_book").get.execute(ujson.Obj("id" -> 123)).left.value
    wrongStr.asInstanceOf[ToolCallError.HandlerError].message should include("String string")

    // Unknown argument
    val unknown = reg.tool("get_book").get.execute(ujson.Obj("id" -> "b1", "extra" -> true)).left.value
    unknown.asInstanceOf[ToolCallError.HandlerError].message should include("unknown argument")

    // Float for Int argument
    val floatForInt = reg.tool("search_books").get.execute(ujson.Obj("limit" -> 2.5)).left.value
    floatForInt.asInstanceOf[ToolCallError.HandlerError].message should include("Int")

    // Non-object for INPUT_OBJECT
    val badObj = reg.tool("search_books").get.execute(ujson.Obj("filter" -> "sci-fi")).left.value
    badObj.asInstanceOf[ToolCallError.HandlerError].message should include("object (BookFilterInput)")

    // Unknown field inside INPUT_OBJECT
    val badInputField =
      reg.tool("search_books").get.execute(ujson.Obj("filter" -> ujson.Obj("nope" -> 1))).left.value
    badInputField.asInstanceOf[ToolCallError.HandlerError].message should include("unknown field")

    // Invalid enum value
    val badEnum = reg.tool("echo_genre").get.execute(ujson.Obj("genre" -> "ROMANCE")).left.value
    badEnum.asInstanceOf[ToolCallError.HandlerError].message should include("one of")

    // Non-array for LIST argument
    val badList = reg.tool("join_tags").get.execute(ujson.Obj("tags" -> "single")).left.value
    badList.asInstanceOf[ToolCallError.HandlerError].message should include("array")

    // Non-object tool args
    val badRoot = reg.tool("join_tags").get.execute(ujson.Str("oops")).left.value
    badRoot.asInstanceOf[ToolCallError.HandlerError].message should include("JSON object")

    lib.resolverCalls.get() shouldBe 0
  }

  it should "turn a throwing resolver, failing ZIO effect, and timeout into tool errors" in {
    val lib = new LibraryApi()
    val reg = CalibanTools
      .registry(
        lib.api,
        CalibanTools.query("throwing_field", "throwingField"),
        CalibanTools.query("failing_effect", "failingEffect")
      )
      .value

    val thrown = reg.tool("throwing_field").get.execute(ujson.Obj()).left.value
    thrown shouldBe a[ToolCallError.HandlerError]
    val thrownMsg = thrown.asInstanceOf[ToolCallError.HandlerError].message
    thrownMsg should include("internal error")
    (thrownMsg should not).include("database connection lost")

    val failed = reg.tool("failing_effect").get.execute(ujson.Obj()).left.value
    failed shouldBe a[ToolCallError.HandlerError]
    val failedMsg = failed.asInstanceOf[ToolCallError.HandlerError].message
    failedMsg should include("internal error")
    (failedMsg should not).include("downstream timeout")

    val slowReg = CalibanTools
      .registry(slowApi, CalibanOptions.default.withTimeout(50.millis), CalibanTools.query("slow"))
      .value
    val timedOut = slowReg.tool("slow").get.execute(ujson.Obj()).left.value
    timedOut shouldBe a[ToolCallError.HandlerError]
    timedOut.asInstanceOf[ToolCallError.HandlerError].message should include("timeout")
  }

  it should "cover union auto-selection, explicit selection edge cases, option builders, and input validation edge cases" in {
    val lib = new LibraryApi()
    val customTool = CalibanTools
      .query("get_book", "book")
      .withSelection(Some("id title __typename"))
      .withDescription(Some("Book lookup"))
      .withRequiresApproval(false)
    val singleArgMutation = CalibanTools.mutation("deleteBook")
    singleArgMutation.name shouldBe "deleteBook"
    singleArgMutation.requiresApproval shouldBe true

    val opts = CalibanOptions(
      allowMutations = true,
      maxDepth = 6,
      maxCost = 80.0,
      maxSelectionDepth = 3,
      maxOutputChars = 200,
      timeout = 10.seconds
    )

    val reg = CalibanTools
      .registry(
        lib.api,
        opts,
        customTool,
        CalibanTools.query("search_any", "searchAny"),
        CalibanTools.query("echo_float", "echoFloat"),
        CalibanTools.query("echo_bool", "echoBool"),
        CalibanTools.query("echo_nested", "echoNested"),
        singleArgMutation
      )
      .value

    // Union auto-selection returns __typename plus member scalar fields
    val hits = reg.tool("search_any").get.execute(ujson.Obj()).value
    (hits.arr.map(_("__typename").str) should contain).allOf("BookHit", "AuthorHit")

    // Custom selection with __typename
    val book = reg.tool("get_book").get.execute(ujson.Obj("id" -> "b1")).value
    book("__typename").str shouldBe "Book"

    // Float, Boolean, and nested input validation
    reg.tool("echo_float").get.execute(ujson.Obj("ratio" -> 1.5)).value.num shouldBe 1.5
    reg.tool("echo_float").get.execute(ujson.Obj("ratio" -> "nope")).left.value
    reg.tool("echo_bool").get.execute(ujson.Obj("flag" -> true)).value.bool shouldBe true
    reg.tool("echo_bool").get.execute(ujson.Obj("flag" -> "yes")).left.value
    reg
      .tool("echo_nested")
      .get
      .execute(ujson.Obj("item" -> ujson.Obj("requiredName" -> "ok")))
      .value
      .str shouldBe "ok"
    reg.tool("echo_nested").get.execute(ujson.Obj("item" -> ujson.Obj())).left.value
    reg.tool("echo_nested").get.execute(ujson.Obj("item" -> ujson.Obj("requiredName" -> ujson.Null))).left.value
    reg.tool("get_book").get.execute(ujson.Obj("id" -> ujson.Null)).left.value
    reg.tool("echo_bool").get.execute(ujson.Obj("flag" -> ujson.Null)).left.value

    // Selection validation edge cases
    CalibanTools
      .registry(lib.api, CalibanTools.query("b", "book").withSelection("id { x }"))
      .left
      .value
      .message should include("does not accept a selection set")
    CalibanTools
      .registry(lib.api, CalibanTools.query("b", "book").withSelection("author"))
      .left
      .value
      .message should include("requires a selection set")
    CalibanTools
      .registry(lib.api, CalibanTools.query("b", "book").withSelection("...BadFrag"))
      .left
      .value
      .message should include("fragment spread")
    CalibanTools
      .registry(lib.api, CalibanTools.query("b", "book").withSelection("... on MissingType { id }"))
      .left
      .value
      .message should include("unknown type")
    CalibanTools
      .registry(lib.api, CalibanTools.query("b", "book").withSelection("... on Book { id }"))
      .isRight shouldBe true
    CalibanTools
      .registry(lib.api, CalibanTools.query("b", "book").withSelection("invalid {{{"))
      .left
      .value
      .message should include("could not be parsed")

    // Surrogate-pair safe truncation
    val emoji = "a" * 10 + "\uD83D\uDE00" + "b" * 10
    val cut   = GraphQLValues.truncate(emoji, 11)
    (cut should not).include("\uD83D\uDE00")
    cut should include("more characters")

    // Loose conversion & ResponseValue conversion helpers
    val loose = GraphQLValues.toInputValueLoose(
      ujson.Obj(
        "n" -> ujson.Null,
        "b" -> ujson.Bool(true),
        "i" -> ujson.Num(42),
        "d" -> ujson.Num(3.14),
        "l" -> ujson.Num(3000000000.0),
        "a" -> ujson.Arr(ujson.Str("x"))
      )
    )
    loose.toString should include("42")
    GraphQLValues.toUJson(_root_.caliban.Value.EnumValue("SCIFI")).str shouldBe "SCIFI"
    GraphQLValues.toUJson(_root_.caliban.Value.IntValue(BigInt("999999999999999999999"))).str shouldBe
      "999999999999999999999"
  }

  it should "describe BigDecimal as number, BigInt and Long as integer, and other custom scalars as string" in {
    val lib = new LibraryApi()
    val reg = CalibanTools
      .registry(
        lib.api,
        CalibanTools.query("echo_big_decimal", "echoBigDecimal"),
        CalibanTools.query("echo_big_int", "echoBigInt"),
        CalibanTools.query("echo_long", "echoLong"),
        CalibanTools.query("echo_custom_tag", "echoCustomTag")
      )
      .value

    val bdSchema = reg.tool("echo_big_decimal").get.schema.toJsonSchema(strict = false)
    bdSchema("properties")("amount")("type").str shouldBe "number"

    val biSchema = reg.tool("echo_big_int").get.schema.toJsonSchema(strict = false)
    biSchema("properties")("total")("type").str shouldBe "integer"

    val longSchema = reg.tool("echo_long").get.schema.toJsonSchema(strict = false)
    longSchema("properties")("count")("type").str shouldBe "integer"

    val customSchema = reg.tool("echo_custom_tag").get.schema.toJsonSchema(strict = false)
    customSchema("properties")("tag")("type").str shouldBe "string"

    reg.tool("echo_big_decimal").get.execute(ujson.Obj("amount" -> 12.5)).value.num shouldBe 12.5
    reg.tool("echo_big_int").get.execute(ujson.Obj("total" -> 42)).value.num.toInt shouldBe 42
    reg.tool("echo_long").get.execute(ujson.Obj("count" -> 100000)).value.num.toLong shouldBe 100000L
    reg.tool("echo_custom_tag").get.execute(ujson.Obj("tag" -> "alpha")).value.str shouldBe "alpha"

    reg.tool("echo_big_decimal").get.execute(ujson.Obj("amount" -> "12.5")).left.value shouldBe a[
      ToolCallError.HandlerError
    ]
    reg.tool("echo_big_int").get.execute(ujson.Obj("total" -> 12.5)).left.value shouldBe a[
      ToolCallError.HandlerError
    ]
    reg.tool("echo_long").get.execute(ujson.Obj("count" -> 12.5)).left.value shouldBe a[
      ToolCallError.HandlerError
    ]
  }

  it should "truncate oversized successful results honestly and leave smaller results unchanged" in {
    val lib = new LibraryApi()
    val reg = CalibanTools
      .registry(
        lib.api,
        CalibanOptions.default.withMaxOutputChars(30),
        CalibanTools.query("get_book", "book"),
        CalibanTools.query("book_count", "bookCount")
      )
      .value

    val small = reg.tool("book_count").get.execute(ujson.Obj()).value
    small.num.toInt shouldBe 3

    val large = reg.tool("get_book").get.execute(ujson.Obj("id" -> "b1")).value
    large("truncated").bool shouldBe true
    large("originalChars").num.toInt should be > 30
    large("content").str should include("more characters")
  }

  it should "fail at build time when a default selection exceeds maxDepth or maxCost" in {
    val lib = new LibraryApi()

    val overDepth = CalibanTools.registry(
      lib.api,
      CalibanOptions.default.withMaxDepth(1).withMaxSelectionDepth(3),
      CalibanTools.query("get_book", "book")
    )
    overDepth.left.value shouldBe a[ValidationError]
    overDepth.left.value.message should include("get_book")
    overDepth.left.value.message should include("max depth")

    val overCost = CalibanTools.registry(
      lib.api,
      CalibanOptions.default.withMaxCost(2.0).withMaxSelectionDepth(3),
      CalibanTools.query("get_book", "book")
    )
    overCost.left.value shouldBe a[ValidationError]
    overCost.left.value.message should include("get_book")
    overCost.left.value.message should include("max cost")

    val valid = CalibanTools.registry(
      lib.api,
      CalibanOptions.default.withMaxDepth(4).withMaxCost(20.0).withMaxSelectionDepth(3),
      CalibanTools.query("get_book", "book")
    )
    valid.isRight shouldBe true
  }
}
