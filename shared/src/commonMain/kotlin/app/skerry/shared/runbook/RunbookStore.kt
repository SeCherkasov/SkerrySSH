package app.skerry.shared.runbook

/**
 * Persistent store for saved runbooks. Same synchronous contract as
 * [app.skerry.shared.snippet.SnippetStore]: mutations are rare and UI-initiated; implementations
 * must be thread-safe.
 */
interface RunbookStore {
    /** All runbooks in library order: what [reorder] last set, then anything it doesn't cover. */
    fun all(): List<Runbook>

    /** Creates a new record or replaces the existing one with the same [Runbook.id] (upsert). */
    fun put(runbook: Runbook)

    /** Removes the record by id; missing id is a no-op. */
    fun remove(id: String)

    /**
     * Atomic reorder: [transform] receives the library in its current order and returns the new one
     * (with updated [Runbook.group] when moving between folders). Read, compute and write happen
     * under one lock, so an order computed from a stale snapshot can't clobber a concurrent write
     * (a merge from background sync). The id set must not change: implementations reject a result
     * that lost, gained or duplicated an entry, and the error must not carry the [Runbook] values
     * themselves — they hold commands.
     *
     * If the order record cannot be read, a content-only edit remains possible. An operation that
     * would also change the order must leave both untouched so the folder cannot be partially moved.
     */
    fun reorder(transform: (List<Runbook>) -> List<Runbook>)
}
