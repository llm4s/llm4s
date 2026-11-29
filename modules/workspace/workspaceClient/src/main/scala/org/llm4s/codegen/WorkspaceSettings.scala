package org.llm4s.codegen

/**
 * Configuration settings for workspace environment.
 *
 * Defines the directory, Docker image, and port configuration
 * for the containerized code workspace.
 *
 * @param workspaceDir directory path containing the codebase to work with
 * @param imageName Docker image name for the workspace container
 * @param hostPort host port for workspace communication
 *
 * @see [[WorkspaceConfigSupport]] for loading settings from configuration
 */
final case class WorkspaceSettings(
  workspaceDir: String,
  imageName: String,
  hostPort: Int
)

/**
 * Companion object with default workspace settings.
 */
object WorkspaceSettings {

  /**
   * Default Docker image for the workspace container: the one the release publishes for this library's version
   * (#3063), `ghcr.io/llm4s/workspace-runner:<version>`, the version read from this jar's manifest (`latest` when run
   * from classes, as in a build).
   */
  private[codegen] val DefaultImage: String =
    "ghcr.io/llm4s/workspace-runner:" +
      Option(classOf[WorkspaceSettings].getPackage).flatMap(p => Option(p.getImplementationVersion)).getOrElse("latest")

  /** Default host port for workspace communication */
  private[codegen] val DefaultPort = 8080
}
