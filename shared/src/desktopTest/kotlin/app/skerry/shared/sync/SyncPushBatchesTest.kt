package app.skerry.shared.sync

import app.skerry.shared.vault.FakeVault
import app.skerry.shared.vault.MergeResult
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultRecord
import app.skerry.sync.wire.PushRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncPushBatchesTest {
    private val session = SyncSession("account", "token", "refresh")
    private val state = InMemorySyncStateStore().apply { setCursor(session.accountId, 7) }
    private val large = ByteArray(1_600_000)

    private fun record(id: String, type: RecordType = RecordType.HOST, blob: ByteArray = large) =
        VaultRecord(id, type, 1, "2026-12-12T12:00:00Z", "device", false, blob)

    private class Snapshot(vararg records: VaultRecord) : Vault by FakeVault() {
        val local = records.associateBy { it.id }.toMutableMap()
        override var isUnlocked = true
        override var revision = 1L
        override fun lock() { isUnlocked = false; revision++ }
        override fun records() = local.values.toList()
        override fun mergeRemote(remote: List<VaultRecord>): MergeResult {
            val applied = remote.filter { it.version > (local[it.id]?.version ?: 0L) }
            applied.forEach { local[it.id] = it }
            if (applied.isNotEmpty()) revision++
            return MergeResult(applied, emptyList())
        }
    }

    @Test
    fun `the limit includes the envelope separator escaped metadata and padded base64`() = runTest {
        val cap = 4 * 1024 * 1024
        val first = record("ü\n\"💻", blob = byteArrayOf(1))
        val last = record("b", blob = byteArrayOf())
        fun bytes(records: List<VaultRecord>) = Json.encodeToString(
            PushRequest(records.map { it.toRemote().toWire() }),
        ).encodeToByteArray().size

        val available = cap - bytes(listOf(first, last))
        val full = last.copy(id = "b" + "x".repeat(available % 4), blob = ByteArray(available / 4 * 3 - 1))
        val exact = listOf(first, full)
        assertEquals(cap, bytes(exact))
        assertEquals(2, exact.pushBatches().single().size)
        val over = listOf(first, full.copy(id = full.id + "x"))
        assertEquals(cap + 1, bytes(over))
        assertEquals(listOf(1, 1), over.pushBatches().map { it.size })
    }

    @Test
    fun `locking during old server refusal prevents retries and cursor publication`() = runTest {
        val vault = Snapshot(record("pin", RecordType.TEAM_PEER), record("order", RecordType.LIBRARY_ORDER, byteArrayOf()))
        val client = object : FakeSyncClient() {
            var attempts = 0
            override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
                attempts++
                vault.lock()
                throw SyncException(SyncException.Kind.PROTOCOL, "unknown type", status = 400)
            }
        }
        assertFailsWith<IllegalStateException> { SyncEngine(client, vault, state).sync(session) }
        assertEquals(1, client.attempts)
        assertEquals(7, state.cursor(session.accountId))
    }

    @Test
    fun `after an interruption pull the concurrent winner and replay only idempotent writes`() = runTest {
        val vault = Snapshot(record("a"), record("b"), record("removed").copy(deleted = true, blob = byteArrayOf()))
        val saved = linkedMapOf<String, RemoteRecord>()
        val starts = mutableListOf<Long>()
        val client = object : FakeSyncClient() {
            var interrupt = true
            override suspend fun pull(session: SyncSession, since: Long): RecordPage {
                starts += since
                val delta = saved.values.drop((since - 7).toInt())
                return RecordPage(delta, since + delta.size)
            }
            override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
                if (interrupt && saved.isNotEmpty()) {
                    interrupt = false
                    saved["b"] = record("b").copy(version = 2, deviceId = "peer").toRemote()
                    throw SyncException(SyncException.Kind.NETWORK, "interrupted")
                }
                records.forEach { saved.putIfAbsent(it.id, it) }
                return RecordPage(emptyList(), 999)
            }
        }
        val engine = SyncEngine(client, vault, state)
        assertFailsWith<SyncException> { engine.sync(session) }
        assertEquals(7, state.cursor(session.accountId))
        assertEquals(listOf(7L), starts)
        val outcome = engine.sync(session)
        assertEquals(listOf(7L, 7L, 9L, 9L, 10L), starts)
        assertEquals(10, outcome.cursor)
        assertEquals(3, outcome.pushed)
        assertEquals(1, outcome.pulled)
        assertEquals("peer", vault.local.getValue("b").deviceId)
        assertEquals(setOf("a", "b", "removed"), saved.keys)
        assertTrue(saved.getValue("removed").deleted)
    }

    @Test
    fun `settings and credentials precede dependent hosts and layout follows them across batches`() = runTest {
        val vault = Snapshot(
            record("layout", RecordType.GROUP), record("host"), record("blocked", RecordType.CREDENTIAL),
            record("key", RecordType.CREDENTIAL), record("off", RecordType.SNIPPET),
            record("local", RecordType.TERMINAL_HISTORY), record("settings", RecordType.SETTINGS, byteArrayOf()),
        )
        val filter = object : DeviceLocalFilter by DeviceLocalFilter.None {
            override fun blocksOutgoing(record: VaultRecord) = record.id == "blocked"
        }
        val client = FakeSyncClient()
        val outcome = SyncEngine(client, vault, settings = { SyncSettings(syncSnippets = false) }, deviceLocal = filter).sync(session)
        assertEquals(listOf("settings", "key", "host", "layout"), client.pushed.map { it.id })
        assertEquals(4, outcome.pushed)
    }

    @Test
    fun `a refused optional batch retries just its types without duplicating earlier pins`() = runTest {
        val vault = Snapshot(
            record("pin", RecordType.TEAM_PEER), record("runbook", RecordType.RUNBOOK),
            record("order", RecordType.LIBRARY_ORDER, byteArrayOf()),
        )
        for (refusal in listOf(400, 404)) {
            val client = object : FakeSyncClient() {
                override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
                    assertTrue(records.count { it.blob.size == large.size } <= 1)
                    if (records.any { it.id == "order" }) {
                        throw SyncException(SyncException.Kind.PROTOCOL, "unknown type", status = refusal)
                    }
                    return super.push(session, records)
                }
            }
            assertEquals(2, SyncEngine(client, vault).sync(session).pushed)
            assertEquals(listOf("pin", "runbook"), client.pushed.map { it.id })
        }
    }

    @Test
    fun `one oversized optional record fails before any push and does not expose its id`() = runTest {
        val vault = Snapshot(record("a"), record("sensitive-id", RecordType.RUNBOOK, ByteArray(3 * 1024 * 1024)))
        val client = FakeSyncClient()
        val error = assertFailsWith<SyncException> { SyncEngine(client, vault, state).sync(session) }
        assertEquals(SyncException.Kind.RECORD_TOO_LARGE, error.kind)
        assertEquals(null, error.status)
        assertFalse(error.message.orEmpty().contains("sensitive-id"))
        assertTrue(client.pushed.isEmpty())
        assertEquals(7, state.cursor(session.accountId))
    }

    @Test
    fun `persistent quota refusal has only one retry and no cursor change`() = runTest {
        val attempts = mutableListOf<String>()
        val client = object : FakeSyncClient() {
            override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
                val id = records.single().id
                attempts += id
                if (id == "a") {
                    throw SyncException(SyncException.Kind.PROTOCOL, "team space storage quota exceeded", status = 413)
                }
                return super.push(session, records)
            }
        }
        val error = assertFailsWith<SyncException> {
            SyncEngine(client, Snapshot(record("a"), record("b")), state).sync(session)
        }
        assertEquals(413, error.status)
        assertEquals(listOf("a", "b", "a"), attempts)
        assertEquals(7, state.cursor(session.accountId))
    }

    @Test
    fun `a settings revision during upload invalidates the remaining snapshot`() = runTest {
        val vault = Snapshot(record("a"), record("b"))
        val client = object : FakeSyncClient() {
            override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
                vault.mergeRemote(listOf(record("settings", RecordType.SETTINGS, byteArrayOf())))
                return super.push(session, records)
            }
        }
        assertFailsWith<IllegalStateException> { SyncEngine(client, vault, state).sync(session) }
        assertEquals(listOf("a"), client.pushed.map { it.id })
        assertEquals(7, state.cursor(session.accountId))
    }

    @Test
    fun `a proxy refusing the second request stops once and retains the old cursor`() = runTest {
        val client = object : FakeSyncClient() {
            var attempts = 0
            override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
                if (++attempts >= 2) throw SyncException(SyncException.Kind.PROTOCOL, "proxy", status = 413)
                return super.push(session, records)
            }
        }
        val failure = assertFailsWith<SyncException> {
            SyncEngine(client, Snapshot(record("a"), record("b"), record("c")), state).sync(session)
        }
        assertEquals(413, failure.status)
        assertEquals(2, client.attempts)
        assertEquals(7, state.cursor(session.accountId))
    }

    @Test
    fun `lock or key replacement during push stops the snapshot even after unlocking`() = runTest {
        for (unlock in listOf(false, true)) {
            val vault = Snapshot(record("a"), record("b"))
            val client = object : FakeSyncClient() {
                override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
                    vault.lock()
                    vault.isUnlocked = unlock
                    return super.push(session, records)
                }
            }
            assertFailsWith<IllegalStateException> { SyncEngine(client, vault, state).sync(session) }
            assertEquals(listOf("a"), client.pushed.map { it.id })
            assertEquals(7, state.cursor(session.accountId))
        }
    }

    @Test
    fun `cancellation in a non suspending push prevents the next batch and final pull`() = runTest {
        val client = object : FakeSyncClient() {
            var pulls = 0
            override suspend fun pull(session: SyncSession, since: Long): RecordPage {
                pulls++
                return super.pull(session, since)
            }
            override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
                currentCoroutineContext().cancel()
                return super.push(session, records)
            }
        }
        val job = launch {
            assertFailsWith<CancellationException> {
                SyncEngine(client, Snapshot(record("a"), record("b")), state).sync(session)
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, client.pulls)
        assertEquals(listOf("a"), client.pushed.map { it.id })
        assertEquals(7, state.cursor(session.accountId))
    }
}
