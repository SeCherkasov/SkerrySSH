package app.skerry.shared.vault

import app.skerry.shared.host.Host
import app.skerry.shared.host.VaultHostStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VaultWriteCostTest {
    private val fs = FakeFileSystem()
    private val file = "/vault.json".toPath()
    private var writes = 0
    private var fail = false
    private fun open() = FileVault(file, IonspinVaultCrypto(), "local", fs, harden = {
        writes++
        check(!fail) { "injected write failure" }
    }, now = { "2026-10-08T12:00:00Z" })

    private val host = Host("first", "Host", "example.com", 22, "root")

    @Test
    fun newHostAndOrderShareOneWrite() = runTest {
        initializeVaultCrypto()
        val vault = open()
        vault.createWithDataKey(IonspinVaultCrypto().newDataKey())
        val store = VaultHostStore(vault)
        writes = 0
        store.put(host)
        assertEquals(1, writes)
        fail = true
        assertFailsWith<IllegalStateException> { store.put(host.copy(id = "second")) }
        assertEquals(listOf(host), store.all())
        fail = false
        val reopened = open()
        assertEquals(UnlockResult.Success, reopened.unlockWithDataKey(vault.exportDataKey()!!))
        assertEquals(listOf(host), VaultHostStore(reopened).all())
        assertEquals(listOf(host.id), WorkspaceLayoutStore(reopened).read().hostOrder)
    }

    @Test
    fun indentedVaultBecomesCompactOnNextEdit() = runTest {
        initializeVaultCrypto()
        val vault = open()
        vault.createWithDataKey(IonspinVaultCrypto().newDataKey())
        VaultHostStore(vault).put(host)
        val key = vault.exportDataKey()!!
        vault.lock()
        val pretty = Json { prettyPrint = true }
        val tree = Json.parseToJsonElement(fs.read(file) { readUtf8() })
        fs.write(file) { writeUtf8(pretty.encodeToString(JsonElement.serializer(), tree)) }
        val oldSize = fs.metadata(file).size!!
        val writer = open()
        assertEquals(UnlockResult.Success, writer.unlockWithDataKey(key))
        val edited = host.copy(label = "Edit")
        VaultHostStore(writer).put(edited)
        assertTrue(fs.metadata(file).size!! < oldSize / 2)
        val reader = open()
        assertEquals(UnlockResult.Success, reader.unlockWithDataKey(writer.exportDataKey()!!))
        assertEquals(listOf(edited), VaultHostStore(reader).all())
    }
}
