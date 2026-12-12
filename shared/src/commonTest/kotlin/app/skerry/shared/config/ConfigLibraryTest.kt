package app.skerry.shared.config

import app.skerry.shared.host.Host
import app.skerry.shared.host.VaultHostStore
import app.skerry.shared.rdp.RdpSpec
import app.skerry.shared.ssh.ConnectionType
import app.skerry.shared.runbook.Runbook
import app.skerry.shared.runbook.RunbookStep
import app.skerry.shared.runbook.VaultRunbookStore
import app.skerry.shared.snippet.Snippet
import app.skerry.shared.snippet.VaultSnippetStore
import app.skerry.shared.tunnel.Tunnel
import app.skerry.shared.tunnel.TunnelDirection
import app.skerry.shared.tunnel.VaultTunnelStore
import app.skerry.shared.vault.FakeVault
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.WorkspaceLayoutStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfigLibraryTest {
    private val source = FakeVault()
    private val library = ConfigLibrary(source)
    private val target = FakeVault()
    private val destination = ConfigLibrary(target)
    private val host = Host("h", "Demo", "example.org", username = "me", credentialId = "key",
        group = "Servers", tags = listOf("prod"), agentForwarding = true, agentKeyIds = listOf("key"))

    init {
        source.put("key", RecordType.CREDENTIAL, "never-export".encodeToByteArray())
        VaultHostStore(source).put(host)
        WorkspaceLayoutStore(source).updateGroups(listOf("Servers", "Empty"), listOf("Desktop"))
        VaultTunnelStore(source).put(Tunnel("t", "Web", "h", TunnelDirection.Dynamic, bindPort = 0, autostart = true))
        VaultSnippetStore(source).apply {
            put(Snippet("z", "First", "echo 1\necho 2"))
            put(Snippet("a", "Second", "ls", group = "Inspect"))
        }
        VaultRunbookStore(source).put(Runbook("r", "Check", steps = listOf(
            RunbookStep.Command("cmd", command = "ls", confirm = false),
            RunbookStep.Transfer("send", localPath = "/tmp/a", remotePath = "/tmp/b"),
        )))
    }

    @Test
    fun roundTripPreservesOrderGroupsReferencesAndCommandsWithoutReadingSecrets() {
        source.unreadable += "key"
        val files = library.export()
        assertFalse(files.values.any { "never-export" in it })
        assertTrue("key" in files.getValue("hosts.toml"))
        assertFailsWith<ConfigError> { destination.preview(files) }
        target.put("key", RecordType.CREDENTIAL, byteArrayOf(1))
        val preview = destination.preview(files)
        assertTrue(preview.changes.all { it.before == null })
        assertEquals(1, target.records().size)
        preview.apply()
        assertEquals(files, destination.export())
        assertEquals(listOf("z", "a"), VaultSnippetStore(target).all().map { it.id })
        assertEquals(host, VaultHostStore(target).all().single())
        assertTrue(destination.preview(files).changes.isEmpty())
        assertEquals(0, source.readsOutsideTransaction)
    }

    @Test
    fun changesAndRemovalsArePinnedToTheReviewedSnapshot() {
        val files = library.export().toMutableMap()
        VaultHostStore(source).put(host.copy(label = "Changed"))
        VaultSnippetStore(source).put(Snippet("extra", "Extra", "pwd"))
        val plan = library.preview(files)
        assertTrue(plan.changes.any { it.id == "extra" && it.after == null })
        assertTrue(plan.changes.any { it.id == "h" && it.before != null && it.after != null })
        val change = plan.changes.single { it.id == "h" }
        assertTrue("label = \"Changed\"" in change.before.orEmpty())
        assertTrue("label = \"Demo\"" in change.after.orEmpty())
        assertTrue("address = \"example.org\"" in change.after.orEmpty())
        assertFalse("vncQuality" in change.after.orEmpty())
        files.clear()
        plan.apply()
        assertEquals(host, VaultHostStore(source).all().single())
        assertTrue(source.records().single { it.id == "extra" }.deleted)
        val stale = library.preview(destination.export())
        VaultHostStore(source).put(host.copy(label = "Concurrent"))
        assertFailsWith<IllegalStateException> { stale.apply() }
        assertEquals("Concurrent", VaultHostStore(source).all().single().label)
    }

    @Test
    fun invalidFieldsAndReferencesReportTheirLineWithoutEchoingInput() {
        val files = library.export()
        val hosts = files.getValue("hosts.toml")
        for (field in listOf("port = 65536", "port = \"22\"", "password = \"secret\"", "jumpHostId = \"h\"",
            "credentialId = \"missing\"", "id = \"key\"", "tags = [\"Prod\"]")) {
            val name = field.substringBefore(" =")
            val edited = hosts.lines().filterNot { it.startsWith("$name =") }.joinToString("\n")
                .replace("# end", "$field\n# end")
            val error = assertFailsWith<ConfigError> { library.preview(files + ("hosts.toml" to edited)) }
            assertEquals("hosts.toml", error.file)
            assertEquals(edited.lines().indexOf(field) + 1, error.line, field)
            assertFalse(error.toString().contains("secret"))
        }
        assertFailsWith<ConfigError> { library.preview(files - "hosts.toml") }
    }

    @Test
    fun refuseUnreadableDataAndInlineSecrets() {
        source.unreadable += "h"
        assertFailsWith<IllegalStateException> { library.export() }
        source.unreadable.clear()
        VaultSnippetStore(source).put(Snippet("x", "Oops", "export PASSWORD=hidden"))
        assertFailsWith<ConfigError> { library.export() }
    }

    @Test
    fun keepsRdpRoutingAndVaultPlaceholdersWithoutResolvingThem() {
        val rdp = Host("rdp", "Farm", "example.org", 3389, "user", connectionType = ConnectionType.RDP,
            rdp = RdpSpec(loadBalanceInfo = "tsv://MS Terminal Services Plugin.1.Collection", wallpaper = false))
        VaultHostStore(source).put(rdp)
        val command = "export PASSWORD=\${{vault:db}}"
        VaultSnippetStore(source).put(Snippet("ref", "Access", command))
        val files = library.export()
        assertTrue(command in files.getValue("snippets.toml"))
        target.put("key", RecordType.CREDENTIAL, byteArrayOf(1))
        destination.preview(files).apply()
        assertEquals(rdp, VaultHostStore(target).all().first { it.id == "rdp" })
        assertEquals(files, destination.export())
    }

    @Test
    fun rejectsWrongStepKindsDanglingTunnelsAndTypeChanges() {
        val files = library.export()
        fun reject(name: String, from: String, to: String) {
            val text = files.getValue(name)
            assertTrue(from in text)
            val bad = text.replace(from, to)
            val error = assertFailsWith<ConfigError> { library.preview(files + (name to bad)) }
            assertEquals(name, error.file)
            assertEquals(bad.lines().indexOfFirst { to in it } + 1, error.line)
        }
        reject("runbooks.toml", "kind = \"command\"", "kind = \"future\"")
        reject("tunnels.toml", "hostId = \"h\"", "hostId = \"gone\"")
        reject("snippets.toml", "id = \"z\"", "id = \"t\"")
        reject("hosts.toml", "connectionType = \"SSH\"", "connectionType = \"BAD\"")
    }
}
