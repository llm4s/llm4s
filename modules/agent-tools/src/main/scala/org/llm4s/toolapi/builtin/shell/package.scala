package org.llm4s.toolapi.builtin

/**
 * Shell tools for executing system commands.
 *
 * These tools provide safe shell access with configurable
 * command allowlists and execution limits.
 *
 * == Configuration ==
 *
 * All shell tools require explicit command allowlisting via [[ShellConfig]]:
 *
 * - Allowed commands list (required for any execution)
 * - Working directory configuration
 * - Timeout limits
 * - Output size limits
 *
 * == Available Tools ==
 *
 * - [[ShellTool]]: Execute shell commands (requires explicit allowlist)
 *
 * @example
 * {{{
 * import scala.concurrent.duration._
 * import org.llm4s.toolapi.builtin.shell._
 * import org.llm4s.toolapi.ToolRegistry
 *
 * // Read-only shell (ls, cat, etc.)
 * val readOnlyShell = ShellTool.createSafe(ShellConfig.readOnly())
 *
 * // Development shell with common dev tools
 * val devShell = ShellTool.createSafe(ShellConfig.development(workingDirectory = Some("/path/to/project")))
 *
 * // Custom restricted shell
 * val customShell = ShellTool.createSafe(ShellConfig(allowedCommands = Seq("git", "npm"), timeout = 60.seconds))
 *
 * val tools = devShell.flatMap(shell => ToolRegistry.of(Seq(shell)))
 * }}}
 */
package object shell
