package app.skerry.ui.teams

import app.skerry.shared.sync.KeyedStateStore
import app.skerry.shared.sync.RecordPage
import app.skerry.shared.sync.RemoteRecord
import app.skerry.shared.sync.SyncClient
import app.skerry.shared.sync.SyncEngine
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.sync.SyncStateStore
import app.skerry.shared.team.TeamClient
import app.skerry.shared.team.TeamScopeRef
import app.skerry.shared.team.TeamMemberStatus
import app.skerry.shared.team.TeamSummary
import app.skerry.shared.team.TeamScopedSyncClient
import app.skerry.shared.vault.Vault
import app.skerry.ui.sync.TeamLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Owns a space cycle's account/link/epoch boundary, including the engine's cursor write. */
internal class TeamSpaceSync(
    private val live: () -> TeamLink?,
    private val spaces: TeamSpaces,
    private val mutex: Mutex,
    private val state: SyncStateStore,
    private val dispatcher: CoroutineDispatcher,
    private val published: (ref: TeamScopeRef, changed: Boolean, completed: Boolean) -> Unit,
) {
    private val generation = MutableStateFlow(0L)

    private val membership = MutableStateFlow<Membership?>(null)

    fun invalidate() {
        generation.update { it + 1 }
        membership.value = null
    }

    /** Publish permissions before key adoption can trigger a team or scope sync. */
    fun updateMembership(session: SyncSession, client: TeamClient, teams: List<TeamSummary>) {
        val current = guard(session, client)
        val link = live() ?: throw CancellationException("Team link ended")
        val captured = generation.value
        current()
        val active = teams.filter { it.status == TeamMemberStatus.ACTIVE }
        membership.update { previous ->
            val sameLink = previous?.takeIf { it.matches(captured, link) }
            Membership(
                captured, link.linkKey, session.accountId, client,
                active.associate { team ->
                    val writable = team.role.canWrite
                    val retained = sameLink?.teams?.get(team.id)?.takeIf { it.writable == writable }
                    team.id to (retained ?: TeamSession(writable))
                },
            )
        }
    }

    fun canWrite(teamId: String): Boolean = teamSession(teamId)?.writable == true

    private fun teamSession(teamId: String): TeamSession? {
        val link = live() ?: return null
        return membership.value?.takeIf { it.matches(generation.value, link) }?.teams?.get(teamId)
    }

    private class Membership(
        val generation: Long,
        val linkKey: String,
        val accountId: String,
        val client: TeamClient,
        val teams: Map<String, TeamSession>,
    ) {
        fun matches(current: Long, link: TeamLink) = generation == current && linkKey == link.linkKey &&
            accountId == link.session.accountId && client === link.client
    }

    // Only sync touches the engines, under mutex. Viewers retain their recovery generation.
    // A write permission change discards even confirmations from a request still in flight.
    private class TeamSession(val writable: Boolean) {
        val spaces = mutableMapOf<TeamScopeRef, SpaceEngine>()
    }

    private class SpaceEngine(val vault: Vault, val epoch: Int, val engine: SyncEngine) {
        // Both account-wide and team-only requests advance the same per-space recovery counter.
        var teamRecoveries = 0L
    }

    fun guard(session: SyncSession, client: TeamClient): () -> Unit {
        val linkKey = live()?.linkKey ?: throw CancellationException("Team link ended")
        val accountId = session.accountId
        val captured = generation.value
        return {
            val current = live() ?: throw CancellationException("Team link ended")
            if (captured != generation.value) throw CancellationException("Team account locked")
            if (current.linkKey != linkKey || current.session.accountId != accountId || current.client !== client) {
                throw CancellationException("Team link changed")
            }
        }.also { it() }
    }

    suspend fun sync(ref: TeamScopeRef, manual: Boolean) {
        val link = live() ?: return
        val current = guard(link.session, link.client)
        mutex.withLock {
            // Keep both signals across prompt cancellation on the dispatcher hop. A committed
            // page refreshes the catalog even if the rest of the cycle never completes.
            var changed = false
            var completed = false
            try {
                withContext(dispatcher) {
                    current()
                    completed = syncLocked(ref, link, current, manual) { changed = true }
                }
            } finally {
                if (completed || changed) {
                    current()
                    published(ref, changed, completed)
                }
            }
        }
    }

    private suspend fun syncLocked(
        ref: TeamScopeRef,
        link: TeamLink,
        current: () -> Unit,
        manual: Boolean,
        onChanged: () -> Unit,
    ): Boolean {
        val vault = spaces.vaultResettingStale(ref) ?: return false
        val epoch = spaces.epoch(ref)
        val valid = {
            current()
            if (!vault.isUnlocked || spaces.key(ref) == null || spaces.epoch(ref) != epoch) {
                throw CancellationException("Team space changed")
            }
        }
        val team = teamSession(ref.teamId)
        val cached = team?.spaces?.get(ref)?.takeIf { it.vault === vault && it.epoch == epoch }
        val space = cached ?: run {
            val client = GuardedSpaceClient(TeamScopedSyncClient(link.client, ref), valid)
            val cursor = GuardedSpaceState(KeyedStateStore(state, teamCursorKey(link.linkKey, ref)), valid)
            val engine = SyncEngine(client, vault, cursor, canPush = { team?.writable == true && teamSession(ref.teamId) === team })
            SpaceEngine(vault, epoch, engine).also { team?.spaces?.put(ref, it) }
        }
        if (manual) space.teamRecoveries++
        val revision = vault.revision
        try {
            space.engine.sync(link.session, link.recoveryGeneration + space.teamRecoveries)
        } finally {
            valid()
            if (vault.revision != revision) onChanged()
        }
        return true
    }
}

/** Validate immediately after network suspension, before the engine can merge or compact a page. */
private class GuardedSpaceClient(private val delegate: SyncClient, private val valid: () -> Unit) : SyncClient by delegate {
    override suspend fun pull(session: SyncSession, since: Long): RecordPage {
        currentCoroutineContext().ensureActive()
        valid()
        return delegate.pull(session, since).also {
            currentCoroutineContext().ensureActive()
            valid()
        }
    }

    override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
        currentCoroutineContext().ensureActive()
        valid()
        return delegate.push(session, records).also {
            currentCoroutineContext().ensureActive()
            valid()
        }
    }
}

private class GuardedSpaceState(private val delegate: SyncStateStore, private val valid: () -> Unit) : SyncStateStore by delegate {
    override fun setCursor(key: String, cursor: Long) {
        valid()
        delegate.setCursor(key, cursor)
    }
}

/** The shared serialization boundary for file/key changes and captured-link validation. */
internal class TeamSpaceAccess(
    val mutex: Mutex,
    val sync: suspend (TeamScopeRef) -> Unit,
    val guard: (SyncSession, TeamClient) -> (() -> Unit),
)
