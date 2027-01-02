package org.llm4s.schema

import org.llm4s.agent.Agent
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.testutil.DocumentedFixture
import org.llm4s.schema.MethodFixtures.*
import org.llm4s.toolapi.{ ToolCallError, ToolCallRequest, ToolFunction, ToolRegistry }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration.DurationInt

/** Tools made from methods (#2326): their schema, names, descriptions, argument errors and dispatch. */
class DerivedToolsSpec extends AnyFlatSpec with Matchers {

  private def built[T](tool: org.llm4s.types.Result[T]): T =
    tool.fold(e => sys.error(s"could not build the tool: ${e.formatted}"), identity)

  private lazy val tools: Map[String, ToolFunction[?]] =
    built(Tools.derive[CustomerService](LiveCustomerService)).map(t => t.name -> t).toMap

  private def parameters(tool: ToolFunction[?]): ujson.Value = tool.schema.toJsonSchema(true)

  "Tools.derive" should "make one tool per public method, in name order, leaving out @notATool methods" in {
    built(Tools.derive[CustomerService](LiveCustomerService)).map(_.name) shouldBe
      List("cancel", "find_orders", "open_orders", "ping", "status")
  }

  it should "derive the parameters' schema that Tool.of derives for the equivalent case class" in {
    val typed      = built(Tool.of[FindOrdersArgs, List[Order]]("find_orders", "unused")(_ => Right(Nil)))
    val fromMethod = parameters(tools("find_orders"))
    val fromClass  = parameters(typed)
    fromMethod("properties") shouldBe fromClass("properties")
    fromMethod("required") shouldBe fromClass("required")
    fromMethod("additionalProperties") shouldBe fromClass("additionalProperties")
    tools("find_orders").schema.toJsonSchema(false)("required") shouldBe typed.schema.toJsonSchema(false)("required")
  }

  it should "describe a tool by its Scaladoc's text, and a parameter by its @param, joining wrapped lines" in {
    tools(
      "find_orders"
    ).description shouldBe "Orders placed by a customer, newest first.\n\nOnly orders that were paid."
    parameters(tools("find_orders"))("properties")("customerId")("description").str shouldBe
      "the customer's id, for example C-1001"
  }

  it should "prefer @description to Scaladoc, for a method and for a parameter, and @toolName to the method name" in {
    tools("open_orders").description shouldBe "How many orders are open"
    tools("cancel").description shouldBe "Cancel an order that has not shipped yet."
    parameters(tools("cancel"))("properties")("orderId")("description").str shouldBe "The order to cancel"
  }

  it should "describe a method and a parameter with neither by their names" in {
    tools("ping").description shouldBe "ping"
    tools("cancel").schema.toJsonSchema(true)("properties")("reason")("description").str shouldBe "reason"
  }

  it should "dispatch a call to the right method, and write its result" in {
    val registry = ToolRegistry.of(tools.values.toSeq).toOption.get
    registry.execute(ToolCallRequest("find_orders", ujson.Obj("customerId" -> "C-7"))) shouldBe
      Right(ujson.Arr(ujson.Obj("id" -> "C-7-1", "total" -> 10.0)))
    registry.execute(ToolCallRequest("find_orders", ujson.Obj("customerId" -> "C-7", "since" -> "2026-01-01"))) shouldBe
      Right(ujson.Arr(ujson.Obj("id" -> "C-7-1", "total" -> 5.0)))
    registry.execute(ToolCallRequest("cancel", ujson.Obj("orderId" -> "O-1", "reason" -> "late"))) shouldBe
      Right(ujson.Obj("orderId" -> "O-1", "refunded" -> true))
    registry.execute(ToolCallRequest("open_orders", ujson.Obj("limit" -> 9))) shouldBe Right(ujson.Num(3))
    registry.execute(ToolCallRequest("ping", ujson.Obj())) shouldBe Right(ujson.Str("pong"))
    registry.execute(ToolCallRequest("status", ujson.Null)) shouldBe Right(ujson.Str("ok"))
  }

  it should "make a Left, a Result's error and a Try's failure the tool's error" in {
    tools("cancel").execute(ujson.Obj("orderId" -> "O-1", "reason" -> "")) shouldBe
      Left(ToolCallError.HandlerError("cancel", "a reason is required"))
    tools("open_orders").execute(ujson.Obj("limit" -> -1)) shouldBe
      Left(ToolCallError.HandlerError("open_orders", "limit must not be negative"))
    tools("find_orders").execute(ujson.Obj("customerId" -> "unknown")) match {
      case Left(ToolCallError.HandlerError("find_orders", message)) => message should include("no such customer")
      case other                                                    => fail(s"expected the Result's error, got $other")
    }
  }

  "Tool.fromMethod" should "build the tool of one method, typed by its result" in {
    val cancel: ToolFunction[Cancellation] = built(Tool.fromMethod(LiveCustomerService.cancelOrder))
    cancel.name shouldBe "cancel"
    cancel.execute(ujson.Obj("orderId" -> "O-2", "reason" -> "late")) shouldBe
      Right(ujson.Obj("orderId" -> "O-2", "refunded" -> true))
  }

  it should "take the Scaladoc and annotations of the method an undocumented override implements" in {
    // `LiveCustomerService`'s methods have neither Scaladoc nor annotations; the trait's have both
    val viaTrait = built(Tool.fromMethod((LiveCustomerService: CustomerService).findOrders))
    val viaClass = built(Tool.fromMethod(LiveCustomerService.findOrders))
    viaClass.description shouldBe viaTrait.description
    viaClass.description shouldBe tools("find_orders").description
    parameters(viaClass) shouldBe parameters(viaTrait)
    val cancel = built(Tool.fromMethod(LiveCustomerService.cancelOrder))
    parameters(cancel)("properties")("orderId")("description").str shouldBe "The order to cancel"
  }

  it should "take a method with an empty parameter list as a function" in {
    val ping = built(Tool.fromMethod(() => LiveCustomerService.ping()))
    ping.name shouldBe "ping"
    ping.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
  }

  it should "evaluate the qualifier once, when the tool is built" in {
    var made                       = 0
    def service(): CustomerService = { made += 1; LiveCustomerService }
    val cancel                     = built(Tool.fromMethod(service().cancelOrder))
    cancel.execute(ujson.Obj("orderId" -> "O-1", "reason" -> "x"))
    cancel.execute(ujson.Obj("orderId" -> "O-2", "reason" -> "y"))
    made shouldBe 1
  }

  it should "read Scaladoc from the TASTy of a class compiled in another run" in {
    val palindrome = built(Tool.fromMethod(DocumentedFixture.isPalindrome))
    palindrome.name shouldBe "is_palindrome"
    palindrome.description should startWith("Check if a word is a palindrome.")
    parameters(palindrome)("properties")("word")("description").str shouldBe "The word to check"
    palindrome.execute(ujson.Obj("word" -> "Level")) shouldBe Right(ujson.Bool(true))
  }

  "Scaladoc" should "be read as its main text and its @param tags, with links written as their text" in {
    val (text, params) = ToolMacros.scaladoc(
      """/** Looks up a [[Customer]] by [[org.llm4s.Id its id]].
        |  *
        |  * @param id   the id
        |  *             of the customer
        |  * @param
        |  * @return the customer
        |  */""".stripMargin
    )
    text shouldBe Some("Looks up a Customer by its id.")
    params shouldBe Map("id" -> "the id of the customer")
    ToolMacros.scaladoc("/** @param x only a tag */") shouldBe (None, Map("x" -> "only a tag"))
  }

  "A tool name" should "be the method name in snake_case" in {
    ToolMacros.snakeCase("findOrders") shouldBe "find_orders"
    ToolMacros.snakeCase("getHTTPStatus") shouldBe "get_http_status"
    ToolMacros.snakeCase("v2Lookup") shouldBe "v2_lookup"
    ToolMacros.snakeCase("ping") shouldBe "ping"
  }

  it should "be ASCII snake_case under a Turkish default locale, where I lower-cases to a dotless i (#3983)" in {
    val previous = java.util.Locale.getDefault
    try {
      java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr"))
      ToolMacros.snakeCase("listItems") shouldBe "list_items"
      ToolMacros.snakeCase("getId") shouldBe "get_id"
      ToolMacros.snakeCase("isIdle") shouldBe "is_idle"
      ToolMacros.ValidName.matches(ToolMacros.snakeCase("listItems")) shouldBe true
    } finally java.util.Locale.setDefault(previous)
  }

  "Tools.derive on a three-method trait" should "yield three tools with names, schemas and descriptions, callable by an agent" in {
    val derived = built(Tools.derive[WeatherService](LiveWeatherService))
    derived.map(_.name) shouldBe Seq("current_temp", "rain_chance", "summary")

    val byName = derived.map(t => t.name -> t).toMap
    byName("current_temp").description shouldBe "Current temperature in Celsius."
    parameters(byName("current_temp"))("properties")("city")("description").str shouldBe "city name"
    parameters(byName("current_temp"))("required").arr.map(_.str) shouldBe Seq("city")

    byName("rain_chance").description shouldBe "Forecast rain probability as a percentage"
    parameters(byName("rain_chance"))("properties")("city")("description").str shouldBe "City name"
    parameters(byName("rain_chance"))("required").arr.map(_.str) shouldBe Seq("city")

    byName("summary").description shouldBe "summary"
    parameters(byName("summary"))("properties")("city")("description").str shouldBe "city"
    parameters(byName("summary"))("required").arr.map(_.str) shouldBe Seq("city")

    val model = ScriptedLLMClient.sequence(
      Reply.toolCall("current_temp", """{"city": "Berlin"}"""),
      Reply.toolCall("rain_chance", """{"city": "Berlin"}"""),
      Reply.toolCall("summary", """{"city": "Berlin"}"""),
      Reply.text("Berlin is 18.5C with a 20% chance of rain: Mild in Berlin.")
    )
    val outcome = for {
      registry <- ToolRegistry.of(derived)
      agent    <- Agent.builder("weather", model).withTools(registry).build()
      result   <- agent.run("Weather in Berlin?")
    } yield result

    outcome.map(_.answer) shouldBe Right(Some("Berlin is 18.5C with a 20% chance of rain: Mild in Berlin."))
  }

  "Tools.derive with Future results" should "return the value, or turn failures and timeouts into tool errors" in {
    val summary: ToolFunction[String] = built(Tool.fromMethod(LiveWeatherService.summary))
    summary.name shouldBe "summary"
    summary.execute(ujson.Obj("city" -> "Paris")) shouldBe Right(ujson.Str("Mild in Paris"))
    summary.execute(ujson.Obj("city" -> "fail")) shouldBe
      Left(ToolCallError.HandlerError("summary", "weather backend down"))
    summary.execute(ujson.Obj("city" -> "boom")) shouldBe
      Left(ToolCallError.HandlerError("summary", "java.lang.RuntimeException"))

    val never = Promise[String]().future
    MethodTools.fromFuture(never, 20.millis) match {
      case Left(message) => message should include("timed out")
      case Right(value)  => fail(s"expected timeout error, got $value")
    }
    MethodTools.fromFuture(Future.successful("ok"), 20.millis) shouldBe Right("ok")
  }

  it should "unwrap Either, Result and Try inside a Future the same way as plain results" in {
    val asyncTools = built(Tools.derive[AsyncResults](LiveAsyncResults)).map(t => t.name -> t).toMap

    asyncTools("find_either").execute(ujson.Obj("id" -> "ok")) shouldBe Right(ujson.Num(7))
    asyncTools("find_either").execute(ujson.Obj("id" -> "missing")) shouldBe
      Left(ToolCallError.HandlerError("find_either", "no such order"))
    asyncTools("find_either").execute(ujson.Obj("id" -> "fail")) shouldBe
      Left(ToolCallError.HandlerError("find_either", "backend down"))

    asyncTools("find_result").execute(ujson.Obj("id" -> "ok")) shouldBe Right(ujson.Num(7))
    asyncTools("find_result").execute(ujson.Obj("id" -> "missing")) match {
      case Left(ToolCallError.HandlerError("find_result", message)) => message should include("no such order")
      case other                                                    => fail(s"expected the Result's error, got $other")
    }
    asyncTools("find_result").execute(ujson.Obj("id" -> "fail")) shouldBe
      Left(ToolCallError.HandlerError("find_result", "backend down"))

    asyncTools("find_try").execute(ujson.Obj("id" -> "ok")) shouldBe Right(ujson.Num(7))
    asyncTools("find_try").execute(ujson.Obj("id" -> "missing")) shouldBe
      Left(ToolCallError.HandlerError("find_try", "no such order"))
    asyncTools("find_try").execute(ujson.Obj("id" -> "fail")) shouldBe
      Left(ToolCallError.HandlerError("find_try", "backend down"))

    val fromEitherMethod: ToolFunction[Int] = built(Tool.fromMethod(LiveAsyncResults.findEither))
    val fromResultMethod: ToolFunction[Int] = built(Tool.fromMethod(LiveAsyncResults.findResult))
    fromEitherMethod.execute(ujson.Obj("id" -> "ok")) shouldBe Right(ujson.Num(7))
    fromResultMethod.execute(ujson.Obj("id" -> "ok")) shouldBe Right(ujson.Num(7))
  }

  "Tools.derive with default parameters" should "omit synthetic default getters and keep parameters required" in {
    val derived = built(Tools.derive[WithDefaults](LiveWithDefaults))
    derived.map(_.name) shouldBe Seq("greet")
    val greet = derived.head
    parameters(greet)("required").arr.map(_.str) shouldBe Seq("name", "greeting")
    greet.execute(ujson.Obj("name" -> "Ada", "greeting" -> "Hi")) shouldBe Right(ujson.Str("Hi, Ada"))
  }

  "Tools.derive on a class with non-public methods" should "leave out private, protected and package-private methods" in {
    val derived = built(Tools.derive[WithPrivate](new WithPrivate))
    derived.map(_.name) shouldBe Seq("public_tool")
    derived.head.execute(ujson.Obj("x" -> 4)) shouldBe Right(ujson.Num(5))
  }
}
