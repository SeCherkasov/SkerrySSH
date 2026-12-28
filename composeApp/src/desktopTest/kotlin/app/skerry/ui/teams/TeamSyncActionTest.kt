package app.skerry.ui.teams

import app.skerry.shared.sync.InMemorySyncStateStore
import app.skerry.shared.sync.RecordPage
import app.skerry.shared.sync.RemoteRecord
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.sync.SyncStateStore
import app.skerry.shared.team.TeamClient
import app.skerry.shared.team.TeamKeyStore
import app.skerry.shared.team.TeamRole
import app.skerry.shared.team.TeamScopeRef
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.initializeVaultCrypto
import app.skerry.ui.sync.TeamLink
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TeamSyncActionTest : TeamsPeerPinFixture() {
    @Test
    fun `manual team action restores missing records in every space at the same tip`() = runBlocking {
        initializeVaultCrypto()
        val f = newFixture()
        val keys = TeamKeyStore(f.vault)
        keys.put(teamId, "Ops", TeamRole.EDITOR, crypto.newDataKey())
        keys.putScope(teamId, "prod", "Prod", crypto.newDataKey())
        val refs = listOf(TeamScopeRef(teamId), TeamScopeRef(teamId, "prod"))
        val base = FakePeerClient(self, teamId)
        base.teams = listOf(activeTeam(TeamRole.EDITOR))
        base.scopeEnvelopes["prod"] = mutableMapOf()
        val stored = mutableMapOf<TeamScopeRef, List<RemoteRecord>>()
        val fullPulls = mutableListOf<TeamScopeRef>()
        val pushes = mutableListOf<TeamScopeRef>()
        val client = object : TeamClient by base {
            override suspend fun pullTeam(session: SyncSession, ref: TeamScopeRef, since: Long): RecordPage {
                if (since == 0L) fullPulls += ref
                return RecordPage(if (since == 0L) stored[ref].orEmpty() else emptyList(), 7)
            }

            override suspend fun pushTeam(session: SyncSession, ref: TeamScopeRef, records: List<RemoteRecord>): RecordPage {
                pushes += ref
                stored[ref] = records
                return RecordPage(records, 7)
            }
        }
        val coord = coordinator(f, client)
        coord.refresh()
        refs.forEach { ref ->
            val vault = assertNotNull(coord.spaceVault(ref))
            vault.put("item-${ref.scopeId}", RecordType.HOST, byteArrayOf(1))
            vault.put("other-${ref.scopeId}", RecordType.HOST, byteArrayOf(2))
        }
        coord.syncTeam(teamId)
        refs.forEach { ref -> stored[ref] = stored.getValue(ref).filter { it.id.startsWith("other-") } }
        fullPulls.clear()
        coord.syncAll()
        assertEquals(refs, pushes)
        coord.syncTeamNow(teamId)
        assertEquals(refs, fullPulls)
        assertEquals(listOf(2, 2), refs.map { stored.getValue(it).size })
        coord.syncTeam(teamId)
        assertEquals(refs + refs, pushes)
        assertNull(coord.lastError.value)
    }

    @Test
    fun `cancelling the next GET after a merge still refreshes the catalog once after replay`() = runBlocking {
        interruptedPull(cancelOnCursorWrite = false)
    }

    @Test
    fun `cancelling inside setCursor still refreshes the catalog once after an empty retry`() = runBlocking {
        interruptedPull(cancelOnCursorWrite = true)
    }

    private suspend fun interruptedPull(cancelOnCursorWrite: Boolean) = withTimeout(15_000) {
        initializeVaultCrypto()
        val f = newFixture()
        val ref = TeamScopeRef(teamId)
        val key = crypto.newDataKey()
        TeamKeyStore(f.vault).put(teamId, "Ops", TeamRole.VIEWER, key)
        val source = assertNotNull(newFixture().teamVaults.open(ref, key))
        source.put("host", RecordType.HOST, byteArrayOf(7))
        val host = source.records().single().run {
            RemoteRecord(id, type.name, version, updatedAt, deviceId, deleted, blob)
        }
        var interrupt: () -> Unit = {}
        val starts = mutableListOf<Long>()
        val base = FakePeerClient(self, teamId)
        base.teams = listOf(activeTeam(TeamRole.VIEWER))
        val client = object : TeamClient by base {
            override suspend fun pullTeam(session: SyncSession, ref: TeamScopeRef, since: Long): RecordPage {
                starts += since
                if (since == 0L) return RecordPage(listOf(host), 7)
                if (!cancelOnCursorWrite) interrupt()
                return RecordPage(emptyList(), since)
            }
        }
        val link = TeamLink(SyncSession(self, "access", "refresh"), client, "test-link")
        val backing = InMemorySyncStateStore()
        val state = object : SyncStateStore by backing {
            override fun setCursor(key: String, cursor: Long) {
                backing.setCursor(key, cursor)
                if (cancelOnCursorWrite) interrupt()
            }
        }
        val coord = TeamsCoordinator(
            live = { link }, vault = f.vault, crypto = crypto, teamVaults = f.teamVaults,
            teamState = state, newId = { error("unused") },
        )
        coord.refresh()
        val first = launch(start = CoroutineStart.LAZY) { coord.syncSpace(ref) }
        interrupt = { first.cancel() }
        first.join()
        interrupt = {}
        assertTrue(first.isCancelled)
        assertContentEquals(byteArrayOf(7), coord.spaceVault(ref)?.openPayload("host"))
        assertEquals(if (cancelOnCursorWrite) 7L else 0L, state.cursor(teamCursorKey(link.linkKey, ref)))
        assertNull(coord.lastSyncedAt.value[teamId])
        coord.syncSpace(ref)
        assertEquals(if (cancelOnCursorWrite) listOf(0L, 7L, 7L) else listOf(0L, 7L, 0L, 7L), starts)
        assertNotNull(coord.lastSyncedAt.value[teamId])
        assertEquals(1, coord.revision.value)
        coord.syncSpace(ref)
        assertEquals(1, coord.revision.value)
        assertNull(coord.lastError.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `cancelling the dispatcher return publishes a committed change once and only for its owner`() = runBlocking {
        initializeVaultCrypto()
        val f = newFixture()
        val ref = TeamScopeRef(teamId)
        val key = crypto.newDataKey()
        TeamKeyStore(f.vault).put(teamId, "Ops", TeamRole.VIEWER, key)
        val source = assertNotNull(newFixture().teamVaults.open(ref, key))
        val base = FakePeerClient(self, teamId)
        base.teams = listOf(activeTeam(TeamRole.VIEWER))
        var tip = 7L
        val client = object : TeamClient by base {
            override suspend fun pullTeam(session: SyncSession, ref: TeamScopeRef, since: Long): RecordPage {
                if (since >= tip) return RecordPage(emptyList(), since)
                val remote = source.records().single().run {
                    RemoteRecord(id, type.name, version, updatedAt, deviceId, deleted, blob)
                }
                return RecordPage(listOf(remote), tip)
            }
        }
        var link = TeamLink(SyncSession(self, "access", "refresh"), client, "test-link")
        val state = InMemorySyncStateStore()
        val worker = TestCoroutineScheduler()
        val ui = TestCoroutineScheduler()
        val coord = TeamsCoordinator(
            live = { link }, vault = f.vault, crypto = crypto, teamVaults = f.teamVaults,
            teamState = state, newId = { error("unused") }, syncDispatcher = StandardTestDispatcher(worker),
        )
        coord.refresh()
        val scope = CoroutineScope(StandardTestDispatcher(ui))
        try {
            fun commitBeforeReturn() = scope.launch { coord.syncSpace(ref) }.also {
                ui.runCurrent()
                worker.runCurrent()
                assertEquals(tip, state.cursor(teamCursorKey(link.linkKey, ref)))
            }
            source.put("host", RecordType.HOST, byteArrayOf(7))
            val first = commitBeforeReturn()
            assertEquals(0, coord.revision.value)
            first.cancel()
            ui.runCurrent()
            assertTrue(first.isCancelled)
            val empty = commitBeforeReturn()
            ui.runCurrent()
            assertTrue(empty.isCompleted && !empty.isCancelled)
            assertEquals(1, coord.revision.value)

            tip++
            source.put("host", RecordType.HOST, byteArrayOf(8))
            val stale = commitBeforeReturn()
            link = link.copy(linkKey = "other-link")
            stale.cancel()
            ui.runCurrent()
            assertEquals(1, coord.revision.value)
            assertNull(coord.lastError.value)
        } finally {
            scope.cancel()
            worker.runCurrent()
            ui.runCurrent()
        }
    }

    @Test
    fun `team cycles use the injected worker and publish back on the caller`() = runBlocking {
        initializeVaultCrypto()
        val caller = Thread.currentThread()
        val f = newFixture()
        val ref = TeamScopeRef(teamId)
        TeamKeyStore(f.vault).put(teamId, "Ops", TeamRole.EDITOR, crypto.newDataKey())
        val base = FakePeerClient(self, teamId)
        base.teams = listOf(activeTeam(TeamRole.EDITOR))
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            val workerThread = withContext(worker) { Thread.currentThread() }
            val writes = mutableListOf<Thread>()
            val published = mutableListOf<Thread>()
            val state = object : SyncStateStore by InMemorySyncStateStore() {
                override fun cursor(key: String): Long {
                    assertSame(workerThread, Thread.currentThread())
                    return 7L
                }
                override fun setCursor(key: String, cursor: Long) {
                    writes += Thread.currentThread()
                }
            }
            val client = object : TeamClient by base {
                override suspend fun pullTeam(session: SyncSession, ref: TeamScopeRef, since: Long): RecordPage {
                    assertSame(workerThread, Thread.currentThread())
                    return RecordPage(emptyList(), since)
                }
                override suspend fun pushTeam(session: SyncSession, ref: TeamScopeRef, records: List<RemoteRecord>): RecordPage {
                    assertSame(workerThread, Thread.currentThread())
                    return RecordPage(records, 7)
                }
            }
            val coord = TeamsCoordinator(
                live = { TeamLink(SyncSession(self, "access", "refresh"), client, "test-link") },
                vault = f.vault, crypto = crypto, teamVaults = f.teamVaults, teamState = state,
                newId = { error("unused") }, syncDispatcher = worker, onTeamsChanged = { published += Thread.currentThread() },
            )
            coord.refresh()
            published.clear()
            assertNotNull(coord.spaceVault(ref)).put("item", RecordType.HOST, byteArrayOf(1))
            coord.syncSpace(ref)
            coord.syncAll()
            assertEquals(listOf(workerThread, workerThread), writes)
            assertEquals(listOf(caller, caller), published)
            assertNull(coord.lastError.value)
        }
    }
}
