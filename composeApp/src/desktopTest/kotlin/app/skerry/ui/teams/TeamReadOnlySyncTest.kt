package app.skerry.ui.teams

import app.skerry.shared.sync.InMemorySyncStateStore
import app.skerry.shared.sync.RecordPage
import app.skerry.shared.sync.RemoteRecord
import app.skerry.shared.sync.SyncEngine
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.team.TeamClient
import app.skerry.shared.team.TeamScopedSyncClient
import app.skerry.shared.team.TeamKeyStore
import app.skerry.shared.team.TeamRole
import app.skerry.shared.team.TeamScopeRef
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.initializeVaultCrypto
import app.skerry.ui.sync.TeamLink
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TeamReadOnlySyncTest : TeamsPeerPinFixture() {
    @Test
    fun `viewer manually reloads restored history at the same tip exactly once`() = runBlocking {
        initializeVaultCrypto()
        val f = newFixture()
        val ref = TeamScopeRef(teamId)
        val key = crypto.newDataKey()
        TeamKeyStore(f.vault).put(teamId, "Ops", TeamRole.VIEWER, key)
        val source = assertNotNull(newFixture().teamVaults.open(ref, key))
        source.put("restored", RecordType.HOST, byteArrayOf(7))
        val restored = source.records().single().run {
            RemoteRecord(id, type.name, version, updatedAt, deviceId, deleted, blob)
        }
        val base = FakePeerClient(self, teamId)
        base.teams = listOf(activeTeam(TeamRole.VIEWER))
        val starts = mutableListOf<Long>()
        val client = object : TeamClient by base {
            override suspend fun pullTeam(session: SyncSession, ref: TeamScopeRef, since: Long): RecordPage {
                starts += since
                return RecordPage(if (since == 0L) listOf(restored) else emptyList(), 7)
            }

            override suspend fun pushTeam(session: SyncSession, ref: TeamScopeRef, records: List<RemoteRecord>): RecordPage =
                error("Viewer must not push")
        }
        var link = TeamLink(SyncSession(self, "access", "refresh"), client, "test-link")
        val state = InMemorySyncStateStore().apply { setCursor(teamCursorKey(link.linkKey, ref), 7) }
        val coord = TeamsCoordinator(
            live = { link }, vault = f.vault, crypto = crypto, teamVaults = f.teamVaults,
            teamState = state, newId = { error("unused") },
        )
        coord.refresh()
        coord.syncSpace(ref)
        link = link.copy(recoveryGeneration = 1)
        coord.syncSpace(ref)
        coord.refresh()
        coord.syncSpace(ref)
        assertEquals(listOf(7L, 0L, 7L, 7L), starts)
        assertContentEquals(byteArrayOf(7), coord.spaceVault(ref)?.openPayload("restored"))
        assertNull(coord.lastError.value)
    }

    @Test
    fun `confirmations belong to one writable space and do not survive a demotion`() = runBlocking {
        initializeVaultCrypto()
        val f = newFixture()
        val base = FakePeerClient(self, teamId)
        val keys = TeamKeyStore(f.vault)
        keys.put(teamId, "Ops", TeamRole.EDITOR, crypto.newDataKey())
        base.teams = listOf(activeTeam(TeamRole.EDITOR))
        lateinit var coord: TeamsCoordinator
        val pushes = mutableListOf<Pair<TeamScopeRef, List<String>>>()
        val client = object : TeamClient by base {
            override suspend fun pullTeam(session: SyncSession, ref: TeamScopeRef, since: Long): RecordPage {
                val record = assertNotNull(coord.spaceVault(ref))
                    .records().first().run { RemoteRecord(id, type.name, version, updatedAt, deviceId, deleted, blob) }
                return RecordPage(if (since == 0L) listOf(record) else emptyList(), 1)
            }

            override suspend fun pushTeam(session: SyncSession, ref: TeamScopeRef, records: List<RemoteRecord>): RecordPage {
                pushes += ref to records.map { it.id }
                return RecordPage(records, 1)
            }
        }
        var link = TeamLink(SyncSession(self, "access", "refresh"), client, "test-link")
        coord = TeamsCoordinator(
            live = { link }, vault = f.vault, crypto = crypto, teamVaults = f.teamVaults,
            teamState = InMemorySyncStateStore(), newId = { error("unused") },
        )
        coord.refresh()
        keys.putScope(teamId, "prod", "Prod", crypto.newDataKey())
        val team = TeamScopeRef(teamId)
        val scope = TeamScopeRef(teamId, "prod")
        for (ref in listOf(team, scope)) {
            val vault = assertNotNull(coord.spaceVault(ref))
            vault.put("a", RecordType.HOST, byteArrayOf(1))
            vault.put("b", RecordType.HOST, byteArrayOf(2))
            coord.syncSpace(ref)
        }
        coord.syncTeam(teamId)
        assertEquals(listOf(team, scope), pushes.map { it.first })
        assertNotNull(coord.spaceVault(scope)).put("b", RecordType.HOST, byteArrayOf(3))
        coord.syncTeam(teamId)
        assertEquals(scope to listOf("b"), pushes.last())
        assertEquals(3, pushes.size)
        link = link.copy(recoveryGeneration = 1)
        coord.syncTeam(teamId)
        coord.syncTeam(teamId)
        assertEquals(listOf(team, scope), pushes.drop(3).map { it.first })
        base.teams = listOf(activeTeam(TeamRole.VIEWER))
        coord.refresh()
        coord.syncSpace(team)
        assertEquals(5, pushes.size)
        base.teams = listOf(activeTeam(TeamRole.EDITOR))
        coord.refresh()
        coord.syncSpace(team)
        assertEquals(team to listOf("a", "b"), pushes.last())
        assertNull(coord.lastError.value)
    }

    @Test
    fun `read-only cycles never snapshot and still merge compact and save the cursor`() = runBlocking {
        initializeVaultCrypto()
        for (initiallyWritable in listOf(false, true)) {
            val sourceFixture = newFixture()
            val receiverFixture = newFixture()
            val ref = TeamScopeRef(teamId)
            val key = crypto.newDataKey()
            val source = assertNotNull(sourceFixture.teamVaults.open(ref, key))
            val receiver = assertNotNull(receiverFixture.teamVaults.open(ref, key))
            source.put("incoming", RecordType.HOST, "remote".encodeToByteArray())
            receiver.put("gone", RecordType.HOST, "old".encodeToByteArray())
            receiver.remove("gone")
            val incoming = source.records().map {
                with(it) { RemoteRecord(id, type.name, version, updatedAt, deviceId, deleted, blob) }
            }
            var writable = initiallyWritable
            val client = object : TeamClient by FakePeerClient(self, teamId) {
                override suspend fun pullTeam(session: SyncSession, ref: TeamScopeRef, since: Long): RecordPage {
                    writable = false // a membership refresh can demote us while pull is suspended
                    return RecordPage(if (since == 0L) incoming else emptyList(), 7, listOf("gone"))
                }

                override suspend fun pushTeam(session: SyncSession, ref: TeamScopeRef, records: List<RemoteRecord>): RecordPage =
                    error("Read-only sync must not push")
            }
            val withoutSnapshot = object : Vault by receiver {
                override fun records() = error("Read-only sync must not snapshot outgoing records")
            }
            val state = InMemorySyncStateStore()
            val result = SyncEngine(TeamScopedSyncClient(client, ref), withoutSnapshot, state, canPush = { writable })
                .sync(SyncSession(self, "access", "refresh"))
            assertEquals(1, result.pulled)
            assertEquals(0, result.pushed)
            assertEquals(7L, state.cursor(self))
            assertContentEquals("remote".encodeToByteArray(), receiver.openPayload("incoming"))
            assertFalse(receiver.records().any { it.id == "gone" })
        }
    }

    @Test
    fun `membership demotion during a team pull suppresses that cycles push`() = runBlocking {
        initializeVaultCrypto()
        val f = newFixture()
        val base = FakePeerClient(self, teamId)
        TeamKeyStore(f.vault).put(teamId, "Ops", TeamRole.EDITOR, crypto.newDataKey())
        base.teams = listOf(activeTeam(TeamRole.EDITOR))
        lateinit var coord: TeamsCoordinator
        var demote = false
        var pushes = 0
        val client = object : TeamClient by base {
            override suspend fun pullTeam(session: SyncSession, ref: TeamScopeRef, since: Long): RecordPage {
                if (demote) {
                    demote = false
                    base.teams = listOf(activeTeam(TeamRole.VIEWER))
                    coord.refresh()
                }
                return RecordPage(emptyList(), since)
            }

            override suspend fun pushTeam(session: SyncSession, ref: TeamScopeRef, records: List<RemoteRecord>): RecordPage {
                pushes++
                return RecordPage(records, 1)
            }
        }
        coord = coordinator(f, client)
        coord.refresh()
        assertNotNull(coord.spaceVault(TeamScopeRef(teamId))).put("local", RecordType.HOST, "local".encodeToByteArray())
        demote = true
        coord.syncTeam(teamId)
        assertEquals(0, pushes)
        assertNotNull(coord.lastSyncedAt.value[teamId])
        assertNull(coord.lastError.value)
    }

    @Test
    fun `viewer share and unshare leave no local changes to publish after promotion`() = runBlocking {
        initializeVaultCrypto()
        val f = newFixture()
        val base = FakePeerClient(self, teamId)
        TeamKeyStore(f.vault).put(teamId, "Ops", TeamRole.OWNER, crypto.newDataKey())
        base.teams = listOf(activeTeam(TeamRole.VIEWER))
        val coord = coordinator(f, base)
        f.vault.put("private", RecordType.HOST, "private".encodeToByteArray())
        assertFalse(coord.shareRecord(TeamScopeRef(teamId), "private", RecordType.HOST))
        coord.refresh()
        val ref = TeamScopeRef(teamId)
        val target = assertNotNull(coord.spaceVault(ref))
        target.put("shared", RecordType.HOST, "shared".encodeToByteArray())
        val before = target.records()
        assertFalse(coord.shareRecord(ref, "private", RecordType.HOST))
        assertEquals(TeamsFailure.Forbidden, coord.lastError.value)
        coord.unshareRecord(ref, "shared")
        assertEquals(before, target.records())
        assertNull(target.openPayload("private"))
        base.teams = listOf(activeTeam(TeamRole.EDITOR))
        coord.refresh()
        assertEquals(before, target.records())
    }
}
