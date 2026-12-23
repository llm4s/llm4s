/*
rule = PositionalPatternsGainFields
*/
package fix.v1

import org.llm4s.error.{ LLMError, ServiceError }
import org.llm4s.trace.TraceEvent

object PositionalPatternsGainFieldsTest {
  def describe(error: LLMError): String = error match {
    case ServiceError(message, status, provider, requestId) => s"$provider $status $message $requestId"
    case _                                                  => ""
  }

  def custom(event: TraceEvent): String = event match {
    case TraceEvent.CustomEvent(name, _, _) => name
    case _                                  => ""
  }

  // ToolQuestion and ToolQuestionRequest gained `answerSchema` (#3456)
  def questionCodecOf(question: org.llm4s.agent.graph.tool.ToolQuestion[String, String]): Any = question match {
    case org.llm4s.agent.graph.tool.ToolQuestion(codec, _) => codec
  }

  def questionOf(request: org.llm4s.agent.graph.toolloop.ToolQuestionRequest): ujson.Value = request match {
    case org.llm4s.agent.graph.toolloop.ToolQuestionRequest(_, _, question, _, _, _, _) => question
  }
}
