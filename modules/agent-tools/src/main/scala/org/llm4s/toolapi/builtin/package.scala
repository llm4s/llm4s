package org.llm4s.toolapi

/**
 * Built-in tools for common agent operations.
 *
 * Every factory returns a `Result`: a tool is `toolSafe` (its default configuration) or `createSafe(config)`, and the
 * search tools' `create(toolConfig)`. Chain them in a `for` and hand the tools to `ToolRegistry.of` or to
 * `AgentBuilder.withTools`.
 *
 * == Core Utilities (No API Keys Required) ==
 *
 * {{{
 * import org.llm4s.toolapi.ToolRegistry
 * import org.llm4s.toolapi.builtin.core._
 *
 * for {
 *   dateTime   <- DateTimeTool.toolSafe
 *   calculator <- CalculatorTool.toolSafe
 *   uuid       <- UUIDTool.toolSafe
 *   json       <- JSONTool.toolSafe
 *   registry   <- ToolRegistry.of(Seq(dateTime, calculator, uuid, json))
 * } yield registry
 * }}}
 *
 * == File System Tools ==
 *
 * {{{
 * import org.llm4s.toolapi.ToolRegistry
 * import org.llm4s.toolapi.builtin.filesystem._
 *
 * val config = FileConfig(maxFileSize = 512 * 1024, allowedPaths = Some(Seq("/srv/agent-data")))
 * for {
 *   readFile <- ReadFileTool.createSafe(config)
 *   listDir  <- ListDirectoryTool.createSafe(config)
 *   fileInfo <- FileInfoTool.createSafe(config)
 *   registry <- ToolRegistry.of(Seq(readFile, listDir, fileInfo))
 * } yield registry
 * }}}
 *
 * == HTTP Tools ==
 *
 * {{{
 * import scala.concurrent.duration._
 * import org.llm4s.toolapi.builtin.http._
 *
 * HTTPTool.createSafe(HttpConfig(timeout = 10.seconds, allowedDomains = Some(Seq("api.example.com"))))
 * }}}
 *
 * == Shell Tools ==
 *
 * {{{
 * import org.llm4s.toolapi.builtin.shell._
 *
 * // Read-only shell (safe commands)
 * ShellTool.createSafe(ShellConfig.readOnly())
 *
 * // Development shell with common dev tools
 * ShellTool.createSafe(ShellConfig.development())
 * }}}
 *
 * == Search Tools ==
 *
 * {{{
 * import org.llm4s.config.ToolsConfigLoader
 * import org.llm4s.toolapi.builtin.search._
 *
 * for {
 *   toolConfig <- ToolsConfigLoader.loadDuckDuckGoSearchTool()
 *   search     <- DuckDuckGoSearchTool.create(toolConfig)
 * } yield search
 * }}}
 *
 * == All Built-in Tools ==
 *
 * {{{
 * import org.llm4s.toolapi.builtin.BuiltinTools
 * import org.llm4s.toolapi.builtin.filesystem.FileConfig
 *
 * // Core utilities and read-only HTTP (no files, no shell)
 * val tools = BuiltinTools.withHttpSafe()
 *
 * // Chosen tools with their own configuration
 * val chosen = BuiltinTools.customSafe(fileConfig = Some(FileConfig(allowedPaths = Some(Seq("/srv/agent-data")))))
 * }}}
 *
 * @see [[org.llm4s.toolapi.builtin.core]] for core utility tools
 * @see [[org.llm4s.toolapi.builtin.filesystem]] for file system tools
 * @see [[org.llm4s.toolapi.builtin.http]] for HTTP tools
 * @see [[org.llm4s.toolapi.builtin.shell]] for shell tools
 * @see [[org.llm4s.toolapi.builtin.search]] for search tools
 */
package object builtin
