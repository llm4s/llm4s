package org.llm4s.mcp

import org.llm4s.error.CancelledError
import org.llm4s.llmconnect.model.UserMessage
import org.llm4s.toolapi._

import java.nio.file.{ Files, Paths }
import java.util.concurrent.CountDownLatch

/**
 * An llm4s tool set served by [[MCPStdioServer]], launched as a subprocess by [[MCPStdioServerProcessSpec]]: `echo`
 * returns its `text`, `stall` blocks until it is interrupted and then writes `interrupted` to the file named by the
 * first argument. It serves one resource and one prompt too (#4224). `echo`'s `println`, and the resource's, check that
 * nothing but JSON-RPC reaches standard output.
 */
object StdioToolServerMain {

  def tools(marker: Option[java.nio.file.Path]): Seq[ToolFunction[_]] = {
    val textArg = Schema.`object`[Map[String, Any]]("Echo").withProperty(Schema.property("text", Schema.string("text")))
    val echo = ToolBuilder[String]("echo", "Echoes its text", textArg)
      .withHandler { p =>
        println("noise from a tool, which must not reach the protocol stream")
        p.getString("text").left.map(e => ToolHandlerError.failed(e.message))
      }
      .build()
      .fold(e => throw new IllegalStateException(e.formatted), identity)
    val stall = ToolBuilder[String]("stall", "Blocks until interrupted", Schema.`object`[Map[String, Any]]("None"))
      .withHandler { _ =>
        CancelledError.catchInterrupt(new CountDownLatch(1).await()) match {
          case Left(_) =>
            marker.foreach(m => Files.writeString(m, "interrupted"))
            Left(ToolHandlerError.failed("interrupted"))
          case Right(_) => Right("released")
        }
      }
      .build()
      .fold(e => throw new IllegalStateException(e.formatted), identity)
    Seq(echo, stall)
  }

  def main(args: Array[String]): Unit = {
    // initialises scala.Console before serve(), so it holds the real standard output unless serve() redirects it
    Console.print("")
    Console.flush()
    val server = MCPStdioServer(
      "stdio-tools",
      "1.0.0",
      tools(args.headOption.map(Paths.get(_))),
      resources = Seq(
        MCPServedResource(
          MCPResource("test://note", "note"),
          () => {
            println("noise from a resource, which must not reach the protocol stream")
            Right(Seq(MCPResourceContents.Text("test://note", "a note")))
          }
        )
      ),
      prompts = Seq(
        MCPServedPrompt(MCPPrompt("greet"), _ => Right(MCPPromptResult(Seq(UserMessage("Say hello")))))
      )
    )
    server.serve()
  }
}
