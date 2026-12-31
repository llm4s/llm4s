package org.llm4s.examples.http.ziohttp

import org.llm4s.error.LLMError
import org.llm4s.examples.http.ChatAgent
import org.llm4s.zio.{ AgentZ, LLMClientZ }
import org.llm4s.ziohttp.ChatRoutes
import zio.*
import zio.http.Server

/** The ZIO HTTP reference app: `llm4s-zio-http`'s routes on a ZIO HTTP (Netty) server. */
object ZioChatServer {

  /** The agent of [[org.llm4s.examples.http.ChatAgent.configure ChatAgent.configure]] over `client`. */
  def agent(client: LLMClientZ): IO[LLMError, AgentZ] = client.agent("chat")(ChatAgent.configure)

  /**
   * A server on `host`:`port` serving the module's routes over `agent`, for as long as the scope is open; succeeds
   * with the port it bound, so port `0` binds an ephemeral one.
   */
  def start(
    agent: AgentZ,
    host: String,
    port: Int,
    heartbeat: Duration = ChatRoutes.DefaultHeartbeat
  ): ZIO[Scope, Throwable, Int] =
    Server
      .defaultWith(_.binding(host, port).gracefulShutdownTimeout(1.second))
      .build
      .flatMap(server => Server.install(new ChatRoutes(agent, heartbeat).routes).provideEnvironment(server))
}
