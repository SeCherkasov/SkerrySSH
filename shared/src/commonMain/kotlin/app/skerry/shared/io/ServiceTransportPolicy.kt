package app.skerry.shared.io

/** Shared URL policy for endpoints that receive account tokens, pairing material or AI prompts. */
object ServiceTransportPolicy {
    /** TLS is required outside explicitly named loopback endpoints; no DNS lookup grants an exception. */
    fun allowsHttp(url: String): Boolean = allows(url, "https", "http")

    fun allowsWebSocket(url: String): Boolean = allows(url, "wss", "ws")

    private fun allows(url: String, secureScheme: String, clearScheme: String): Boolean {
        if (url.any { it <= ' ' || it == '\\' || it.code == 127 }) return false
        val scheme = url.substringBefore("://", "").lowercase()
        if (scheme != secureScheme && scheme != clearScheme) return false
        val authority = url.substringAfter("://").takeWhile { it !in "/?#" }
        val host = parseHost(authority) ?: return false
        return scheme == secureScheme || host in LOOPBACK_HOSTS
    }

    private fun parseHost(authority: String): String? {
        if (authority.startsWith('[')) {
            val end = authority.indexOf(']')
            if (end < 0 || !validPortSuffix(authority.substring(end + 1))) return null
            val literal = authority.substring(1, end).lowercase()
            return literal.takeIf { ':' in it && it.all { c -> c in "0123456789abcdef:." } }
        }
        val host = authority.substringBefore(':')
        if (!validPortSuffix(authority.substring(host.length))) return null
        return host.lowercase().takeIf { it.split('.').all(::validLabel) }
    }

    private fun validLabel(label: String): Boolean {
        if (label.isEmpty() || label.first() == '-' || label.last() == '-') return false
        return label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
    }

    private fun validPortSuffix(suffix: String): Boolean {
        if (suffix.isEmpty()) return true
        if (!suffix.startsWith(':')) return false
        val port = suffix.drop(1)
        if (port.any { it !in '0'..'9' }) return false
        return (port.toIntOrNull() ?: return false) in 1..65535
    }

    private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "0:0:0:0:0:0:0:1")
}
