package app.skerry.ui.sync

import app.skerry.shared.sync.RecordPage
import app.skerry.shared.sync.RemoteRecord
import app.skerry.shared.sync.SyncClient
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.sync.SyncSignal
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.initializeVaultCrypto
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

class SyncCoordinatorIncrementalPushTest {
    @Test
    fun `automatic cycles reuse confirmations but manual sync and a new link send the full snapshot`() = runBlocking {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val account = "maya"
        val password = "vault-A"
        val vault = newAccountVault(crypto, password)
        vault.put("a", RecordType.HOST, byteArrayOf(1))
        vault.put("b", RecordType.HOST, byteArrayOf(2))
        val base = ReactivatingClient(wrapOwnKey(vault, crypto, password, account), reactivated = false)
        val signals = Channel<SyncSignal>(Channel.UNLIMITED)
        val batches = Channel<List<String>>(Channel.UNLIMITED)
        val completed = Channel<Unit>(Channel.UNLIMITED)
        val client = object : SyncClient by base {
            override fun changes(session: SyncSession) = flow {
                for (signal in signals) {
                    emit(signal) // The collector runs the entire cycle before returning.
                    completed.send(Unit)
                }
            }
            override suspend fun pull(session: SyncSession, since: Long): RecordPage {
                val r = vault.records().first { it.id == "a" }
                val record = with(r) { RemoteRecord(id, type.name, version, updatedAt, deviceId, deleted, blob) }
                return RecordPage(if (since == 0L) listOf(record) else emptyList(), 1)
            }
            override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
                batches.send(records.map { it.id })
                return RecordPage(records, 1)
            }
        }
        val sync = SyncCoordinator({ client }, crypto, vault)
        suspend fun expectBoth() {
            assertEquals(setOf("a", "b"), batches.receive().toSet())
        }
        try {
            withTimeout(15_000) {
                sync.connect("https://work.test", account, password.toCharArray())
                expectBoth()
                signals.send(SyncSignal.Account(2))
                completed.receive()
                assertEquals(0, (sync.status.value as? SyncStatus.Online)?.lastPushed)
                vault.put("b", RecordType.HOST, byteArrayOf(3))
                signals.send(SyncSignal.Account(3))
                completed.receive()
                assertEquals(listOf("b"), batches.receive())
                sync.syncNow()
                expectBoth()
                sync.connect("https://home.test", account, password.toCharArray())
                expectBoth()
            }
        } finally {
            sync.close()
            signals.cancel()
            batches.cancel()
            completed.cancel()
        }
    }
}
