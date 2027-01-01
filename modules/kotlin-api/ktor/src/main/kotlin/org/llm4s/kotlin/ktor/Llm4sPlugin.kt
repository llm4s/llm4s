package org.llm4s.kotlin.ktor

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.createApplicationPlugin
import io.ktor.util.AttributeKey
import org.llm4s.kotlin.AgentKt
import org.llm4s.kotlin.LLMClientKt
import org.llm4s.kotlin.agent
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import org.llm4s.kotlin.Llm4s as CoreLlm4s

/**
 * Marks the receiver of [Llm4sPluginConfig] so nested blocks cannot accidentally call outer DSL members.
 */
@DslMarker
annotation class Llm4sKtorDsl

/**
 * Shared defaults and helpers for `llm4s-ktor`, matching `llm4s-http4s` and `llm4s-zio-http`.
 */
object Llm4sKtor {
    /** How often an idle SSE stream sends a `: keep-alive` comment frame. */
    val DefaultHeartbeat: Duration = 15.seconds

    /** The largest request body read by the built-in chat routes (1 MiB). */
    const val DefaultMaxBodyBytes: Long = 1024L * 1024L

    /** The SSE heartbeat comment line, ignored by standard `EventSource` clients. */
    const val KeepAliveComment: String = ": keep-alive\n\n"

    /** Default error handler that writes the failure's type and message to standard error. */
    val logToStderr: (Throwable) -> Unit = { error ->
        System.err.println("llm4s-ktor: ${error.javaClass.simpleName}: ${error.message}")
    }
}

/**
 * Runtime state attached to a Ktor [Application] when [Llm4s] is installed.
 *
 * @property client the installed [LLMClientKt], or `null` when only a pre-built [AgentKt] was supplied.
 * @property agent the default [AgentKt] used by [llm4sChat] and [llm4sStream] when no override is passed.
 * @property heartbeat default SSE keep-alive interval for streaming routes.
 * @property maxBodyBytes maximum accepted request body size in bytes for built-in chat routes.
 * @property onError callback invoked with every error reported by a route or SSE `error` frame.
 */
class Llm4sInstance internal constructor(
    val client: LLMClientKt?,
    val agent: AgentKt,
    val heartbeat: Duration,
    val maxBodyBytes: Long,
    val onError: (Throwable) -> Unit,
)

/**
 * Configuration block for `install(Llm4s) { ... }`.
 *
 * By default the plugin loads the default provider section from `application.conf` via
 * [org.llm4s.kotlin.Llm4s.createDefaultClient], owns the resulting [LLMClientKt], closes it when the Ktor
 * application stops, and creates a streaming [AgentKt] named `"chat"`.
 *
 * ```kotlin
 * install(Llm4s) {
 *     client { Llm4s.ollama { model = "llama3.2" } }
 *     heartbeat = 10.seconds
 * }
 * ```
 */
@Llm4sKtorDsl
class Llm4sPluginConfig {
    /** How often an idle SSE stream sends a `: keep-alive` comment; must be positive. */
    var heartbeat: Duration = Llm4sKtor.DefaultHeartbeat

    /** Maximum request body size in bytes for built-in chat routes; must be positive. */
    var maxBodyBytes: Long = Llm4sKtor.DefaultMaxBodyBytes

    /**
     * Called with every error a route or SSE `error` frame reports (and any exception thrown while closing the
     * managed client on shutdown). The default writes to standard error.
     */
    var onError: (Throwable) -> Unit = Llm4sKtor.logToStderr

    internal var clientSource: ClientSource? = null
    internal var agentSource: AgentSource? = null

    /**
     * Uses a pre-built [client] (for example a wrapped `FakeLlmClient` in tests or a client shared across modules).
     *
     * When [manageLifecycle] is `false` (the default), the plugin leaves closing [client] to the caller.
     * Set [manageLifecycle] to `true` to close [client] on Ktor `ApplicationStopped`.
     */
    fun client(client: LLMClientKt, manageLifecycle: Boolean) {
        clientSource = ClientSource.Existing(client, manageLifecycle)
    }

    /** Uses a pre-built [client] without closing it when the application stops. */
    fun client(client: LLMClientKt) {
        client(client, manageLifecycle = false)
    }

    /**
     * Builds the [LLMClientKt] with [factory] when the plugin is installed and closes it when the Ktor application
     * stops.
     */
    fun client(factory: () -> LLMClientKt) {
        clientSource = ClientSource.Owned(factory)
    }

    /**
     * Loads the default provider section from `application.conf` via [org.llm4s.kotlin.Llm4s.createDefaultClient]
     * and closes the client when the Ktor application stops.
     */
    fun defaultClient() {
        clientSource = ClientSource.Owned(CoreLlm4s::createDefaultClient)
    }

    /** Uses a pre-built [agent] for the chat routes. If no client is configured, no default config is loaded. */
    fun agent(agent: AgentKt) {
        agentSource = AgentSource.Existing(agent)
    }

    /** Builds the [AgentKt] from the plugin's [LLMClientKt] using [factory]. */
    fun agent(factory: (LLMClientKt) -> AgentKt) {
        agentSource = AgentSource.FromClient(factory)
    }

    internal sealed interface ClientSource {
        data class Existing(val client: LLMClientKt, val manageLifecycle: Boolean) : ClientSource
        data class Owned(val factory: () -> LLMClientKt) : ClientSource
    }

    internal sealed interface AgentSource {
        data class Existing(val agent: AgentKt) : AgentSource
        data class FromClient(val factory: (LLMClientKt) -> AgentKt) : AgentSource
    }
}

private val Llm4sInstanceKey = AttributeKey<Llm4sInstance>("Llm4s")

/**
 * Ktor server plugin that reads llm4s configuration (or uses a supplied client/agent), owns the client's lifecycle
 * (closing it on [ApplicationStopped]), and exposes the [Llm4sInstance] through [Application.llm4s].
 *
 * Installing the plugin twice on the same [Application] throws Ktor's `DuplicatePluginException`.
 */
val Llm4s = createApplicationPlugin(name = "Llm4s", createConfiguration = ::Llm4sPluginConfig) {
    val heartbeat = pluginConfig.heartbeat
    val maxBodyBytes = pluginConfig.maxBodyBytes
    val onError = pluginConfig.onError
    require(heartbeat.isPositive()) { "heartbeat must be positive" }
    require(maxBodyBytes > 0L) { "maxBodyBytes must be positive" }

    val configuredClient = pluginConfig.clientSource
    val configuredAgent = pluginConfig.agentSource

    // Skip loading default application.conf only when the caller gave a pre-built agent and no client.
    val resolvedClient: Pair<LLMClientKt?, Boolean> = when (configuredClient) {
        is Llm4sPluginConfig.ClientSource.Existing -> configuredClient.client to configuredClient.manageLifecycle
        is Llm4sPluginConfig.ClientSource.Owned -> configuredClient.factory() to true
        null -> if (configuredAgent is Llm4sPluginConfig.AgentSource.Existing) {
            null to false
        } else {
            CoreLlm4s.createDefaultClient() to true
        }
    }

    val client = resolvedClient.first
    val manageLifecycle = resolvedClient.second
    val closed = AtomicBoolean(false)

    fun closeManagedClient() {
        if (manageLifecycle && client != null && closed.compareAndSet(false, true)) {
            try {
                client.close()
            } catch (e: Throwable) {
                onError(e)
            }
        }
    }

    val resolvedAgent = try {
        when (configuredAgent) {
            is Llm4sPluginConfig.AgentSource.Existing -> configuredAgent.agent
            is Llm4sPluginConfig.AgentSource.FromClient -> configuredAgent.factory(requireNotNull(client))
            null -> agent("chat", requireNotNull(client)) { streaming() }.getOrThrow()
        }
    } catch (e: Throwable) {
        closeManagedClient()
        throw e
    }

    application.attributes.put(
        Llm4sInstanceKey,
        Llm4sInstance(
            client = client,
            agent = resolvedAgent,
            heartbeat = heartbeat,
            maxBodyBytes = maxBodyBytes,
            onError = onError,
        ),
    )

    if (manageLifecycle && client != null) {
        application.monitor.subscribe(ApplicationStopped) {
            closeManagedClient()
        }
    }
}

/**
 * The [Llm4sInstance] installed on this [Application].
 * Throws [IllegalStateException] if the [Llm4s] plugin has not been installed.
 */
val Application.llm4s: Llm4sInstance
    get() = attributes.getOrNull(Llm4sInstanceKey)
        ?: throw IllegalStateException("Llm4s plugin is not installed; call install(Llm4s) first")

/**
 * The [Llm4sInstance] installed on this call's [Application].
 * Throws [IllegalStateException] if the [Llm4s] plugin has not been installed.
 */
val ApplicationCall.llm4s: Llm4sInstance
    get() = application.llm4s
