package app.skerry.shared.sync

import app.skerry.sync.wire.PushRequest
import app.skerry.sync.wire.RecordDto
import java.util.Base64
import kotlinx.serialization.json.Json

internal actual val emptyPushBytes = Json.encodeToString(PushRequest(emptyList())).encodeToByteArray().size

internal fun RemoteRecord.toWire(encodedBlob: String = Base64.getEncoder().encodeToString(blob)) =
    RecordDto(id, type, version, updatedAt, deviceId, deleted, encodedBlob)

internal actual fun RemoteRecord.encodedRecordBytes(): Long {
    // Let the real serializer handle escaping and Unicode. Padded base64 needs no JSON escapes,
    // so count its ASCII bytes without allocating a second copy of the encoded ciphertext.
    val metadata = Json.encodeToString(toWire(encodedBlob = "")).encodeToByteArray().size
    return metadata + 4L * ((blob.size + 2L) / 3)
}
