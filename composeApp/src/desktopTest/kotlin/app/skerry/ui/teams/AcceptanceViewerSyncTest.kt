package app.skerry.ui.teams

import app.skerry.shared.sync.RecordPage
import app.skerry.shared.sync.RemoteRecord
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.team.TeamClient
import app.skerry.shared.team.TeamKeyStore
import app.skerry.shared.team.TeamRole
import app.skerry.shared.team.TeamScopeRef
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.initializeVaultCrypto
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AcceptanceViewerSyncTest : TeamsPeerPinFixture() {
    @Test
    fun `viewer keeps pulling populated team and scope without uploading the received snapshot`() = runBlocking {
        initializeVaultCrypto()
        val f = newFixture()
        val remote = newFixture()
        val base = FakePeerClient(self, teamId)
        val keys = TeamKeyStore(f.vault)
        val team = TeamScopeRef(teamId)
        val scope = TeamScopeRef(teamId, "ops")
        val key = crypto.newDataKey()
        val scopeKey = crypto.newDataKey()
        // The stored role may predate the latest membership change.
        keys.put(teamId, "Ops", TeamRole.EDITOR, key)
        keys.putScope(teamId, "ops", "Ops", scopeKey)
        base.scopeEnvelopes["ops"] = mutableMapOf()
        val sources = mapOf(
            team to assertNotNull(remote.teamVaults.open(team, key)),
            scope to assertNotNull(remote.teamVaults.open(scope, scopeKey)),
        )
        val pushed = mutableListOf<TeamScopeRef>()
        val client = object : TeamClient by base {
            override suspend fun pullTeam(session: SyncSession, ref: TeamScopeRef, since: Long): RecordPage {
                val records = sources.getValue(ref).records()
                val delta = records.drop(since.toInt()).map {
                    with(it) { RemoteRecord(id, type.name, version, updatedAt, deviceId, deleted, blob) }
                }
                return RecordPage(delta, records.size.toLong())
            }

            override suspend fun pushTeam(session: SyncSession, ref: TeamScopeRef, records: List<RemoteRecord>): RecordPage {
                pushed += ref
                return RecordPage(records, records.size.toLong())
            }
        }
        val coord = coordinator(f, client)
        base.teams = listOf(activeTeam(TeamRole.VIEWER))
        coord.refresh()
        for (index in 1..2) {
            val payload = "host-$index".encodeToByteArray()
            sources.values.forEach { it.put("item-$index", RecordType.HOST, payload) }
            coord.syncAll()
            assertNull(coord.lastError.value)
            for (ref in sources.keys) {
                assertContentEquals(payload, coord.spaceVault(ref)?.openPayload("item-$index"))
            }
            assertEquals(emptyList(), pushed)
        }
        assertNotNull(coord.lastSyncedAt.value[teamId])
        base.teams = listOf(activeTeam(TeamRole.EDITOR))
        coord.refresh()
        coord.syncAll()
        assertEquals(listOf(team, scope), pushed)
        base.teams = listOf(activeTeam(TeamRole.VIEWER))
        coord.refresh()
        coord.syncAll()
        assertEquals(listOf(team, scope), pushed)
    }
}
