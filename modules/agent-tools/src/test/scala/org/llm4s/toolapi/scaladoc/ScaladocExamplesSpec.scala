package org.llm4s.toolapi.scaladoc

import org.llm4s.testutil.GuideMirror
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path }
import scala.jdk.CollectionConverters._

/**
 * Every Scala example in the Scaladoc of `llm4s-agent-tools`, as written, so that each one compiles against the
 * real API (#3065): an example that names a method that does not exist, or calls one with the wrong arguments, fails
 * the build. [[ScaladocExamplesSpec]] fails when an example and its copy here differ, or when a copy has no example.
 *
 * The copies are only compiled, never run: some read the application's configuration or name directories of a
 * machine that is not this one. Each returns what it builds, so none of its values is unused.
 */
object ScaladocExamples {

  /** org/llm4s/config/ToolsConfigLoader.scala */
  def toolsConfigLoader: Any = {
    // guide-block
    import org.llm4s.config.ToolsConfigLoader
    import org.llm4s.toolapi.builtin.search.BraveSearchTool

    for
      config <- ToolsConfigLoader.loadBraveSearchTool()
      tool   <- BraveSearchTool.create(config)
    yield tool
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/BuiltinTools.scala */
  def builtintools: Any = {
    // guide-block
    import org.llm4s.toolapi.ToolRegistry
    import org.llm4s.toolapi.builtin.BuiltinTools

    // Safe tools for production use; `BuiltinTools.registry` also reports each tool's hints (read-only, ...)
    for {
      tools    <- BuiltinTools.withHttpSafe()
      registry <- BuiltinTools.registry(tools)
    } yield registry

    // Development tools with file and shell access
    for {
      tools <- BuiltinTools.developmentSafe(
        workingDirectory = Some("/home/user/project")
      )
      registry <- ToolRegistry.of(tools)
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/package.scala */
  def builtinPackage: Any = {
    // guide-block
    import org.llm4s.toolapi.ToolRegistry
    import org.llm4s.toolapi.builtin.core._

    for {
      dateTime   <- DateTimeTool.toolSafe
      calculator <- CalculatorTool.toolSafe
      uuid       <- UUIDTool.toolSafe
      json       <- JSONTool.toolSafe
      registry   <- ToolRegistry.of(Seq(dateTime, calculator, uuid, json))
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/package.scala */
  def builtinPackage2: Any = {
    // guide-block
    import org.llm4s.toolapi.ToolRegistry
    import org.llm4s.toolapi.builtin.filesystem._

    val config = FileConfig(maxFileSize = 512 * 1024, allowedPaths = Some(Seq("/srv/agent-data")))
    for {
      readFile <- ReadFileTool.createSafe(config)
      listDir  <- ListDirectoryTool.createSafe(config)
      fileInfo <- FileInfoTool.createSafe(config)
      registry <- ToolRegistry.of(Seq(readFile, listDir, fileInfo))
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/package.scala */
  def builtinPackage3: Any = {
    // guide-block
    import scala.concurrent.duration._
    import org.llm4s.toolapi.builtin.http._

    HTTPTool.createSafe(HttpConfig(timeout = 10.seconds, allowedDomains = Some(Seq("api.example.com"))))
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/package.scala */
  def builtinPackage4: Any = {
    // guide-block
    import org.llm4s.toolapi.builtin.shell._

    // Read-only shell (safe commands)
    ShellTool.createSafe(ShellConfig.readOnly())

    // Development shell with common dev tools
    ShellTool.createSafe(ShellConfig.development())
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/package.scala */
  def builtinPackage5: Any = {
    // guide-block
    import org.llm4s.config.ToolsConfigLoader
    import org.llm4s.toolapi.builtin.search._

    for {
      toolConfig <- ToolsConfigLoader.loadDuckDuckGoSearchTool()
      search     <- DuckDuckGoSearchTool.create(toolConfig)
    } yield search
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/package.scala */
  def builtinPackage6: Any = {
    // guide-block
    import org.llm4s.toolapi.builtin.BuiltinTools
    import org.llm4s.toolapi.builtin.filesystem.FileConfig

    // Core utilities and read-only HTTP (no files, no shell)
    val tools = BuiltinTools.withHttpSafe()

    // Chosen tools with their own configuration
    val chosen = BuiltinTools.customSafe(fileConfig = Some(FileConfig(allowedPaths = Some(Seq("/srv/agent-data")))))
    // end-guide-block
    (tools, chosen)
  }

  /** org/llm4s/toolapi/builtin/core/CalculatorTool.scala */
  def coreCalculatortool: Any = {
    // guide-block
    import org.llm4s.toolapi.ToolRegistry
    import org.llm4s.toolapi.builtin.core.CalculatorTool

    for {
      calculator <- CalculatorTool.toolSafe
      registry   <- ToolRegistry.of(Seq(calculator))
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/core/DateTimeTool.scala */
  def coreDatetimetool: Any = {
    // guide-block
    import org.llm4s.toolapi.ToolRegistry
    import org.llm4s.toolapi.builtin.core.DateTimeTool

    for {
      dateTime <- DateTimeTool.toolSafe
      registry <- ToolRegistry.of(Seq(dateTime))
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/core/JSONTool.scala */
  def coreJsontool: Any = {
    // guide-block
    import org.llm4s.toolapi.ToolRegistry
    import org.llm4s.toolapi.builtin.core.JSONTool

    for {
      json     <- JSONTool.toolSafe
      registry <- ToolRegistry.of(Seq(json))
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/core/UUIDTool.scala */
  def coreUuidtool: Any = {
    // guide-block
    import org.llm4s.toolapi.ToolRegistry
    import org.llm4s.toolapi.builtin.core.UUIDTool

    for {
      uuid     <- UUIDTool.toolSafe
      registry <- ToolRegistry.of(Seq(uuid))
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/core/package.scala */
  def corePackage: Any = {
    // guide-block
    import org.llm4s.toolapi.builtin.core._
    import org.llm4s.toolapi.ToolRegistry

    // Recommended: Safe API returning Result
    for {
      dateTime   <- DateTimeTool.toolSafe
      calculator <- CalculatorTool.toolSafe
      uuid       <- UUIDTool.toolSafe
      json       <- JSONTool.toolSafe
      registry   <- ToolRegistry.of(Seq(dateTime, calculator, uuid, json))
    } yield registry

    // Or use the convenience val
    allToolsSafe.flatMap(ToolRegistry.of)
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/filesystem/FileInfoTool.scala */
  def filesystemFileinfotool: Any = {
    // guide-block
    import org.llm4s.toolapi.builtin.filesystem._

    for {
      infoTool <- FileInfoTool.createSafe(FileConfig(allowedPaths = Some(Seq("/srv/agent-data"))))
      registry <- org.llm4s.toolapi.ToolRegistry.of(Seq(infoTool))
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/filesystem/ListDirectoryTool.scala */
  def filesystemListdirectorytool: Any = {
    // guide-block
    import org.llm4s.toolapi.builtin.filesystem._

    // a directory reached through a link (`/tmp` on macOS) is refused unless followSymlinks is set
    for {
      listTool <- ListDirectoryTool.createSafe(FileConfig(allowedPaths = Some(Seq("/srv/agent-data"))))
      registry <- org.llm4s.toolapi.ToolRegistry.of(Seq(listTool))
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/filesystem/ReadFileTool.scala */
  def filesystemReadfiletool: Any = {
    // guide-block
    import org.llm4s.toolapi.builtin.filesystem._

    for {
      readTool <- ReadFileTool.createSafe(
        FileConfig(maxFileSize = 512 * 1024, allowedPaths = Some(Seq("/home/user/workspace")))
      )
      registry <- org.llm4s.toolapi.ToolRegistry.of(Seq(readTool))
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/filesystem/WriteFileTool.scala */
  def filesystemWritefiletool: Any = {
    // guide-block
    import org.llm4s.toolapi.builtin.filesystem._

    for {
      writeTool <- WriteFileTool.createSafe(WriteConfig(allowedPaths = Seq("/home/user/output")))
      registry  <- org.llm4s.toolapi.ToolRegistry.of(Seq(writeTool))
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/filesystem/package.scala */
  def filesystemPackage: Any = {
    // guide-block
    import org.llm4s.toolapi.builtin.filesystem._
    import org.llm4s.toolapi.ToolRegistry

    // Read-only tools with default config (blocked: FileConfig.DefaultBlockedPaths)
    for {
      readFile <- ReadFileTool.toolSafe
      listDir  <- ListDirectoryTool.toolSafe
      fileInfo <- FileInfoTool.toolSafe
      registry <- ToolRegistry.of(Seq(readFile, listDir, fileInfo))
    } yield registry

    // Or use the convenience val
    readOnlyToolsSafe.flatMap(ToolRegistry.of)

    // Tools with custom restrictions
    val config = FileConfig(
      maxFileSize = 512 * 1024,
      allowedPaths = Some(Seq("/tmp", "/home/user/workspace"))
    )

    for {
      readFile <- ReadFileTool.createSafe(config)
      listDir  <- ListDirectoryTool.createSafe(config)
      registry <- ToolRegistry.of(Seq(readFile, listDir))
    } yield registry

    // Write tool with explicit allowlist
    val writeConfig = WriteConfig(
      allowedPaths = Seq("/tmp/output"),
      allowOverwrite = true
    )

    for {
      writeTool <- WriteFileTool.createSafe(writeConfig)
      registry  <- ToolRegistry.of(Seq(writeTool))
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/http/HTTPTool.scala */
  def httpHttptool: Any = {
    // guide-block
    import org.llm4s.toolapi.builtin.http._

    for {
      httpTool <- HTTPTool.createSafe(
        HttpConfig(allowedDomains = Some(Seq("api.example.com")), allowedMethods = Seq("GET", "POST"))
      )
      registry <- org.llm4s.toolapi.ToolRegistry.of(Seq(httpTool))
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/http/package.scala */
  def httpPackage: Any = {
    // guide-block
    import scala.concurrent.duration._
    import org.llm4s.toolapi.builtin.http._
    import org.llm4s.toolapi.ToolRegistry

    // Read-only HTTP tool (GET/HEAD only)
    for {
      readOnlyTool <- HTTPTool.createSafe(HttpConfig.readOnly())
      registry     <- ToolRegistry.of(Seq(readOnlyTool))
    } yield registry

    // Restricted to specific domains
    for {
      restrictedTool <- HTTPTool.createSafe(HttpConfig.restricted(Seq("api.example.com", "data.example.org")))
      registry       <- ToolRegistry.of(Seq(restrictedTool))
    } yield registry

    // The default methods (GET and HEAD) and SSRF guard, with a longer timeout and a larger response cap
    for {
      fullTool <- HTTPTool.createSafe(HttpConfig(timeout = 60.seconds, maxResponseSize = 50 * 1024 * 1024))
      registry <- ToolRegistry.of(Seq(fullTool))
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/search/DuckDuckGoSearchTool.scala */
  def searchDuckduckgosearchtool: Any = {
    // guide-block
    import org.llm4s.config.ToolsConfigLoader
    import org.llm4s.toolapi.builtin.search._

    // Load configuration at the application edge
    val toolConfigResult = ToolsConfigLoader.loadDuckDuckGoSearchTool()

    for {
      toolConfig <- toolConfigResult
      searchTool <- DuckDuckGoSearchTool.create(toolConfig)
      registry   <- org.llm4s.toolapi.ToolRegistry.of(Seq(searchTool))
    } yield registry
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/search/DuckDuckGoSearchTool.scala */
  def searchDuckduckgosearchtool2: Any = {
    // guide-block
    import org.llm4s.config.DuckDuckGoSearchToolConfig
    import org.llm4s.toolapi.builtin.search.DuckDuckGoSearchTool

    val testConfig = DuckDuckGoSearchToolConfig(apiUrl = "https://api.duckduckgo.com")
    val searchTool = DuckDuckGoSearchTool.create(testConfig)
    // end-guide-block
    searchTool
  }

  /** org/llm4s/toolapi/builtin/search/DuckDuckGoSearchTool.scala */
  def searchDuckduckgosearchtool3: Any = {
    // guide-block
    import scala.concurrent.duration._
    import org.llm4s.config.ToolsConfigLoader
    import org.llm4s.toolapi.builtin.search._

    // Load config at the application edge, then create the tool with custom runtime settings
    for {
      toolConfig <- ToolsConfigLoader.loadDuckDuckGoSearchTool()
      searchTool <- DuckDuckGoSearchTool.create(
        toolConfig = toolConfig,
        config = Some(DuckDuckGoSearchConfig(timeout = 5.seconds, maxResults = 5, safeSearch = true))
      )
    } yield searchTool
    // end-guide-block
  }

  /** org/llm4s/toolapi/builtin/search/package.scala */
  def searchPackage: Any = {
    // guide-block
    import org.llm4s.config.ToolsConfigLoader
    import org.llm4s.toolapi.builtin.search._
    import org.llm4s.toolapi.ToolRegistry
    import org.llm4s.types.Result

    // Load and create all search tools using Result
    val searchTools: Result[ToolRegistry] = for {
      // Load DuckDuckGo configuration and create tool
      duckDuckGoConfig <- ToolsConfigLoader.loadDuckDuckGoSearchTool()
      duckDuckGoTool   <- DuckDuckGoSearchTool.create(duckDuckGoConfig)

      // Load Brave Search configuration and create tool
      braveConfig <- ToolsConfigLoader.loadBraveSearchTool()
      braveTool   <- BraveSearchTool.create(braveConfig)

      // Load Exa Search configuration and create tool
      exaConfig <- ToolsConfigLoader.loadExaSearchTool()
      exaTool   <- ExaSearchTool.create(exaConfig)

      // Register all tools
      tools <- ToolRegistry.of(Seq(duckDuckGoTool, braveTool, exaTool))
    } yield tools

    // A Left names the configuration or validation error
    val loaded: String = searchTools.fold(error => error.message, registry => registry.tools.map(_.name).mkString(", "))
    // end-guide-block
    loaded
  }

  /** org/llm4s/toolapi/builtin/search/package.scala */
  def searchPackage2: Any = {
    // guide-block
    import org.llm4s.config.ToolsConfigLoader
    import org.llm4s.toolapi.builtin.search.ExaSearchTool

    // Load just Exa Search
    val exaTool = for {
      config <- ToolsConfigLoader.loadExaSearchTool()
      tool   <- ExaSearchTool.create(config)
    } yield tool
    // end-guide-block
    exaTool
  }

  /** org/llm4s/toolapi/builtin/shell/ShellTool.scala */
  def shellShelltool: Any = {
    // guide-block
    import org.llm4s.toolapi.builtin.shell._

    // Read-only shell (safe commands)
    val readOnlyShell = ShellTool.createSafe(ShellConfig.readOnly())

    // Development shell (common dev tools)
    val devShell = ShellTool.createSafe(ShellConfig.development(workingDirectory = Some("/home/user/project")))

    val tools = devShell.flatMap(shell => org.llm4s.toolapi.ToolRegistry.of(Seq(shell)))
    // end-guide-block
    (readOnlyShell, tools)
  }

  /** org/llm4s/toolapi/builtin/shell/package.scala */
  def shellPackage: Any = {
    // guide-block
    import scala.concurrent.duration._
    import org.llm4s.toolapi.builtin.shell._
    import org.llm4s.toolapi.ToolRegistry

    // Read-only shell (ls, cat, etc.)
    val readOnlyShell = ShellTool.createSafe(ShellConfig.readOnly())

    // Development shell with common dev tools
    val devShell = ShellTool.createSafe(ShellConfig.development(workingDirectory = Some("/path/to/project")))

    // Custom restricted shell
    val customShell = ShellTool.createSafe(ShellConfig(allowedCommands = Seq("git", "npm"), timeout = 60.seconds))

    val tools = devShell.flatMap(shell => ToolRegistry.of(Seq(shell)))
    // end-guide-block
    (readOnlyShell, customShell, tools)
  }
}

/** Keeps [[ScaladocExamples]] and the module's Scaladoc examples the same, whitespace aside (#3065). */
class ScaladocExamplesSpec extends AnyFlatSpec with Matchers {

  private val Sources = "modules/agent-tools/src/main/scala"
  private val Copies  = "modules/agent-tools/src/test/scala/org/llm4s/toolapi/scaladoc/ScaladocExamplesSpec.scala"

  private def normalise(text: String): String = text.replaceAll("\\s+", " ").trim

  /** The `{{{ ... }}}` blocks of a source's Scaladoc, without the ` * ` margin, with the line each starts on. */
  private def blocks(relative: String): Vector[(Int, String)] = {
    val lines = GuideMirror.read(relative).split("\r?\n", -1).toVector
    val out   = Vector.newBuilder[(Int, String)]
    var i     = 0
    while (i < lines.length)
      if (lines(i).trim == "* {{{") {
        val start = i + 1
        var end   = start
        while (end < lines.length && lines(end).trim != "* }}}") end += 1
        require(end < lines.length, s"$relative:${i + 1}: a `{{{` block is never closed")
        out += (i + 1) -> lines.slice(start, end).map(_.replaceFirst("^\\s*\\*( |$)", "")).mkString("\n")
        i = end + 1
      } else i += 1
    out.result()
  }

  /** A block of configuration, not Scala: the HOCON of `llm4s.tools`. */
  private def isConfiguration(block: String): Boolean = block.trim.startsWith("llm4s {")

  private lazy val examples: Vector[(String, String)] = {
    val root  = GuideMirror.root.resolve(Sources)
    val files = Files.walk(root).iterator().asScala.filter(_.toString.endsWith(".scala")).toVector.sorted
    files.flatMap { (file: Path) =>
      val relative = GuideMirror.root.relativize(file).toString.replace('\\', '/')
      blocks(relative).collect { case (line, text) if !isConfiguration(text) => s"$relative:$line" -> text }
    }
  }

  private lazy val copies: Vector[String] = GuideMirror.regions(Copies).map { case (_, text) => normalise(text) }

  "Every Scala example in the module's Scaladoc" should "be compiled, as written, by ScaladocExamples" in {
    examples should not be empty
    val missing = examples.collect { case (where, text) if !copies.contains(normalise(text)) => s"$where:\n$text" }
    withClue(missing.mkString("\n\n"))(missing shouldBe empty)
  }

  "Every copy in ScaladocExamples" should "still be an example in the Scaladoc" in {
    val written = examples.map { case (_, text) => normalise(text) }.toSet
    val stale =
      GuideMirror.regions(Copies).collect { case (line, text) if !written(normalise(text)) => s"$Copies:$line" }
    withClue(stale.mkString("\n"))(stale shouldBe empty)
  }
}
