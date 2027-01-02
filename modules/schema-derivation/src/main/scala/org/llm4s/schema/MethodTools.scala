package org.llm4s.schema

import org.llm4s.toolapi.ToolFunction
import org.llm4s.types.Result
import upickle.default.{ ReadWriter, Reader }

import scala.concurrent.{ Await, Future }
import scala.concurrent.duration.{ DurationInt, FiniteDuration }
import scala.util.Try

/**
 * What the code [[ToolMacros]] generates calls at run time: everything about a method-made tool that does not need
 * the compiler. Internal to the module.
 */
private[schema] object MethodTools {

  /**
   * The tool of one method. `fields`, `schemas`, `readers` and `descriptions` are its parameters, in order;
   * `invoke` calls the method with the decoded arguments, in the same order.
   */
  def build[R](
    name: String,
    description: String,
    fields: List[String],
    schemas: List[SchemaOf[?]],
    readers: List[Reader[?]],
    descriptions: List[Option[String]],
    invoke: List[Any] => Either[String, R]
  )(using ReadWriter[R]): Result[ToolFunction[R]] = {
    val arguments = SchemaOf.product[Any](name, Some(description), fields, schemas, descriptions, fields.map(_ => None))
    Tool.parametersOf(name, arguments).map { parameters =>
      ToolFunction[R](
        name,
        description,
        parameters,
        extractor =>
          Tool
            .decodeFields(parameters, extractor.params, readers)
            .left
            .map(Tool.refused)
            .flatMap(arguments => invoke(arguments).left.map(org.llm4s.toolapi.ToolHandlerError.failed))
      )
    }
  }

  /** A method's `Result`: its error, formatted, is the tool's. */
  def fromResult[R](result: Result[R]): Either[String, R] = result.left.map(_.formatted)

  /** Default wait when a derived tool calls a method that returns a `Future`. */
  private[schema] val DefaultFutureTimeout: FiniteDuration = 30.seconds

  /** A method's `Try`: a failure's message is the tool's error. */
  def fromTry[R](result: Try[R]): Either[String, R] =
    result.toEither.left.map(e => Option(e.getMessage).getOrElse(e.getClass.getName))

  /** A method's `Future`: awaited up to `timeout`; a failure or timeout's message is the tool's error. */
  def fromFuture[R](result: Future[R], timeout: FiniteDuration = DefaultFutureTimeout): Either[String, R] =
    fromTry(Try(Await.result(result, timeout)))

  /** The tools of a service, or the first that could not be built. */
  def all(tools: List[Result[ToolFunction[?]]]): Result[Seq[ToolFunction[?]]] =
    tools.foldRight[Result[List[ToolFunction[?]]]](Right(Nil)) { (tool, rest) =>
      for {
        t  <- tool
        ts <- rest
      } yield t :: ts
    }
}
