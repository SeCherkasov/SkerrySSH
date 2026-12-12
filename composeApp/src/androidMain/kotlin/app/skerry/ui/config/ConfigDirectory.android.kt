package app.skerry.ui.config

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.skerry.shared.config.ConfigLibrary
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Composable
internal actual fun rememberConfigPicker(onResult: (ConfigDirectory?) -> Unit): () -> Unit {
    val resolver = LocalContext.current.applicationContext.contentResolver
    val result = rememberUpdatedState(onResult)
    var busy by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        try {
            result.value(uri?.let { AndroidConfigDirectory(resolver, it) })
        } finally {
            busy = false
        }
    }
    // The operation finishes within this grant's lifetime; no persistent broad storage access.
    return remember(picker) {
        {
            if (!busy) {
                busy = true
                try {
                    picker.launch(null)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    busy = false
                    throw e
                } catch (_: Exception) {
                    busy = false
                    result.value(null)
                }
            }
        }
    }
}

internal class AndroidConfigDirectory(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ConfigDirectory {
    private data class Document(val uri: Uri, val mime: String, val size: Long?)

    private fun root(): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    /** Scan once: findDocument-style first-match lookups silently accept duplicate provider names. */
    private fun documents(): Map<String, Document> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val found = mutableMapOf<String, Document>()
        val ids = mutableSetOf<String>()
        resolver.query(children, columns, null, null, null)?.use { cursor ->
            var count = 0
            while (cursor.moveToNext()) {
                if (++count > MAX_CHILDREN) throw ConfigDirectoryException()
                val name = cursor.getString(1) ?: continue
                if (name !in ConfigLibrary.files) continue
                val id = cursor.getString(0) ?: throw ConfigDirectoryException()
                if (name in found || !ids.add(id)) throw ConfigDirectoryException()
                found[name] = Document(
                    DocumentsContract.buildDocumentUriUsingTree(tree, id),
                    cursor.getString(2).orEmpty(),
                    if (cursor.isNull(3)) null else cursor.getLong(3),
                )
            }
        } ?: throw ConfigDirectoryException()
        return found
    }

    override suspend fun read(): Map<String, String> = configOperation {
        withContext(io) {
            val documents = documents()
            if (documents.keys != ConfigLibrary.files.toSet()) throw ConfigDirectoryException()
            ConfigLibrary.files.associateWith { name ->
                currentCoroutineContext().ensureActive()
                val document = documents.getValue(name)
                if (document.mime == DocumentsContract.Document.MIME_TYPE_DIR ||
                    (document.size ?: 0) > ConfigLibrary.MAX_FILE_BYTES
                ) throw ConfigDirectoryException()
                resolver.openInputStream(document.uri)?.use { input -> configRead(input::read) }
                    ?: throw ConfigDirectoryException()
            }
        }
    }

    override suspend fun write(files: Map<String, String>) = configOperation {
        withContext(io) {
            val output = configOutput(files)
            if (documents().isNotEmpty()) throw ConfigDirectoryException()
            val created = mutableListOf<Uri>()
            try {
                for ((name, bytes) in output) {
                    currentCoroutineContext().ensureActive()
                    val uri = DocumentsContract.createDocument(resolver, root(), "application/octet-stream", name)
                        ?: throw ConfigDirectoryException()
                    created.add(uri)
                    // A provider may rename the new document or race another exporter. Validate
                    // the exact name and identity before opening any output stream.
                    val current = documents()
                    if (current[name]?.uri != uri || current.size != created.size ||
                        current.values.map { it.uri }.toSet() != created.toSet()
                    ) throw ConfigDirectoryException()
                    resolver.openOutputStream(uri, "w")?.use { it.write(bytes) }
                        ?: throw ConfigDirectoryException()
                }
            } catch (failure: Exception) {
                // This executes in the blocking IO section even after coroutine cancellation.
                // Providers can refuse deletion; never claim an incomplete snapshot succeeded.
                created.asReversed().forEach { uri ->
                    runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                }
                throw failure
            }
        }
    }

    private companion object {
        const val MAX_CHILDREN = 4096
    }
}
