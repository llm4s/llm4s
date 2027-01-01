package org.llm4s.caliban

import org.llm4s.annotation.Experimental

/** The root GraphQL operation type a [[CalibanTool]] exposes. */
@Experimental
enum CalibanOperation {

  /** A read-only root `Query` field. */
  case Query

  /** A root `Mutation` field; requires `CalibanOptions.withAllowMutations(true)`. */
  case Mutation
}

/**
 * One root query or mutation field of a Caliban `GraphQL` API offered to a model as a tool, before it is built into a
 * [[org.llm4s.toolapi.ToolFunction ToolFunction]] by [[CalibanTools.registry]] or [[CalibanTools.fieldTools]].
 *
 * The tool's parameter schema is derived from the field's arguments in Caliban's introspection schema. For a field that
 * returns an object, list of objects, interface or union, [[selection]] sets the GraphQL selection set sent with the
 * query; when `None`, one is derived automatically from the return type's scalar and enum fields up to
 * [[CalibanOptions.maxSelectionDepth]].
 *
 * Create one with [[CalibanTools.query]] or [[CalibanTools.mutation]].
 *
 * @param name             the tool's name, as the model calls it; `[a-zA-Z0-9_-]{1,64}`
 * @param fieldName        the root field name on the API's `Query` or `Mutation` type
 * @param operation        whether the field belongs to `Query` or `Mutation`
 * @param selection        optional GraphQL selection set (without outer braces) for non-scalar return types
 * @param requiresApproval whether an agent should ask before running the tool; `false` for queries and `true` for
 *                         mutations by default; read with [[CalibanTools.requiringApproval]]
 * @param description      optional description shown to the model in place of the field's introspection description
 */
@Experimental
final case class CalibanTool private (
  name: String,
  fieldName: String,
  operation: CalibanOperation,
  selection: Option[String],
  requiresApproval: Boolean,
  description: Option[String]
) {

  /** Sets whether an agent should ask before the tool runs. */
  def withRequiresApproval(requiresApproval: Boolean): CalibanTool = copy(requiresApproval = requiresApproval)

  /** Sets the GraphQL selection set (without outer braces) used for non-scalar return types. */
  def withSelection(selection: String): CalibanTool = copy(selection = Some(selection))

  /** Sets or clears the GraphQL selection set; `None` restores automatic selection from introspection. */
  def withSelection(selection: Option[String]): CalibanTool = copy(selection = selection)

  /** Sets the description shown to the model, in place of the field's introspection description. */
  def withDescription(description: String): CalibanTool = copy(description = Some(description))

  /** Sets or clears the description shown to the model; `None` uses the field's introspection description. */
  def withDescription(description: Option[String]): CalibanTool = copy(description = description)
}

/** Creates a [[CalibanTool]]; [[CalibanTools.query]] and [[CalibanTools.mutation]] are the usual ways in. */
@Experimental
object CalibanTool {

  /**
   * Creates a [[CalibanTool]] for `fieldName` on `operation`, with automatic selection and no custom description.
   *
   * @param name             the tool's name, matching `[a-zA-Z0-9_-]{1,64}`
   * @param fieldName        the root field name in the GraphQL schema
   * @param operation        whether the field is on `Query` or `Mutation`
   * @param requiresApproval whether an agent should ask before running the tool
   */
  def apply(
    name: String,
    fieldName: String,
    operation: CalibanOperation,
    requiresApproval: Boolean
  ): CalibanTool =
    new CalibanTool(name, fieldName, operation, None, requiresApproval, None)
}
