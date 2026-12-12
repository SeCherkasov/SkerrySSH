package app.skerry.shared.config

import app.skerry.shared.host.Host
import app.skerry.shared.runbook.Runbook
import app.skerry.shared.snippet.Snippet
import app.skerry.shared.tunnel.Tunnel
import app.skerry.shared.vault.LibraryOrder
import app.skerry.shared.vault.LibraryOrderStore
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultRecord
import app.skerry.shared.vault.VaultWrite
import app.skerry.shared.vault.WorkspaceLayout
import app.skerry.shared.vault.WorkspaceLayoutStore
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** Only these payloads can cross the directory boundary. No vault envelope or credential codec. */
internal enum class Section(
    val file: String,
    val type: RecordType,
    val serializer: KSerializer<out Any>,
    val singleton: String? = null,
) {
    Hosts("hosts.toml", RecordType.HOST, Host.serializer()),
    Tunnels("tunnels.toml", RecordType.TUNNEL, Tunnel.serializer()),
    Snippets("snippets.toml", RecordType.SNIPPET, Snippet.serializer()),
    Runbooks("runbooks.toml", RecordType.RUNBOOK, Runbook.serializer()),
    Layout("layout.toml", RecordType.GROUP, WorkspaceLayout.serializer(), WorkspaceLayoutStore.LAYOUT_ID),
    Order("order.toml", RecordType.LIBRARY_ORDER, LibraryOrder.serializer(), LibraryOrderStore.ORDER_ID);

    fun read(row: ConfigRow): Entry = readTyped(serializer, row)

    private fun <T : Any> readTyped(codec: KSerializer<T>, row: ConfigRow): Entry {
        val value = try {
            json.decodeFromJsonElement(codec, row.fields)
        } catch (_: IllegalArgumentException) {
            // Recover only the field location. Never surface decoder text, which includes input.
            val field = row.lines.keys.firstOrNull { key ->
                !codec.descriptor.acceptsField(key, row.fields.getValue(key))
            }
            throw ConfigError(file, row.lines[field] ?: row.line)
        }
        val fields = json.encodeToJsonElement(codec, value).jsonObject
        val id = singleton ?: (fields["id"] as JsonPrimitive).content
        return Entry(this, id, fields, value, row)
    }
}

private fun SerialDescriptor.acceptsField(key: String, value: JsonElement): Boolean {
    val index = getElementIndex(key)
    if (index < 0) return false
    return getElementDescriptor(index).accepts(value)
}

private fun SerialDescriptor.accepts(value: JsonElement): Boolean =
    when (kind) {
        SerialKind.ENUM -> value is JsonPrimitive && value.content in elementNames
        PrimitiveKind.INT -> value is JsonPrimitive && value.intOrNull != null
        PrimitiveKind.BOOLEAN -> value is JsonPrimitive && value.content in setOf("true", "false")
        PrimitiveKind.STRING -> value is JsonPrimitive && value.isString
        StructureKind.CLASS -> value is JsonObject && value.all { (k, v) -> acceptsField(k, v) }
        StructureKind.LIST -> value is JsonArray && value.all { getElementDescriptor(0).accepts(it) }
        else -> true
    }

private val json = Json { encodeDefaults = true; explicitNulls = false }

internal class Entry(
    val section: Section,
    val id: String,
    val fields: JsonObject,
    val model: Any,
    val row: ConfigRow,
) {
    fun checkField(name: String, valid: Boolean) {
        if (!valid) throw ConfigError(section.file, row.lines[name] ?: row.line)
    }
}

// Keep the target and its credentials visible even if only one field changed.
private val contextFields = setOf("label", "address", "port", "username", "connectionType", "credentialId",
    "jumpHostId", "agentKeyIds", "hostId", "autostart")

private fun Entry.reviewText(other: Entry?): String {
    if (other == null) return ConfigToml.preview(fields)
    val changed = (fields.keys + other.fields.keys).filter { fields[it] != other.fields[it] }
    val lines = (changed.sorted() + contextFields.filter { it in fields }).distinct()
    // A field absent on this side is explicitly marked, including clearing a credential or jump.
    val shown = lines.mapNotNull { name -> fields[name]?.let { name to it } }.toMap()
    val missing = lines.filterNot { it in fields }.map { "$it = —" }
    return (missing + ConfigToml.preview(JsonObject(shown))).joinToString("\n").trimEnd()
}

class ConfigChange internal constructor(val file: String, val id: String, val before: String?, val after: String?)

/** The reviewed vault state no longer matches; build and review a fresh preview before applying. */
class ConfigPreviewStaleException : IllegalStateException("Configuration preview is stale")

class ConfigPreview internal constructor(val changes: List<ConfigChange>, private val commit: () -> Unit) {
    fun apply() = commit()
}

private class Snapshot(val revision: Long, val records: Map<String, VaultRecord>, val items: Map<String, Entry>)

/** Use off the UI thread. The preview owns its parsed data, never a path that can change under it. */
class ConfigLibrary(private val vault: Vault) {
    companion object {
        val files: List<String> = Section.entries.map { it.file }
        const val MAX_FILE_BYTES = 1_048_576
    }

    private fun snapshot(): Snapshot = vault.transaction {
        check(vault.isUnlocked)
        val all = vault.records()
        val records = all.associateBy { it.id }
        check(records.size == all.size)
        val entries = mutableMapOf<String, Entry>()
        for (record in all) {
            if (record.deleted) continue
            val section = Section.entries.firstOrNull {
                it.type == record.type && (it.singleton == null || it.singleton == record.id)
            } ?: continue
            val payload = checkNotNull(vault.openPayload(record.id))
            val fields = try {
                json.parseToJsonElement(payload.decodeToString(throwOnInvalidSequence = true)).jsonObject
            } finally {
                payload.fill(0)
            }
            val item = section.read(ConfigRow(fields, 1, emptyMap()))
            check(item.id == record.id)
            entries[item.id] = item
        }
        // Older vaults have no order singleton. Materialize the visible fallback order before
        // sorting the files by stable id, so importing into a fresh vault keeps the same UI order.
        fun order(section: Section, stored: List<String>): List<String> {
            val ids = entries.values.filter { it.section == section }.map { it.id }.toSet()
            return (stored.filter { it in ids } + ids).distinct()
        }
        val layout = entries[WorkspaceLayoutStore.LAYOUT_ID]?.model as? WorkspaceLayout ?: WorkspaceLayout()
        val library = entries[LibraryOrderStore.ORDER_ID]?.model as? LibraryOrder ?: LibraryOrder()
        fun singleton(section: Section, fields: JsonObject) {
            entries[checkNotNull(section.singleton)] = section.read(ConfigRow(fields, 1, emptyMap()))
        }
        singleton(Section.Layout, json.encodeToJsonElement(WorkspaceLayout.serializer(),
            layout.copy(hostOrder = order(Section.Hosts, layout.hostOrder))).jsonObject)
        singleton(Section.Order, json.encodeToJsonElement(LibraryOrder.serializer(), library.copy(
            snippets = order(Section.Snippets, library.snippets), runbooks = order(Section.Runbooks, library.runbooks),
        )).jsonObject)
        Snapshot(vault.revision, records, entries)
    }

    fun export(): Map<String, String> {
        val current = snapshot()
        val result = Section.entries.associate { section ->
            val rows = current.items.values.filter { it.section == section }.sortedBy { it.id }.map { it.fields }
            section.file to ConfigToml.encode(rows)
        }
        // Never produce a directory that this version would reject or silently truncate on return.
        parse(result, current.records)
        return result
    }

    private fun parse(files: Map<String, String>, records: Map<String, VaultRecord>): Map<String, Entry> {
        val entries = mutableMapOf<String, Entry>()
        for (section in Section.entries) {
            val file = section.file
            val rows = ConfigToml.decode(file, files[file] ?: throw ConfigError(file, 1))
            if (section.singleton != null && rows.size != 1) throw ConfigError(file, 1)
            for (row in rows) {
                val entry = section.read(row)
                val existing = records[entry.id]
                entry.checkField("id", existing == null || existing.type == section.type)
                entry.checkField("id", entries.put(entry.id, entry) == null)
            }
        }
        validateConfig(entries, records)
        return entries
    }

    fun preview(files: Map<String, String>): ConfigPreview {
        val current = snapshot()
        val desired = parse(files, current.records)
        val ids = (current.items.keys + desired.keys).sorted().filter {
            current.items[it]?.fields != desired[it]?.fields
        }
        val changes = ids.map { id ->
            val old = current.items[id]?.takeIf { current.records[id]?.deleted == false }
            val new = desired[id]
            ConfigChange((new ?: checkNotNull(old)).section.file, id, old?.reviewText(new), new?.reviewText(old))
        }
        return ConfigPreview(changes) {
            vault.transaction {
                if (!vault.isUnlocked || vault.revision != current.revision) throw ConfigPreviewStaleException()
                // Also protects Vault implementations without a revision counter.
                if (vault.records().associateBy { it.id } != current.records) throw ConfigPreviewStaleException()
                val writes = mutableListOf<VaultWrite>()
                try {
                    for (id in ids) {
                        val item = desired[id]
                        val type = (item ?: current.items.getValue(id)).section.type
                        val payload = item?.fields?.toString()?.encodeToByteArray() ?: byteArrayOf()
                        writes += VaultWrite(id, type, payload, deleted = item == null)
                    }
                    if (writes.isNotEmpty()) vault.putAll(writes)
                } finally {
                    writes.forEach { it.payload.fill(0) }
                }
            }
        }
    }
}
