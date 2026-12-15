package app.skerry.shared.sync

import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultRecordCodec
import app.skerry.shared.vault.trashOriginType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

/**
 * What syncs between devices — an account-level setting (one for the whole account, not per
 * device): stored as an encrypted [RecordType.SETTINGS] record in the vault, so it travels over
 * the same E2E sync and applies uniformly everywhere.
 *
 * OFF semantics: "type doesn't participate in sync", without deletion. A disabled type is neither
 * pushed nor pulled, but local records on each device stay as-is, and blobs already uploaded to
 * the server just sit there (zero-knowledge, so the server can't read them anyway). No tombstones
 * are created on disable — that would erase data on other devices.
 *
 * Grouped as in the UI (WHAT SYNCS section): "Snippets" is its own toggle ([syncSnippets]);
 * everything forming a working connection (hosts/groups/credentials/keys/known-hosts/tunnels) is
 * under "Hosts & groups" ([syncHosts]). The settings record itself ([RecordType.SETTINGS]) always
 * syncs, otherwise a disable would never reach other devices.
 */
@Serializable
data class SyncSettings(
    val syncHosts: Boolean = true,
    val syncSnippets: Boolean = true,
) {
    /**
     * Whether [type] syncs under the current flags. [RecordType.SETTINGS] always does.
     *
     * [id] matters only for [RecordType.TRASH]: a trash snapshot follows the toggle of the type it
     * holds (encoded in its id — the payload is ciphertext to this check), so disabling snippets
     * keeps deleted snippets on the device too. A snapshot whose origin type can't be read syncs
     * only when nothing is gated.
     */
    fun shouldSync(type: RecordType, id: String = ""): Boolean = when (type) {
        RecordType.SETTINGS -> true
        // Team keys and the identity pair carry access to Teams: always synced between a user's
        // devices, otherwise a team wouldn't open on a second device. A verified peer fingerprint
        // travels with them — a colleague verified on the desktop must be pinned on the phone too,
        // or the device that happens to run the next rotation seals to an unchecked key (#319).
        RecordType.TEAM, RecordType.TEAM_IDENTITY, RecordType.TEAM_PEER -> true
        // A runbook is a checklist of the same commands, saved and shared for the same reasons, so
        // it follows the snippets toggle instead of adding a switch nobody would set differently.
        // The library order is a list of snippet and runbook ids and nothing else, so it follows
        // them: with snippets off, the ids of records that never leave the device don't either.
        RecordType.SNIPPET, RecordType.RUNBOOK, RecordType.RUNBOOK_RUN, RecordType.LIBRARY_ORDER -> syncSnippets
        RecordType.HOST,
        RecordType.GROUP,
        RecordType.IDENTITY,
        RecordType.CREDENTIAL,
        RecordType.KNOWN_HOST,
        // Host key trust, whether remembered per host or delegated to a CA, follows the same toggle.
        RecordType.TRUSTED_CA,
        RecordType.TUNNEL -> syncHosts
        RecordType.TRASH -> trashOriginType(id)?.let { shouldSync(it) } ?: (syncHosts && syncSnippets)
        // Terminal command history is local (per-host, encrypted in the vault) but never synced:
        // large, sensitive, and device-specific. Deliberately excluded from WHAT SYNCS.
        RecordType.TERMINAL_HISTORY -> false
    }
}

/** An existing sync policy could not be read. Sync must stop until the user saves new choices. */
class SyncSettingsUnreadableException : IllegalStateException("Sync settings are unreadable")

/**
 * The account's sync policy. Only a genuinely absent policy uses the historical all-enabled
 * defaults when unlocked. Locked reads retain the display defaults; sync separately requires an
 * unlocked vault. An existing unreadable, deleted or mistyped policy stops sync rather than changing
 * the user's privacy choices. Saving replaces the policy with both explicitly selected flags.
 */
class SyncSettingsStore(private val vault: Vault) {
    private val codec = VaultRecordCodec(vault, RecordType.SETTINGS, SyncSettings.serializer())

    fun load(): SyncSettings = vault.transaction {
        if (!vault.isUnlocked) return@transaction SyncSettings()
        try {
            val records = vault.records()
            val record = records.firstOrNull { it.id == RECOVERY_ID && it.type == RecordType.SETTINGS }
                ?: records.firstOrNull { it.id == SETTINGS_ID }
                ?: return@transaction SyncSettings()
            if (record.type != RecordType.SETTINGS || record.deleted) throw SyncSettingsUnreadableException()
            codec.decode(vault.openPayload(record.id)) ?: throw SyncSettingsUnreadableException()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Do not leak payload/crypto details through the UI error, or replace them with defaults.
            throw SyncSettingsUnreadableException()
        }
    }

    fun save(settings: SyncSettings) = vault.transaction {
        // Never retype or erase a different store's record, even if it is a tombstone.
        // Keep using the recovered policy across compaction and on devices without the collision.
        val recover = vault.records().any {
            (it.id == SETTINGS_ID && it.type != RecordType.SETTINGS) ||
                (it.id == RECOVERY_ID && it.type == RecordType.SETTINGS)
        }
        codec.put(if (recover) RECOVERY_ID else SETTINGS_ID, settings)
    }

    companion object {
        /** Stable id of the sync settings singleton record in the vault. */
        const val SETTINGS_ID = "sync.settings"
        private const val RECOVERY_ID = "sync.settings.recovered"

        fun isPolicy(type: RecordType, id: String): Boolean =
            type == RecordType.SETTINGS && (id == SETTINGS_ID || id == RECOVERY_ID)
    }
}
