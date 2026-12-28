package app.skerry.shared.terminal

import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultRecordCodec
import app.skerry.shared.vault.VaultRecordStatus
import kotlinx.serialization.Serializable

/**
 * Per-host persistence of terminal command history. [key] is a stable host identifier
 * (protocol+account+address+port); commands are stored newest-first. The vault-backed implementation
 * ([VaultTerminalHistoryStore]) gives encryption at rest; tests use in-memory.
 *
 * Security: only echoed input reaches here — password/passphrase input (no echo) is filtered out
 * upstream via [app.skerry.shared.ssh.ShellChannel.echoSuppressed] (see `TerminalScreenState.typeInput`).
 * Storing in the vault (not a plaintext file) keeps any secrets that do slip in under the same
 * encryption as hosts/keys.
 */
interface TerminalHistoryStore {
    /** History for [key], newest-first; empty if nothing saved or the vault is locked. */
    fun load(key: String): List<String>

    /**
     * Initial history and a way to bind each edit to its storage owner before dispatching it.
     * Null means the terminal keeps history in memory only.
     */
    fun openSession(key: String, label: String): TerminalHistorySession? =
        TerminalHistorySession(load(key)) { edits ->
            {
                save(key, edits.applyTo(load(key)), label)
                true
            }
        }

    /**
     * Save [commands] (newest-first) for [key]; silent no-op on a locked vault. [label] is the
     * human-readable host name shown next to a command in the palette; `null` keeps whatever label
     * is already stored, so a caller that doesn't know it can't erase it.
     */
    fun save(key: String, commands: List<String>, label: String? = null)

    /** Every host's history, for cross-host search. Empty on a locked vault. */
    fun all(): List<TerminalHistoryRecord>
}

class TerminalHistorySession(
    val commands: List<String>,
    /** Binds a batch before dispatch. The write returns false if persistence was unavailable. */
    val prepareBatch: (List<TerminalHistoryEdit>) -> (() -> Boolean)?,
) {
    fun prepare(edit: TerminalHistoryEdit): (() -> Boolean)? = prepareBatch(listOf(edit))
}

sealed interface TerminalHistoryEdit {
    val command: String

    data class Record(override val command: String) : TerminalHistoryEdit
    data class Forget(override val command: String) : TerminalHistoryEdit
}

private fun List<TerminalHistoryEdit>.applyTo(commands: List<String>): List<String> {
    val oldestFirst = commands.asReversed().toCollection(LinkedHashSet())
    for (edit in this) {
        oldestFirst.remove(edit.command)
        if (edit is TerminalHistoryEdit.Record) oldestFirst.add(edit.command)
    }
    return oldestFirst.toList().asReversed()
}

class VaultHistorySession internal constructor(
    val commands: List<String>,
    val apply: (VaultTerminalHistoryStore, List<TerminalHistoryEdit>) -> Boolean,
)

/**
 * [TerminalHistoryStore] over [Vault]: one [RecordType.TERMINAL_HISTORY] record per host key, payload
 * JSON [TerminalHistoryRecord]. The record id is deterministic from [key], so re-saving is an upsert.
 * [RecordType.TERMINAL_HISTORY] is excluded from sync
 * ([app.skerry.shared.sync.SyncSettings.shouldSync]) — history stays local to the device. The list is
 * capped at [cap] on save.
 */
class VaultTerminalHistoryStore(
    private val vault: Vault,
    private val cap: Int = 300,
) : TerminalHistoryStore {

    private class Owner(val id: String, val generation: String?, val instance: Vault?)

    private val codec = VaultRecordCodec(vault, RecordType.TERMINAL_HISTORY, TerminalHistoryRecord.serializer())

    override fun load(key: String): List<String> = vault.transaction {
        if (!vault.isUnlocked) emptyList() else readHistory(idOf(key), key)?.commands.orEmpty()
    }

    override fun openSession(key: String, label: String): TerminalHistorySession? =
        openVaultSession(key, label)?.let { session ->
            TerminalHistorySession(session.commands) { edits -> { session.apply(this, edits) } }
        }

    fun openVaultSession(key: String, label: String): VaultHistorySession? = vault.transaction {
        if (!vault.isUnlocked) return@transaction null
        val id = idOf(key)
        val generation = vault.historyGeneration
        val owner = Owner(id, generation, vault.takeIf { generation == null })
        VaultHistorySession(readHistory(id, key)?.commands.orEmpty()) { store, edits ->
            store.applyEdits(key, label, owner, edits)
        }
    }

    private fun applyEdits(key: String, label: String, owner: Owner, edits: List<TerminalHistoryEdit>): Boolean =
        vault.transaction {
            if (!vault.isUnlocked || vault.historyGeneration != owner.generation || idOf(key) != owner.id) return@transaction false
            if (owner.generation == null && vault !== owner.instance) return@transaction false
            val current = readHistory(owner.id, key)?.commands ?: return@transaction false
            val updated = edits.applyTo(current).take(cap)
            if (updated != current) codec.put(owner.id, TerminalHistoryRecord(key, updated, label))
            true
        }

    override fun save(key: String, commands: List<String>, label: String?) = vault.transaction {
        if (!vault.isUnlocked) return@transaction
        val id = idOf(key)
        val current = readHistory(id, key) ?: return@transaction
        codec.put(id, TerminalHistoryRecord(key, commands.take(cap), label ?: current.label))
    }

    /** Called under the vault transaction. Only a genuinely absent id starts with empty history. */
    private fun readHistory(id: String, key: String): TerminalHistoryRecord? {
        val payload = when (vault.recordStatus(id, RecordType.TERMINAL_HISTORY)) {
            VaultRecordStatus.ABSENT -> return TerminalHistoryRecord(key, emptyList())
            VaultRecordStatus.UNAVAILABLE -> return null
            VaultRecordStatus.LIVE -> vault.openPayload(id) ?: return null
        }
        return try {
            codec.decode(payload)?.takeIf { it.key == key }
        } finally {
            payload.fill(0)
        }
    }

    override fun all(): List<TerminalHistoryRecord> {
        if (!vault.isUnlocked) return emptyList()
        return codec.list()
    }

    private fun idOf(key: String): String = vault.privateRecordId(RecordType.TERMINAL_HISTORY, "$ID_PREFIX$key")

    private companion object {
        const val ID_PREFIX = "termhist:"
    }
}

/**
 * History record payload: host [key] + commands newest-first, plus the human-readable host [label]
 * shown in the command palette. [label] is nullable because records written before the palette
 * existed don't carry one.
 */
@Serializable
data class TerminalHistoryRecord(
    val key: String,
    val commands: List<String>,
    val label: String? = null,
)

/** Stable history key for a target host: protocol|account@address:port (see `SshTarget`). */
fun terminalHistoryKey(connectionType: String, username: String, host: String, port: Int): String =
    "$connectionType|$username@$host:$port"
