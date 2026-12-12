package app.skerry.shared.host

import app.skerry.shared.ssh.SshConfigHost
import app.skerry.shared.ssh.SshConfigImport
import app.skerry.shared.ssh.SshConfigImportPlan
import app.skerry.shared.vault.Credential
import app.skerry.shared.vault.CredentialStore
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.TrashStore
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultWrite
import app.skerry.shared.vault.WorkspaceLayout
import app.skerry.shared.vault.VaultRecordCodec
import app.skerry.shared.vault.WorkspaceLayoutStore
import app.skerry.shared.vault.requireSameIds
import app.skerry.shared.vault.sortedByOrder

/**
 * [HostStore] over the encrypted [Vault]: each profile is a [RecordType.HOST] record whose payload
 * is the JSON serialization of [Host] (address/login/group/tags inside the encrypted blob). Tree
 * order is stored separately in [WorkspaceLayout] (a single record) to survive LWW sync
 * deterministically — [Vault.records] order can't be relied on (putting an existing record doesn't
 * move it, and merge arrives in server_seq order). Modeled on [app.skerry.shared.vault.CredentialStore].
 *
 * Requires an unlocked vault for mutations (like [CredentialStore]). Reading [all] on a locked vault
 * safely returns an empty list: the controller is built before the master password is entered and
 * reloads via `reload()` after unlock. A corrupt/unparseable profile is silently skipped — one bad
 * record doesn't break the whole list.
 */
class VaultHostStore(
    private val vault: Vault,
    private val layout: WorkspaceLayoutStore = WorkspaceLayoutStore(vault),
    /**
     * Trash to snapshot deletions into. Opt-in on purpose: the default deletes outright, so a store
     * built over a TEAM vault (which has no trash screen) can't silently keep a decrypted snapshot
     * of an un-shared secret readable by every member holding the teamKey. The platform entry points
     * pass a [TrashStore] for the personal vault.
     */
    trash: TrashStore? = null,
) : HostStore {

    private val codec = VaultRecordCodec(vault, RecordType.HOST, Host.serializer(), trash) { it.label }

    override fun all(): List<Host> {
        if (!vault.isUnlocked) return emptyList()
        // Team peers can encrypt arbitrary payloads: only the authenticated record owns this ID.
        return codec.list { it.id }.sortedByOrder(layout.read().hostOrder) { it.id }
    }

    override fun put(host: Host) = vault.transaction {
        // Profile write and layout read-modify-write under one vault lock (like [reorder]):
        // otherwise a concurrent mergeRemote from background sync landing between read() and write()
        // would be clobbered.
        codec.put(host.id, host)
        // readOrNull, not read: a layout record that exists but cannot be decrypted reads as an
        // empty layout, and writing over it would replace the whole account's host order with this
        // one host. The profile is saved either way; only the order is left as it is.
        val current = layout.readOrNull() ?: return@transaction
        if (host.id !in current.hostOrder) {
            layout.write(current.copy(hostOrder = current.hostOrder + host.id))
        }
    }

    override fun putAll(hosts: List<Host>): Unit = vault.transaction {
        if (hosts.isEmpty()) return@transaction
        val current = layout.readOrNull()
        val updated = current?.let {
            val known = it.hostOrder.toHashSet()
            val added = hosts.map { host -> host.id }.filter { id -> known.add(id) }
            it.copy(hostOrder = it.hostOrder + added)
        }
        commitBatch(hosts, current, updated)
    }

    /** Plan against the authoritative labels and commit file references, profiles and order together. */
    fun importSshConfig(
        parsed: List<SshConfigHost>,
        selected: Set<String>,
        defaultUser: String?,
        newId: () -> String,
        beforeCommit: () -> Unit = {},
    ): SshConfigImportPlan = vault.transaction {
        check(vault.isUnlocked)
        val plan = SshConfigImport.plan(
            parsed, selected, defaultUser, newId,
            CredentialStore(vault).all().mapTo(mutableSetOf()) { it.label },
        )
        if (plan.hosts.isEmpty()) return@transaction plan
        val current = checkNotNull(layout.readOrNull()) { "Workspace layout cannot be read" }
        val updated = current.copy(hostOrder = current.hostOrder + plan.hosts.map { it.id })
        commitBatch(plan.hosts, current, updated, beforeCommit, plan.credentials)
        plan
    }

    override fun remove(id: String) = vault.transaction {
        // See [put]: layout update is atomic with the record removal.
        codec.remove(id)
        val current = layout.readOrNull() ?: return@transaction // see [put]
        if (id in current.hostOrder) {
            layout.write(current.copy(hostOrder = current.hostOrder - id))
        }
    }

    override fun reorder(transform: (List<Host>) -> List<Host>) = vault.transaction {
        val existing = layout.readOrNull()
        val current = codec.list { it.id }.sortedByOrder(existing?.hostOrder.orEmpty()) { it.id }
        val updated = transform(current)
        requireSameIds(current, updated) { it.id }
        commitBatch(changedHosts(current, updated), existing, existing?.copy(
            hostOrder = reorderedIds(existing.hostOrder, current, updated),
        ))
    }

    override fun editGroup(
        oldName: String,
        newName: String?,
        beforeCommit: () -> Unit,
        transform: (List<Host>) -> List<Host>,
    ) = vault.transaction {
        // Unlike a plain reorder, this operation cannot succeed with only half the group renamed.
        val existing = checkNotNull(layout.readOrNull()) { "Workspace layout cannot be read" }
        val current = codec.list { it.id }.sortedByOrder(existing.hostOrder) { it.id }
        val updated = transform(current)
        requireSameIds(current, updated) { it.id }
        val updatedLayout = existing.copy(
            hostOrder = reorderedIds(existing.hostOrder, current, updated),
            groups = editedGroups(existing.groups, oldName, newName),
            remoteDesktopGroups = editedGroups(existing.remoteDesktopGroups, oldName, newName),
        )
        commitBatch(changedHosts(current, updated), existing, updatedLayout, beforeCommit)
    }

    private fun changedHosts(current: List<Host>, updated: List<Host>): List<Host> {
        val byId = current.associateBy { it.id }
        return updated.filter { byId[it.id] != it }
    }

    private fun editedGroups(groups: List<String>, oldName: String, newName: String?): List<String> {
        if (oldName !in groups || oldName == newName) return groups
        val merged = mutableSetOf<String>()
        return groups.mapNotNull { if (it == oldName) newName else it }
            .filter { it != newName || merged.add(it) }
    }

    private fun reorderedIds(existing: List<String>, current: List<Host>, updated: List<Host>): List<String> {
        if (current.map { it.id } == updated.map { it.id }) return existing
        val readable = current.mapTo(mutableSetOf()) { it.id }
        val replacements = updated.map { it.id }.iterator()
        // An unreadable profile is still live. Keep its slot so it returns to the same position
        // after another key becomes available, rather than silently dropping it from the layout.
        return buildList {
            existing.forEach { id ->
                if (id !in readable) add(id) else if (replacements.hasNext()) add(replacements.next())
            }
            while (replacements.hasNext()) add(replacements.next())
        }
    }

    private fun commitBatch(
        hosts: List<Host>,
        currentLayout: WorkspaceLayout?,
        updatedLayout: WorkspaceLayout?,
        beforeCommit: () -> Unit = {},
        credentials: List<Credential> = emptyList(),
    ) {
        val writes = mutableListOf<VaultWrite>()
        try {
            credentials.forEach {
                val payload = VaultRecordCodec.json.encodeToString(Credential.serializer(), it).encodeToByteArray()
                writes += VaultWrite(it.id, RecordType.CREDENTIAL, payload)
            }
            hosts.forEach { writes += VaultWrite(it.id, RecordType.HOST, codec.encode(it)) }
            if (updatedLayout != null && updatedLayout != currentLayout) {
                val payload = VaultRecordCodec.json.encodeToString(
                    WorkspaceLayout.serializer(), updatedLayout,
                ).encodeToByteArray()
                writes += VaultWrite(WorkspaceLayoutStore.LAYOUT_ID, RecordType.GROUP, payload)
            }
            beforeCommit()
            if (writes.isNotEmpty()) vault.putAll(writes)
        } finally {
            writes.forEach { it.payload.fill(0) }
        }
    }
}
