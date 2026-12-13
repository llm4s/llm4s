package org.llm4s.agent.agui

import org.llm4s.annotation.Experimental

/**
 * One AG-UI `Interrupt` of a `RUN_FINISHED` interrupt outcome: something the run needs answered before it continues
 * (design, decision 4). `id` is the llm4s `InterruptId` as it is, composite ids (`p~c`) included, and a `resume`
 * entry answers it by that id.
 *
 * @param id the interrupt id
 * @param reason `tool_call`, `input_required`, or an `llm4s:*` reason
 * @param message a prompt for whoever answers: an approval's reason
 * @param toolCallId the tool call it is bound to, for a root thread's tool-bound interrupt
 * @param responseSchema the JSON Schema of the expected answer: an approval's
 * @param subagentRunId the subagent run that raised it, for a delegated interrupt
 * @param metadata extra fields: `ag-ui:tool-execution` for a root approval, and the llm4s details under `llm4s`
 */
@Experimental
final case class AguiInterrupt private (
  id: String,
  reason: String,
  message: Option[String],
  toolCallId: Option[String],
  responseSchema: Option[ujson.Obj],
  subagentRunId: Option[String],
  metadata: ujson.Obj
):
  def withId(value: String): AguiInterrupt                        = copy(id = value)
  def withReason(value: String): AguiInterrupt                    = copy(reason = value)
  def withMessage(value: String): AguiInterrupt                   = copy(message = Some(value))
  def withMessage(value: Option[String]): AguiInterrupt           = copy(message = value)
  def withToolCallId(value: String): AguiInterrupt                = copy(toolCallId = Some(value))
  def withToolCallId(value: Option[String]): AguiInterrupt        = copy(toolCallId = value)
  def withResponseSchema(value: ujson.Obj): AguiInterrupt         = copy(responseSchema = Some(value))
  def withResponseSchema(value: Option[ujson.Obj]): AguiInterrupt = copy(responseSchema = value)
  def withSubagentRunId(value: String): AguiInterrupt             = copy(subagentRunId = Some(value))
  def withSubagentRunId(value: Option[String]): AguiInterrupt     = copy(subagentRunId = value)
  def withMetadata(value: ujson.Obj): AguiInterrupt               = copy(metadata = value)

  /** The interrupt's AG-UI JSON; an absent field is left out, and so is an empty `metadata`. */
  def toJson: ujson.Obj =
    val obj = ujson.Obj("id" -> id, "reason" -> reason)
    message.foreach(m => obj("message") = m)
    toolCallId.foreach(t => obj("toolCallId") = t)
    responseSchema.foreach(s => obj("responseSchema") = ujson.copy(s))
    subagentRunId.foreach(s => obj("subagentRunId") = s)
    if metadata.value.nonEmpty then obj("metadata") = ujson.copy(metadata)
    obj

@Experimental
object AguiInterrupt:

  def apply(
    id: String,
    reason: String,
    message: Option[String] = None,
    toolCallId: Option[String] = None,
    responseSchema: Option[ujson.Obj] = None,
    subagentRunId: Option[String] = None,
    metadata: ujson.Obj = ujson.Obj()
  ): AguiInterrupt =
    new AguiInterrupt(id, reason, message, toolCallId, responseSchema, subagentRunId, metadata)

  /**
   * The answer schema of an approval, root or delegated: the interrupts page's recommended `{approved, editedArgs?}`,
   * plus `reason`, llm4s's addition for a rejection (design, decision 4).
   */
  def approvalSchema: ujson.Obj = ujson.Obj(
    "type" -> "object",
    "properties" -> ujson.Obj(
      "approved"   -> ujson.Obj("type" -> "boolean"),
      "editedArgs" -> ujson.Obj("type" -> "object"),
      "reason"     -> ujson.Obj("type" -> "string")
    ),
    "required" -> ujson.Arr("approved")
  )
