package app.skerry.ui.sync

import app.skerry.shared.sync.AccountSummary
import app.skerry.shared.sync.RemoteDevice
import app.skerry.shared.sync.SyncClient
import app.skerry.shared.sync.SyncException
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.sync.WebAccessClient
import kotlin.coroutines.cancellation.CancellationException

/**
 * Account settings requests. [activeSession] captures one session generation. On a web-access 401,
 * [refresh] returns a retry session for that same generation, returns null if the session has ended,
 * or throws the cause of a failed refresh.
 */
internal class SyncAccountManagement(
    private val activeSession: () -> Session?,
    private val refresh: suspend (Session) -> SyncSession?,
    private val onRevokeFailed: suspend (Long, SyncStatus.Failed) -> Unit,
) {
    data class Session(val client: SyncClient, val session: SyncSession, val epoch: Long)

    suspend fun listDevices(): List<RemoteDevice> {
        val (c, s) = activeSession() ?: return emptyList()
        return try {
            c.listDevices(s)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * The server's own view of this account — device count, stored ciphertext, instance version — for
     * the Teams screen's Server card. Null without a session or when the call fails: the card then
     * shows what it knows (the endpoint) and dashes for the rest, which is what an unreachable server
     * actually means.
     */
    suspend fun serverSummary(): AccountSummary? {
        val (c, s) = activeSession() ?: return null
        return try {
            c.accountSummary(s)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Revoke another device by [deviceId] (Settings → Account). No-op without an active session.
     * Returns `true` if the server confirmed the revoke — the UI rereads the device list on that. The
     * UI doesn't offer revoking the current device (that's [SyncCoordinator.disconnect]).
     */
    suspend fun revokeDevice(deviceId: String): Boolean {
        val (c, s, epoch) = activeSession() ?: return false
        return try {
            c.revokeDevice(s, deviceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Revoke is a security action (reaction to a lost device): a silent false is indistinguishable
            // in the UI from "no such device", so the user doesn't know if it revoked. Signal the error via
            // status so the Sync section shows the failure, and return false (list isn't reread).
            onRevokeFailed(epoch, SyncStatus.Failed(SyncFailureReason.RevokeFailed, e.message))
            false
        }
    }

    /**
     * Whether the account currently has a web password (Settings → Sync → Web access), or `null`
     * when it can't be told: no session, a server too old to answer, or the request failed. `null`
     * is not `false` — the card must not report "web access is off" for an account that has it on.
     */
    suspend fun webAccessEnabled(): Boolean? = try {
        onWebAccess { c, s -> c.webAccessEnabled(s) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Every failure collapses into "can't tell": the card renders it as unknown and still
        // offers to set a password, which is the one action that works from an unknown state.
        null
    }

    /**
     * Set or rotate the web password — the credential that opens the browser account zone, and the
     * only one that ever does. Not the master password: the server serving that page is the server
     * the master password protects, so it never travels there.
     *
     * Owns [password] and wipes it before returning.
     */
    suspend fun setWebPassword(password: CharArray): WebAccessChange = try {
        webAccessChange { c, s -> c.setWebPassword(s, password) }
    } finally {
        // Wiped here rather than in the client: the wire needs an immutable String, so the array is
        // the only copy this side can actually clear. Also covers the cancelled-mid-submit path.
        password.fill(' ')
    }

    /**
     * Remove web access. The server closes the browser session in the same transaction, so this is
     * both "no more sign-ins" and "the one signed in now is out".
     */
    suspend fun clearWebPassword(): WebAccessChange = webAccessChange { c, s -> c.clearWebPassword(s) }

    /** [op] against the web-access endpoints, its failures turned into a [WebAccessChange]. */
    private suspend fun webAccessChange(op: suspend (WebAccessClient, SyncSession) -> Unit): WebAccessChange = try {
        onWebAccess(op)?.let { WebAccessChange.Success } ?: WebAccessChange.NotConnected
    } catch (e: CancellationException) {
        throw e
    } catch (e: SyncException) {
        val failure = syncFailure(e)
        WebAccessChange.Failed(failure.reason, failure.detail)
    } catch (e: Exception) {
        WebAccessChange.Failed(SyncFailureReason.ConnectFailed, e.message)
    }

    /** The web endpoint uses a short-lived access token, so retry its request once after a 401. */
    private suspend fun <T> onWebAccess(op: suspend (WebAccessClient, SyncSession) -> T): T? {
        val live = activeSession() ?: return null
        val web = live.client as? WebAccessClient ?: return null
        return try {
            op(web, live.session)
        } catch (e: SyncException) {
            if (e.kind != SyncException.Kind.UNAUTHORIZED) throw e
            val fresh = refresh(live) ?: throw e
            op(web, fresh)
        }
    }
}
