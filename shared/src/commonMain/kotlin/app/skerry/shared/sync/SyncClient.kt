package app.skerry.shared.sync

import kotlinx.coroutines.flow.Flow

/**
 * Device identity within an account (id is stable, generated on first login).
 * [platform] is a display label (e.g. "Android 34", "Linux") for the admin console; `null` means
 * "don't report" (the server keeps the already-known value).
 */
data class DeviceInfo(val id: String, val name: String, val platform: String? = null)

/**
 * Active session with the sync server: accountId and a token pair (see design doc §4). [reactivated] is a
 * transient signal from the [login] that produced this session — `true` only when this device was revoked
 * and this login cleared the revocation; the coordinator uses it to rebuild the vault from the server before
 * its first push. Not part of session identity: [refresh] and [register] carry the default `false`.
 */
data class SyncSession(
    val accountId: String,
    val accessToken: String,
    val refreshToken: String,
    val reactivated: Boolean = false,
) {
    /**
     * Redacted, like [PairingPayload]: the refresh token is thirty days of full account access, and the
     * generated `toString()` would print both of them into the first exception message or log line that
     * ever interpolates a session — including the wrappers that hold one.
     */
    override fun toString(): String = "SyncSession($accountId, accessToken=***, refreshToken=***, reactivated=$reactivated)"
}

/**
 * Encrypted record as sent over the wire: metadata is plaintext, [blob] is XChaCha20-Poly1305
 * ciphertext (see `VaultRecord`). Client-side domain model; JSON/base64 serialization is a
 * network-layer detail. `equals`/`hashCode` are default (ByteArray by reference) — not used as a
 * collection key.
 */
data class RemoteRecord(
    val id: String,
    val type: String,
    val version: Long,
    val updatedAt: String,
    val deviceId: String,
    val deleted: Boolean,
    val blob: ByteArray,
)

/**
 * A delta page: records plus the new sync cursor (`lastSyncVersion`). [compactedIds] are tombstone
 * ids the server considers fully propagated (all devices have read them): the client physically
 * forgets them ([Vault.compact]) and stops pushing them, otherwise a re-push would resurrect them
 * after a server-side purge. Empty for an older server (the field is optional on the wire).
 */
data class RecordPage(val records: List<RemoteRecord>, val cursor: Long, val compactedIds: List<String> = emptyList())

data class RemoteDevice(
    val id: String,
    val name: String,
    val createdAt: Long,
    val lastSeenAt: Long,
    val revoked: Boolean,
    val current: Boolean,
)

/**
 * What the server holds for the signed-in account, as it sees it: counts, ciphertext size, and the
 * version of the instance answering ([serverVersion] is empty on a server too old to report one).
 * Metadata only — the server has nothing else to tell about an account.
 */
data class AccountSummary(
    val devices: Int,
    val activeDevices: Int,
    val records: Int,
    val storageBytes: Long,
    val serverVersion: String,
)

/** Quick pairing ticket (variant B): a QR code and its expiry. */
data class PairingTicket(val code: String, val expiresAt: Long)

/** Result of claiming a pairing on a new device: encrypted dataKey plus a ready session. */
data class PairingResult(val accountId: String, val encryptedDataKey: ByteArray, val session: SyncSession)

/**
 * Longest account id this client will accept from a server — the same bound the server enforces at
 * registration. It matters on the paths where the id is the SERVER's answer rather than the user's typing
 * (a device joining by pairing learns it from the claim): it goes into the config, into the account key
 * derivation, and into a per-link store key rewritten on every cycle.
 */
const val MAX_ACCOUNT_ID_CHARS = 320

/**
 * Client for the self-hosted sync server. Contract lives in the
 * core module; implementation is platform-specific (JVM: Ktor client + Nimbus SRP). Zero-knowledge:
 * only the [authKey]-derived SRP verifier and ciphertext blobs leave the device; password/masterKey/
 * dataKey never do. [authKey] is computed by the caller via `VaultCrypto.deriveAuthKey`.
 *
 * Network/protocol errors are signaled via [SyncException]; expected outcomes like "wrong
 * password/no account" are also [SyncException] with the matching [SyncException.Kind].
 */
interface SyncClient {

    /** Registers a new account: the client computes the SRP salt/verifier from [authKey]. */
    suspend fun register(
        accountId: String,
        authKey: ByteArray,
        wrappedDataKey: ByteArray,
        device: DeviceInfo,
    ): SyncSession

    /** Logs in via SRP (password never transmitted): challenge -> proof -> tokens. */
    suspend fun login(accountId: String, authKey: ByteArray, device: DeviceInfo): SyncSession

    /**
     * Rotates the account password (issue #32). Proves the CURRENT password with an SRP handshake
     * ([currentAuthKey]), then atomically swaps the server-side SRP verifier and wrapped dataKey to
     * the new password's ([newAuthKey] → verifier, [newWrappedDataKey] → wrap) and revokes every
     * device except [device], forcing them to re-authenticate with the new password. The dataKey
     * itself is unchanged — only its wrap. Returns a fresh session for [device]. Wrong current
     * password → [SyncException.Kind.UNAUTHORIZED].
     */
    suspend fun changePassword(
        accountId: String,
        currentAuthKey: ByteArray,
        newAuthKey: ByteArray,
        newWrappedDataKey: ByteArray,
        device: DeviceInfo,
    ): SyncSession

    /** Wrapped dataKey to decrypt on this device (pairing variant A). */
    suspend fun fetchWrappedDataKey(session: SyncSession): ByteArray

    /** Delta of records since server cursor `since`. */
    suspend fun pull(session: SyncSession, since: Long): RecordPage

    /** Batch upsert; response is the LWW-winning state and the new cursor. */
    suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage

    suspend fun listDevices(session: SyncSession): List<RemoteDevice>

    /** The account's own totals as the server holds them (`GET /account/summary`). */
    suspend fun accountSummary(session: SyncSession): AccountSummary

    suspend fun revokeDevice(session: SyncSession, deviceId: String): Boolean

    /** Rotates tokens via refresh. */
    suspend fun refresh(session: SyncSession): SyncSession

    /** Starts pairing on the logged-in device: stores the encrypted transferKey-wrapped dataKey, returns a code. */
    suspend fun startPairing(session: SyncSession, encryptedDataKey: ByteArray): PairingTicket

    /** Claims a pairing on a new device by code (no login required). */
    suspend fun claimPairing(code: String, device: DeviceInfo): PairingResult

    /** Stream of "changes available" signals (WS push). Completes when the connection closes. */
    fun changes(session: SyncSession): Flow<SyncSignal>

    /**
     * Lightweight server availability check (health probe `GET /healthz`, unauthenticated):
     * `true` if the server responded successfully. Deliberately does not throw — any network/
     * protocol failure yields `false`. Feeds a "server reachable" indicator that must work even
     * with a locked vault (there may be no active session).
     */
    suspend fun ping(): Boolean

    /** Releases network resources (HTTP/WS client). */
    suspend fun close()
}

/**
 * Live-sync signal from the `/sync` WS channel. Frames carry no content, only "what to reread":
 * `{cursor}` -> [Account]; `team:{id}:{cursor}` -> [Team]; `shares:{id}` -> [Shares];
 * `teams` -> [Membership].
 */
sealed interface SyncSignal {
    /** Changes appeared in the account vault up to [cursor] — do a delta pull. */
    data class Account(val cursor: Long) : SyncSignal

    /** Records appeared in team [teamId] up to [cursor] — sync the team vault. */
    data class Team(val teamId: String, val cursor: Long) : SyncSignal

    /** The team's live shared sessions changed — reread its share directory. */
    data class Shares(val teamId: String) : SyncSignal

    /** Account's team membership/invites changed — reread the team list. */
    data object Membership : SyncSignal
}

/**
 * Sync client error: network, protocol, or expected (no account / wrong password). [status] is the HTTP status of the answer that refused the call, or null when the failure was not
 * an answer at all — a dropped connection, or a reply past the client's size cap.
 */
class SyncException(
    val kind: Kind,
    message: String,
    cause: Throwable? = null,
    val status: Int? = null,
) : Exception(message, cause) {
    enum class Kind {
        NETWORK,
        UNAUTHORIZED,
        CONFLICT,
        NOT_FOUND,
        GONE,
        PROTOCOL,
        /** A local record cannot fit in a single encoded push. No HTTP request was made for it. */
        RECORD_TOO_LARGE,
        /**
         * The server refused on purpose (403): registration is closed, the account id is on its
         * blocklist, or the account lacks the right for a team operation. Not retryable, and the
         * only explanation lives in the server's message — which is why it is carried in
         * [SyncException.message] instead of being flattened to a status code.
         */
        FORBIDDEN,
        /** The server's own rate limiter (429) — register, SRP login and pairing claim are throttled. */
        TOO_MANY_REQUESTS,
        /** Any 5xx: the server is down, restarting, or a reverse proxy in front of it has nothing to talk to. */
        SERVER_ERROR,
    }
}
