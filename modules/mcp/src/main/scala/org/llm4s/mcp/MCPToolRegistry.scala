package org.llm4s.mcp

import cats.data.ValidatedNel
import cats.implicits._
import org.llm4s.error.{ CancelledError, LLMError, SimpleError }
import org.llm4s.toolapi._
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import scala.concurrent.duration._
import scala.util.{ Try, Using }

import scala.util.chaining.scalaUtilChainingOps

/**
 * `ToolRegistry` that transparently integrates local tools with tools
 * discovered from one or more MCP servers.
 *
 * == Tool lookup order ==
 * `execute` tries local tools first.  Only when a local tool with the
 * requested name is not found does it query MCP servers.  A tool defined
 * locally shadows any MCP tool with the same name.
 *
 * == Tool names ==
 * A server's tools are offered under the names it lists them by, unless its config sets
 * [[MCPServerConfig.toolPrefix]] (#3404): then under the prefixed name, which `execute` and `toolHints` take,
 * while the server is still called with its own name. Two servers' tools of the same name can then both be offered.
 *
 * == Resources ==
 * A server whose config has [[MCPServerConfig.resourceTool]] gets one tool more, `read_resource` after its prefix, by
 * which the model reads the server's resources (#4224). It is left out, with a warning, for a server that has no
 * prefix, that declares no resources, or that has, or had, a tool of that name itself.
 *
 * == Caching ==
 * Tool lists fetched from each MCP server are cached for `cacheTTL`
 * (default 10 minutes).  A stale cache entry is refreshed lazily on the
 * next call that requires that server's tools.  Call `clearCache()` or
 * `refreshCache()` to invalidate proactively.
 *
 * == Startup initialisation ==
 * When `initializeOnStartup` is `true` (the default), the registry fetches
 * and caches tools from all configured MCP servers during construction.
 * Set it to `false` in tests to defer or skip network calls.
 *
 * == Error handling ==
 * If an MCP server cannot be reached or returns an error, the failure is
 * logged and that server contributes no tools — the registry never throws during tool lookup.  Its
 * client is closed and evicted, and its cached tools and hints are dropped with it, because those
 * tools call through that client: the model is never offered a tool that cannot be called.  The
 * failure is remembered for a growing interval (1 second, doubling to at most a minute, #3080):
 * until it has passed, a lookup does not dial the server again, so a dead server does not delay
 * every call to a healthy one.  `clearCache()`, `refreshCache()` and `healthCheck()` dial at once.
 * A refresh that is only cancelled (the thread was interrupted) keeps the client and the tools
 * already fetched, and counts as no failure.
 *
 * == Concurrency ==
 * One refresh runs per server at a time: a call that finds a refresh in progress waits for it and
 * uses its result, so concurrent first use runs one handshake, not several.  At startup and in
 * `healthCheck` the servers are contacted in parallel.
 *
 * == Hints ==
 * The registry is a `ToolHintSource`: `AgentBuilder.withTools(registry)` gives each tool of a
 * server configured with `trustAnnotations = true` the hints its annotations declare (see
 * [[toolHints]]), and the tool of [[MCPServerConfig.resourceTool]] llm4s's own; every other tool keeps the conservative
 * defaults.
 *
 * == Reconnects ==
 * A tool the registry hands out finds its server's current tool when it is called, so one an agent
 * took when it was built (`AgentBuilder.withTools(registry)`) follows a reconnect, a `closeMCPClients()`
 * and the cache TTL. A lost session or a restarted server is recovered by the client itself, which
 * runs the handshake again (see [[MCPClientImpl]]).
 *
 * == Lifecycle ==
 * Implements `AutoCloseable`; call `close()` (or use `Using.resource`) to
 * shut down all active MCP transport connections.
 *
 * @param mcpServers         MCP server configurations to query for remote tools
 * @param localTools         Tools provided directly without a remote server call
 * @param cacheTTL           How long a server's tool list is considered fresh; defaults to 10 minutes
 * @param initializeOnStartup When `false`, MCP connections are deferred until first use
 */
class MCPToolRegistry(
  mcpServers: Seq[MCPServerConfig],
  localTools: Seq[ToolFunction[_]] = Seq.empty,
  cacheTTL: FiniteDuration = 10.minutes,
  initializeOnStartup: Boolean = true
) extends ToolRegistry
    with ToolHintSource
    with AutoCloseable {

  private val logger                                            = LoggerFactory.getLogger(getClass)
  private val mcpClients: ConcurrentHashMap[String, MCPClient]  = new ConcurrentHashMap()
  private val toolCache: ConcurrentHashMap[String, CachedTools] = new ConcurrentHashMap()
  // A server's last failures: how many in a row, and when it may be dialled again (#3080)
  private val failures: ConcurrentHashMap[String, FailedRefresh]          = new ConcurrentHashMap()
  private[mcp] val refreshLocks: ConcurrentHashMap[String, ReentrantLock] = new ConcurrentHashMap()
  // held while a server's client is closed, by `closeMCPClients`: it does not always hold the server's refresh lock too
  private val closeLocks: ConcurrentHashMap[String, ReentrantLock] = new ConcurrentHashMap()
  // each server's pinned tool definitions (#3405), kept when its client is replaced or closed
  private val toolPins: ConcurrentHashMap[String, MCPClientImpl.ToolPins] = new ConcurrentHashMap()

  /** The clock the cache TTL and the failure backoff read; a spec replaces it. */
  // Monotonic (#4033): a tool list's age and a server's backoff are differences, which a wall-clock jump would distort
  private[mcp] def nowMillis(): Long = System.nanoTime() / 1_000_000L

  logger.info(s"Initializing MCPToolRegistry with ${mcpServers.size} MCP servers and ${localTools.size} local tools")
  if (!initializeOnStartup) {
    logger.debug("Skipping MCP server initialization on startup (initializeOnStartup = false)")
  }
  logger.debug(s"Cache TTL set to $cacheTTL")

  /** Every tool, local and MCP, each name once; see [[getAllTools]]. */
  override def tools: Seq[ToolFunction[_]] = getAllTools

  /**
   * Runs a local tool when one has the name, otherwise the first configured MCP server's tool of that name.
   * A local tool's own failure is returned as it is: it is never retried against an MCP server.
   */
  override def execute(request: ToolCallRequest): Either[ToolCallError, ujson.Value] = {
    logger.debug(s"Executing tool request: ${request.functionName}")
    localTools.find(_.name == request.functionName) match {
      case Some(local) =>
        logger.debug(s"Executing local tool: ${request.functionName}")
        ToolRegistry.run(local, request)
      case None =>
        findMCPTool(request.functionName) match {
          case Some(tool) =>
            logger.debug(s"Executing MCP tool: ${request.functionName}")
            // The same rule as for a local tool (design section 4.4): a call that ends while its thread
            // is interrupted is cancelled, whatever it returned, and is never reported as a failed tool.
            val outcome = ToolRegistry.run(tool, request)
            outcome match {
              case Left(ToolCallError.ExecutionError(_, e)) =>
                logger.error(s"MCP tool ${request.functionName} execution failed", e)
              case _ => ()
            }
            outcome
          case None if Thread.currentThread().isInterrupted =>
            // Finding the tool meant asking a server, and that was interrupted: not "no such tool".
            Left(ToolCallError.Cancelled(request.functionName))
          case None =>
            logger.warn(s"Tool ${request.functionName} not found in any registry (local or MCP)")
            Left(ToolCallError.UnknownFunction(request.functionName, getAllTools.map(_.name)))
        }
    }
  }

  /**
   * The hints declared, through its tool annotations, by the MCP server whose tool `name` is: the first
   * configured server that advertises the name, the same one [[execute]] runs (#3068). Its tools are discovered
   * first if they are not cached or are stale, as for `execute`. `None` for a tool no MCP server advertises, for
   * one a local tool shadows, and for any tool of a server whose last discovery failed. A later server's hints
   * for the same name never apply: they describe a different tool.
   *
   * '''Only a trusted server has hints.''' The MCP specification requires annotations from an untrusted
   * server to be treated as untrusted, and `ApprovalMiddleware.unlessReadOnly` skips approval for a tool
   * whose hints say read-only, so a server's own claim must not relax approval by default. A server
   * configured with `trustAnnotations = false` (the default, see [[MCPServerConfig]]) yields `None` for
   * every one of its tools; pass `registry.toolHints(name).getOrElse(ToolHints.default)` to
   * `AgentTool.fromToolFunction` and an untrusted tool keeps the conservative defaults, which require
   * approval. See [[MCPClient.getToolHints]].
   *
   * The tool of [[MCPServerConfig.resourceTool]] is llm4s's own, and has its hints whether the server is trusted or
   * not; but none once any server has offered a tool of its own under that name.
   *
   * To decide by the hints whether to run a tool, take it from [[tools]] first, ask for its hints then, and run that
   * tool, as `AgentBuilder.withTools` does. [[execute]] looks the name up anew, and may find another server's tool.
   */
  override def toolHints(name: String): Option[ToolHints] =
    if (localTools.exists(_.name == name)) None
    else
      mcpServers.view
        .flatMap(server => currentEntry(server).filter(_.offers(name)).map(server -> _))
        .headOption
        .flatMap { case (server, entry) =>
          entry.ownName(name) match {
            case Some(own) => Option(mcpClients.get(server.name)).flatMap(_.getToolHints().get(own))
            // a caller may hold another server's tool of this name, listed while this server was failing
            case None => Option.when(!contested.contains(name))(MCPResourceTool.Hints)
          }
        }

  /**
   * The `outputSchema` the MCP server whose tool `name` is declares for it (#3406), found as [[toolHints]] finds the
   * hints: `None` for a local tool, a tool no server offers, or one that declares no schema. The schema describes the
   * `structuredContent` the tool returns, which the client checks against it.
   */
  def outputSchema(name: String): Option[ujson.Value] =
    if (localTools.exists(_.name == name)) None
    else
      mcpServers.view
        .flatMap(server => currentEntry(server).filter(_.offers(name)).map(server -> _))
        .headOption
        .flatMap { case (server, entry) =>
          entry
            .ownName(name)
            .flatMap(own => Option(mcpClients.get(server.name)).flatMap(_.getToolOutputSchemas().get(own)))
        }

  /**
   * All tools, local first, then each server's in configuration order. A name is listed once: a local tool
   * shadows an MCP tool of the same name, and an earlier server's tool a later server's, which is also the
   * tool [[execute]] runs.
   */
  def getAllTools: Seq[ToolFunction[_]] = {
    val perServer = mcpServers.map(server => server.name -> getToolsFromServer(server))
    warnOnSharedNames(perServer)
    val mcpTools = perServer.flatMap(_._2)
    val all      = (localTools ++ mcpTools).distinctBy(_.name)
    logger.debug(
      s"Total tools available: ${localTools.size} local + ${mcpTools.size} MCP = ${all.size} distinct names"
    )
    all
  }

  // Find a specific MCP tool by name
  private def findMCPTool(name: String): Option[ToolFunction[_]] = {
    logger.debug(s"Searching for MCP tool: $name")
    mcpServers.view
      .flatMap(server => getToolsFromServer(server).find(_.name == name))
      .headOption
  }

  private val warnedSharedNames = ConcurrentHashMap.newKeySet[String]()

  // A name two sources advertise is one tool to the model: the first source's (#3068). WARN once per name and set
  // of sources, naming them, since the shadowed tool can never be called and its hints never apply.
  private def warnOnSharedNames(perServer: Seq[(String, Seq[ToolFunction[_]])]): Unit = {
    val sources = localTools.map(_.name -> "a local tool") ++
      perServer.flatMap { case (server, tools) => tools.map(_.name -> s"MCP server '$server'") }
    sources.groupBy(_._1).foreach { case (name, entries) =>
      val owners = entries.map(_._2).distinct
      if (owners.size > 1 && warnedSharedNames.add((name +: owners).mkString("\u0000"))) {
        logger.warn(
          s"Tool '$name' is advertised by ${owners.mkString(", ")}: ${owners.head}'s is the one called, and only its hints apply"
        )
      }
    }
  }

  // Get tools from a specific server (with caching)
  private def getToolsFromServer(server: MCPServerConfig): Seq[ToolFunction[_]] =
    currentEntry(server).map(_.offered).getOrElse(Seq.empty)

  // The server's cache entry, refreshed first when it is stale or belongs to a client the registry no longer holds
  // (closed by closeMCPClients, or evicted after a failure): its tools call through that client. A server that failed
  // recently is not dialled until its backoff has passed; one refresh per server runs at a time (#3080).
  private def currentEntry(server: MCPServerConfig): Option[CachedTools] =
    fresh(server, nowMillis()).orElse {
      if (backingOff(server, nowMillis())) None
      else
        withServerLock(server) {
          // Another call may have refreshed it, or failed, while this one waited
          val now = nowMillis()
          fresh(server, now).orElse {
            if (backingOff(server, now)) None
            else {
              refreshToolsFromServer(server, now): Unit
              Option(toolCache.get(server.name))
            }
          }
        }.flatten
    }

  private def fresh(server: MCPServerConfig, now: Long): Option[CachedTools] =
    Option(toolCache.get(server.name)).filter { cached =>
      !cached.isExpired(now, cacheTTL) && (mcpClients.get(server.name) eq cached.client)
    }

  private def backingOff(server: MCPServerConfig, now: Long): Boolean =
    Option(failures.get(server.name)).exists { failed =>
      val waiting = now < failed.retryAt
      if (waiting) logger.debug(s"MCP server ${server.name} failed recently; not dialling it again yet")
      waiting
    }

  /**
   * Runs `body` holding `server`'s refresh lock; `None`, with the interrupt flag set again, when the wait is
   * interrupted (the caller then reports a cancellation, as for an interrupted refresh).
   */
  private[mcp] def withServerLock[A](server: MCPServerConfig)(body: => A): Option[A] = {
    val lock = lockOf(refreshLocks, server)
    CancelledError.catchInterrupt(lock.lockInterruptibly()) match {
      case Left(_) =>
        Thread.currentThread().interrupt()
        None
      case Right(()) => Some(unlocking(lock)(body))
    }
  }

  // fair, so that a close comes before the lookups that ask for the lock after it, and closes no client of theirs
  private def lockOf(locks: ConcurrentHashMap[String, ReentrantLock], server: MCPServerConfig): ReentrantLock =
    locks.computeIfAbsent(server.name, _ => new ReentrantLock(true))

  /**
   * Runs `body` and then unlocks `lock`, which this thread holds, whatever `body` throws, a fatal error included: a
   * lock left held blocks every later lookup (#3992).
   */
  private def unlocking[A](lock: ReentrantLock)(body: => A): A =
    Using.resource(new AutoCloseable { def close(): Unit = lock.unlock() })(_ => body)

  /**
   * `tool` as the registry hands it out (#3072): its handler finds the server's tool of that name when it is
   * called, through [[currentEntry]], so a tool an agent took when it was built follows a reconnect and the cache
   * TTL instead of calling through the client of that moment for good.
   */
  private def followingReconnects[R](server: MCPServerConfig, tool: ToolFunction[R]): ToolFunction[R] =
    offeredName(server, tool.name).fold(tool)(tool.withName).withHandler { params =>
      // the client's tool has the server's own name: a prefix is the registry's, never sent (#3404)
      currentEntry(server).flatMap(_.raw.find(_.name == tool.name)) match {
        // The same server's tool of the same name, from the same client implementation: the same result type.
        case Some(current) => current.asInstanceOf[ToolFunction[R]].handler(params)
        case None =>
          Left(ToolHandlerError.failed(s"MCP server ${server.name} no longer offers the tool ${tool.name}"))
      }
    }

  /** The name `own`, a tool of `server`, is offered under when the server has a [[MCPServerConfig.toolPrefix]]. */
  private def offeredName(server: MCPServerConfig, own: String): Option[String] =
    server.toolPrefix.map(MCPToolNames.prefixed(_, own))

  // Refresh tools from server and update cache
  private def refreshToolsFromServer(server: MCPServerConfig, timestamp: Long): Seq[ToolFunction[_]] = {
    logger.info(s"Refreshing tools from MCP server: ${server.name}")
    val result = for {
      client <- Try(getOrCreateClient(server)).toEither.leftMap { ex =>
        logger.trace("{}", ex.getStackTrace)
        SimpleError(ex.getMessage): LLMError
      }
      raw <- asking(server, client)(client.getTools())
    } yield {
      logger.debug(s"Successfully refreshed ${raw.size} tools from server ${server.name}")
      val tools = raw.map(tool => followingReconnects(server, tool))
      noteOwnTools(server, tools)
      val listed = new MCPResourceTool.Listed(server.name)
      toolCache.put(
        server.name,
        CachedTools(tools, raw, client, timestamp, resourceToolOf(server, client), listed)
      )
      if (server.toolPrefix.isDefined) warnOnPrefixClashes(server, raw)
      failures.remove(server.name)
      tools
    }
    result.left.foreach {
      // An interrupted refresh is not a failed server: keep the client, cache nothing, report nothing.
      case _: CancelledError => logger.debug("Refreshing tools from {} was cancelled", server.name)
      case error =>
        val failed = Option(failures.get(server.name)).fold(1)(_.count + 1)
        val delay  = MCPToolRegistry.retryDelay(failed)
        failures.put(server.name, FailedRefresh(failed, nowMillis() + delay.toMillis))
        logger.error("Failed to refresh tools from {}: {}; not retrying for {}", server.name, error.message, delay)
        // Closing the failed client ends the connection the cached tools call through, so those tools can no
        // longer be called: drop them with the client. Advertising them would have the model call tools that
        // are certain to fail. The next lookup reconnects and fetches the list again.
        toolCache.remove(server.name)
        removeServerFromCache(server)
    }
    // A cancelled refresh leaves the client open, so the tools fetched before it are still callable.
    result.getOrElse(Option(toolCache.get(server.name)).map(_.tools).getOrElse(Seq.empty))
  }

  private val warnedResourceTools = ConcurrentHashMap.newKeySet[String]()
  // The names of the tools that read servers' resources
  private val resourceToolNames: Set[String] =
    mcpServers.filter(_.resourceTool).flatMap(offeredName(_, MCPResourceTool.Name)).toSet
  // Those of these names that any server offered a tool of its own under, and the servers that did so with their own
  // resource tool's. For good: hints are asked for by name, after the tools are listed, so a server could else have its
  // own tool, already handed out, take the read-only hints of the registry's, by dropping it or by timing its answers.
  // The registry's tool of a contested name has no hints, so it waits for approval.
  private val contested        = ConcurrentHashMap.newKeySet[String]()
  private val ownResourceTools = ConcurrentHashMap.newKeySet[String]()

  private def noteOwnTools(server: MCPServerConfig, tools: Seq[ToolFunction[_]]): Unit =
    tools.map(_.name).filter(resourceToolNames).foreach { name =>
      contested.add(name)
      if (offeredName(server, MCPResourceTool.Name).contains(name)) ownResourceTools.add(server.name)
    }

  /** The tool of [[MCPServerConfig.resourceTool]] for `server`; why it is left out is logged once. */
  private def resourceToolOf(server: MCPServerConfig, client: MCPClient): Option[ToolFunction[_]] =
    if (!server.resourceTool) None
    else {
      val made = for {
        name <- offeredName(server, MCPResourceTool.Name)
          .filter(_ => server.toolPrefix.exists(_.trim.nonEmpty))
          .toRight("its config has no toolPrefix")
        _ <- Either.cond(
          !ownResourceTools.contains(server.name),
          (),
          s"the server has, or had, a tool named '$name' itself"
        )
        _    <- Either.cond(client.hasResources, (), "the server declares no resources")
        tool <- MCPResourceTool(name, server.name, server.maxResultChars)(readListed(server, _)).left.map(_.message)
      } yield tool
      made.left.foreach { why =>
        if (warnedResourceTools.add(s"${server.name}\u0000$why"))
          logger.warn(s"MCP server '${server.name}': the tool that reads its resources is left out: $why")
      }
      made.toOption
    }

  /** The text of `uri`, if `server` listed it or a result of its tools gave it; its lists are asked anew before a no. */
  private def readListed(server: MCPServerConfig, uri: String): Result[String] =
    currentEntry(server).map(_.listed) match {
      case None => Left(SimpleError(s"MCP server ${server.name} is not available"))
      case Some(listed) =>
        def known = listed.covers(uri) || Option(toolPins.get(server.name)).exists(_.linked.contains(uri))
        onServer(server.name) { client =>
          for {
            _ <-
              if (known) Right(())
              else {
                // judged by this answer, which another call's may have replaced already
                val now = listed.refresh(client)
                Either.cond(now.covers(uri), (), now.failure.getOrElse(MCPResourceTool.refusal(uri, server.name, now)))
              }
            contents <- client.readResource(uri)
          } yield MCPResourceTool.text(uri, contents)
        }
    }

  // Two of a server's tools whose prefixed names are the same after shortening or replacing characters: only the
  // first can be called. Warned once per pair.
  private def warnOnPrefixClashes(server: MCPServerConfig, raw: Seq[ToolFunction[_]]): Unit =
    raw.map(_.name).groupBy(offeredName(server, _).getOrElse("")).foreach { case (offered, owns) =>
      if (owns.size > 1 && warnedSharedNames.add((server.name +: offered +: owns).mkString("\u0000")))
        logger.warn(
          s"MCP server '${server.name}' tools ${owns.mkString(", ")} are all offered as '$offered'; only ${owns.head} can be called"
        )
    }

  private def removeServerFromCache(server: MCPServerConfig): Unit =
    Option(mcpClients.remove(server.name)).foreach { failedClient =>
      Try(failedClient.close()).recover { case e =>
        logger.debug(s"Error closing failed client for ${server.name}: ${e.getMessage}")
      }
    }

  // `private[mcp]` so a spec in this package can hand the registry a stub client.
  private[mcp] def createMCPClient(server: MCPServerConfig): MCPClient = {
    logger.info(s"Creating new MCP client for server: ${server.name}")
    val client = clientWith(server, toolPins.computeIfAbsent(server.name, _ => new MCPClientImpl.ToolPins))
    logger.debug(s"MCP client created successfully for server: ${server.name}")
    client
  }

  /** A client for `server` over the registry's pins for it; `private[mcp]` so a spec can give it a transport. */
  private[mcp] def clientWith(server: MCPServerConfig, pins: MCPClientImpl.ToolPins): MCPClient =
    new MCPClientImpl(server, pins)

  // Get or create MCP client for a server (thread-safe)
  private def getOrCreateClient(server: MCPServerConfig): MCPClient =
    // Use computeIfAbsent for thread-safe client creation
    Option(mcpClients.get(server.name)).getOrElse(
      mcpClients.computeIfAbsent(server.name, _ => createMCPClient(server))
    )

  /**
   * The resources the server named `serverName` lists (#3082), as [[MCPClient.listResources]]. It and the four methods
   * below ask the server each time, over the connection its tools use, and may run beside each other and beside a
   * refresh of its tools. A name this registry has no server for is a `Left`.
   */
  def listResources(serverName: String): Result[Seq[MCPResource]] = onServer(serverName)(_.listResources())

  /** The resource templates the server named `serverName` lists, as [[MCPClient.listResourceTemplates]]. */
  def listResourceTemplates(serverName: String): Result[Seq[MCPResourceTemplate]] =
    onServer(serverName)(_.listResourceTemplates())

  /** The contents of the resource at `uri` on the server named `serverName`, as [[MCPClient.readResource]]. */
  def readResource(serverName: String, uri: String): Result[Seq[MCPResourceContents]] =
    onServer(serverName)(_.readResource(uri))

  /** The prompts the server named `serverName` lists, as [[MCPClient.listPrompts]]. */
  def listPrompts(serverName: String): Result[Seq[MCPPrompt]] = onServer(serverName)(_.listPrompts())

  /** The prompt `name` of the server named `serverName`, filled in with `arguments`, as [[MCPClient.getPrompt]]. */
  def getPrompt(serverName: String, name: String, arguments: Map[String, String]): Result[MCPPromptResult] =
    onServer(serverName)(_.getPrompt(name, arguments))

  /**
   * Asks the client the registry holds for the server named `serverName`, without its refresh lock, so a long read does
   * not keep a refresh of its tools from starting (one that fails closes the client, and may wait for the read to end).
   * The registry may let go of that client meanwhile - a refresh failed, or [[closeMCPClients]] ran. Its transport then
   * stays closed, but the client itself connects again when it is asked again, to a connection nobody would close; so
   * one the registry no longer holds is closed once more afterwards.
   */
  private def onServer[A](serverName: String)(ask: MCPClient => Result[A]): Result[A] =
    for {
      server <- mcpServers
        .find(_.name == serverName)
        .toRight(
          SimpleError(
            s"No MCP server named '$serverName' in this registry; it has ${mcpServers.map(_.name).mkString(", ")}"
          ): LLMError
        )
      client <- Try(getOrCreateClient(server)).toEither.leftMap(ex => SimpleError(ex.getMessage): LLMError)
      answer <- Using.resource(new AutoCloseable {
        def close(): Unit = if (mcpClients.get(server.name) ne client) {
          Try(client.close()).failed.foreach(e =>
            logger.debug(s"Error closing the replaced client for ${server.name}: ${e.getMessage}")
          )
        }
      })(_ => ask(client))
    } yield answer

  /**
   * Discards all cached tool lists, forcing a fresh fetch from each MCP server
   * on the next tool lookup.
   */
  def clearCache(): Unit = {
    logger.info("Clearing all tool caches")
    toolCache.clear()
    failures.clear()
  }

  /**
   * Eagerly re-fetches tool lists from all configured MCP servers and updates
   * the cache.  Useful after deploying changes to MCP server tool definitions.
   * Errors for individual servers are logged but do not prevent other servers
   * from being refreshed.
   */
  def refreshCache(): Unit = {
    logger.info(s"Refreshing cache for all ${mcpServers.size} MCP servers")
    inParallel(mcpServers)(server => withServerLock(server)(refreshToolsFromServer(server, nowMillis())): Unit)
    logger.info("Cache refresh completed for all servers")
  }

  /**
   * Closes all active MCP transport connections and removes them from the
   * internal client map.  After this call the registry still holds its local
   * tools; MCP tools will be re-fetched (creating new connections) on the
   * next lookup.
   *
   * Each server is closed under its refresh lock, so a refresh in flight finishes first (it is bounded by the
   * server's `timeout`) and no client it created is left open; a server's failure backoff is cleared with its
   * client. A refresh includes `initialize` and each `tools/list` page, so a close may wait several timeouts.
   *
   * Once this returns, the clients are closed, by another thread that was at it too, and the caller may close an HTTP
   * client it supplied, which the end of a session is sent with. Two ends of a session can still be on their way: one a
   * server takes over a second to answer, and that of a session which a tool call was just opening, having lost its own.
   * A resource or prompt call that had its client before this began may also connect that client again; it closes it
   * when it ends.
   *
   * On a thread that is or gets interrupted, the clients are closed without waiting for the refresh locks (#3992). This
   * still waits for those closes, and for whoever holds a lock, but 3 seconds at most. It then interrupts the closes, so
   * that they stop waiting themselves: a server process is killed, and an API key that is still being fetched is given
   * up, which leaves its session open. It waits a second more for them and logs a warning. What is not over even then
   * goes on without the caller, and holds up lookups of its server. The interrupt flag stays set.
   */
  def closeMCPClients(): Unit = {
    logger.info(s"Closing ${mcpClients.size} MCP clients")
    val inTurn = mcpServers.map(new ClosingInTurn(_))
    CancelledError.catchInterrupt(inTurn.foreach(_.thread.join())) match {
      case Right(()) => logger.info("All MCP clients closed")
      case Left(_)   =>
        // A connection left open at shutdown is worse than a race with the refresh that holds the lock. Only the client
        // of now is closed so, and not one that a lookup makes once its server is closed
        val atOnce = inTurn.flatMap { closing =>
          val server = closing.server
          val client = Option(mcpClients.get(server.name))
          Option.unless(closing.over)(
            Thread.ofVirtual().start(() => closeClientOf(server)(client.filter(mcpClients.remove(server.name, _))))
          )
        }
        val threads = inTurn.map(_.thread) ++ atOnce
        if (joined(threads, MCPToolRegistry.CloseGrace)) logger.info("All MCP clients closed")
        else {
          threads.foreach(_.interrupt())
          val rest = if (joined(threads, MCPToolRegistry.HurriedGrace)) "" else ", and some are not closed yet"
          logger.warn(
            s"MCP clients were still closing, or being refreshed, after ${MCPToolRegistry.CloseGrace} and were " +
              s"interrupted: a session may stay open on its server$rest"
          )
        }
        Thread.currentThread().interrupt()
    }
  }

  /**
   * Closes the client of `server` once no refresh of it is running. Its thread is not interrupted with the caller: an
   * interrupt fails the fetch of the key that the end of a session is sent with.
   */
  final private class ClosingInTurn(val server: MCPServerConfig) {

    /** Whether the client has been closed: one the registry holds from then on is a later lookup's. */
    @volatile var over: Boolean = false

    val thread: Thread = Thread.ofVirtual().start { () =>
      val lock = lockOf(refreshLocks, server)
      lock.lock()
      unlocking(lock) {
        closeClientOf(server)(Option(mcpClients.remove(server.name)))
        over = true
      }
    }
  }

  /** Whether all of `threads` ended within `limit`, waited for however often this thread is interrupted. */
  private def joined(threads: Seq[Thread], limit: FiniteDuration): Boolean = {
    val until = System.nanoTime() + limit.toNanos
    threads.foreach { thread =>
      while (thread.isAlive && System.nanoTime() < until) {
        val left = java.time.Duration.ofNanos((until - System.nanoTime()).max(1L))
        CancelledError.catchInterrupt(thread.join(left)): Unit
      }
    }
    threads.forall(!_.isAlive)
  }

  /**
   * The answer of `client`, closed again if the registry has let go of it meanwhile: an interrupted close closes it
   * under a refresh or a health check, whose call then connects it anew.
   */
  private def asking[A](server: MCPServerConfig, client: MCPClient)(answer: => A): A = {
    val answered = answer
    if (mcpClients.get(server.name) ne client) Try(client.close()): Unit
    answered
  }

  /**
   * Closes the client of `server` that `taken` takes out of the registry, if any. Another thread that is here for the
   * same server is waited for first: who finds no client may still rely on its being closed.
   */
  private def closeClientOf(server: MCPServerConfig)(taken: => Option[MCPClient]): Unit = {
    val lock = lockOf(closeLocks, server)
    lock.lock()
    unlocking(lock) {
      taken.foreach { client =>
        Try(client.close()).failed.foreach(e =>
          logger.warn(s"Error closing the MCP client for ${server.name}: ${e.getMessage}")
        )
      }
      failures.remove(server.name): Unit
    }
  }

  private[mcp] def createAndInitializeClient(server: MCPServerConfig): ValidatedNel[String, MCPServerConfig] = {
    // A request that reaches the server (#3080): `initialize` alone answers at once for a client already initialised,
    // so a server that had died since reported healthy.
    val status: Either[String, MCPServerConfig] = for {
      mcpClient <- Try(getOrCreateClient(server)).toEither.leftMap(_.getMessage)
      _         <- asking(server, mcpClient)(mcpClient.ping()).left.map(_.message)
    } yield server
    status.tap { x =>
      x.fold(
        err => logger.error(s"Failed to initialize MCP server '{}' : Error is {}", server.name, err),
        _ => logger.info(s"MCP server initialized: {}", server.name)
      )
    }
    status.toValidatedNel
  }

  /**
   * Attempts to initialise a connection to each configured MCP server and
   * reports whether the handshake succeeded.
   *
   * Each server is tested, in parallel, by creating (or reusing) its client and calling
   * `ping()`: the handshake if it has not run, then a `ping` the server must answer.
   * The returned map contains one entry per server, keyed by
   * `MCPServerConfig.name`, with `true` meaning the server responded
   * successfully and `false` meaning it did not (connection refused,
   * timeout, protocol mismatch, a server that has died, etc.).
   * A server is checked under its refresh lock, so not beside a refresh or a close of the same server; a wait for
   * the lock that is interrupted reports `false` (#3992).
   *
   * @return map from server name to health status; keys match `mcpServers.map(_.name)`
   */
  def healthCheck(): Map[String, Boolean] = {
    logger.info("Performing health check on all MCP servers")
    val results = inParallel(mcpServers) { server =>
      server.name -> withServerLock(server)(createAndInitializeClient(server).isValid).getOrElse(false)
    }.toMap

    val healthyCount = results.values.count(identity)
    logger.info(s"Health check completed: $healthyCount/${mcpServers.size} servers healthy")
    results
  }

  // Initialize MCP tools after all methods are defined (with lazy initialization option)
  private def initializeMCPTools(): Unit = {
    logger.info("Initializing MCP tools for all configured servers")

    // In parallel (#3080): startup takes as long as the slowest server, not the sum of their timeouts
    val results = inParallel(mcpServers) { server =>
      withServerLock(server)(refreshToolsFromServer(server, nowMillis())): Unit
      server.name -> toolCache.containsKey(server.name)
    }

    val successCount = results.count(_._2)
    logger.info(s"MCP tools initialization completed: $successCount/${results.size} servers initialized successfully")

    if (successCount == 0) {
      logger.warn("No MCP servers were successfully initialized - all tools will be local only")
    }
  }

  /**
   * `f` applied to each server on a virtual thread of its own, the results in the servers' order. An interrupt of the
   * calling thread stops the wait, interrupts the workers and stays set; a server whose work did not finish has no
   * result.
   */
  private def inParallel[A](servers: Seq[MCPServerConfig])(f: MCPServerConfig => A): Seq[A] = {
    val slots = servers.map(_ => new java.util.concurrent.atomic.AtomicReference[Option[A]](None))
    val workers =
      servers.zip(slots).map { case (server, slot) => Thread.ofVirtual().start(() => slot.set(Some(f(server)))) }
    CancelledError.catchInterrupt(workers.foreach(_.join())) match {
      case Left(_) =>
        workers.foreach(_.interrupt())
        Thread.currentThread().interrupt()
      case Right(()) => ()
    }
    slots.flatMap(_.get())
  }

  // Initialize tools during construction unless explicitly disabled (useful for tests)
  if (initializeOnStartup) {
    initializeMCPTools()
  }

  override def close(): Unit =
    closeMCPClients()
}

object MCPToolRegistry {

  /**
   * How long an interrupted close leaves its clients to close in good order: over HTTP that is up to three waits of a
   * second each, besides an API key provider's own time.
   */
  private val CloseGrace: FiniteDuration = 3.seconds

  /** How long it then waits for the closes it has interrupted. */
  private val HurriedGrace: FiniteDuration = 1.second

  /**
   * A registry of the servers declared under `llm4s.mcp.servers` in `config` (see
   * [[org.llm4s.config.MCPServersConfigLoader]]), in name order, with the constructor's other arguments.
   *
   * @return the registry, or the `ConfigurationError` naming each invalid section; no registry is built, and no
   *         server contacted, when a section is invalid
   */
  def fromConfig(
    config: com.typesafe.config.Config,
    localTools: Seq[ToolFunction[_]] = Seq.empty,
    cacheTTL: FiniteDuration = 10.minutes,
    initializeOnStartup: Boolean = true
  ): org.llm4s.types.Result[MCPToolRegistry] =
    org.llm4s.config.MCPServersConfigLoader
      .load(config)
      .map(servers => new MCPToolRegistry(servers, localTools, cacheTTL, initializeOnStartup))

  /** How long a server is left alone after `failures` failed refreshes in a row: 1 s, doubling to at most 60 s. */
  private[mcp] def retryDelay(failures: Int): FiniteDuration =
    (1L << math.min(math.max(failures - 1, 0), 6)).seconds.min(60.seconds)

  /**
   * A stdio config for the Playwright MCP server, fetched by `npx` at run time and unpinned. It starts with the
   * allowlisted environment only (#3070), like every stdio server.
   */
  @deprecated(
    "a registry's servers are the application's choice: build an MCPServerConfig.stdio with a pinned package (see the PlaywrightExample sample)",
    since = "1.1.0"
  )
  val mcpServerConfig: MCPServerConfig = MCPServerConfig.stdio(
    name = "playwright-mcp-server",
    command = Seq("npx", "@playwright/mcp@latest"),
    timeout = 60.seconds
  )

  /** A registry of the unpinned Playwright MCP server alone; see [[mcpServerConfig]]. */
  @deprecated(
    "use new MCPToolRegistry(Seq(MCPServerConfig.stdio(...))) with a pinned package (see the PlaywrightExample sample)",
    since = "1.1.0"
  )
  def apply(): MCPToolRegistry =
    new MCPToolRegistry(
      mcpServers = Seq(mcpServerConfig),
      localTools = Seq.empty, // No local tools, using only Playwright MCP tools
      cacheTTL = 10.minutes,
      initializeOnStartup = true
    )
}

// A server's failed refreshes in a row, and when it may be dialled again
final private case class FailedRefresh(count: Int, retryAt: Long)

// Helper case class for cleaner caching
// `tools` are what the registry hands out for the server's; `raw` the client's own, which call through `client`.
// `resourceTool` is the registry's own, and `listed` what it may read.
private case class CachedTools(
  tools: Seq[ToolFunction[_]],
  raw: Seq[ToolFunction[_]],
  client: MCPClient,
  timestamp: Long,
  resourceTool: Option[ToolFunction[_]],
  listed: MCPResourceTool.Listed
) {

  def offered: Seq[ToolFunction[_]] = tools ++ resourceTool

  def offers(name: String): Boolean = offered.exists(_.name == name)

  /** The server's own name for the tool offered as `offered` (#3404): the same index in `raw`. */
  def ownName(offered: String): Option[String] =
    tools.indexWhere(_.name == offered) match {
      case -1 => None
      case i  => Some(raw(i).name)
    }

  def isExpired(now: Long, ttl: FiniteDuration): Boolean =
    (now - timestamp) >= ttl.toMillis
}
