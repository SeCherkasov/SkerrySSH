package app.skerry.server.db

import app.skerry.server.routes.testServices
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlin.system.measureNanoTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecordBatchReadTest {
    private val account = "alice@example.com"

    private fun record(id: Int, version: Long = 1, device: String = "a", bytes: Int = 128) =
        IncomingRecord("r$id", "HOST", version, "2026-01-01T00:00:00Z", device, false, ByteArray(bytes))

    @Test
    fun thousandRecordPushUsesBoundedReads() = withReadProbe { db, probe ->
        seedAccount(db)
        val repo = RecordRepository(db)
        val rounds = if (System.getenv("SKERRY_BENCH") == "1") 6 else 1
        val counts = mutableListOf<Int>()
        repeat(rounds) { round ->
            val start = round * 1000
            val records = List(1000) { record(start + it) }
            val mixed = records.mapIndexed { i, rec -> if (i % 2 == 0) record(start + i, 2) else rec }
            for ((label, batch) in listOf("new" to records, "unchanged" to records, "mixed" to mixed)) {
                probe.reset()
                val result: UpsertResult
                val elapsed = measureNanoTime { result = repo.upsert(account, batch) }
                counts += probe.queries
                println("PUSH $round $label reads=${probe.queries} us=${elapsed / 1000}")
                assertEquals(batch.map { it.id }, result.records.map { it.id })
                val expected = when (label) {
                    "new" -> 1000L
                    "mixed" -> 500L
                    else -> 0L
                }
                assertEquals(expected, result.cursor - result.seqBefore)
                assertEquals(expected > 0, result.changed)
            }
        }
        assertTrue(counts.all { it in 2..6 }, "account plus bounded record reads: $counts")
    }

    @Test
    fun repeatedIdsSeeEarlierWinnersAndQuotaRollsBackEveryWrite() = withTestDb { db ->
        seedAccount(db)
        seedAccount(db, "other")
        val repo = RecordRepository(db, maxAccountBytes = 256)
        repo.upsert("other", listOf(record(1, 90)))
        val request = listOf(record(1, 2), record(1, 1), record(1, 2, "c"), record(1, 2, "b"), record(2))
        val result = repo.upsert(account, request)
        assertEquals(listOf(1L, 1L, 2L, 2L, 3L), result.records.map { it.serverSeq })
        assertEquals(listOf("a", "a", "c", "c", "a"), result.records.map { it.deviceId })
        assertFalse(repo.upsert(account, request).changed)
        assertFailsWith<StorageQuotaExceededException> {
            repo.upsert(account, listOf(record(1, 3), record(3)))
        }
        assertEquals(listOf(2L, 3L), repo.delta(account, 0).map { it.serverSeq })
        assertEquals(3L, repo.upsert(account, emptyList()).cursor)
        assertEquals(90L, repo.delta("other", 0).single().version)
    }

    @Test
    fun repeatedIdAcrossReadBatchesSeesTheWinnerFromTheFirstBatch() = withTestDb { db ->
        seedAccount(db)
        val repo = RecordRepository(db)
        val initial = listOf(record(0, 3, "b")) + List(999) { record(it + 1) }
        val result = repo.upsert(account, initial + listOf(record(0, 3, "a"), record(0, 3, "c")))
        assertEquals(1L, result.records[1000].serverSeq)
        assertEquals("b", result.records[1000].deviceId)
        assertEquals("c", result.records.last().deviceId)
        assertEquals(1001L, result.records.last().serverSeq)
        assertEquals(1001L, result.cursor)
    }

    @Test
    fun concurrentWritersKeepTheGreatestDeviceAndDistinctCursors() = runBlocking {
        val services = testServices()
        services.accounts.create(account, "00", "ab", byteArrayOf(1, 2, 3))
        val repo = services.records
        val pushes = coroutineScope {
            listOf("a", "b").mapIndexed { i, device ->
                async { repo.upsert(account, listOf(record(0, 7, device), record(i + 1))) }
            }.awaitAll()
        }.sortedBy { it.seqBefore }
        assertEquals(pushes.first().cursor, pushes.last().seqBefore)
        val saved = repo.delta(account, 0)
        assertEquals("b", saved.single { it.id == "r0" }.deviceId)
        assertEquals(3, saved.map { it.serverSeq }.distinct().size)
        assertEquals(pushes.last().cursor, saved.last().serverSeq)
    }
}
