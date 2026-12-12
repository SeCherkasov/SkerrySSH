package app.skerry.shared.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ConfigTomlTest {
    @Test
    fun roundTripsNestedValuesAndEscapedTextDeterministically() {
        val row = JsonObject(mapOf(
            "text" to JsonPrimitive("\"\\\n\r\t\b\u000c Привет 你好 😀 # end"),
            "enabled" to JsonPrimitive(true),
            "port" to JsonPrimitive(-22),
            "steps" to JsonArray(listOf(JsonObject(mapOf("command" to JsonPrimitive("echo hi"))))),
        ))
        val encoded = ConfigToml.encode(listOf(row))
        assertEquals(listOf(row), ConfigToml.decode("hosts.toml", encoded).map { it.fields })
        assertEquals(encoded, ConfigToml.encode(listOf(JsonObject(row.entries.reversed().associate { it.toPair() }))))
        assertEquals(true, encoded.endsWith("# end\n"))
    }

    @Test
    fun tracksTableAndFieldLinesWithCommentsAndCrLf() {
        val rows = ConfigToml.decode("hosts.toml", "# comment\r\nversion = 1 # schema\r\n\r\n[[record]]\r\nid = \"abc\" # hi\r\n# end\r\n")
        assertEquals(4, rows.single().line)
        assertEquals(mapOf("id" to 5), rows.single().lines)
    }

    @Test
    fun rejectsMalformedValuesWithoutLeakingContents() {
        val values = listOf(
            "\"secret\\q\"", "\"secret\\uD800\"", "\"secret\\U00110000\"",
            "\"secret\u0001\"", "\"unterminated", "null", "1.5", "01", "9223372036854775808",
            "[1,,2]", "{ a = 1, a = 2 }", "{ a = 1, }", "[1] junk", "'literal'",
        )
        for (value in values) {
            val error = assertFailsWith<ConfigError> {
                ConfigToml.decode("hosts.toml", "version = 1\n[[record]]\nid = $value\n# end\n")
            }
            assertEquals("hosts.toml", error.file)
            assertEquals(3, error.line)
            assertNull(error.message)
            assertNull(error.cause)
        }
    }

    @Test
    fun rejectsDuplicateAndUnexpectedStructureAtOffendingLine() {
        val cases = listOf(
            "version = 2\n# end\n" to 1,
            "[[record]]\n# end\n" to 1,
            "version = 1\nid = 2\n# end\n" to 2,
            "version = 1\nversion = 1\n# end\n" to 2,
            "version = 1\n[[record]]\nid = 1\nid = 2\n# end\n" to 4,
            "version = 1\n[[other]]\n# end\n" to 2,
            "version = 1\n# end\n[[record]]\n" to 3,
            "version = 1\n[[record]]\nid = 1\n" to 4,
        )
        for ((text, line) in cases) {
            assertEquals(line, assertFailsWith<ConfigError> { ConfigToml.decode("hosts.toml", text) }.line)
        }
    }

    @Test
    fun decodesUnicodeEscapesAndTrailingArrayComma() {
        val row = ConfigToml.decode("x", "version = 1\n[[record]]\nname = \"\\u0410\\U0001F600\"\nlist = [true, false,]\n# end").single()
        assertEquals(JsonPrimitive("А😀"), row.fields["name"])
        assertEquals(JsonArray(listOf(JsonPrimitive(true), JsonPrimitive(false))), row.fields["list"])
    }

    @Test
    fun rejectsBareCarriageReturnsAndNonAsciiEscapeDigits() {
        val invalid = listOf(
            "version = 1\r# end\n" to 1,
            "version = 1\n[[record]]\rname = \"x\"\n# end\n" to 2,
            "version = 1\n[[record]]\nname = \"\\u٠٠٤١\"\n# end\n" to 3,
            "version = 1\n[[record]]\nname = \"\\U٠٠٠٠٠٠٤١\"\n# end\n" to 3,
        )
        for ((text, line) in invalid) {
            assertEquals(line, assertFailsWith<ConfigError> { ConfigToml.decode("x", text) }.line)
        }
    }

    @Test
    fun boundsFieldAndValueCountsAndRejectsUnsupportedOutput() {
        val fields = (1..129).joinToString("\n") { "field$it = true" }
        assertFailsWith<ConfigError> {
            ConfigToml.decode("x", "version = 1\n[[record]]\n$fields\n# end\n")
        }
        val values = List(50_001) { "0" }.joinToString(",")
        assertFailsWith<ConfigError> {
            ConfigToml.decode("x", "version = 1\n[[record]]\nitems = [$values]\n# end\n")
        }
        for (value in listOf(JsonNull, JsonPrimitive(1.5), JsonPrimitive("\uD800"))) {
            assertFailsWith<ConfigError> {
                ConfigToml.encode(listOf(JsonObject(mapOf("value" to value))))
            }
        }
    }

    @Test
    fun boundsBytesRecordsAndNesting() {
        assertFailsWith<ConfigError> { ConfigToml.decode("x", "#".repeat(1_048_577)) }
        assertFailsWith<ConfigError> { ConfigToml.decode("x", "#" + "界".repeat(350_000)) }
        assertFailsWith<ConfigError> {
            ConfigToml.decode("x", "version = 1\n" + "[[record]]\n".repeat(2001) + "# end\n")
        }
        assertFailsWith<ConfigError> {
            ConfigToml.decode("x", "version = 1\n[[record]]\nx = " + "[".repeat(100) + "0" + "]".repeat(100) + "\n# end\n")
        }
        assertEquals(emptyList(), ConfigToml.decode("x", ConfigToml.encode(emptyList())))
    }
}
