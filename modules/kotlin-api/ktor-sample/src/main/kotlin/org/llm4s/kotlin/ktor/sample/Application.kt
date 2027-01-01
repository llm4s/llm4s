package org.llm4s.kotlin.ktor.sample

import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import org.llm4s.kotlin.ktor.Llm4s
import org.llm4s.kotlin.ktor.Llm4sPluginConfig
import org.llm4s.kotlin.ktor.llm4sChatRoutes

/**
 * Sample Ktor application wiring the [Llm4s] plugin and mounting `POST /chat` and `POST /chat/stream`.
 *
 * By default `install(Llm4s)` reads the default provider section from `application.conf` and closes the client on
 * application stop. Tests pass a [configure] block to substitute a `FakeLlmClient`.
 */
fun Application.llm4sSampleModule(configure: Llm4sPluginConfig.() -> Unit = {}) {
    install(Llm4s, configure)
    routing {
        llm4sChatRoutes()
    }
}

/** Starts the sample server on port `8080`. */
fun main() {
    embeddedServer(Netty, port = 8080) {
        llm4sSampleModule()
    }.start(wait = true)
}
