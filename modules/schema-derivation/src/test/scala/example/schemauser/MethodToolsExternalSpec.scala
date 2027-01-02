package example.schemauser

import org.llm4s.error.ValidationError
import org.llm4s.schema.*
import org.llm4s.toolapi.ToolCallError
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.Future

/**
 * Tools derived from methods in a package outside `org.llm4s`, as a user's are: the code the macros generate must
 * compile and run there (#2326).
 */
class MethodToolsExternalSpec extends AnyFlatSpec with Matchers {

  /** Converts temperatures. */
  trait Temperatures {

    /**
     * Celsius as Fahrenheit.
     *
     * @param celsius degrees Celsius
     */
    def toFahrenheit(celsius: Double): Double

    @description("Refuses a temperature below absolute zero")
    def check(kelvin: Double): Either[String, Boolean]
  }

  object Converter extends Temperatures {
    def toFahrenheit(celsius: Double): Double          = celsius * 9 / 5 + 32
    def check(kelvin: Double): Either[String, Boolean] = if (kelvin < 0) Left("below absolute zero") else Right(true)
  }

  "Tools derived outside org.llm4s" should "be described by Scaladoc and call the service" in {
    val tools = Tools.derive[Temperatures](Converter).fold(e => fail(e.formatted), identity)
    tools.map(_.name) shouldBe Seq("check", "to_fahrenheit")
    tools(1).description shouldBe "Celsius as Fahrenheit."
    tools(1).execute(ujson.Obj("celsius" -> 100)) shouldBe Right(ujson.Num(212))
    tools.head.execute(ujson.Obj("kelvin" -> -1)) shouldBe Left(
      ToolCallError.HandlerError("check", "below absolute zero")
    )
  }

  it should "build the tool of one method" in {
    val tool = Tool.fromMethod(Converter.toFahrenheit).fold(e => fail(e.formatted), identity)
    tool.name shouldBe "to_fahrenheit"
    tool.execute(ujson.Obj("celsius" -> 0)) shouldBe Right(ujson.Num(32))
  }

  it should "support Future results outside org.llm4s" in {
    trait AsyncEcho {
      def echo(text: String): Future[String]
      def checked(n: Int): Future[Either[String, Int]]
      def lookup(id: String): Future[Result[Int]]
    }
    object LiveAsyncEcho extends AsyncEcho {
      def echo(text: String): Future[String] = Future.successful(s"echo:$text")
      def checked(n: Int): Future[Either[String, Int]] =
        if (n < 0) Future.successful(Left("negative")) else Future.successful(Right(n))
      def lookup(id: String): Future[Result[Int]] =
        if (id == "missing") Future.successful(Left(ValidationError.invalid("id", "not found")))
        else Future.successful(Right(42))
    }
    val tools =
      Tools.derive[AsyncEcho](LiveAsyncEcho).fold(e => fail(e.formatted), identity).map(t => t.name -> t).toMap
    tools.keySet shouldBe Set("checked", "echo", "lookup")
    tools("echo").execute(ujson.Obj("text" -> "hi")) shouldBe Right(ujson.Str("echo:hi"))
    tools("checked").execute(ujson.Obj("n" -> 3)) shouldBe Right(ujson.Num(3))
    tools("checked").execute(ujson.Obj("n" -> -1)) shouldBe Left(ToolCallError.HandlerError("checked", "negative"))
    tools("lookup").execute(ujson.Obj("id" -> "ok")) shouldBe Right(ujson.Num(42))
    tools("lookup").execute(ujson.Obj("id" -> "missing")) match {
      case Left(ToolCallError.HandlerError("lookup", msg)) => msg should include("not found")
      case other                                           => fail(s"expected Result error, got $other")
    }
  }
}
