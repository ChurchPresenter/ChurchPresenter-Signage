package org.churchpresenter.signage.agent

import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.churchpresenter.signage.core.PlayerMessage
import org.churchpresenter.signage.core.ServerMessage
import org.churchpresenter.signage.core.SignageJson
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * The other ChurchPresenters that know this screen, connected beside the lead one: computers that
 * share its signage folder, each able to see and control it. They are told its status and what it
 * reports, and their commands are acted on. What they publish is not: the content comes from the
 * lead alone, so the screen never swaps between two copies of the same setup.
 */
internal class Followers(
    private val dialer: Dialer,
    private val locator: ServerLocator,
    private val session: PlayerSession,
    /** Held while a message is acted on, shared with the lead connection. */
    private val handling: Mutex,
    /** The address of a knock, waiting up to the given time for one; null when none came. */
    private val awaitKnock: suspend (withinMs: Long) -> String?,
) {
    private val reports = MutableSharedFlow<PlayerMessage>(extraBufferCapacity = BUFFERED_REPORTS)

    /** Passes what was sent to the lead (a preview, an update's progress) to the followers too. */
    fun relay(message: PlayerMessage) {
        reports.tryEmit(message)
    }

    /**
     * Connects to every other ChurchPresenter that knows this screen by [token], looking again every
     * [LOOK_EVERY_MS] and at once on a knock, until cancelled. Does nothing when the lead at
     * [leadAddress] is too old to say which one it is, since a second connection to it could not be
     * told apart. [onReleased] is called when one of them removes this screen.
     */
    suspend fun run(leadAddress: String, token: String, onReleased: suspend () -> Unit) {
        val lead = instanceAt(leadAddress, token) ?: return
        val connected = ConcurrentHashMap<String, String>()
        connected[lead] = leadAddress
        coroutineScope {
            var knocked: String? = null
            while (true) {
                val found = (listOfNotNull(knocked) + locator.browse()).distinct() - connected.values.toSet()
                found.forEach { address ->
                    val id = instanceAt(address, token)
                    if (id != null && connected.putIfAbsent(id, address) == null) launch {
                        try {
                            follow(address, token, onReleased)
                        } finally {
                            connected.remove(id)
                        }
                    }
                }
                knocked = awaitKnock(LOOK_EVERY_MS)
            }
        }
    }

    /**
     * Which ChurchPresenter answers at [address], as it names itself; null when none does, it does
     * not know this screen, or it is too old to say.
     */
    private suspend fun instanceAt(address: String, token: String): String? = try {
        dialer.open(address).use { link ->
            val response = link.client.get("${link.http}/api/signage/instance") { bearerAuth(token) }
            response.bodyAsText().trim().takeIf { response.status.isSuccess() && it.isNotEmpty() }
        }
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        Log.info("No answer from $address: ${e.message}")
        null
    } catch (e: IOException) {
        Log.info("ChurchPresenter not reachable at $address: ${e.message}")
        null
    } catch (e: IllegalStateException) {
        Log.info("No answer from $address: ${e.message}")
        null
    } catch (e: IllegalArgumentException) {
        Log.info("Cannot reach $address: ${e.message}")
        null
    }

    private suspend fun follow(address: String, token: String, onReleased: suspend () -> Unit) {
        var link: Link? = null
        try {
            val open = dialer.open(address).also { link = it }
            open.client.webSocket(urlString = "${open.ws}/api/signage/ws", request = { bearerAuth(token) }) {
                Log.info("Also controlled by the ChurchPresenter at $address")
                suspend fun tell(message: PlayerMessage) =
                    send(Frame.Text(SignageJson.encodeToString(PlayerMessage.serializer(), message)))
                tell(session.hello())
                val reporter = launch {
                    while (true) {
                        tell(session.status())
                        delay(STATUS_EVERY_MS)
                    }
                }
                val forwarder = launch { reports.collect { tell(it) } }
                val removed = incoming.consumeAsFlow()
                    .mapNotNull { frame -> (frame as? Frame.Text)?.let(::decode)?.takeIf(::isCommand) }
                    .firstOrNull { handling.withLock { session.handle(it, address) } == SessionNext.RECONNECT }
                if (removed != null) onReleased()
                reporter.cancel()
                forwarder.cancel()
            }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            Log.info("Connection to $address ended: ${e.message}")
        } catch (e: IOException) {
            Log.info("Connection to $address ended: ${e.message}")
        } catch (e: IllegalStateException) {
            Log.info("Connection to $address ended: ${e.message}")
        } finally {
            link?.close()
        }
    }

    private fun decode(frame: Frame.Text): ServerMessage? = try {
        SignageJson.decodeFromString(ServerMessage.serializer(), frame.readText())
    } catch (e: IllegalArgumentException) {
        Log.warn("Ignoring a message this agent cannot read", e)
        null
    }

    /** Whether a follower's [message] is acted on: a command, not its content or a word on pairing. */
    private fun isCommand(message: ServerMessage): Boolean = when (message) {
        is ServerMessage.ManifestChanged,
        is ServerMessage.Unsupported,
        is ServerMessage.PairingPending,
        is ServerMessage.Paired,
        ServerMessage.PairingRejected,
        -> false
        else -> true
    }

    private companion object {
        const val LOOK_EVERY_MS = 60_000L
        const val STATUS_EVERY_MS = 60_000L
        const val BUFFERED_REPORTS = 16
    }
}
