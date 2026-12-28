package app.skerry.ui.host

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.skerry.shared.ai.AiPolicy
import app.skerry.shared.container.ContainerSpec
import app.skerry.shared.host.Host
import app.skerry.shared.host.HostStore
import app.skerry.shared.rdp.RdpFileHost
import app.skerry.shared.rdp.RdpFileImport
import app.skerry.shared.ssh.ConnectionType
import app.skerry.shared.ssh.isRdp
import app.skerry.shared.ssh.isRemoteDesktop
import app.skerry.shared.ssh.SshConfigHost
import app.skerry.shared.ssh.SshConfigImport
import app.skerry.shared.host.VaultHostStore
import app.skerry.shared.ssh.SshConfigImportPlan
import app.skerry.shared.vault.Credential
import app.skerry.shared.tag.normalizeTags
import app.skerry.ui.design.filteredIndexToFull

/**
 * Editable profile fields without [Host.id]: the create/edit form operates on a draft, and
 * [HostManagerController] assigns identity. [id] == null creates a new host, otherwise updates
 * the existing one.
 */
data class HostDraft(
    val id: String? = null,
    val label: String,
    val address: String,
    val port: Int = 22,
    val username: String,
    val group: String? = null,
    val credentialId: String? = null,
    /** Answer the server's questions instead of using a stored secret (see [Host.interactiveAuth]). */
    val interactiveAuth: Boolean = false,
    val tags: List<String> = emptyList(),
    val aiPolicy: AiPolicy = AiPolicy.Strict,
    val connectionType: ConnectionType = ConnectionType.SSH,
    val jumpHostId: String? = null,
    /** Reach the host by typing `ssh` on the jump host (see [Host.jumpViaShell]). */
    val jumpViaShell: Boolean = false,
    val agentForwarding: Boolean = false,
    val agentKeyIds: List<String> = emptyList(),
    val confirmAgentSignatures: Boolean = true,
    val keepAliveSeconds: Int = 30,
    val notes: String? = null,
    /** Container/pod to exec into; only set for [ConnectionType.CONTAINER] profiles. */
    val container: ContainerSpec? = null,
    /**
     * RDP-only settings (audio redirection, a farm's routing token); only meaningful on an
     * [ConnectionType.RDP] profile, where the form is what owns them — see [HostManagerController.save].
     */
    val rdp: app.skerry.shared.rdp.RdpSpec? = null,
)

/**
 * Host manager state over [HostStore]: keeps the profile list as Compose state and routes
 * mutations to the store, rereading [hosts] after each one. Id generation is injected ([newId]) —
 * deterministic in tests, a UUID generator on the platform.
 *
 * The store is synchronous. [HostGroupEdit] runs group writes on a worker. The controller holds no
 * coroutine scope of its own, unlike [app.skerry.ui.connection.ConnectionController], which hosts
 * the terminal output stream.
 */
@Stable
class HostManagerController(
    private val store: HostStore,
    private val newId: () -> String,
) {
    var hosts by mutableStateOf(canonicalHosts())
        private set

    /**
     * The list as every comparison reads it, the way a snippet's is: a record written by an older
     * client or synced from a peer keeps the tag it was given, and a tag carrying a character that
     * draws as nothing would file the host under a chip that reads like another one's.
     *
     * Every read goes through here, not only the first: the vault starts locked, so the list this
     * controller is built with is empty and the real one arrives through [reload] after unlock —
     * and again after every sync merge.
     */
    private fun canonicalHosts(): List<Host> = store.all().map { it.withCanonicalTags() }

    fun find(id: String): Host? = hosts.firstOrNull { it.id == id }

    /**
     * Reread the list from the store. Needed after writes bypassing the controller (e.g. vault
     * migration writes remapped [Host.credentialId] straight into [HostStore] on unlock).
     */
    fun reload() { prepareReload().invoke() }

    fun prepareReload(): () -> Unit {
        val incoming = canonicalHosts()
        return { hosts = incoming }
    }

    /**
     * Create (if [HostDraft.id] == null) or update a profile and reread the list. Returns the
     * assigned id — for a new host this is the generated [newId], so callers can highlight the
     * newly created record.
     */
    fun save(draft: HostDraft): String {
        val host = prepareHost(draft)
        store.put(host)
        reload()
        return host.id
    }

    /** Capture the form and session-owned preferences before dispatching any storage work. */
    internal fun prepareHost(draft: HostDraft): Host {
        val id = draft.id ?: newId()
        val previous = draft.id?.let(::find)
        return Host(
            id = id,
            label = draft.label,
            address = draft.address,
            port = draft.port,
            username = draft.username,
            group = draft.group,
            credentialId = draft.credentialId,
            interactiveAuth = draft.interactiveAuth,
            tags = normalizeTags(draft.tags),
            aiPolicy = draft.aiPolicy,
            connectionType = draft.connectionType,
            jumpHostId = draft.jumpHostId,
            jumpViaShell = draft.jumpViaShell,
            agentForwarding = draft.agentForwarding,
            agentKeyIds = draft.agentKeyIds.toList(),
            confirmAgentSignatures = draft.confirmAgentSignatures,
            keepAliveSeconds = draft.keepAliveSeconds,
            notes = draft.notes,
            container = draft.container,
            // Not a form field — toggled from the live session; a form save must not reset it.
            // A NEW remote-desktop profile starts following the window (F-06): that is what
            // every mature client defaults to, and a fixed-size desktop in a differently sized
            // viewport is a scaled, soft picture.
            vncResizeToWindow = previous?.vncResizeToWindow ?: draft.connectionType.isRemoteDesktop,
            vncQuality = previous?.vncQuality ?: app.skerry.shared.graphics.RemoteDesktopQuality.Auto,
            // On an RDP profile the draft owns these: the form was prefilled from the stored
            // spec, so it carries the farm routing token back even though nobody edits it.
            // Any other profile type keeps what is stored — it has no RDP fields to speak with.
            rdp = if (draft.connectionType.isRdp) draft.rdp else previous?.rdp,
        )
    }

    internal fun persistConnection(
        host: Host,
        credential: Credential?,
        putPreview: (Credential) -> Unit,
        beforeCommit: () -> Unit,
    ) {
        if (store is VaultHostStore) return store.putConnection(host, credential, beforeCommit)
        // Manual stores have no batch API. Write the host first so a rejected host leaves no secret.
        val previous = if (credential != null) store.all().find { it.id == host.id } else null
        beforeCommit()
        store.put(host)
        if (credential != null) {
            try {
                putPreview(credential)
            } catch (e: Exception) {
                if (previous == null) store.remove(host.id) else store.put(previous)
                throw e
            }
        }
    }

    /**
     * Persist a batch of already-built profiles (e.g. from an `ssh_config` import) and reread once.
     * Ids are pre-assigned by the caller so intra-batch references (ProxyJump → [Host.jumpHostId])
     * are already resolved; existing hosts are left untouched.
     */
    fun importHosts(imported: List<Host>) {
        // Canonical on write like [save]: an `ssh_config` tag is whatever the file said.
        store.putAll(imported.map { it.copy(tags = normalizeTags(it.tags)) })
        hosts = canonicalHosts()
    }

    /**
     * Create a profile from a parsed `.rdp` file and return its id. Unlike an `ssh_config` import
     * this is always a single profile — one file describes one connection.
     */
    fun importRdpFile(entry: RdpFileHost): String {
        val id = newId()
        val imported = RdpFileImport.toHost(entry, id)
        store.put(imported.copy(tags = normalizeTags(imported.tags)))
        hosts = canonicalHosts()
        return id
    }

    /** Storage phase of [SshConfigImportEdit]; publishing is a separate, revision-guarded reload. */
    internal fun persistSshConfig(
        parsed: List<SshConfigHost>,
        selected: Set<String>,
        defaultUser: String?,
        beforeCommit: () -> Unit = {},
    ): SshConfigImportPlan {
        val persistent = store as? VaultHostStore
        if (persistent != null) return persistent.importSshConfig(parsed, selected, defaultUser, newId, beforeCommit)
        // In-memory design previews have no persistent vault.
        val plan = SshConfigImport.plan(parsed, selected, defaultUser, newId)
        beforeCommit()
        store.putAll(plan.hosts)
        return plan
    }

    /** Persist the VNC "Resize to window" toggle changed from a live session (unknown id: no-op). */
    fun setVncResizeToWindow(id: String, enabled: Boolean) {
        val host = find(id) ?: return
        store.put(host.copy(vncResizeToWindow = enabled))
        hosts = canonicalHosts()
    }

    /** Remember the live session's quality choice on the profile (V-03). */
    fun setVncQuality(id: String, quality: app.skerry.shared.graphics.RemoteDesktopQuality) {
        val host = find(id) ?: return
        store.put(host.copy(vncQuality = quality))
        hosts = canonicalHosts()
    }

    /**
     * Drop every profile's reference to the vault secret [credentialId], which is about to be
     * deleted. Written straight onto the stored hosts, not through a [HostDraft]: a draft carries
     * the form's fields, so rebuilding one here would rewrite everything it does not name — the
     * profile's type first of all — back to its default.
     *
     * One [HostStore.reorder] pass rather than a write per host: read-compute-write happens under
     * the store's lock over the store's own snapshot, so a sync merge landing between the dialog's
     * last recomposition and this call is not clobbered by a stale record, and a host the merge
     * rebound to another secret keeps it — only the id being deleted is cleared.
     */
    fun unbindCredential(credentialId: String) {
        store.reorder { all ->
            all.map { if (it.credentialId == credentialId) it.copy(credentialId = null) else it }
        }
        hosts = canonicalHosts()
    }

    fun delete(id: String) {
        store.remove(id)
        hosts = canonicalHosts()
    }

    /**
     * Manual reorder (drag-and-drop): move host [hostId] into folder [targetGroup] at
     * [targetIndexInGroup] among its hosts. Covers both reordering within a folder and moving to
     * another (rewriting [Host.group]). Computed by pure [moveHostToGroup], committed atomically
     * via [HostStore.replaceAll].
     */
    fun moveHost(hostId: String, targetGroup: String?, targetIndexInGroup: Int) {
        // Computed inside store.reorder, over the store's current snapshot under its lock, not
        // over the (possibly stale) Compose-state hosts; otherwise races a concurrent write (migration).
        store.reorder { moveHostToGroup(it, hostId, targetGroup, targetIndexInGroup) }
        hosts = canonicalHosts()
    }

    /**
     * Manual reorder from a sidebar: [targetIndexInGroup] counts only the rows the list had on
     * screen ([visibleIds] — its section, its search box and its tag chip all narrow it), so it is
     * translated into the catalog's own index first. Dropping a shell host below the last visible
     * one must not push it past a remote desktop filed in the same folder, or past a host the
     * search hid — neither is on screen and neither one's place is the user's to change here.
     */
    fun moveHostInSection(hostId: String, targetGroup: String?, targetIndexInGroup: Int, visibleIds: Set<String>) {
        store.reorder { all ->
            val group = targetGroup?.takeIf { it.isNotBlank() }
            // Same basis as moveHostToGroup's insertion: the target group without the dragged host.
            val siblings = all.filter { it.id != hostId && it.group?.takeIf(String::isNotBlank) == group }
            val visible = siblings.withIndex().filter { it.value.id in visibleIds }.map { it.index }
            // Alone on screen in its own folder the drag says nothing about order, so the host keeps
            // the place it has rather than being sent past every row the filter hid.
            val here = all.filter { it.group?.takeIf(String::isNotBlank) == group }.indexOfFirst { it.id == hostId }
            val index = filteredIndexToFull(
                siblings.size, visible, targetIndexInGroup,
                whenNothingVisible = if (here < 0) siblings.size else here,
            )
            moveHostToGroup(all, hostId, targetGroup, index)
        }
        hosts = canonicalHosts()
    }

    /** Manual reorder: move folder [group] as a whole to [targetGroupIndex] among folders. */
    fun moveFolder(group: String?, targetGroupIndex: Int) {
        store.reorder { moveGroup(it, group, targetGroupIndex) }
        hosts = canonicalHosts()
    }

    /**
     * Folder reorder from a sidebar: [targetGroupIndex] counts only the folders that held a row on
     * screen ([visibleIds]), and is translated into the catalog's folder order — a folder the other
     * section, the search or the tag chip left out of this list keeps its place.
     */
    fun moveFolderInSection(group: String?, targetGroupIndex: Int, visibleIds: Set<String>) {
        store.reorder { all ->
            val moving = group?.takeIf { it.isNotBlank() }
            val names = all.map { it.group?.takeIf(String::isNotBlank) }.distinct()
            val folders = names.filterNot { it == moving }
            val visible = folders.withIndex()
                .filter { (_, name) -> all.any { it.group?.takeIf(String::isNotBlank) == name && it.id in visibleIds } }
                .map { it.index }
            // No other folder on screen: the drag conveys no order, so this one stays where it is.
            val here = names.indexOf(moving)
            val index = filteredIndexToFull(
                folders.size, visible, targetGroupIndex,
                whenNothingVisible = if (here < 0) folders.size else here,
            )
            moveGroup(all, group, index)
        }
        hosts = canonicalHosts()
    }

    /** Storage phase of [HostGroupEdit]. A null target ungroups the hosts without deleting them. */
    internal fun renameGroup(oldName: String, newName: String?, beforeCommit: () -> Unit) {
        store.editGroup(oldName, newName, beforeCommit) { renameHostGroup(it, oldName, newName) }
    }
}

/** [Host] with its tags in the form every comparison uses ([normalizeTags]). */
private fun Host.withCanonicalTags(): Host {
    val canonical = normalizeTags(tags)
    return if (canonical == tags) this else copy(tags = canonical)
}
