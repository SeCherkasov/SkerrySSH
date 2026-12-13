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
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TeamReadOnlySyncTest : TeamsPeerPinFixture() {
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
