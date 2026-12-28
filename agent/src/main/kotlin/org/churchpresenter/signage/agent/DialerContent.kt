package org.churchpresenter.signage.agent

import java.io.IOException
import java.io.InputStream

/** Syncs from the ChurchPresenter at [address], over whichever link it can be trusted on. */
internal suspend fun Dialer.sync(address: String, store: PlayerStore, token: String): SyncResult = try {
    open(address).use { ManifestSync(store, HttpContentSource(it.client, it.http, token)).sync() }
} catch (e: IOException) {
    SyncResult.Failed("link: ${e.message}")
}

/** Streams what the ChurchPresenter at [address] serves at [path] to [consume]. */
internal suspend fun Dialer.download(address: String, token: String, path: String, consume: (InputStream) -> Unit) {
    open(address).use { HttpContentSource(it.client, it.http, token).download(path, consume) }
}
