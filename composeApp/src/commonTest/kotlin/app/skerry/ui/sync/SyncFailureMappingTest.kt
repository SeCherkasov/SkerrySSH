package app.skerry.ui.sync

import app.skerry.shared.sync.SyncException
import kotlin.test.Test
import kotlin.test.assertEquals

class SyncFailureMappingTest {
    @Test
    fun `oversized local record has its own corrective reason`() {
        val error = SyncException(SyncException.Kind.RECORD_TOO_LARGE, "Oversized HOST record")
        assertEquals(SyncStatus.Failed(SyncFailureReason.RecordTooLarge, error.message), syncFailure(error))
    }

    @Test
    fun `remote request limit preserves the server quota detail`() {
        val detail = "storage quota exceeded"
        val error = SyncException(SyncException.Kind.PROTOCOL, detail, status = 413)
        assertEquals(SyncStatus.Failed(SyncFailureReason.RequestTooLarge, detail), syncFailure(error))
    }

    @Test
    fun `other protocol failures retain their meaning`() {
        val error = SyncException(SyncException.Kind.PROTOCOL, "bad response", status = 400)
        assertEquals(SyncStatus.Failed(SyncFailureReason.Protocol, "bad response"), syncFailure(error))
    }

    @Test
    fun `network failures retain the reason used for automatic retry`() {
        val error = SyncException(SyncException.Kind.NETWORK, "offline")
        assertEquals(SyncStatus.Failed(SyncFailureReason.Network, "offline"), syncFailure(error))
    }
}
