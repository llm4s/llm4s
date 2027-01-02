package org.llm4s.examples.http.ziohttp

import org.llm4s.agent.Agent
import org.llm4s.agent.agui.AguiScope
import org.llm4s.config.Llm4sConfig
import org.llm4s.error.LLMError
import org.llm4s.examples.http.ChatAgent
import org.llm4s.llmconnect.{ LLMClient, LLMConnect }
import org.llm4s.zio.AgentZ
import org.llm4s.ziohttp.{ AgentRunRoutes, ChatRoutes }
import zio.*
import zio.http.{ Routes, Server }

/** The ZIO HTTP reference app: `llm4s-zio-http`'s routes on a ZIO HTTP (Netty) server. */
object ZioChatServer {

  /**
   * The client the app serves when it is not running `--fake`: the provider section `llm4s.defaultProvider` names in
   * `application.conf`, built as `llm4s-zio`'s `LLMClientZ.layer` builds it, and closed when the scope closes.
   */
  val client: ZIO[Scope, LLMError, LLMClient] =
    ZIO.acquireRelease(
      ZIO.blocking(
        ZIO.fromEither(
          for {
            registry <- Llm4sConfig.modelRegistryService()
            config   <- Llm4sConfig.defaultProvider()
            client   <- LLMConnect.getClient(config)(using registry)
          } yield client
        )
      )
    )(client => ZIO.attemptBlocking(client.close()).orDie)

  /** The agent of [[org.llm4s.examples.http.ChatAgent.configure ChatAgent.configure]] over `client`. */
  def agent(client: LLMClient): IO[LLMError, Agent] =
    ZIO.attempt(ChatAgent.configure(Agent.builder("chat", client)).build()).orDie.flatMap(ZIO.fromEither(_))

  /**
   * A server on `host`:`port` serving the module's routes over `agent`, for as long as the scope is open; succeeds
   * with the port it bound, so port `0` binds an ephemeral one.
   *
   * The chat routes take the agent through `llm4s-zio`'s `AgentZ`; the agent run route takes the agent itself, because
   * `AguiRun` runs the core `Agent`. One agent serves both, so a chat turn and a run see the same conversation rules.
   *
   * Request streaming is on because ZIO HTTP refuses a body of about 100 KiB or more itself, before a route sees it,
   * when it is off: the routes' own `maxBodyBytes` limit (one megabyte by default) could never be reached, and the
   * refusal comes back as a `413` with no body. With streaming on, the routes read the body and answer the same `413`
   * with the `PayloadTooLarge` JSON.
   */
  def start(
    agent: Agent,
    host: String,
    port: Int,
    heartbeat: Duration = ChatRoutes.DefaultHeartbeat
  ): ZIO[Scope, Throwable, Int] =
    Server
      .defaultWith(_.binding(host, port).gracefulShutdownTimeout(1.second).enableRequestStreaming)
      .build
      .flatMap(server =>
        Server
          .install(
            Routes.fromIterable(
              new ChatRoutes(AgentZ(agent), heartbeat).routes.routes ++
                // The reference app authenticates nobody and has no tenants, so it checks nothing before a run. A real
                // service passes a check here instead: `beforeRun` has no default so that forgetting one is a compile
                // error, and a refusal is the `Response` the hook fails with, such as a 403 for another caller's thread.
                new AgentRunRoutes(agent, _ => AguiScope.Unscoped, AgentRunRoutes.NoCheck).routes.routes
            )
          )
          .provideEnvironment(server)
      )
}
