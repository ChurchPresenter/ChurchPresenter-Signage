package org.churchpresenter.signage.agent

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.churchpresenter.signage.core.Platform
import org.churchpresenter.signage.core.PlayerMessage
import org.churchpresenter.signage.core.ServerMessage
import org.churchpresenter.signage.core.SignageJson
import java.util.Collections
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.websocket.WebSockets as ServerWebSockets

/** An unpaired player's search: who it tries, in which order, and what it does when one holds it back. */
@OptIn(ExperimentalPathApi::class)
class ServerConnectionTest {
    private val setup = pairedStore()
    private val root = setup.first
    private val store = setup.second
    private val engine = PlayerEngine(store, FakeCec(), MutableClock(instant("2026-10-19T08:00"))::read)
    private val session = PlayerSession(
        store, engine, AgentInfo("0.1.0", Platform.LINUX_ARM64, 1920, 1080),
        sync = { ManifestSync(store, FakeSource("v1", manifestOf(pictureA), listOf(pictureA))).sync() },
        random = Random(7),
    )
    private val servers = mutableListOf<EmbeddedServer<*, *>>()

    @AfterTest
    fun cleanUp() {
        servers.forEach { it.stop(0, 0) }
        root.deleteRecursively()
    }

    /** A ChurchPresenter on a free port that lists each hello's order in [log], declining when asked. */
    private inner class Instance(val name: String, declines: Boolean, val log: MutableList<String>) {
        val greeted = CompletableDeferred<Unit>()
        private val server = embeddedServer(ServerCIO, port = 0) {
            install(ServerWebSockets)
            routing {
                webSocket("/api/signage/ws") {
                    incoming.receive()
                    log += name
                    if (declines) close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "held after removal"))
                    greeted.complete(Unit)
                    for (ignored in incoming) Unit
                }
            }
        }.also { it.start(wait = false); servers += it }
        val address: String = runBlocking { "127.0.0.1:${server.engine.resolvedConnectors().first().port}" }
    }

    private fun connectAndWaitFor(
        locator: ServerLocator,
        stopWhen: CompletableDeferred<Unit>,
    ) = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        HttpClient(CIO) { install(WebSockets) }.use { client ->
            val connection = ServerConnection(client, store, locator, session)
            val job = scope.launch { connection.run() }
            try {
                withTimeout(WAIT_MS) { stopWhen.await() }
            } finally {
                job.cancel()
                scope.cancel()
            }
        }
    }

    @Test
    fun aDeclinedConnectionMovesOnToTheNextChurchPresenterInTheSamePass() {
        store.saveIdentity(store.identity().released())
        val log = Collections.synchronizedList(mutableListOf<String>())
        val a = Instance("a", declines = true, log)
        val b = Instance("b", declines = false, log)
        connectAndWaitFor(locator(a.address, b.address), b.greeted)
        assertEquals(listOf("a", "b"), log.toList())
    }

    @Test
    fun anUnpairedPlayerLooksAroundBeforeReturningToTheLastOneItUsed() {
        val log = Collections.synchronizedList(mutableListOf<String>())
        val a = Instance("a", declines = true, log)
        val b = Instance("b", declines = false, log)
        store.saveIdentity(store.identity().released().copy(lastAddress = a.address))
        connectAndWaitFor(locator(b.address), b.greeted)
        assertEquals(listOf("b"), log.toList())
    }

    @Test
    fun aPlayerWaitingOnOneChurchPresenterGoesWhenAnotherAsksForIt() = runBlocking {
        store.saveIdentity(store.identity().released())
        val log = Collections.synchronizedList(mutableListOf<String>())
        val a = Instance("a", declines = false, log)
        val b = Instance("b", declines = false, log)
        val scope = CoroutineScope(Dispatchers.IO)
        HttpClient(CIO) { install(WebSockets) }.use { client ->
            val connection = ServerConnection(client, store, locator(b.address), session)
            val job = scope.launch { connection.run() }
            try {
                withTimeout(WAIT_MS) { b.greeted.await() }
                connection.nudged(a.address)
                withTimeout(WAIT_MS) { a.greeted.await() }
            } finally {
                job.cancel()
                scope.cancel()
            }
        }
        assertEquals(listOf("b", "a"), log.toList())
    }

    private fun locator(vararg addresses: String) = ServerLocator { addresses.toList() }

    /** A ChurchPresenter that knows this screen: it names itself and keeps what each connection sends it. */
    private inner class Owner(id: String?) {
        val heard = Channel<PlayerMessage>(Channel.UNLIMITED)
        val connected = CompletableDeferred<DefaultWebSocketServerSession>()
        private val server = embeddedServer(ServerCIO, port = 0) {
            install(ServerWebSockets)
            routing {
                if (id != null) get("/api/signage/instance") { call.respondText(id) }
                webSocket("/api/signage/ws") {
                    connected.complete(this)
                    for (frame in incoming) {
                        val text = (frame as? Frame.Text)?.readText() ?: continue
                        heard.send(SignageJson.decodeFromString(PlayerMessage.serializer(), text))
                    }
                }
            }
        }.also { it.start(wait = false); servers += it }
        val address: String = runBlocking { "127.0.0.1:${server.engine.resolvedConnectors().first().port}" }

        suspend fun say(message: ServerMessage) =
            connected.await().send(Frame.Text(SignageJson.encodeToString(ServerMessage.serializer(), message)))

        suspend fun drop() = connected.await().close(CloseReason(CloseReason.Codes.GOING_AWAY, "bye"))
    }

    private fun running(vararg others: Owner, lead: Owner, test: suspend () -> Unit) {
        store.saveIdentity(store.identity().copy(lastAddress = lead.address))
        runBlocking {
            val scope = CoroutineScope(Dispatchers.IO)
            HttpClient(CIO) { install(WebSockets) }.use { client ->
                val locator = ServerLocator { listOf(lead.address) + others.map { it.address } }
                val job = scope.launch { ServerConnection(client, store, locator, session).run() }
                try {
                    withTimeout(WAIT_MS) { test() }
                } finally {
                    job.cancel()
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun aSecondChurchPresenterSharingTheScreenIsConnectedToo() {
        val lead = Owner("one")
        val other = Owner("two")
        running(other, lead = lead) {
            assertTrue(lead.heard.receive() is PlayerMessage.Hello)
            assertTrue(other.heard.receive() is PlayerMessage.Hello)
        }
    }

    @Test
    fun theSameChurchPresenterAtASecondAddressIsNotConnectedTwice() {
        val lead = Owner("one")
        val again = Owner("one")
        val other = Owner("two")
        running(again, other, lead = lead) {
            other.connected.await()
            assertFalse(again.connected.isCompleted)
        }
    }

    @Test
    fun aLeadTooOldToNameItselfIsUsedAlone() {
        val lead = Owner(null)
        val other = Owner("two")
        running(other, lead = lead) {
            lead.connected.await()
            assertNull(withTimeoutOrNull(QUIET_MS) { other.connected.await() })
        }
    }

    @Test
    fun aRemovalFromTheSecondReleasesTheScreen() {
        val lead = Owner("one")
        val other = Owner("two")
        running(other, lead = lead) {
            other.connected.await()
            other.say(ServerMessage.Released)
            while (store.identity().isPaired) delay(POLL_MS)
        }
    }

    @Test
    fun whenTheLeadGoesTheOtherIsLetGoAndConnectedAgain() {
        val lead = Owner("one")
        val other = Owner("two")
        running(other, lead = lead) {
            val first = other.connected.await()
            lead.drop()
            first.closeReason.await()
        }
    }

    private companion object {
        const val QUIET_MS = 500L
        const val POLL_MS = 10L
        const val WAIT_MS = 15_000L
    }
}
