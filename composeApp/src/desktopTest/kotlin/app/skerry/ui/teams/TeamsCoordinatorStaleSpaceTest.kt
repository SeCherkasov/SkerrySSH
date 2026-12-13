package app.skerry.ui.teams

import app.skerry.shared.sync.InMemorySyncStateStore
import app.skerry.shared.sync.RecordPage
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.team.TeamClient
import app.skerry.shared.team.TeamKeyStore
import app.skerry.shared.team.TeamScopeRef
import app.skerry.shared.team.TeamVaults
import app.skerry.shared.vault.FileVault
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.initializeVaultCrypto
import app.skerry.ui.sync.TeamLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TeamsCoordinatorStaleSpaceTest {
    @Test
    fun `account switch discards a late space pull`() = runBlocking {
        stalePull { current = current!!.copy(session = SyncSession("other", "a", "r"), linkKey = "other") }
    }

    @Test
    fun `locking discards a late space pull even after reopening`() = runBlocking {
        stalePull { coordinator.lock() }
    }

    @Test
    fun `key rotation discards a late pull under the old epoch`() = runBlocking {
        stalePull { keys.rekey("team", crypto.newDataKey(), 1) }
    }

    @Test
    fun `revocation discards a late space pull`() = runBlocking {
        stalePull { keys.remove("team") }
    }

    private suspend fun stalePull(invalidate: Fixture.() -> Unit) {
        val f = Fixture()
        try {
            f.initialize()
            kotlinx.coroutines.coroutineScope {
                val pending = async { f.coordinator.syncSpace(f.ref) }
                f.entered.await()
                f.invalidate()
                f.release.complete(Unit)
                assertFailsWith<CancellationException> { pending.await() }
            }
            assertEquals(3L, f.state.cursor(teamCursorKey("link", f.ref)))
            assertEquals(0, f.coordinator.revision.value)
            assertEquals(emptyMap(), f.coordinator.lastSyncedAt.value)
            assertEquals(0, f.notifications)
            assertEquals(1, f.pulls)
            if (f.space.isUnlocked) {
                assertEquals(1, f.space.records().size, "a late compacted-id response must not mutate the space")
            }
        } finally {
            f.close()
        }
    }

    private class Fixture {
        val crypto = IonspinVaultCrypto()
        private val root = Files.createTempDirectory("skerry-stale-space").toString().toPath()
        val vault = FileVault(root / "account.json", crypto, "device", FileSystem.SYSTEM, now = { "2026-12-13T00:00:00Z" })
        private val vaults = TeamVaults(root / "spaces", crypto, "device", FileSystem.SYSTEM, now = { "2026-12-13T00:00:00Z" })
        val keys = TeamKeyStore(vault)
        val state = InMemorySyncStateStore()
        val ref = TeamScopeRef("team")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var pulls = 0
        var notifications = 0
        lateinit var space: app.skerry.shared.vault.Vault
        var current: TeamLink? = null
        private val base = TeamsCoordinatorSpaceResetCursorTest.RecordingClient({ emptyList() }, { emptyList() }, null)
        private val client = object : TeamClient by base {
            override suspend fun pullTeam(session: SyncSession, ref: TeamScopeRef, since: Long): RecordPage {
                pulls++
                entered.complete(Unit)
                release.await()
                return RecordPage(emptyList(), 99, compactedIds = listOf("local"))
            }
        }
        val coordinator = TeamsCoordinator(
            live = { current }, vault = vault, crypto = crypto, teamVaults = vaults,
            teamState = state, newId = { error("unused") }, onTeamsChanged = { notifications++ },
        )

        suspend fun initialize() {
            initializeVaultCrypto()
            vault.create("master".toCharArray())
            val key = crypto.newDataKey()
            keys.put("team", "Team", app.skerry.shared.team.TeamRole.OWNER, key)
            space = vaults.open(ref, key)!!
            space.put("local", RecordType.HOST, "{}".encodeToByteArray())
            state.setCursor(teamCursorKey("link", ref), 3)
            current = TeamLink(SyncSession("self", "a", "r"), client, "link")
        }

        fun close() {
            vaults.lockAll()
            vault.lock()
            FileSystem.SYSTEM.deleteRecursively(root)
        }
    }
}
