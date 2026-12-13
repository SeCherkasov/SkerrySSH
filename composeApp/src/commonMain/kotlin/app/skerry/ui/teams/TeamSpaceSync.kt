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
import app.skerry.shared.team.TeamScopedSyncClient
import app.skerry.ui.sync.TeamLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Owns a space cycle's account/link/epoch boundary, including the engine's cursor write. */
internal class TeamSpaceSync(
    private val live: () -> TeamLink?,
    private val spaces: TeamSpaces,
    private val mutex: Mutex,
    private val state: SyncStateStore,
    private val published: (TeamScopeRef, Int) -> Unit,
) {
    private val generation = MutableStateFlow(0L)

    fun invalidate() { generation.update { it + 1 } }

    fun guard(session: SyncSession, client: TeamClient): () -> Unit {
        val link = live() ?: throw CancellationException("Team link ended")
        val captured = generation.value
        return {
            val current = live() ?: throw CancellationException("Team link ended")
            if (captured != generation.value) throw CancellationException("Team account locked")
            if (current.linkKey != link.linkKey || current.session.accountId != session.accountId || current.client !== client) {
                throw CancellationException("Team link changed")
            }
        }.also { it() }
    }

    suspend fun sync(ref: TeamScopeRef) {
        val link = live() ?: return
        val current = guard(link.session, link.client)
        mutex.withLock {
            current()
            val vault = spaces.vaultResettingStale(ref) ?: return
            val epoch = spaces.epoch(ref)
            val valid = {
                current()
                if (!vault.isUnlocked || spaces.key(ref) == null || spaces.epoch(ref) != epoch) {
                    throw CancellationException("Team space changed")
                }
            }
            val scoped = TeamScopedSyncClient(link.client, ref)
            val client = GuardedSpaceClient(scoped, valid)
            val cursor = GuardedSpaceState(KeyedStateStore(state, teamCursorKey(link.linkKey, ref)), valid)
            val outcome = SyncEngine(client, vault, cursor).sync(link.session)
            valid()
            published(ref, outcome.pulled)
        }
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
