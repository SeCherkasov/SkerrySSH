package app.skerry.ui.sync

import app.skerry.shared.sync.SyncClient
import app.skerry.shared.sync.SyncException
import app.skerry.shared.sync.SyncOutcome
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.sync.SyncSignal
import app.skerry.shared.team.AccountKeys
import app.skerry.shared.team.TeamClient
import app.skerry.shared.team.TeamMember
import app.skerry.shared.team.TeamMemberStatus
import app.skerry.shared.team.TeamRole
import app.skerry.shared.vault.initializeVaultCrypto
import app.skerry.ui.teams.TeamsPeerPinFixture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TeamsRefreshConcurrencyTest : TeamsPeerPinFixture() {
    private class Client(sync: SyncClient, team: TeamClient) : SyncClient by sync, TeamClient by team {
        val refreshes = AtomicInteger()
        val calls = CopyOnWriteArrayList<Pair<String, String>>()
        val staleEntered = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var expectedStale = 2
        private var mutations = 0
        val createdScopes get() = mutations

        override fun changes(session: SyncSession): Flow<SyncSignal> = flow { awaitCancellation() }
        override suspend fun refresh(session: SyncSession): SyncSession {
            refreshes.incrementAndGet()
            return SyncSession(session.accountId, "fresh", "refresh-fresh")
        }
        private suspend fun authenticate(operation: String, session: SyncSession) {
            calls += operation to session.accessToken
            if (session.accessToken == "access") {
                if (staleEntered.incrementAndGet() == expectedStale) entered.complete(Unit)
                release.await()
                throw SyncException(SyncException.Kind.UNAUTHORIZED, "expired")
            }
        }
        override suspend fun members(session: SyncSession, teamId: String): List<TeamMember> {
            authenticate("members", session)
            return listOf(TeamMember(session.accountId, TeamRole.OWNER, TeamMemberStatus.ACTIVE, 0))
        }
        override suspend fun fetchPublicKey(session: SyncSession, accountId: String): AccountKeys? {
            authenticate("lookup", session)
            return AccountKeys(byteArrayOf(1), byteArrayOf(2))
        }
        override suspend fun createScope(session: SyncSession, teamId: String, scopeId: String, envelope: ByteArray) {
            // A successful earlier write must not be replayed because the next call expired.
            mutations++
        }
    }

    private suspend fun connected(): Pair<SyncCoordinator, Client> {
        initializeVaultCrypto()
        val f = newFixture()
        val inner = ReactivatingClient(wrapOwnKey(f.vault, crypto, "master", self), reactivated = false)
        val client = Client(inner, FakePeerClient(self, teamId))
        val sync = SyncCoordinator(
            clientFactory = { client }, crypto = crypto, vault = f.vault,
            configStore = InMemorySyncConfigStore(),
            engineFactory = { SyncRunner { SyncOutcome(0, 0, 1) } },
        )
        sync.connect("https://teams.test", self, "master".toCharArray(), keepConnected = true)
        sync.status.awaitStatus("Teams test connection") { it is SyncStatus.Online || it is SyncStatus.Failed }
        assertTrue(sync.status.value is SyncStatus.Online)
        return sync to client
    }

    @Test
    fun `simultaneous expired members and key lookup share one refresh`() = runBlocking {
        val (sync, client) = connected()
        try {
            val link = assertNotNull(sync.currentTeamLink())
            val members = async { link.client.members(link.session, teamId) }
            val lookup = async { link.client.fetchPublicKey(link.session, bob) }
            client.entered.await()
            client.release.complete(Unit)
            assertEquals(TeamRole.OWNER, members.await().single().role)
            assertNotNull(lookup.await())
            assertEquals(1, client.refreshes.get())
            assertEquals(listOf("access", "fresh"), client.calls.filter { it.first == "members" }.map { it.second })
            assertEquals(listOf("access", "fresh"), client.calls.filter { it.first == "lookup" }.map { it.second })
            assertSame(link.client, assertNotNull(sync.currentTeamLink()).client)
        } finally { sync.close() }
    }

    @Test
    fun `refresh of a later request does not replay a successful mutation`() = runBlocking {
        val (sync, client) = connected()
        try {
            client.expectedStale = 1
            client.release.complete(Unit)
            val link = assertNotNull(sync.currentTeamLink())
            link.client.createScope(link.session, teamId, "scope", byteArrayOf(1))
            assertEquals(TeamRole.OWNER, link.client.members(link.session, teamId).single().role)
            assertEquals(1, client.createdScopes)
            assertEquals(1, client.refreshes.get())
        } finally { sync.close() }
    }

    @Test
    fun `late members 401 cannot refresh after same client enters another generation`() = runBlocking {
        val (sync, client) = connected()
        try {
            client.expectedStale = 1
            val old = assertNotNull(sync.currentTeamLink())
            val members = async {
                assertFailsWith<SyncException> { old.client.members(old.session, teamId) }
            }
            client.entered.await()
            sync.connect("https://other-teams.test", self, "master".toCharArray(), keepConnected = true)
            awaitSync("replacement generation") {
                while (sync.currentTeamLink()?.linkKey == old.linkKey) delay(10)
            }
            client.release.complete(Unit)
            assertEquals(SyncException.Kind.UNAUTHORIZED, members.await().kind)
            assertEquals(0, client.refreshes.get())
            assertEquals(listOf("members" to "access"), client.calls)
            // A retired handle is also refused before a fresh network request starts.
            assertFailsWith<SyncException> { old.client.fetchPublicKey(old.session, bob) }
            assertEquals(1, client.calls.size)
        } finally { sync.close() }
    }
}
