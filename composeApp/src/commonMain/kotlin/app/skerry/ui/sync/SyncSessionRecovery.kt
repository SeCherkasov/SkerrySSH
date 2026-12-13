package app.skerry.ui.sync

import app.skerry.shared.sync.SyncClient
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.vault.DataKey
import kotlinx.coroutines.delay

/** Saved-token recovery has no authority to publish a session or change client ownership. */
internal class SyncSessionRecovery(private val tokens: SealedTokenCodec) {
    data class Restored(val session: SyncSession, val config: SyncConfig)

    suspend fun restore(
        client: SyncClient,
        config: SyncConfig,
        dataKey: DataKey,
        checkCurrent: () -> Unit,
    ): Restored? {
        val sealed = config.sealedRefreshToken ?: return null
        val token = tokens.open(dataKey, sealed) ?: return null
        checkCurrent()
        val session = client.refresh(SyncSession(config.accountId, "", token))
        checkCurrent()
        return Restored(session, config.copy(sealedRefreshToken = tokens.seal(dataKey, session.refreshToken)))
    }

    suspend fun retry(shouldRetry: () -> Boolean, runSync: suspend () -> Unit) {
        var backoff = RETRY_MIN_MS
        while (true) {
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(RETRY_MAX_MS)
            if (!shouldRetry()) return
            runSync()
        }
    }
}

private const val RETRY_MIN_MS = 5_000L
private const val RETRY_MAX_MS = 60_000L
