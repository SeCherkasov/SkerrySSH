package app.skerry.shared.host

import app.skerry.shared.vault.requireSameIds

/** Synchronous, thread-safe profile storage. Vault-backed group edits run on a worker. */
interface HostStore {
    /** All profiles in insertion/update order. */
    fun all(): List<Host>

    /** Create a new record or replace an existing one with the same [Host.id] (upsert). */
    fun put(host: Host)

    /** Upserts a batch in order. Persistent stores may commit the batch in one write. */
    fun putAll(hosts: List<Host>) { hosts.forEach(::put) }

    /** Remove the record by id; missing id is a no-op. */
    fun remove(id: String)

    /**
     * Atomic reorder: [transform] receives the current profile list and returns the new order
     * (with updated [Host.group] when moving between folders). Read, compute, and write happen
     * under one lock — otherwise a reorder computed from a stale snapshot could clobber a concurrent
     * write (e.g. a vault migration redirecting [Host.credentialId]). The id set must not change:
     * implementations must reject a result with a different id set (a lost/duplicated profile means
     * a lost secret reference). The error message must not include the [Host] values themselves.
     */
    fun reorder(transform: (List<Host>) -> List<Host>)

    /**
     * Changes group membership and matching custom folders together. [newName] null deletes the
     * group. Persistent stores commit the transformed profiles and layout in one batch;
     * [beforeCommit] can abort immediately before that batch is submitted.
     */
    fun editGroup(
        oldName: String,
        newName: String?,
        beforeCommit: () -> Unit,
        transform: (List<Host>) -> List<Host>,
    ) = reorder { current ->
        val updated = transform(current)
        requireSameIds(current, updated) { it.id }
        beforeCommit()
        updated
    }
}
