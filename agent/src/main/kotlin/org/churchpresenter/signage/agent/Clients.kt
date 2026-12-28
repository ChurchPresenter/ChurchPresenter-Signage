package org.churchpresenter.signage.agent

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import javax.net.ssl.X509TrustManager

/** The client the player talks to ChurchPresenter with in the clear, and to everything else. */
internal fun plainClient(): HttpClient = client(null)

/** A client for one encrypted link, trusting what [trust] does. */
internal fun encryptedClient(trust: X509TrustManager): HttpClient = client(trust)

private fun client(trust: X509TrustManager?): HttpClient = HttpClient(CIO) {
    install(WebSockets) { pingIntervalMillis = PING_MS }
    install(HttpTimeout) { connectTimeoutMillis = CONNECT_TIMEOUT_MS }
    trust?.let { engine { https { trustManager = it } } }
}

private const val PING_MS = 15_000L
private const val CONNECT_TIMEOUT_MS = 5_000L
