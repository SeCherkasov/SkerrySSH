package app.skerry.shared.terminal

import app.skerry.shared.sync.SyncSettings
import app.skerry.shared.terminal.TerminalHistoryEdit.Forget
import app.skerry.shared.terminal.TerminalHistoryEdit.Record
import app.skerry.shared.vault.FakeVault
import app.skerry.shared.vault.FileVault
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.UnlockResult
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultFileCodec
import app.skerry.shared.vault.VaultRecord
import app.skerry.shared.vault.initializeVaultCrypto
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VaultTerminalHistoryStoreTest {
    @Test
    fun `unknown serialized history type reserves its id and survives unrelated writes`() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val fs = FakeFileSystem()
        val path = "/unknown.json".toPath()
        var failWrite = false
        val vault = FileVault(path, crypto, "device", fs, harden = { check(!failWrite) }) { "now" }
        vault.createWithDataKey(crypto.newDataKey())
        // A delegated Vault must retain FileVault's indexed lookup, including opaque ids.
        var listings = 0
        val store = VaultTerminalHistoryStore(object : Vault by vault {
            override fun records() = vault.records().also { listings++ }
        })
        store.save("host", listOf("private command"))
        val session = checkNotNull(store.openSession("host", "host"))
        val forget = checkNotNull(session.prepare(Forget("private command")))
        val record = checkNotNull(session.prepare(Record("new command")))
        val file = VaultFileCodec(path, fs) {}
        val original = file.read()
        val row = original.records.single()
        val json = Json.encodeToJsonElement(VaultRecord.serializer(), row).jsonObject
        val unknown = JsonObject(json + ("type" to JsonPrimitive("FUTURE_HISTORY")) + ("extra" to JsonPrimitive(42)))

        // A previous client may have added a second record. Even after the type becomes
        // recognizable, editing only the first copy would leave the command in the file.
        val cases = listOf(
            emptyList<VaultRecord>() to listOf(unknown),
            original.records to listOf(unknown),
            listOf(row, row) to emptyList<JsonObject>(),
        )
        for ((known, opaque) in cases) {
            val key = checkNotNull(vault.exportDataKey())
            vault.lock()
            file.write(original.meta, known, opaque)
            val before = fs.read(path) { readUtf8() }
            assertEquals(UnlockResult.Success, vault.unlockWithDataKey(key))
            assertFalse(forget())
            assertFalse(record())
            store.save("host", listOf("replacement"))
            assertEquals(before, fs.read(path) { readUtf8() })

            failWrite = true
            assertFailsWith<IllegalStateException> { vault.createWithDataKey(crypto.newDataKey()) }
            failWrite = false
            assertFalse(record())
            store.save("other", listOf("unrelated"))
            val rewritten = file.read()
            assertEquals(opaque, rewritten.unknown)
            assertEquals(known.size, rewritten.records.count { it.id == row.id })
            assertEquals(listOf("unrelated"), store.load("other"))
        }
        val key = checkNotNull(vault.exportDataKey())
        vault.lock()
        file.write(original.meta, original.records, original.unknown)
        assertEquals(UnlockResult.Success, vault.unlockWithDataKey(key))
        assertTrue(forget())
        assertEquals(emptyList(), store.load("host"))
        assertEquals(0, listings)
        vault.lock()
    }

    @Test
    fun `unreadable history cannot acknowledge forget or be replaced by record`() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val fs = FakeFileSystem()
        val path = "/history.json".toPath()
        val vault = FileVault(path, crypto, "device", fs) { "now" }
        vault.createWithDataKey(crypto.newDataKey())
        val store = VaultTerminalHistoryStore(vault)
        val commands = listOf("private command", "earlier")
        store.save("host", commands)
        val session = checkNotNull(store.openSession("host", "host"))
        val forget = checkNotNull(session.prepare(Forget("private command")))
        val record = checkNotNull(session.prepare(Record("new command")))
        val file = VaultFileCodec(path, fs) {}
        val original = file.read()
        val row = original.records.single()
        val changes = listOf(row.copy(version = row.version + 1), row.copy(deleted = true), row.copy(type = RecordType.HOST))
        for (tampered in changes) {
            val key = checkNotNull(vault.exportDataKey())
            vault.lock()
            file.write(original.meta, listOf(tampered), original.unknown)
            val before = fs.read(path) { readUtf8() }
            assertEquals(UnlockResult.Success, vault.unlockWithDataKey(key))
            assertFalse(forget())
            assertFalse(record())
            store.save("host", listOf("replacement"), label = "host")
            assertEquals(before, fs.read(path) { readUtf8() })
        }
        val key = checkNotNull(vault.exportDataKey())
        vault.lock()
        file.write(original.meta, original.records, original.unknown)
        assertEquals(UnlockResult.Success, vault.unlockWithDataKey(key))
        assertEquals(commands, store.load("host"))
        assertTrue(forget())
        assertTrue(record())
        assertEquals(listOf("new command", "earlier"), store.load("host"))
        vault.lock()
    }

    @Test
    fun `malformed history is preserved and a missing record can still be created`() {
        val vault = FakeVault()
        val store = VaultTerminalHistoryStore(vault)
        val session = checkNotNull(store.openSession("host", "host"))
        assertTrue(checkNotNull(session.prepare(Record("first")))())
        val id = vault.records().single().id
        for (invalid in listOf("invalid", """{"key":"another","commands":["first"]}""")) {
            vault.put(id, RecordType.TERMINAL_HISTORY, invalid.encodeToByteArray())
            assertFalse(checkNotNull(session.prepare(Forget("first")))())
            assertFalse(checkNotNull(session.prepare(Record("second")))())
            assertEquals(invalid, vault.openPayload(id)?.decodeToString())
        }
    }

    @Test
    fun `edits to readable history use the indexed payload without listing the vault`() {
        val backing = FakeVault()
        var listings = 0
        val vault = object : Vault by backing {
            override fun records() = backing.records().also { listings++ }
        }
        val store = VaultTerminalHistoryStore(vault)
        store.save("host", listOf("earlier"))
        val session = checkNotNull(store.openSession("host", "host"))
        listings = 0
        assertTrue(checkNotNull(session.prepare(Record("new")))())
        assertTrue(checkNotNull(session.prepare(Forget("earlier")))())
        store.save("host", listOf("last"))
        assertEquals(0, listings)
        assertEquals(listOf("last"), store.load("host"))
        assertEquals(0, backing.readsOutsideTransaction)
    }

    @Test
    fun `a block writes once and a locked forget reports failure`() {
        val backing = FakeVault()
        var writes = 0
        val vault = object : Vault by backing {
            override fun put(id: String, type: RecordType, payload: ByteArray) {
                writes++
                backing.put(id, type, payload)
            }
        }
        val store = VaultTerminalHistoryStore(vault, cap = 3)
        store.save("host", listOf("earlier"))
        val session = checkNotNull(store.openSession("host", "host"))
        val batch = listOf(Record("one"), Record("two"), Record("one"), Record("three"))
        assertTrue(checkNotNull(session.prepareBatch(batch))())
        assertEquals(2, writes)
        assertEquals(listOf("three", "one", "two"), store.load("host"))
        val forget = checkNotNull(session.prepare(Forget("one")))
        backing.locked = true
        assertFalse(forget())
        backing.locked = false
        assertEquals(listOf("three", "one", "two"), store.load("host"))
        assertTrue(forget())
        assertEquals(listOf("three", "two"), store.load("host"))
    }
    @Test
    fun `a queued snapshot cannot restore history after reset even if the data key returns`() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val vault = FileVault("/vault.json".toPath(), crypto, "device", FakeFileSystem()) { "now" }
        vault.createWithDataKey(crypto.newDataKey())
        val restoreKey = checkNotNull(vault.exportDataKey())
        val store = VaultTerminalHistoryStore(vault)
        store.save("host", listOf("earlier"))
        val old = checkNotNull(store.openSession("host", "host"))
        assertEquals(listOf("earlier"), old.commands)
        old.prepare(Record("before reset"))?.invoke()
        assertEquals(listOf("before reset", "earlier"), store.load("host"))

        vault.reset()
        vault.createWithDataKey(restoreKey)
        store.save("host", listOf("after reset"))
        old.prepare(Record("queued"))?.invoke()
        assertEquals(listOf("after reset"), store.load("host"))
    }

    @Test
    fun `existing history writers survive password changes and preserve concurrent commands`() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val fs = FakeFileSystem()
        val path = "/vault.json".toPath()
        val vault = FileVault(path, crypto, "device", fs) { "now" }
        vault.create("first".toCharArray())
        val store = VaultTerminalHistoryStore(vault)
        store.save("host", listOf("private command", "earlier"))
        val a = checkNotNull(store.openSession("host", "host"))
        val b = checkNotNull(store.openSession("host", "host"))

        assertTrue(vault.changePassword("first".toCharArray(), "second".toCharArray()))
        a.prepare(Forget("private command"))?.invoke()
        b.prepare(Record("from b"))?.invoke()
        assertTrue(vault.rewrapUnder("third".toCharArray()))
        a.prepare(Record("from a"))?.invoke()

        val reopened = FileVault(path, crypto, "device", fs) { "now" }
        assertEquals(UnlockResult.Success, reopened.unlock("third".toCharArray()))
        assertEquals(vault.historyGeneration, reopened.historyGeneration)
        assertEquals(listOf("from a", "from b", "earlier"), VaultTerminalHistoryStore(reopened).load("host"))
    }

    @Test
    fun `save then load round-trips newest first`() {
        val store = VaultTerminalHistoryStore(FakeVault())
        store.save("h1", listOf("git push", "ls", "cd /tmp"))
        assertEquals(listOf("git push", "ls", "cd /tmp"), store.load("h1"))
    }

    @Test
    fun `history is isolated per key`() {
        val vault = FakeVault()
        VaultTerminalHistoryStore(vault).save("h1", listOf("uptime"))
        VaultTerminalHistoryStore(vault).save("h2", listOf("whoami"))
        assertEquals(listOf("uptime"), VaultTerminalHistoryStore(vault).load("h1"))
        assertEquals(listOf("whoami"), VaultTerminalHistoryStore(vault).load("h2"))
    }

    @Test
    fun `save upserts the same record per key`() {
        val vault = FakeVault()
        val store = VaultTerminalHistoryStore(vault)
        store.save("h1", listOf("a"))
        store.save("h1", listOf("b", "a"))
        assertEquals(listOf("b", "a"), store.load("h1"))
        // Exactly one history record per key (upsert, not accumulation).
        assertEquals(1, vault.records().count { it.type == RecordType.TERMINAL_HISTORY && !it.deleted })
    }

    @Test
    fun `caps stored commands`() {
        val store = VaultTerminalHistoryStore(FakeVault(), cap = 2)
        store.save("h1", listOf("c3", "c2", "c1"))
        assertEquals(listOf("c3", "c2"), store.load("h1")) // tail dropped
    }

    @Test
    fun `unknown key loads empty`() {
        assertEquals(emptyList(), VaultTerminalHistoryStore(FakeVault()).load("nope"))
    }

    @Test
    fun `all returns every host's history for cross-host search`() {
        val vault = FakeVault()
        val store = VaultTerminalHistoryStore(vault)
        store.save("h1", listOf("uptime"), label = "root@alpha")
        store.save("h2", listOf("whoami"))

        val all = store.all()

        assertEquals(setOf("h1", "h2"), all.map { it.key }.toSet())
        assertEquals("root@alpha", all.single { it.key == "h1" }.label)
        assertEquals(null, all.single { it.key == "h2" }.label)
    }

    @Test
    fun `all is empty on a locked vault`() {
        val vault = FakeVault()
        VaultTerminalHistoryStore(vault).save("h1", listOf("uptime"))
        vault.locked = true

        assertEquals(emptyList(), VaultTerminalHistoryStore(vault).all())
    }

    @Test
    fun `saving without a label keeps the one already stored`() {
        val vault = FakeVault()
        val store = VaultTerminalHistoryStore(vault)
        store.save("h1", listOf("uptime"), label = "root@alpha")

        store.save("h1", listOf("ls", "uptime"))

        assertEquals("root@alpha", store.all().single().label)
    }

    @Test
    fun `terminal history never syncs regardless of flags`() {
        assertFalse(SyncSettings(syncHosts = true, syncSnippets = true).shouldSync(RecordType.TERMINAL_HISTORY))
        assertTrue(SyncSettings().shouldSync(RecordType.SETTINGS)) // control: settings still syncs
    }
}
