package app.skerry.shared.config

import app.skerry.shared.ai.SecretRedactor
import app.skerry.shared.host.Host
import app.skerry.shared.runbook.Runbook
import app.skerry.shared.runbook.isRunnable
import app.skerry.shared.snippet.Snippet
import app.skerry.shared.ssh.ConnectionType
import app.skerry.shared.tag.normalizeTags
import app.skerry.shared.text.normalizeGroup
import app.skerry.shared.text.stripInvisible
import app.skerry.shared.tunnel.Tunnel
import app.skerry.shared.tunnel.TunnelDirection
import app.skerry.shared.vault.LibraryOrder
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.VaultRecord
import app.skerry.shared.vault.WorkspaceLayout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val identifier = Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")

internal fun validateConfig(items: Map<String, Entry>, records: Map<String, VaultRecord>) {
    for (item in items.values) with(item) {
        checkField("id", identifier.matches(id))
        // Json can coerce quoted numerics and the legacy step decoder accepts unknown kinds.
        // Match every supplied value against the typed representation, recursively.
        for ((key, value) in row.fields) checkField(key, value.matchesValue(fields[key]) && !value.hasSecret())
        (fields["label"] as? JsonPrimitive)?.let { checkField("label", it.content.isLabel()) }
        when (val value = model) {
            is Host -> {
                checkHost(value, items)
                checkCredentials(value, records)
            }
            is Tunnel -> checkTunnel(value, items)
            is Snippet -> {
                checkField("command", value.command.isNotBlank())
                checkLabels(value.group, value.tags)
            }
            is Runbook -> checkRunbook(value)
            is WorkspaceLayout -> {
                checkOrder("hostOrder", value.hostOrder, Section.Hosts, items)
                checkField("groups", value.groups.all { it.isLabel() })
                checkField("remoteDesktopGroups", value.remoteDesktopGroups.all { it.isLabel() })
            }
            is LibraryOrder -> {
                checkOrder("snippets", value.snippets, Section.Snippets, items)
                checkOrder("runbooks", value.runbooks, Section.Runbooks, items)
            }
        }
    }
}

private fun Entry.checkCredentials(value: Host, records: Map<String, VaultRecord>) {
    fun credential(id: String) = identifier.matches(id) &&
        records[id]?.let { !it.deleted && it.type == RecordType.CREDENTIAL } == true
    checkField("credentialId", value.credentialId?.let(::credential) != false)
    checkField("agentKeyIds", value.agentKeyIds.all(::credential) &&
        (!value.agentForwarding || value.agentKeyIds.isNotEmpty()))
}

private fun Entry.checkRunbook(value: Runbook) {
    checkLabels(value.group, value.tags)
    checkField("policy", value.policy.watchdogMinutes >= 0)
    checkField("steps", value.steps.map { it.id }.distinct().size == value.steps.size &&
        value.steps.all { identifier.matches(it.id) && it.isRunnable })
}

private fun Entry.checkTunnel(value: Tunnel, items: Map<String, Entry>) {
    checkField("hostId", (items[value.hostId]?.model as? Host)?.connectionType == ConnectionType.SSH)
    checkField("bindHost", value.bindHost.isLabel())
    checkField("bindPort", value.bindPort in 0..65535)
    val dynamic = value.direction == TunnelDirection.Dynamic
    checkField("destHost", if (dynamic) value.destHost == null else value.destHost?.isLabel() == true)
    checkField("destPort", if (dynamic) value.destPort == null else (value.destPort ?: 0) in 1..65535)
}

private fun Entry.checkOrder(field: String, order: List<String>, section: Section, items: Map<String, Entry>) {
    val expected = items.values.filter { it.section == section }.map { it.id }.toSet()
    checkField(field, order.size == expected.size && order.toSet() == expected)
}

private fun Entry.checkLabels(group: String?, tags: List<String>) {
    checkField("tags", normalizeTags(tags) == tags)
    checkField("group", normalizeGroup(group) == group)
}

private fun Entry.checkHost(host: Host, items: Map<String, Entry>) {
    checkLabels(host.group, host.tags)
    val type = host.connectionType
    checkField("address", (type == ConnectionType.LOCAL && host.address.isEmpty()) || host.address.isLabel())
    checkField("username", stripInvisible(host.username) == host.username)
    checkField("port", when (type) {
        ConnectionType.LOCAL -> host.port >= 0
        ConnectionType.SERIAL -> host.port > 0
        else -> host.port in 1..65535
    })
    checkField("container", if (type == ConnectionType.CONTAINER) host.container?.isComplete == true else host.container == null)
    checkField("rdp", host.rdp == null || type == ConnectionType.RDP)
    checkField("keepAliveSeconds", host.keepAliveSeconds >= 0)
    checkField("jumpViaShell", !host.jumpViaShell || (type == ConnectionType.SSH && host.jumpHostId != null))
    var next = host.jumpHostId
    val seen = mutableSetOf(host.id)
    while (next != null) {
        val jump = items[next]?.model as? Host
        checkField("jumpHostId", jump?.connectionType == ConnectionType.SSH && seen.add(next))
        next = jump?.jumpHostId
    }
}

private fun String.isLabel() = isNotBlank() && stripInvisible(this) == this

private fun JsonElement.matchesValue(actual: JsonElement?): Boolean = when (this) {
    is JsonObject -> actual is JsonObject && all { (key, value) -> value.matchesValue(actual[key]) }
    is JsonArray -> actual is JsonArray && size == actual.size && indices.all { this[it].matchesValue(actual[it]) }
    is JsonPrimitive -> this == actual
}

private fun JsonElement.hasSecret(): Boolean = when (this) {
    is JsonObject -> values.any { it.hasSecret() }
    is JsonArray -> any { it.hasSecret() }
    is JsonPrimitive -> isString && SecretRedactor.containsExplicitSecret(content)
}
