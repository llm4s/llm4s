package org.llm4s.samples.agent

import org.llm4s.agent.{ Agent, AgentStatus }
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.samples.util.AgentResults
import org.llm4s.mcp._
import org.llm4s.toolapi.tools.WeatherTool
import org.slf4j.LoggerFactory

import scala.concurrent.duration._
import scala.util.Using

/**
 * Example demonstrating agent execution with MCP tool integration
 *
 * This example shows how an LLM agent can seamlessly use both local tools
 * and remote MCP tools with automatic fallback between transport protocols.
 *
 * Start the MCPServer first: sbt "samples/runMain org.llm4s.samples.mcp.DemonstrationMCPServer"
 * Then run: sbt "samples/runMain org.llm4s.samples.agent.MCPAgentExample"
 *
 * @needs service `DemonstrationMCPServer` running first, and a configured provider
 */
object MCPAgentExample {
  private val logger = LoggerFactory.getLogger(getClass)

  def main(args: Array[String]): Unit = {
    logger.info("🚀 MCP Agent Example - Agent with MCP Tools")

    // Set up MCP server configuration (automatically tries latest protocol with fallback)
    val serverConfig = MCPServerConfig.streamableHTTP(
      name = "mcp-tools-server",
      url = "http://localhost:8080/mcp",
      timeout = 30.seconds
    )

    val startTime = System.currentTimeMillis()
    val agentState = for {
      providerCfg     <- Llm4sConfig.defaultProvider()
      registryService <- Llm4sConfig.modelRegistryService()
      given org.llm4s.model.ModelRegistryService = registryService
      client      <- LLMConnect.getClient(providerCfg)
      weatherTool <- WeatherTool.toolSafe
      query = "Convert 100 USD to EUR and then check the weather in Paris"
      _     = logger.info(s"🎯 Running agent query: $query")
      agentState <- Using.resource(new MCPToolRegistry(Seq(serverConfig), Seq(weatherTool), 10.minutes)) {
        mcpRegistry =>
          val allTools = mcpRegistry.getAllTools
          logger.info(s"📦 Available tools (${allTools.size} total):")
          allTools.zipWithIndex.foreach { case (tool, index) =>
            val source = if (tool.description == org.llm4s.toolapi.tools.WeatherTool.Description) "local" else "MCP"
            logger.info(s"   ${index + 1}. ${tool.name} ($source): ${tool.description}")
          }
          Agent
            .builder("mcp-agent", client)
            .withTools(mcpRegistry)
            .withMaxSteps(5)
            .build()
            .flatMap(_.run(query))
      }
    } yield agentState

    val duration = System.currentTimeMillis() - startTime
    agentState match {
      case Right(finalState) =>
        finalState.status match {
          case AgentStatus.Completed(answer) =>
            logger.info(s"✅ Query successfully completed in ${duration}ms")
            logger.info(s"💬 Agent Response: $answer")
          case other =>
            logger.warn(s"❌ Query ended without an answer after ${duration}ms: ${AgentResults.describe(other)}")
        }

        // Show execution summary
        logger.info(s"📊 Summary: ${finalState.messages.size} messages, status ${finalState.status}")

      case Left(error) =>
        logger.info(s"❌ Query failed to completed in ${duration}ms")
        logger.error(s"❌ Query failed: $error")
    }

    logger.info("✨ MCP Agent Example completed!")
  }
}
