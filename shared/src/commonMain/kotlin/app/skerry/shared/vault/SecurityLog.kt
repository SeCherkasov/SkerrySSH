package app.skerry.shared.vault

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.decodeFromJsonElement
import okio.FileSystem
import okio.Path

/**
 * Type of security event. Fixed set of what the app can honestly track: master password,
 * biometrics, device-pairing lifecycle, and key material leaving the vault. UI labels are
 * localized separately; only stable identifiers live here.
 */
enum class SecurityEventType {
    /** Vault created (initial master password setup) — baseline for "last password change". */
    VaultCreated,

    /** Master password changed ([Vault.changePassword]). */
    MasterPasswordChanged,

    /** Biometric unlock enabled. */
    BiometricEnabled,

    /** Biometric unlock disabled. */
    BiometricDisabled,

    /** Successful biometric unlock. */
    UnlockedBiometric,

    /** Trusted-device unlock through the OS keyring turned on (issue #398). */
    TrustedDeviceEnabled,

    /** Trusted-device unlock turned off — by the user, the experimental switch, or a reset. */
    TrustedDeviceDisabled,

    /** The vault opened through the OS keyring, without the master password. */
    UnlockedTrustedDevice,

    /** New device paired (quick pairing) — [detail] carries the device name. */
    DevicePaired,

    /**
     * A private key left the vault as a file ("Export key", behind re-authentication) — [detail]
     * carries the credential id, never the label: the vault treats labels as secret
     * ([Credential.toString] redacts them), and this log is plaintext on disk.
     */
    KeyExported,

    /**
     * An automatic lock ran but one of its cleanups failed — the vault is locked, yet something it
     * was supposed to drop is still holding a secret (a tunnel that refused to close, say). Recorded
     * with no [SecurityEvent.detail]: the exception's own text carries host names, and this log is
     * plaintext on disk.
     */
    LockIncomplete,

    /**
     * A sync cycle refused records the server handed back — they did not authenticate under the
     * account key, or would have re-typed a record holding their id. [SecurityEvent.detail] carries
     * the count.
     */
    SyncRecordsRejected,

    /** A forwarded signature was issued. Detail contains the credential ID. */
    AgentSignature,
}

/**
 * One log entry: type, ISO-8601 timestamp ([at], as in [Vault] — a string from injectable clock)
 * and an optional detail ([detail], e.g. the paired device name).
 */
@Serializable
data class SecurityEvent(
    val type: SecurityEventType,
    val at: String,
    val detail: String? = null,
)

/**
 * Local security event log. Deliberately not synced across devices — it's a per-device audit
 * trail (like a system login log), not shared account data.
 */
interface SecurityLog {
    /** Record an event at the current time (clock is internal to the implementation). */
    fun record(type: SecurityEventType, detail: String? = null)

    /** Most recent events, newest first, at most [limit]. */
    fun recent(limit: Int = 20): List<SecurityEvent>

    /**
     * Timestamp of the last master password change: the newest [SecurityEventType.VaultCreated]
     * or [SecurityEventType.MasterPasswordChanged] event. `null` if no such event exists yet
     * (e.g. vault created before the log existed).
     */
    fun lastPasswordChangeAt(): String?

    /** Clear the log (vault reset / factory reset). */
    fun clear()
}

/**
 * [SecurityLog] over okio [FileSystem]: a JSON array of events in one file, shared code for
 * desktop and Android (like [FileVault]). Stored in chronological order; oldest entries are
 * evicted once [max] is exceeded. A corrupt or missing file reads as an empty log. Writes are
 * atomic via a temp file.
 *
 * Mutations ([record]/[clear]) are read-modify-write, so they're serialized with a
 * multiplatform [SynchronizedObject] (like [FileVault]): the log is called from the UI coroutine
 * and potentially from background pairing/sync, so unsynchronized concurrent writes could lose
 * an event.
 *
 * [harden] is a platform hook that sets private permissions (0600 on POSIX) on the finished
 * file, since audit metadata (paired device names, password-change timestamps) shouldn't be
 * world-readable under a shared home directory. No-op by default (tests on
 * [okio.fakefilesystem]); JVM call sites pass `PrivateConfig.harden`. Called on the temp file
 * before [FileSystem.atomicMove] so the target never has a window with umask permissions.
 */
class FileSecurityLog(
    private val path: Path,
    private val fileSystem: FileSystem,
    private val max: Int = 50,
    private val harden: (Path) -> Unit = {},
    private val clock: () -> String,
) : SecurityLog {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = SynchronizedObject()

    override fun record(type: SecurityEventType, detail: String?): Unit = synchronized(lock) {
        val events = (readForRewrite() + SecurityEvent(type, clock(), detail)).takeLast(max)
        write(events)
    }

    override fun recent(limit: Int): List<SecurityEvent> = synchronized(lock) {
        read().asReversed().take(limit)
    }

    override fun lastPasswordChangeAt(): String? = synchronized(lock) {
        read().lastOrNull {
            it.type == SecurityEventType.VaultCreated || it.type == SecurityEventType.MasterPasswordChanged
        }?.at
    }

    override fun clear(): Unit = synchronized(lock) {
        if (fileSystem.exists(path)) fileSystem.delete(path)
    }

    /**
     * Read the log in chronological order; any error (missing file/corrupt JSON) → empty.
     *
     * Entry by entry, not the array in one piece: an event written by a newer build carries a
     * [SecurityEventType] this one has no name for, and `ignoreUnknownKeys` does not cover unknown
     * enum *values*. A strict decode would throw for the whole file, which reads as an empty log and
     * is then overwritten by the next [record] — the device's audit trail destroyed by a downgrade,
     * looking exactly like a wipe someone did on purpose. One unrecognised entry is dropped instead.
     */
    private fun read(): List<SecurityEvent> = runCatching { readForRewrite() }.getOrDefault(emptyList())

    /**
     * [read] for a caller about to replace the file: a file that exists but cannot be read throws
     * instead of reading as empty, since writing "empty plus one event" over it would erase the trail.
     * Corrupt contents still read as empty — those are lost either way.
     */
    private fun readForRewrite(): List<SecurityEvent> {
        if (!fileSystem.exists(path)) return emptyList()
        val text = fileSystem.read(path) { readUtf8() }
        return runCatching {
            json.decodeFromString<JsonArray>(text).mapNotNull { entry ->
                runCatching { json.decodeFromJsonElement<SecurityEvent>(entry) }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    // Atomic write + harden on tmp before move — see [atomicWriteUtf8].
    private fun write(events: List<SecurityEvent>) {
        atomicWriteUtf8(fileSystem, path, json.encodeToString(events), harden)
    }
}
