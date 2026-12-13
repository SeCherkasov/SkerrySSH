package app.skerry.sync.wire

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalSerializationApi::class)
class WireCompatibilityTest {
    // Same settings as configureServer (server/Plugins.kt) and KtorSyncClient.syncClientConfig:
    // unknown additions are accepted, defaults omitted, and explicit nulls retained.
    private val json = Json { ignoreUnknownKeys = true }
    private val fixtures = requireNotNull(javaClass.getResourceAsStream("/compatibility/wire.json")) {
        "Missing synthetic compatibility fixtures"
    }.bufferedReader().use { json.parseToJsonElement(it.readText()).jsonObject }

    @Test
    fun `older registration omits platform without inventing one`() {
        val request = decode<RegisterRequest>("register-legacy")
        assertNull(request.platform)
        assertEquals("BgcI/Q==", request.wrappedDataKey)
        assertEncoding("register-legacy", request)
    }

    @Test
    fun `older login defaults reactivation to false`() {
        val response = decode<VerifyResponse>("verify-legacy")
        assertFalse(response.reactivated)
        assertEncoding("verify-legacy", response)
    }

    @Test
    fun `current login retains reactivation`() {
        val response = decode<VerifyResponse>("verify-current")
        assertTrue(response.reactivated)
        assertEncoding("verify-current", response)
    }

    @Test
    fun `older account summary defaults server version but requires explicit last seen`() {
        val response = decode<AccountSummaryResponse>("summary-legacy")
        assertEquals("", response.serverVersion)
        assertNull(response.lastSeenAt)
        assertEquals(9_007_199_254_740_993L, response.syncSeq)
        assertEncoding("summary-legacy", response)
    }

    @Test
    fun `older account and team deltas default compaction to empty`() {
        // Both /vault/records and /teams/{id}/records use this exact contract.
        val response = decode<RecordsResponse>("records-legacy")
        assertEquals(emptyList(), response.compactedIds)
        assertEquals(9_007_199_254_740_993L, response.cursor)
        assertEquals(3L, response.records.single().version)
        assertEquals("AAEC+/8=", response.records.single().blob)
        assertEncoding("records-legacy", response)
    }

    @Test
    fun `current delta retains tombstones compaction and independent cursor`() {
        val response = decode<RecordsResponse>("records-current")
        assertTrue(response.records.single().deleted)
        assertEquals(listOf("fixture-compacted"), response.compactedIds)
        assertEquals(9_007_199_254_740_993L, response.cursor)
        assertEncoding("records-current", response)
    }

    @Test
    fun `empty snapshot retains zero cursor and omits default compaction`() {
        val response = decode<RecordsResponse>("records-empty")
        assertEquals(RecordsResponse(emptyList(), 0), response)
        assertEncoding("records-empty", response)
    }

    @Test
    fun `push contracts use the same record fields without a compaction field`() {
        val delta = fixture("records-current")
        val response = JsonObject(delta - "compactedIds")
        val pushResponse = json.decodeFromString<PushResponse>(response.toString())
        assertEquals(9_007_199_254_740_993L, pushResponse.cursor)
        assertEquals(response, json.parseToJsonElement(json.encodeToString(pushResponse)))
        val request = JsonObject(mapOf("records" to delta.getValue("records")))
        val pushRequest = json.decodeFromString<PushRequest>(request.toString())
        assertEquals(pushResponse.records, pushRequest.records)
        assertEquals(request, json.parseToJsonElement(json.encodeToString(pushRequest)))
    }

    @Test
    fun `older team metadata retains pre rotation defaults`() {
        val team = decode<TeamDto>("team-legacy")
        assertNull(team.envelope)
        assertEquals(0L, team.keyEpoch)
        assertNull(team.keyEnvelope)
        assertEncoding("team-legacy", team)
        val member = decode<TeamMemberDto>("member-legacy")
        assertNull(member.lastSeenAt)
        assertNull(member.devices)
        assertEncoding("member-legacy", member)
        assertEquals(TeamScopeDto("fixture-scope"), decode<TeamScopeDto>("scope-legacy"))
    }

    @Test
    fun `current team key envelopes retain encoded strings and epoch`() {
        val team = decode<TeamDto>("team-current")
        assertEquals("AAEC+/8=", team.envelope)
        assertEquals("BgcI/Q==", team.keyEnvelope)
        assertEquals(7L, team.keyEpoch)
        assertEncoding("team-current", team)
    }

    @Test
    fun `older activity defaults optional subject and total while empty total is always encoded`() {
        val activity = decode<TeamActivityResponse>("activity-legacy")
        val entry = activity.entries.single()
        assertNull(entry.recordId)
        assertNull(entry.recordType)
        assertNull(entry.scopeId)
        assertNull(entry.durationSec)
        assertEquals(0L, activity.total)
        assertEquals(
            json.parseToJsonElement("""{"entries":[],"total":0}"""),
            json.parseToJsonElement(json.encodeToString(TeamActivityResponse(emptyList()))),
        )
    }

    @Test
    fun `sharing preserves opaque metadata and zero viewers`() {
        val shares = decode<SharesResponse>("shares-current")
        assertEquals("AAEC+/8=", shares.shares.single().meta)
        assertEquals(0, shares.shares.single().viewers)
        assertEncoding("shares-current", shares)
    }

    @Test
    fun `future additions are ignored in requests responses and nested records`() {
        assertUnknownAddition<RegisterRequest>("register-legacy")
        assertUnknownAddition<VerifyResponse>("verify-current")
        assertUnknownAddition<AccountSummaryResponse>("summary-legacy")
        assertUnknownAddition<RecordsResponse>("records-current")
        assertUnknownAddition<TeamDto>("team-current")
        assertUnknownAddition<SharesResponse>("shares-current")
        val record = fixture("records-current").getValue("records").jsonArray.single().jsonObject
        val extended = JsonObject(record + ("futureRecordField" to JsonPrimitive(true)))
        assertEquals(
            json.decodeFromString<RecordDto>(record.toString()),
            json.decodeFromString<RecordDto>(extended.toString()),
        )
    }

    @Test
    fun `required account and sync fields cannot silently become defaults`() {
        assertRequired<RegisterRequest>("register-legacy", "accountId", "srpSalt", "srpVerifier", "wrappedDataKey", "deviceId", "deviceName")
        assertRequired<VerifyResponse>("verify-current", "m2", "accessToken", "refreshToken")
        assertRequired<AccountSummaryResponse>(
            "summary-legacy", "accountId", "createdAt", "syncSeq", "devices", "activeDevices",
            "records", "tombstones", "storageBytes", "lastSeenAt",
        )
        assertRequired<RecordsResponse>("records-current", "records", "cursor")
        val record = fixture("records-current").getValue("records").jsonArray.single().jsonObject
        assertRequiredFields<RecordDto>(record, listOf("id", "type", "version", "updatedAt", "deviceId", "deleted", "blob"))
    }

    @Test
    fun `required team and sharing fields cannot silently become defaults`() {
        assertRequired<TeamDto>("team-current", "id", "ownerAccountId", "role", "status", "createdAt", "memberCount")
        assertRequired<TeamScopeDto>("scope-legacy", "scopeId")
        assertRequired<SharesResponse>("shares-current", "shares")
        val share = fixture("shares-current").getValue("shares").jsonArray.single().jsonObject
        assertRequiredFields<ShareDto>(share, listOf("shareId", "hostAccountId", "meta", "startedAt", "viewers"))
    }

    private fun fixture(name: String): JsonObject = fixtures.getValue(name).jsonObject

    private inline fun <reified T> decode(name: String): T = json.decodeFromString(fixture(name).toString())

    private inline fun <reified T> assertEncoding(name: String, value: T) {
        assertEquals(fixture(name), json.parseToJsonElement(json.encodeToString(value)), name)
    }

    private inline fun <reified T> assertUnknownAddition(name: String) {
        val extended = JsonObject(fixture(name) + ("futureField" to json.parseToJsonElement("""{"nested":[1,null]}""")))
        assertEquals(decode<T>(name), json.decodeFromString<T>(extended.toString()), name)
    }

    private inline fun <reified T> assertRequired(name: String, vararg fields: String) {
        assertRequiredFields<T>(fixture(name), fields.toList())
    }

    private inline fun <reified T> assertRequiredFields(source: JsonObject, fields: List<String>) {
        fields.forEach { field ->
            val failure = assertFailsWith<MissingFieldException>(field) {
                json.decodeFromString<T>(JsonObject(source - field).toString())
            }
            assertEquals(listOf(field), failure.missingFields, field)
        }
    }
}
