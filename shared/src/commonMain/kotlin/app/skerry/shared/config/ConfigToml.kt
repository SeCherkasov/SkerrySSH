package app.skerry.shared.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/** A location only: configuration contents must never enter diagnostic messages. */
class ConfigError(val file: String, val line: Int) : IllegalArgumentException()

internal class ConfigRow(val fields: JsonObject, val line: Int, val lines: Map<String, Int>)

/** Deliberately limited TOML: single-line values, bare keys and record array tables only. */
internal object ConfigToml {
    private const val MAX_BYTES = 1_048_576
    private const val MAX_RECORDS = 2_000
    private const val MAX_FIELDS = 128
    private const val MAX_DEPTH = 16
    private const val MAX_VALUES = 50_000

    fun decode(file: String, text: String): List<ConfigRow> {
        if (text.length > MAX_BYTES || text.encodeToByteArray().size > MAX_BYTES) throw ConfigError(file, 1)
        validateLineEndings(file, text)
        return Decoder(file).decode(text)
    }

    private fun validateLineEndings(file: String, text: String) {
        var line = 1
        text.forEachIndexed { index, c ->
            if (c == '\r' && text.getOrNull(index + 1) != '\n') throw ConfigError(file, line)
            if (c == '\n') line++
        }
    }

    private class Decoder(val file: String) {
        private val rows = mutableListOf<ConfigRow>()
        private var fields: MutableMap<String, JsonElement>? = null
        private var locations = mutableMapOf<String, Int>()
        private var header = 0
        private var version = false
        private var ended = false
        private var number = 0
        private val budget = Budget()

        fun decode(text: String): List<ConfigRow> {
            // Avoid a list proportional to attacker-controlled line count.
            for (raw in text.lineSequence()) {
                number++
                accept(raw.trim(' ', '\t'))
            }
            if (!ended) throw ConfigError(file, number.coerceAtLeast(1))
            finish()
            return rows
        }

        private fun finish() {
            fields?.let { rows += ConfigRow(JsonObject(it), header, locations.toMap()) }
        }

        private fun accept(line: String) {
            if (line.isEmpty()) return
            if (ended) throw ConfigError(file, number)
            when {
                line == "# end" -> {
                    if (!version) throw ConfigError(file, number)
                    ended = true
                }
                line.startsWith('#') -> validateComment(line)
                line.startsWith('[') -> table(ValueParser(file, number, line, budget))
                else -> assignment(ValueParser(file, number, line, budget))
            }
        }

        private fun validateComment(line: String) {
            if (line.any { isInvalidControl(it) }) throw ConfigError(file, number)
        }

        private fun table(parser: ValueParser) {
            parser.header()
            val pending = if (fields == null) 0 else 1
            if (!version || rows.size + pending >= MAX_RECORDS) throw ConfigError(file, number)
            finish()
            fields = linkedMapOf()
            locations = linkedMapOf()
            header = number
        }

        private fun assignment(parser: ValueParser) {
            val (key, value) = parser.assignment()
            if (!version) {
                if (key != "version" || value != JsonPrimitive(1)) throw ConfigError(file, number)
                version = true
                return
            }
            val current = fields ?: throw ConfigError(file, number)
            if (key in current || current.size >= MAX_FIELDS) throw ConfigError(file, number)
            current[key] = value
            locations[key] = number
        }
    }

    fun encode(rows: List<JsonObject>): String {
        if (rows.size > MAX_RECORDS) throw ConfigError("", 1)
        val writer = Writer()
        writer.append("version = 1\n")
        rows.forEach { row ->
            writer.append("\n[[record]]\n")
            writer.fields(row)
        }
        writer.append("# end\n")
        return writer.toString()
    }

    fun preview(row: JsonObject): String = Writer().apply { fields(row) }.toString().trimEnd()

    private class Budget {
        var values = 0
        fun take(file: String, line: Int, depth: Int) {
            if (depth > MAX_DEPTH || ++values > MAX_VALUES) throw ConfigError(file, line)
        }
    }

    private class ValueParser(val file: String, val line: Int, val text: String, val budget: Budget) {
        var pos = 0
        fun fail(): Nothing = throw ConfigError(file, line)
        fun space() { while (pos < text.length && (text[pos] == ' ' || text[pos] == '\t')) pos++ }
        fun take(c: Char): Boolean {
            if (pos < text.length && text[pos] == c) { pos++; return true }
            return false
        }
        fun expect(c: Char) { if (!take(c)) fail() }
        fun end() {
            space()
            if (take('#')) {
                while (pos < text.length) {
                    val c = text[pos++]
                    if (isInvalidControl(c)) fail()
                }
            }
            if (pos != text.length) fail()
        }
        fun header() {
            if (!text.startsWith("[[record]]")) fail()
            pos = "[[record]]".length
            end()
        }
        fun key(): String {
            space()
            val start = pos
            while (pos < text.length && isKey(text[pos])) pos++
            if (start == pos) fail()
            return text.substring(start, pos)
        }
        fun assignment(): Pair<String, JsonElement> {
            val key = key()
            space(); expect('='); space()
            val value = value(0)
            end()
            return key to value
        }
        fun value(depth: Int): JsonElement {
            budget.take(file, line, depth)
            space()
            if (pos == text.length) fail()
            return when (text[pos]) {
                '"' -> JsonPrimitive(string())
                '[' -> array(depth)
                '{' -> table(depth)
                else -> scalar()
            }
        }
        fun array(depth: Int): JsonArray {
            expect('['); space()
            val result = mutableListOf<JsonElement>()
            if (take(']')) return JsonArray(result)
            while (true) {
                result += value(depth + 1)
                space()
                if (take(']')) break
                expect(','); space()
                if (take(']')) break
            }
            return JsonArray(result)
        }
        fun table(depth: Int): JsonObject {
            expect('{'); space()
            val result = linkedMapOf<String, JsonElement>()
            if (take('}')) return JsonObject(result)
            while (true) {
                val key = key()
                if (key in result || result.size >= MAX_FIELDS) fail()
                space(); expect('=')
                result[key] = value(depth + 1)
                space()
                if (take('}')) break
                expect(','); space()
            }
            return JsonObject(result)
        }
        fun scalar(): JsonPrimitive {
            val start = pos
            while (pos < text.length && text[pos] !in " \t,]}#") pos++
            val token = text.substring(start, pos)
            return when (token) {
                "true" -> JsonPrimitive(true)
                "false" -> JsonPrimitive(false)
                else -> {
                    if (!isInteger(token)) fail()
                    JsonPrimitive(token.toLongOrNull() ?: fail())
                }
            }
        }
        fun string(): String {
            expect('"')
            val result = StringBuilder()
            while (pos < text.length) {
                val c = text[pos++]
                if (c == '"') return result.toString()
                if (c == '\\') escape(result) else literal(result, c)
            }
            fail()
        }
        private fun escape(result: StringBuilder) {
            if (pos == text.length) fail()
            when (val escape = text[pos++]) {
                '"', '\\' -> result.append(escape)
                'b' -> result.append('\b')
                't' -> result.append('\t')
                'n' -> result.append('\n')
                'f' -> result.append('\u000c')
                'r' -> result.append('\r')
                'u' -> unicode(result, 4)
                'U' -> unicode(result, 8)
                else -> fail()
            }
        }
        private fun literal(result: StringBuilder, c: Char) {
            if (isInvalidControl(c)) fail()
            when {
                c.isHighSurrogate() -> {
                    if (pos == text.length || !text[pos].isLowSurrogate()) fail()
                    result.append(c).append(text[pos++])
                }
                c.isLowSurrogate() -> fail()
                else -> result.append(c)
            }
        }
        fun unicode(result: StringBuilder, digits: Int) {
            if (text.length - pos < digits) fail()
            var code = 0L
            repeat(digits) {
                val digit = text[pos++]
                if (digit !in "0123456789abcdefABCDEF") fail()
                code = code * 16 + digit.digitToInt(16)
            }
            if (code > 0x10ffff || code in 0xd800L..0xdfffL) fail()
            if (code <= 0xffff) result.append(code.toInt().toChar()) else {
                val supplementary = code.toInt() - 0x10000
                result.append((0xd800 + (supplementary shr 10)).toChar())
                result.append((0xdc00 + (supplementary and 0x3ff)).toChar())
            }
        }
    }

    private class Writer {
        private val out = StringBuilder()
        private var bytes = 0
        private val budget = Budget().apply { values = 1 }
        fun append(value: String) {
            if (value.length > MAX_BYTES || bytes + value.length > MAX_BYTES) throw ConfigError("", 1)
            bytes += value.encodeToByteArray().size
            if (bytes > MAX_BYTES) throw ConfigError("", 1)
            out.append(value)
        }
        fun appendChar(value: Char) {
            bytes += when {
                value.code < 0x80 -> 1
                value.code < 0x800 -> 2
                else -> 3
            }
            if (bytes > MAX_BYTES) throw ConfigError("", 1)
            out.append(value)
        }
        fun fields(row: JsonObject) {
            if (row.size > MAX_FIELDS) throw ConfigError("", 1)
            row.keys.sorted().forEach { key ->
                key(key)
                append(" = ")
                value(row.getValue(key), 0)
                append("\n")
            }
        }
        fun key(key: String) {
            if (key.isEmpty() || key.any { !isKey(it) }) throw ConfigError("", 1)
            append(key)
        }
        fun value(value: JsonElement, depth: Int) {
            budget.take("", 1, depth)
            when (value) {
                JsonNull -> throw ConfigError("", 1)
                is JsonObject -> {
                    if (value.size > MAX_FIELDS) throw ConfigError("", 1)
                    append("{")
                    value.keys.sorted().forEachIndexed { index, key ->
                        if (index > 0) append(", ")
                        key(key); append(" = "); value(value.getValue(key), depth + 1)
                    }
                    append("}")
                }
                is JsonArray -> {
                    append("[")
                    value.forEachIndexed { index, item ->
                        if (index > 0) append(", ")
                        value(item, depth + 1)
                    }
                    append("]")
                }
                is JsonPrimitive -> when {
                    value.isString -> string(value.content)
                    value.booleanOrNull != null -> append(value.content)
                    value.longOrNull != null && isInteger(value.content) -> append(value.content)
                    else -> throw ConfigError("", 1)
                }
            }
        }
        fun string(value: String) {
            append("\"")
            var index = 0
            while (index < value.length) {
                val c = value[index++]
                if (c.isHighSurrogate()) {
                    if (index == value.length || !value[index].isLowSurrogate()) throw ConfigError("", 1)
                    append("$c${value[index++]}")
                } else {
                    character(c)
                }
            }
            append("\"")
        }
        private fun character(c: Char) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\t' -> append("\\t")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> when {
                    c.code < 0x20 || c.code == 0x7f -> append("\\u" + c.code.toString(16).padStart(4, '0'))
                    c.isLowSurrogate() -> throw ConfigError("", 1)
                    else -> appendChar(c)
                }
            }
        }
        override fun toString(): String = out.toString()
    }

    private fun isInvalidControl(c: Char): Boolean = c.code < 0x20 && c != '\t' || c.code == 0x7f

    private fun isKey(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-'

    private fun isInteger(token: String): Boolean {
        val digits = if (token.startsWith('-') || token.startsWith('+')) token.substring(1) else token
        return digits.isNotEmpty() && digits.all { it in '0'..'9' } && (digits.length == 1 || digits[0] != '0')
    }
}
