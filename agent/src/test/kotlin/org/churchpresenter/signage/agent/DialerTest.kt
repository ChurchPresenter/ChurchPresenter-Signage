package org.churchpresenter.signage.agent

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.network.tls.certificates.buildKeyStore
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import org.churchpresenter.signage.core.PROVE_PATH
import org.churchpresenter.signage.core.ProofRequest
import org.churchpresenter.signage.core.ProofResponse
import org.churchpresenter.signage.core.SECURE_PORT_PATH
import org.churchpresenter.signage.core.SignageJson
import org.churchpresenter.signage.core.serverProof
import org.churchpresenter.signage.core.sha256Hex
import java.io.IOException
import java.security.KeyStore
import java.util.Collections
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.ktor.server.cio.CIO as ServerCIO

/** Which ChurchPresenter a player trusts with its token, and over what. */
@OptIn(ExperimentalPathApi::class)
class DialerTest {
    private val setup = pairedStore()
    private val root = setup.first
    private val store = setup.second
    private val client = plainClient()
    private val dialer = Dialer(client, store)
    private val servers = mutableListOf<EmbeddedServer<*, *>>()
    private val tokens = Collections.synchronizedList(mutableListOf<String>())
    private val tokenHash = sha256Hex(store.identity().token.orEmpty().toByteArray())

    @AfterTest
    fun cleanUp() {
        servers.forEach { it.stop(0, 0) }
        client.close()
        root.deleteRecursively()
    }

    private fun keyStore(): KeyStore = buildKeyStore {
        certificate(ALIAS) { password = PASSWORD }
    }

    private fun port(server: EmbeddedServer<*, *>): Int =
        runBlocking { server.engine.resolvedConnectors().first().port }

    /** A ChurchPresenter's encrypted side, answering each proof request with what [proofs] says. */
    private fun encrypted(keys: KeyStore, proofs: (ProofRequest) -> List<String>): Int {
        val server = embeddedServer(
            Netty,
            applicationEnvironment {},
            { sslConnector(keys, ALIAS, { PASSWORD.toCharArray() }, { PASSWORD.toCharArray() }) { port = 0 } },
        ) {
            routing {
                post(PROVE_PATH) {
                    val asked = SignageJson.decodeFromString(ProofRequest.serializer(), call.receiveText())
                    val answer = ProofResponse(proofs(asked))
                    call.respondText(SignageJson.encodeToString(ProofResponse.serializer(), answer))
                }
                get("/token") {
                    tokens += call.request.headers[HttpHeaders.Authorization].orEmpty()
                    call.respondText("ok")
                }
            }
        }.also { it.start(wait = false); servers += it }
        return port(server)
    }

    /** The plain side, saying where the encrypted one is; null for a ChurchPresenter from before it. */
    private fun plain(securePort: Int?): String {
        val server = embeddedServer(ServerCIO, port = 0) {
            routing { if (securePort != null) get(SECURE_PORT_PATH) { call.respondText("$securePort") } }
        }.also { it.start(wait = false); servers += it }
        return "127.0.0.1:${port(server)}"
    }

    private fun fingerprint(keys: KeyStore): String = sha256Hex(keys.getCertificate(ALIAS).encoded)

    /** One that knows this screen, and says so for its own certificate. */
    private fun owner(): String {
        val keys = keyStore()
        return plain(encrypted(keys) { listOf(serverProof(tokenHash, it.playerId, it.nonce, fingerprint(keys))) })
    }

    @Test
    fun oneThatKnowsTheScreenIsTrustedAndRemembered() = runBlocking {
        dialer.open(owner()).use { link ->
            assertTrue(link.secure)
            val answer = link.client.get("${link.http}/token") { bearerAuth(store.identity().token.orEmpty()) }
            assertEquals("ok", answer.bodyAsText())
        }
        assertTrue(store.identity().secure)
    }

    @Test
    fun oneThatDoesNotKnowTheScreenGetsNoLink() {
        val address = plain(encrypted(keyStore()) { emptyList() })
        assertFailsWith<IOException> { runBlocking { dialer.open(address) } }
        assertEquals(emptyList(), tokens.toList())
        assertFalse(store.identity().secure)
    }

    @Test
    fun aProofPassedOnFromTheOwnerDoesNotFitAnotherCertificate() {
        val ownerKeys = keyStore()
        val address = plain(
            encrypted(keyStore()) {
                listOf(serverProof(tokenHash, it.playerId, it.nonce, fingerprint(ownerKeys)))
            },
        )
        assertFailsWith<IOException> { runBlocking { dialer.open(address) } }
    }

    @Test
    fun aScreenThatHasBeenEncryptedNeverGoesBackToPlain() {
        store.saveIdentity(store.identity().copy(secure = true))
        val address = plain(securePort = null)
        assertFailsWith<IOException> { runBlocking { dialer.open(address) } }
    }

    @Test
    fun aScreenNotYetEncryptedStillReachesAnOlderChurchPresenter() = runBlocking {
        val address = plain(securePort = null)
        dialer.open(address).use { assertEquals("http://$address", it.http) }
    }

    @Test
    fun anUnpairedPlayerTakesTheEncryptedLinkWithNothingToProve() = runBlocking {
        store.saveIdentity(store.identity().released())
        dialer.open(plain(encrypted(keyStore()) { error("nothing to prove") })).use { assertTrue(it.secure) }
        assertFalse(store.identity().secure)
    }

    private companion object {
        const val ALIAS = "signage"
        const val PASSWORD = "test-password"
    }
}
