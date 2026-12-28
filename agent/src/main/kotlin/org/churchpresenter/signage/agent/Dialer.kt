package org.churchpresenter.signage.agent

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import org.churchpresenter.signage.core.PROVE_PATH
import org.churchpresenter.signage.core.ProofRequest
import org.churchpresenter.signage.core.ProofResponse
import org.churchpresenter.signage.core.SECURE_PORT_PATH
import org.churchpresenter.signage.core.SignageJson
import org.churchpresenter.signage.core.serverProof
import org.churchpresenter.signage.core.sha256Hex
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/** An open way to one ChurchPresenter: its addresses and the client that reaches them. */
class Link(
    /** `http://host:port`, or `https://host:port` over the encrypted link. */
    val http: String,
    /** `ws://host:port`, or `wss://host:port` over the encrypted link. */
    val ws: String,
    val client: HttpClient,
    /** Encrypted and, for a paired screen, proven to know it. */
    val secure: Boolean,
) : AutoCloseable {
    /** Closes the client made for this link; the player's own plain one is left open. */
    override fun close() {
        if (secure) client.close()
    }
}

/**
 * Opens the way to a ChurchPresenter at an address. One with an encrypted port is reached over it, and
 * a paired player sends its token there only after the other end has shown it knows this screen
 * ([serverProof]). A player that has connected that way once never goes back to the plain port.
 */
class Dialer(
    private val plain: HttpClient,
    private val store: PlayerStore,
    private val encrypted: (X509TrustManager) -> HttpClient = ::encryptedClient,
    private val random: SecureRandom = SecureRandom(),
) {
    /** The link to [address] (`host:port`); [IOException] when it cannot be reached or trusted. */
    suspend fun open(address: String): Link {
        val port = securePort(address)
        if (port == null) {
            if (store.identity().secure) throw IOException("no encrypted link, which this screen requires")
            return Link("http://$address", "ws://$address", plain, secure = false)
        }
        val authority = "${address.substringBeforeLast(':')}:$port"
        val trust = OneCertificate()
        val client = encrypted(trust)
        var trusted = false
        try {
            prove(client, "https://$authority", trust)
            trusted = true
        } catch (e: CertificateException) {
            throw IOException("the certificate changed", e)
        } finally {
            if (!trusted) client.close()
        }
        return Link("https://$authority", "wss://$authority", client, secure = true)
    }

    private suspend fun securePort(address: String): Int? {
        val response = plain.get("http://$address$SECURE_PORT_PATH")
        if (!response.status.isSuccess()) return null
        return response.bodyAsText().trim().toIntOrNull()?.takeIf { it in PORTS }
    }

    /** Asks the other end to show it knows this screen. An unpaired player has nothing to protect yet. */
    private suspend fun prove(client: HttpClient, base: String, trust: OneCertificate) {
        val identity = store.identity()
        val token = identity.token ?: return
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val response = client.post("$base$PROVE_PATH") {
            contentType(ContentType.Application.Json)
            setBody(SignageJson.encodeToString(ProofRequest.serializer(), ProofRequest(identity.playerId, nonce)))
        }
        val certificate = trust.fingerprint
        val proofs = if (response.status.isSuccess()) decode(response.bodyAsText()) else emptyList()
        val tokenHash = sha256Hex(token.toByteArray())
        val expected = certificate?.let { serverProof(tokenHash, identity.playerId, nonce, it) }
        if (expected == null || expected !in proofs) throw IOException("it did not show it knows this screen")
        if (!identity.secure) store.saveIdentity(store.identity().copy(secure = true))
    }

    private fun decode(body: String): List<String> = try {
        SignageJson.decodeFromString(ProofResponse.serializer(), body).proofs
    } catch (_: IllegalArgumentException) {
        emptyList()
    }

    private companion object {
        const val NONCE_BYTES = 32
        val PORTS = 1..65_535
    }
}

/**
 * Takes the first certificate it is shown, whoever signed it, and no other after it: ChurchPresenter's
 * is its own, so what makes it trusted is the proof tied to it, not a signature.
 */
internal class OneCertificate : X509TrustManager {
    @Volatile
    var fingerprint: String? = null
        private set

    @Synchronized
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val shown = sha256Hex(chain.first().encoded)
        if (fingerprint == null) fingerprint = shown
        if (fingerprint != shown) throw CertificateException("not the certificate this link began with")
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String): Unit =
        throw CertificateException("this player has no clients")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
