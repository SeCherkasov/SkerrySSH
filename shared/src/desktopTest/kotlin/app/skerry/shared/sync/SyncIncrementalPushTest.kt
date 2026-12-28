package app.skerry.shared.sync

import app.skerry.shared.vault.FakeVault
import app.skerry.shared.vault.MergeResult
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SyncIncrementalPushTest {
    private val session = SyncSession("account", "token", "refresh")
    private val state = InMemorySyncStateStore().apply { setCursor(session.accountId, 7) }
    private val vault = FakeVault().apply {
        put("a", RecordType.HOST, byteArrayOf(1))
        put("b", RecordType.HOST, byteArrayOf(2))
    }

    private class Server : FakeSyncClient() {
        var tip = 7L
        var respond: (List<RemoteRecord>) -> List<RemoteRecord> = { batch -> batch.map { it.copy(blob = it.blob.copyOf()) } }
        var compacted = emptyList<String>()
        var failPull: Exception? = null
        val starts = mutableListOf<Long>()

        override suspend fun pull(session: SyncSession, since: Long): RecordPage {
            starts += since
            failPull?.let { throw it }
            return RecordPage(if (since < tip) serverRecords else emptyList(), tip, compacted)
        }

        override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
            pushed += records
            return RecordPage(respond(records), tip)
        }
    }

    private val server = Server()
    private val engine = SyncEngine(server, vault, state)

    @Test
    fun `manual recovery starts at zero until it completes then returns to incremental push`() = runTest {
        engine.sync(session)
        server.serverRecords = server.pushed.toList()
        server.starts.clear()
        server.failPull = CancellationException()
        assertFailsWith<CancellationException> { engine.sync(session, recoveryGeneration = 1) }
        server.failPull = null
        assertEquals(2, engine.sync(session, recoveryGeneration = 1).pushed)
        assertEquals(listOf(0L, 0L), server.starts.take(2))
        assertEquals(0, engine.sync(session, recoveryGeneration = 1).pushed)
    }

    @Test
    fun `only changed records and tombstones travel after a confirmed push`() = runTest {
        assertEquals(2, engine.sync(session).pushed)
        assertEquals(0, engine.sync(session).pushed)
        server.pushed.clear()
        vault.put("b", RecordType.HOST, byteArrayOf(3))
        assertEquals(1, engine.sync(session).pushed)
        vault.remove("a")
        assertEquals(1, engine.sync(session).pushed)
        assertEquals(listOf("b", "a"), server.pushed.map { it.id })
        assertTrue(server.pushed.last().deleted)
        server.compacted = listOf("a")
        assertEquals(0, engine.sync(session).pushed)
        server.compacted = emptyList()
        vault.put("a", RecordType.HOST, byteArrayOf(4))
        assertEquals(1, engine.sync(session).pushed)
    }

    @Test
    fun `only a unique exact winner acknowledges each submitted record`() = runTest {
        val failures = listOf<(RemoteRecord) -> List<RemoteRecord>>(
            { emptyList() }, { listOf(it, it.copy(deviceId = "peer")) },
            { listOf(it.copy(blob = byteArrayOf(9))) }, { listOf(it.copy(version = it.version + 1)) },
            { listOf(it.copy(type = "GROUP")) }, { listOf(it.copy(updatedAt = "stale")) },
            { listOf(it.copy(deleted = true)) }, { listOf(it.copy(deviceId = "peer")) },
        )
        for (failure in failures) {
            val fresh = SyncEngine(server, vault, state)
            server.respond = { batch -> batch.flatMap { if (it.id == "a") failure(it) else listOf(it) } }
            fresh.sync(session)
            server.pushed.clear()
            assertEquals(1, fresh.sync(session).pushed)
            assertEquals("a", server.pushed.single().id)
        }
    }

    @Test
    fun `same metadata after resealing still needs a push`() = runTest {
        val bytes = byteArrayOf(1)
        val local = object : Vault by vault {
            override fun records() = listOf(vault.records().first().copy(blob = bytes))
        }
        val sync = SyncEngine(server, local, state)
        sync.sync(session)
        bytes[0] = 2
        assertEquals(1, sync.sync(session).pushed)
    }

    @Test
    fun `a different pulled winner invalidates the old acknowledgement even if merge rejects it`() = runTest {
        engine.sync(session)
        server.serverRecords = listOf(server.pushed.first().copy(version = 3))
        server.tip++
        server.pushed.clear()
        assertEquals(1, engine.sync(session).pushed)
        assertEquals("a", server.pushed.single().id)
    }

    @Test
    fun `cursor reset rollback account change and a new engine all require full pushes`() = runTest {
        engine.sync(session)
        assertEquals(2, SyncEngine(server, vault, state).sync(session).pushed)
        state.setCursor("other", 7)
        assertEquals(2, engine.sync(session.copy(accountId = "other")).pushed)
        assertEquals(2, engine.sync(session).pushed)
        server.tip = 3
        server.starts.clear()
        assertEquals(2, engine.sync(session).pushed)
        assertTrue(0L in server.starts)
        state.setCursor(session.accountId, 0)
        assertEquals(2, engine.sync(session).pushed)
    }

    @Test
    fun `discarded pages cannot grow the full pull replay set`() = runTest {
        val pushes = PushAcknowledgements(session.accountId)
        val local = vault.records().associateByTo(mutableMapOf()) { it.id }
        val row = local.getValue("a").toRemote()
        repeat(128) { index ->
            val discarded = List(64) { offset ->
                row.copy(
                    id = "untrusted-$index-$offset",
                    type = if (offset % 2 == 0) "UNKNOWN" else "HOST",
                    deviceId = "discarded-$index-$offset",
                )
            }
            val page = RecordPage(discarded + row.copy(blob = row.blob.copyOf()), index + 1L)
            pushes.pulled(page, index.toLong())
            pushes.matchFullPull(page, local)
            assertEquals(1, pushes.replayCount)
        }
        // A contradictory later page must revoke an exact match, even for an unknown type.
        val conflict = RecordPage(listOf(row.copy(type = "UNKNOWN")), 129L)
        pushes.pulled(conflict, 128L)
        pushes.matchFullPull(conflict, local)
        assertEquals(0, pushes.replayCount)
        val deletion = local.getValue("b").copy(deleted = true, version = 2L)
        local[deletion.id] = deletion
        pushes.matchFullPull(RecordPage(listOf(deletion.toRemote()), 130L), local)
        assertEquals(1, pushes.replayCount)
        pushes.matchFullPull(RecordPage(emptyList(), 130L, listOf("a", "b")), local)
        assertEquals(0, pushes.replayCount)
        assertEquals(setOf("a"), local.keys)
    }

    @Test
    fun `full pull tracks newly applied rows across pages without rescanning the vault`() = runTest {
        val rows = vault.records().map { it.toRemote() }
        val added = vault.records().first().copy(id = "new")
        var reads = 0
        val local = object : Vault by vault {
            var applied = false
            override fun records(): List<VaultRecord> {
                reads++
                return if (applied) vault.records() + added else vault.records()
            }
            override fun mergeRemote(remote: List<VaultRecord>): MergeResult {
                if (remote.single().id != added.id || applied) return MergeResult.EMPTY
                applied = true
                return MergeResult(remote, emptyList())
            }
        }
        val client = object : FakeSyncClient() {
            override suspend fun pull(session: SyncSession, since: Long): RecordPage {
                val next = when (since) {
                    0L -> rows.first()
                    1L -> added.toRemote()
                    2L -> rows.last()
                    in 3L..99L -> rows.first().copy(id = "ignored-$since", type = "UNKNOWN")
                    else -> return RecordPage(emptyList(), since)
                }
                return RecordPage(listOf(next), since + 1)
            }
            override suspend fun push(session: SyncSession, records: List<RemoteRecord>) = RecordPage(records, 101L)
        }
        val result = SyncEngine(client, local, state).sync(session, recoveryGeneration = 1L)
        assertEquals(1, result.pulled)
        assertEquals(3, result.pushed)
        assertEquals(100L, result.cursor)
        assertTrue(reads <= 2, "one local index and one outgoing snapshot suffice")
    }

    @Test
    fun `purged trailing tombstone leaves a gap between a full account GET and a no-op PUT`() = runTest {
        // The last live rows have seq 6 and 7. Purging tombstone 8 keeps Accounts.syncSeq at 8.
        val rows = vault.records().map { it.toRemote() }
        val starts = mutableListOf<Long>()
        val client = object : FakeSyncClient() {
            override suspend fun pull(session: SyncSession, since: Long): RecordPage {
                starts += since
                return when {
                    since < 6 -> RecordPage(listOf(rows.first()), 6)
                    since < 7 -> RecordPage(listOf(rows.last()), 7)
                    else -> RecordPage(emptyList(), since)
                }
            }

            override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
                pushed += records
                return RecordPage(rows.map { it.copy(blob = it.blob.copyOf()) }, 8)
            }
        }
        val sync = SyncEngine(client, vault, state)
        val recovered = sync.sync(session, recoveryGeneration = 1L)
        assertEquals(2, recovered.pushed)
        assertEquals(7L, recovered.cursor)
        assertEquals(0, sync.sync(session, recoveryGeneration = 1L).pushed)
        assertEquals(listOf(0L, 6L, 7L, 7L, 7L), starts)
        assertEquals(7L, state.cursor(session.accountId))
    }

    @Test
    fun `seeing an older winner in a full pull does not excuse a lost edit`() = runTest {
        val old = vault.records().map { it.toRemote() }
        vault.put("b", RecordType.HOST, byteArrayOf(3))
        val client = object : FakeSyncClient() {
            override suspend fun pull(session: SyncSession, since: Long) =
                RecordPage(if (since == 0L) old else emptyList(), 7)

            override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
                pushed += records
                return RecordPage(records, 8)
            }
        }
        val sync = SyncEngine(client, vault, state)
        assertFailsWith<IllegalStateException> { sync.sync(session, recoveryGeneration = 1L) }
        assertEquals(listOf("a", "b", "a", "b"), client.pushed.map { it.id })
    }

    @Test
    fun `rollback after an acknowledged PUT restores the snapshot before reporting success`() = runTest {
        val batches = mutableListOf<List<String>>()
        val starts = mutableListOf<Long>()
        val restored = vault.records().map { it.toRemote() }
        val client = object : FakeSyncClient() {
            override suspend fun pull(session: SyncSession, since: Long): RecordPage {
                starts += since
                // The restore loses b's edit between its acknowledgement at 8 and the final GET.
                return RecordPage(if (since == 0L) restored else emptyList(), 7)
            }

            override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
                batches += records.map { it.id }
                return RecordPage(records, if (batches.size == 2) 8 else 7)
            }
        }
        val sync = SyncEngine(client, vault, state)
        sync.sync(session)
        vault.put("b", RecordType.HOST, byteArrayOf(3))
        starts.clear()
        assertEquals(3, sync.sync(session).pushed)
        assertEquals(listOf(7L, 7L, 0L), starts.take(3))
        assertEquals(listOf(listOf("a", "b"), listOf("b"), listOf("a", "b")), batches)
        assertEquals(0, sync.sync(session).pushed)
    }

    @Test
    fun `intermediate pages below the acknowledged PUT cursor do not trigger recovery`() = runTest {
        val client = object : FakeSyncClient() {
            override suspend fun pull(session: SyncSession, since: Long): RecordPage {
                check(since >= 7)
                return when {
                    pushed.isEmpty() -> RecordPage(emptyList(), 7)
                    since < 9 -> RecordPage(listOf(pushed[(since - 7).toInt()]), since + 1)
                    else -> RecordPage(emptyList(), since)
                }
            }

            override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
                pushed += records
                return RecordPage(records, 9)
            }
        }
        val sync = SyncEngine(client, vault, state)
        assertEquals(9L, sync.sync(session).cursor)
        assertEquals(0, sync.sync(session).pushed)
    }

    @Test
    fun `a lower PUT cursor restores skipped records in the same cycle`() = runTest {
        engine.sync(session)
        vault.put("b", RecordType.HOST, byteArrayOf(3))
        // GET echoes 7. Only PUT reveals that the restored history has lost a.
        server.respond = { batch ->
            server.tip = 2
            server.serverRecords = batch
            batch
        }
        server.pushed.clear()
        server.starts.clear()
        val repaired = engine.sync(session)
        assertEquals(listOf("b", "a", "b"), server.pushed.map { it.id })
        assertEquals(3, repaired.pushed)
        assertEquals(2L, repaired.cursor)
        assertEquals(listOf(7L, 0L), server.starts.take(2))
        assertEquals(0, engine.sync(session).pushed)
    }

    @Test
    fun `repeated rollback is bounded and does not commit the cursor`() = runTest {
        engine.sync(session)
        vault.put("b", RecordType.HOST, byteArrayOf(3))
        server.serverRecords = server.pushed.toList()
        server.respond = { batch -> server.tip--; batch }
        server.pushed.clear()
        assertFailsWith<IllegalStateException> { engine.sync(session) }
        assertEquals(7L, state.cursor(session.accountId))
        assertEquals(3, server.pushed.size)
    }

    @Test
    fun `errors and cancellation on the final pull leave the snapshot unconfirmed`() = runTest {
        for (failure in listOf(CancellationException(), SyncException(SyncException.Kind.NETWORK, "lost"))) {
            val fresh = SyncEngine(server, vault, state)
            server.respond = { server.failPull = failure; it }
            assertFailsWith<Exception> { fresh.sync(session) }.also { assertEquals(failure, it) }
            server.failPull = null
            server.respond = { it }
            assertEquals(2, fresh.sync(session).pushed)
        }
    }

    @Test
    fun `a refused optional type stays pending without resending the accepted batch`() = runTest {
        vault.put("pin", RecordType.TEAM_PEER, byteArrayOf(1))
        vault.put("order", RecordType.LIBRARY_ORDER, byteArrayOf(1))
        server.respond = { batch ->
            if (batch.any { it.id == "order" }) throw SyncException(SyncException.Kind.PROTOCOL, "old", status = 400)
            batch
        }
        assertEquals(3, engine.sync(session).pushed)
        server.pushed.clear()
        assertEquals(0, engine.sync(session).pushed)
        assertEquals("order", server.pushed.single().id)
        server.respond = { it }
        assertEquals(1, engine.sync(session).pushed)
    }

    @Test
    fun `excluded records lose their confirmations and read only cycles cannot retain any`() = runTest {
        var blocked = false
        var writable = true
        var hosts = true
        val filter = object : DeviceLocalFilter by DeviceLocalFilter.None {
            override fun blocksOutgoing(record: VaultRecord) = blocked && record.id == "b"
        }
        val sync = SyncEngine(server, vault, state, { SyncSettings(syncHosts = hosts) }, filter, canPush = { writable })
        sync.sync(session)
        blocked = true
        assertEquals(0, sync.sync(session).pushed)
        blocked = false
        assertEquals(1, sync.sync(session).pushed)
        hosts = false
        assertEquals(0, sync.sync(session).pushed)
        hosts = true
        assertEquals(2, sync.sync(session).pushed)
        writable = false
        assertEquals(0, sync.sync(session).pushed)
        writable = true
        assertEquals(2, sync.sync(session).pushed)
    }
}
