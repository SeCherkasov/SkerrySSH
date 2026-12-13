package app.skerry.ui.sync

import app.skerry.shared.share.SessionShareClient
import app.skerry.shared.share.ShareChannel
import app.skerry.shared.share.ShareEvent
import app.skerry.shared.share.SharedSessionInfo
import app.skerry.shared.sync.SyncClient
import app.skerry.shared.sync.SyncException
import app.skerry.shared.sync.SyncOutcome
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.sync.SyncSignal
import app.skerry.shared.team.TeamClient
import app.skerry.shared.team.TeamMember
import app.skerry.shared.team.TeamMemberStatus
import app.skerry.shared.team.TeamRole
import app.skerry.shared.vault.initializeVaultCrypto
import app.skerry.ui.teams.TeamsPeerPinFixture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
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

/** #513: the Live sessions directory renews the same session used by Teams. */
class ShareDirectoryRefreshTest : TeamsPeerPinFixture() {
    private class Client(sync: SyncClient, team: TeamClient) :
        SyncClient by sync, TeamClient by team, SessionShareClient {
        val refreshes = AtomicInteger()
        val calls = CopyOnWriteArrayList<Pair<String, String>>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        private val staleCalls = AtomicInteger()
        var gatedCalls = 0
        var rejection = SyncException.Kind.UNAUTHORIZED
        var refreshFailure: Exception? = null
        val sockets = AtomicInteger()
        val blocks = AtomicInteger()
        private val channel = object : ShareChannel {
            override suspend fun send(frame: ByteArray) = Unit
            override suspend fun receive(): ShareEvent? = null
            override suspend fun close() = Unit
        }

        override fun changes(session: SyncSession): Flow<SyncSignal> = flow { awaitCancellation() }
        override suspend fun refresh(session: SyncSession): SyncSession {
            refreshes.incrementAndGet()
            refreshFailure?.let { throw it }
            return SyncSession(session.accountId, "fresh", "refresh-fresh")
        }
        private suspend fun authenticate(name: String, session: SyncSession) {
            calls += name to session.accessToken
            if (session.accessToken == "access") {
                if (gatedCalls > 0) {
                    if (staleCalls.incrementAndGet() == gatedCalls) entered.complete(Unit)
                    release.await()
                }
                throw SyncException(rejection, "directory request rejected")
            }
        }
        override suspend fun listShares(session: SyncSession, teamId: String): List<SharedSessionInfo> {
            authenticate("shares", session)
            return listOf(SharedSessionInfo("share-1", session.accountId, byteArrayOf(1), 1, 0))
        }
        override suspend fun members(session: SyncSession, teamId: String): List<TeamMember> {
            authenticate("members", session)
            return listOf(TeamMember(session.accountId, TeamRole.OWNER, TeamMemberStatus.ACTIVE, 0))
        }
        override suspend fun hostShare(
            session: SyncSession, teamId: String, shareId: String, meta: ByteArray,
            block: suspend (ShareChannel) -> Unit,
        ) {
            sockets.incrementAndGet()
            // Fail after running application code: replaying this block would repeat its effects.
            block(channel)
            throw SyncException(SyncException.Kind.UNAUTHORIZED, "socket closed")
        }
        override suspend fun joinShare(
            session: SyncSession, teamId: String, shareId: String, block: suspend (ShareChannel) -> Unit,
        ) {
            sockets.incrementAndGet()
            block(channel)
            throw SyncException(SyncException.Kind.UNAUTHORIZED, "socket closed")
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
        sync.connect("https://shares.test", self, "master".toCharArray(), keepConnected = true)
        sync.status.awaitStatus("share directory connection") { it is SyncStatus.Online || it is SyncStatus.Failed }
        assertTrue(sync.status.value is SyncStatus.Online)
        return sync to client
    }

    @Test
    fun `expired directory token refreshes and lists shares without reopening Teams`() = runBlocking {
        val (sync, client) = connected()
        try {
            val link = assertNotNull(sync.currentShareLink())
            assertEquals("share-1", link.client.listShares(link.session, teamId).single().shareId)
            assertEquals(listOf("shares" to "access", "shares" to "fresh"), client.calls)
            assertEquals(1, client.refreshes.get())
            assertSame(link.client, assertNotNull(sync.currentShareLink()).client)
            // The caller may retain this link while enumerating several teams.
            link.client.listShares(link.session, "other-team")
            assertEquals("fresh", client.calls.last().second)
            assertEquals(1, client.refreshes.get())
        } finally { sync.close() }
    }

    @Test
    fun `simultaneous members and shares 401 share one refresh`() = runBlocking {
        val (sync, client) = connected()
        try {
            client.gatedCalls = 2
            val teams = assertNotNull(sync.currentTeamLink())
            val relay = assertNotNull(sync.currentShareLink())
            val members = async { teams.client.members(teams.session, teamId) }
            val shares = async { relay.client.listShares(relay.session, teamId) }
            client.entered.await()
            client.release.complete(Unit)
            assertEquals(TeamRole.OWNER, members.await().single().role)
            assertEquals("share-1", shares.await().single().shareId)
            assertEquals(1, client.refreshes.get())
        } finally { sync.close() }
    }

    @Test
    fun `directory permission denial is not refreshed`() = runBlocking {
        val (sync, client) = connected()
        try {
            client.rejection = SyncException.Kind.FORBIDDEN
            val link = assertNotNull(sync.currentShareLink())
            assertEquals(SyncException.Kind.FORBIDDEN,
                assertFailsWith<SyncException> { link.client.listShares(link.session, teamId) }.kind)
            assertEquals(0, client.refreshes.get())
            assertEquals(1, client.calls.size)
        } finally { sync.close() }
    }

    @Test
    fun `directory refresh cancellation propagates and a later attempt can recover`() = runBlocking {
        val (sync, client) = connected()
        try {
            client.refreshFailure = CancellationException("cancel refresh")
            val link = assertNotNull(sync.currentShareLink())
            assertFailsWith<CancellationException> { link.client.listShares(link.session, teamId) }
            client.refreshFailure = null
            assertEquals("share-1", link.client.listShares(link.session, teamId).single().shareId)
            assertEquals(2, client.refreshes.get())
        } finally { sync.close() }
    }

    @Test
    fun `late directory 401 cannot refresh after disconnect`() = runBlocking {
        val (sync, client) = connected()
        try {
            client.gatedCalls = 1
            val link = assertNotNull(sync.currentShareLink())
            val listing = async {
                assertFailsWith<SyncException> { link.client.listShares(link.session, teamId) }
            }
            client.entered.await()
            sync.disconnect()
            sync.status.awaitStatus("directory disconnect") { it is SyncStatus.Disabled }
            client.release.complete(Unit)
            assertEquals(SyncException.Kind.UNAUTHORIZED, listing.await().kind)
            assertEquals(0, client.refreshes.get())
            assertFailsWith<SyncException> { link.client.listShares(link.session, teamId) }
            assertEquals(1, client.calls.size)
        } finally { sync.close() }
    }

    @Test
    fun `socket failures do not refresh or replay host and viewer blocks`() = runBlocking {
        val (sync, client) = connected()
        try {
            val link = assertNotNull(sync.currentShareLink())
            assertFailsWith<SyncException> {
                link.client.hostShare(link.session, teamId, "share-1", byteArrayOf()) { client.blocks.incrementAndGet(); Unit }
            }
            assertFailsWith<SyncException> {
                link.client.joinShare(link.session, teamId, "share-1") { client.blocks.incrementAndGet(); Unit }
            }
            assertEquals(2, client.sockets.get())
            assertEquals(2, client.blocks.get())
            assertEquals(0, client.refreshes.get())
        } finally { sync.close() }
    }
}
