package org.llm4s.samples.workspace

import org.llm4s.config.Llm4sConfig
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.samples.workspace.ScalaFixerOfflineExample.{ Task, ask, report, writeProject }
import org.llm4s.workspace.ContainerisedWorkspace

import java.nio.file.Files
import scala.util.Using

/**
 * The agent of [[ScalaFixerOfflineExample]] on the configured model, with real Scala CLI in the workspace container.
 *
 * The image is the workspace-runner image with Scala CLI, which `src/main/docker/scala-cli/Dockerfile` of this module
 * builds. Commands in the container have no network. You are asked about each edit before it is applied.
 *
 * @needs service Docker and the image, and a configured provider
 *
 * @run sbt "workspaceSamples/runMain org.llm4s.samples.workspace.ScalaFixerExample <image> [port]"
 */
object ScalaFixerExample {

  def main(args: Array[String]): Unit = {
    val outcome = for {
      image <- args.headOption.toRight(ValidationError("args", "usage: ScalaFixerExample <image> [port]"))
      port = args.lift(1).flatMap(_.toIntOption).getOrElse(18080)
      providerConfig  <- Llm4sConfig.defaultProvider()
      registryService <- Llm4sConfig.modelRegistryService()
      given org.llm4s.model.ModelRegistryService = registryService
      client <- LLMConnect.getClient(providerConfig)
      root      = writeProject(Files.createTempDirectory("llm4s-scala-fixer"))
      workspace = new ContainerisedWorkspace(root.toString, image, port, extraAllowedCommands = Set("scala-cli"))
      _ <- Either.cond(
        workspace.startContainer(),
        (),
        ValidationError("workspace", s"could not start a container from $image")
      )
    } yield
    // the container is stopped and removed whatever happens
    Using.resource(workspace) { _ =>
      println(s"Project: $root\nModel: ${providerConfig.model.asString}\nTask: $Task")
      report(ScalaFixer.agent(client, workspace).flatMap(agent => ScalaFixer.run(agent, Task)(ask)), root)
    }
    outcome.left.foreach(e => println(s"Failed: ${e.formatted}"))
  }
}
