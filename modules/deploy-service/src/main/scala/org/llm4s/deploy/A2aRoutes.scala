package org.llm4s.deploy

import org.llm4s.agent.Agent
import org.llm4s.agent.a2a.{ A2aAgentCard, A2aOptions, A2aReply, A2aScope, A2aServer, A2aSkill, A2aSse }
import org.llm4s.agent.graph.{ Principal, TenantId }
import org.llm4s.types.Result

/**
 * The example service's A2A endpoints (#2450; design `docs/superpowers/specs/2026-12-05-a2a-protocol-design.md`, slice
 * A4), for any A2A 1.0 client over the JSON-RPC binding:
 *
 *  - `GET /.well-known/agent-card.json`: the agent card, which names `config.a2aUrl` as the endpoint.
 *  - `POST /a2a`: one JSON-RPC request, with its `A2A-Version` header or request parameter. The turn runs in this
 *    process. `SendStreamingMessage` answers Server-Sent Events, with a keep-alive comment every
 *    `config.a2aKeepAlive`; a client that leaves cancels its turn (leaving a
 *    `SubscribeToTask` stream only ends that stream). Everything else answers one JSON body, a JSON-RPC
 *    error included, with status `200`. `204` for a notification, `413` for a body longer than `config.maxBodyBytes`,
 *    which is not parsed.
 *
 * Tasks are kept in this process: behind a load balancer, a client's requests must reach the instance that holds its
 * task. `X-Tenant-Id` names the tenant, as for [[AgentRoutes]]. It is not authentication, and every caller of a tenant
 * is the same principal here, so each can read the others' tasks: a real server passes the caller it authenticated.
 */
class A2aRoutes(server: A2aServer, config: AgentServiceConfig) extends cask.Routes {

  import A2aRoutes.*

  private val card = ujson.write(server.card.toJson)

  @cask.get("/.well-known/agent-card.json")
  def agentCard(): cask.Response[String] = cask.Response(card, 200, JsonHeaders)

  @cask.post("/a2a")
  def rpc(request: cask.Request, params: cask.QueryParams): cask.Response[geny.Writable] =
    AgentRoutes.bodyOf(request, config.maxBodyBytes) match {
      case None =>
        val reply = AgentRoutes.tooLarge(config.maxBodyBytes)
        json(ujson.write(reply.body), reply.status)
      case Some(body) =>
        val version = AgentRoutes.header(request, "a2a-version").orElse(params.value.get(Version).flatMap(_.headOption))
        server.handle(body, scopeOf(AgentRoutes.tenantOf(request)), version) match {
          case A2aReply.Single(response) => json(response, 200)
          case A2aReply.Events(run) =>
            val stream = new SseStream(config.a2aKeepAlive, write => run(response => write(A2aSse.frame(response))))
            cask.Response(stream, 200, SseStream.Headers)
          case A2aReply.NoReply => cask.Response(geny.Writable.StringWritable(""), 204)
        }
    }

  initialize()
}

object A2aRoutes {

  /**
   * Who an A2A run acts for. The example has no authentication, so every run names this one principal; a real server
   * names the caller it authenticated.
   */
  val ExamplePrincipal: Principal = Principal("a2a-example")

  private val Version     = "A2A-Version"
  private val JsonHeaders = Seq("Content-Type" -> "application/json")

  /** The example agent's card, with `url` as its endpoint. */
  def card(url: String): A2aAgentCard =
    A2aAgentCard("LLM4S example agent", "The example agent of the LLM4S deploy service", url)
      .withSkills(Vector(A2aSkill("chat", "Chat", "Answers a message", tags = Vector("chat"))))

  /** The routes over `agent`, which should stream; refused when `config.a2aUrl` is not an absolute http(s) URL. */
  def of(agent: Agent, config: AgentServiceConfig): Result[A2aRoutes] =
    // a body within maxBodyBytes has no more characters than that, so the adapter's own cap never applies first
    A2aServer(agent, card(config.a2aUrl), A2aOptions.default.withMaxRequestChars(config.maxBodyBytes))
      .map(new A2aRoutes(_, config))

  private[deploy] def scopeOf(tenant: Option[TenantId]): A2aScope =
    tenant.fold[A2aScope](A2aScope.Unscoped)(A2aScope.Tenant(_, ExamplePrincipal))

  private def json(body: String, status: Int): cask.Response[geny.Writable] =
    cask.Response(geny.Writable.StringWritable(body), status, JsonHeaders)
}
