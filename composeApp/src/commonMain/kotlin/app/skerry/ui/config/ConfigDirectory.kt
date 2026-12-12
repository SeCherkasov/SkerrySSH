package app.skerry.ui.config

import androidx.compose.runtime.Composable
import app.skerry.shared.config.ConfigLibrary
import kotlinx.coroutines.CancellationException

/** A selected directory, never a path that the UI reparses or follows during confirmation. */
internal interface ConfigDirectory {
    suspend fun read(): Map<String, String>
    /** Writes a fresh snapshot; existing snapshot files are never replaced. */
    suspend fun write(files: Map<String, String>)
}

/** No provider exception, path or document content may escape through a user-visible error. */
internal class ConfigDirectoryException : Exception("Configuration directory operation failed")

@Composable
internal expect fun rememberConfigPicker(onResult: (ConfigDirectory?) -> Unit): () -> Unit

internal fun configOutput(files: Map<String, String>): Map<String, ByteArray> {
    if (files.keys != ConfigLibrary.files.toSet()) throw ConfigDirectoryException()
    return ConfigLibrary.files.associateWith { name ->
        val text = files.getValue(name)
        if (text.length > ConfigLibrary.MAX_FILE_BYTES) throw ConfigDirectoryException()
        val bytes = text.encodeToByteArray(throwOnInvalidSequence = true)
        if (bytes.size > ConfigLibrary.MAX_FILE_BYTES) throw ConfigDirectoryException()
        bytes
    }
}

/** Bounded even when a provider reports a false size or the file grows while it is read. */
internal fun configRead(read: (ByteArray) -> Int): String {
    val bytes = ByteArray(ConfigLibrary.MAX_FILE_BYTES)
    var size = 0
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        if (count == 0 || count > buffer.size || count > ConfigLibrary.MAX_FILE_BYTES - size) {
            throw ConfigDirectoryException()
        }
        buffer.copyInto(bytes, size, endIndex = count)
        size += count
    }
    return bytes.decodeToString(endIndex = size, throwOnInvalidSequence = true)
}

internal suspend fun <T> configOperation(block: suspend () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    throw ConfigDirectoryException()
}
