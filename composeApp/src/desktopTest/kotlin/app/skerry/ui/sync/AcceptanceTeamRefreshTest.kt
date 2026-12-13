package app.skerry.ui.sync

import app.skerry.shared.sync.SyncClient
import app.skerry.shared.sync.SyncException
import app.skerry.shared.sync.SyncOutcome
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.sync.SyncSignal
import app.skerry.shared.team.AccountKeys
import app.skerry.shared.team.TeamClient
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
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Teams must recover at the individual network call, retaining its live-link identity. */
class AcceptanceTeamRefreshTest : TeamsPeerPinFixture() {
    private class Client(sync: SyncClient, team: TeamClient) : SyncClient by sync, TeamClient by team {
        val tokens = CopyOnWriteArrayList<String>()
        val refreshCalls = AtomicInteger()
        var failure = SyncException.Kind.UNAUTHORIZED
        var rejectFresh = false
        var refreshFailure: Exception? = null
        var entered: CompletableDeferred<Unit>? = null
        var release: CompletableDeferred<Unit>? = null

        override fun changes(session: SyncSession): Flow<SyncSignal> = flow { awaitCancellation() }

        override suspend fun refresh(session: SyncSession): SyncSession {
            refreshCalls.incrementAndGet()
            refreshFailure?.let { throw it }
            return SyncSession(session.accountId, "fresh", "refresh-fresh")
        }

        override suspend fun fetchPublicKey(session: SyncSession, accountId: String): AccountKeys? {
            tokens += session.accessToken
            if (session.accessToken == "access") {
                entered?.complete(Unit)
                release?.await()
            }
            if (session.accessToken == "access" || rejectFresh) throw SyncException(failure, "request rejected")
            return AccountKeys(byteArrayOf(1), byteArrayOf(2))
        }
    }

    private class Connected(val sync: SyncCoordinator, val client: Client, val config: InMemorySyncConfigStore)

    private suspend fun connected(): Connected {
        initializeVaultCrypto()
        val f = newFixture()
        val inner = ReactivatingClient(wrapOwnKey(f.vault, crypto, "master", self), reactivated = false)
        val client = Client(inner, FakePeerClient(self, teamId))
        val config = InMemorySyncConfigStore()
        val sync = SyncCoordinator(
            clientFactory = { client }, crypto = crypto, vault = f.vault, configStore = config,
            engineFactory = { SyncRunner { SyncOutcome(0, 0, 1) } },
        )
        sync.connect("https://teams.test", self, "master".toCharArray(), keepConnected = true)
        sync.status.awaitStatus("Teams test connection") { it is SyncStatus.Online || it is SyncStatus.Failed }
        assertTrue(sync.status.value is SyncStatus.Online)
        return Connected(sync, client, config)
    }

    @Test
    fun `expired Teams lookup refreshes once and keeps the client identity`() = runBlocking {
        val f = connected()
        try {
            val link = assertNotNull(f.sync.currentTeamLink())
            assertNotNull(link.client.fetchPublicKey(link.session, bob), "a refreshable lookup must succeed")
            assertEquals(listOf("access", "fresh"), f.client.tokens)
            assertEquals(1, f.client.refreshCalls.get())
            assertSame(link.client, assertNotNull(f.sync.currentTeamLink()).client)
            assertEquals("fresh", assertNotNull(f.sync.currentSession()).accessToken)
        } finally { f.sync.close() }
    }

    @Test
    fun `a captured Teams link uses the already rotated token without refreshing again`() = runBlocking {
        val f = connected()
        try {
            val link = assertNotNull(f.sync.currentTeamLink())
            link.client.fetchPublicKey(link.session, bob)
            link.client.fetchPublicKey(link.session, carol)
            assertEquals(1, f.client.refreshCalls.get())
            assertEquals("fresh", f.client.tokens.last())
        } finally { f.sync.close() }
    }

    @Test
    fun `ordinary Teams 403 is neither refreshed nor retried`() = runBlocking {
        val f = connected()
        try {
            f.client.failure = SyncException.Kind.FORBIDDEN
            val link = assertNotNull(f.sync.currentTeamLink())
            val error = assertFailsWith<SyncException> { link.client.fetchPublicKey(link.session, bob) }
            assertEquals(SyncException.Kind.FORBIDDEN, error.kind)
            assertEquals(listOf("access"), f.client.tokens)
            assertEquals(0, f.client.refreshCalls.get())
        } finally { f.sync.close() }
    }

    @Test
    fun `a second Teams 401 stops after one retry`() = runBlocking {
        val f = connected()
        try {
            f.client.rejectFresh = true
            val link = assertNotNull(f.sync.currentTeamLink())
            val error = assertFailsWith<SyncException> { link.client.fetchPublicKey(link.session, bob) }
            assertEquals(SyncException.Kind.UNAUTHORIZED, error.kind)
            assertEquals(listOf("access", "fresh"), f.client.tokens)
            assertEquals(1, f.client.refreshCalls.get())
        } finally { f.sync.close() }
    }

    @Test
    fun `dead Teams refresh drops the session and requests reconnect`() = runBlocking {
        val f = connected()
        try {
            f.client.refreshFailure = SyncException(SyncException.Kind.UNAUTHORIZED, "refresh rejected")
            val link = assertNotNull(f.sync.currentTeamLink())
            assertFailsWith<SyncException> { link.client.fetchPublicKey(link.session, bob) }
            assertNull(f.sync.currentSession())
            assertTrue(f.sync.status.value is SyncStatus.Configured)
            assertNull(f.config.load()?.sealedRefreshToken)
        } finally { f.sync.close() }
    }

    @Test
    fun `Teams reports the refresh network failure while retaining the session`() = runBlocking {
        val f = connected()
        try {
            f.client.refreshFailure = SyncException(SyncException.Kind.NETWORK, "refresh unavailable")
            val link = assertNotNull(f.sync.currentTeamLink())
            val error = assertFailsWith<SyncException> { link.client.fetchPublicKey(link.session, bob) }
            assertEquals(SyncException.Kind.NETWORK, error.kind)
            assertNotNull(f.sync.currentSession())
            assertEquals(listOf("access"), f.client.tokens)
        } finally { f.sync.close() }
    }

    @Test
    fun `Teams refresh cancellation propagates and allows a later attempt`() = runBlocking {
        val f = connected()
        try {
            f.client.refreshFailure = CancellationException("cancel refresh")
            val link = assertNotNull(f.sync.currentTeamLink())
            assertFailsWith<CancellationException> { link.client.fetchPublicKey(link.session, bob) }
            assertNotNull(f.sync.currentSession())
            f.client.refreshFailure = null
            assertNotNull(link.client.fetchPublicKey(link.session, bob))
            assertEquals(2, f.client.refreshCalls.get())
        } finally { f.sync.close() }
    }

    @Test
    fun `a Teams 401 arriving after disconnect cannot refresh the retired generation`() = runBlocking {
        val f = connected()
        try {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            f.client.entered = entered
            f.client.release = release
            val link = assertNotNull(f.sync.currentTeamLink())
            val lookup = async {
                assertFailsWith<SyncException> { link.client.fetchPublicKey(link.session, bob) }
            }
            entered.await()
            f.sync.disconnect()
            f.sync.status.awaitStatus("disconnect") { it is SyncStatus.Disabled }
            release.complete(Unit)
            lookup.await()
            assertEquals(0, f.client.refreshCalls.get())
            assertEquals(listOf("access"), f.client.tokens)
            assertNull(f.sync.currentTeamLink())
        } finally { f.sync.close() }
    }
}
