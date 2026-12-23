package org.llm4s.agent.guardrails

/**
 * Marks a guardrail that checks the form of the text it is given (its length, that it is JSON, its JSON's shape) and
 * not what the text says. `ToolGuardrailMiddleware` guards a JSON value in two forms, and gives a check of this kind
 * the JSON text in both: the form with its strings written unescaped is not JSON, and is not the length the value has.
 */
private[llm4s] trait SerializedFormCheck

/** A guardrail made of others, which `ToolGuardrailMiddleware` reaches into for their [[SerializedFormCheck]]s. */
private[llm4s] trait ComposedGuardrail[A] {

  /** The same composition over `change` of each member. */
  private[llm4s] def mapMembers(change: Guardrail[A] => Guardrail[A]): Guardrail[A]
}
