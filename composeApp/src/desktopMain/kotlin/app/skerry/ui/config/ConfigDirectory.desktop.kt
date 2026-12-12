package app.skerry.ui.config

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import app.skerry.shared.config.ConfigLibrary
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.DirectoryStream
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import javax.swing.JFileChooser

@Composable
internal actual fun rememberConfigPicker(onResult: (ConfigDirectory?) -> Unit): () -> Unit {
    val result = rememberUpdatedState(onResult)
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    return remember(scope) {
        {
            if (!busy) {
                busy = true
                scope.launch {
                    try {
                        val selected = try {
                            withContext(Dispatchers.Swing) {
                                val picker = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY }
                                if (picker.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) picker.selectedFile.toPath() else null
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        result.value(selected?.let { DesktopConfigDirectory(it) })
                    } finally {
                        busy = false
                    }
                }
            }
        }
    }
}

internal class DesktopConfigDirectory(
    private val directory: Path,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ConfigDirectory {
    private fun root(): Path {
        val path = directory.toAbsolutePath().normalize()
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) throw ConfigDirectoryException()
        // Resolve ancestors once; later operations never follow a snapshot-file symlink.
        return path.toRealPath()
    }

    override suspend fun read(): Map<String, String> = configOperation {
        withContext(io) {
            val root = root()
            Files.newDirectoryStream(root).use { stream ->
                val access = DirectoryAccess(root, stream)
                val keys = mutableSetOf<Any>()
                ConfigLibrary.files.associateWith { name ->
                    currentCoroutineContext().ensureActive()
                    val attributes = access.attributes(name)
                    if (!attributes.isRegularFile || attributes.size() > ConfigLibrary.MAX_FILE_BYTES ||
                        attributes.fileKey()?.let { !keys.add(it) } == true
                    ) throw ConfigDirectoryException()
                    access.open(name, setOf(READ, NOFOLLOW_LINKS)).use { channel ->
                        Channels.newInputStream(channel).use { input -> configRead(input::read) }
                    }
                }
            }
        }
    }

    override suspend fun write(files: Map<String, String>) = configOperation {
        withContext(io) {
            val output = configOutput(files)
            val root = root()
            Files.newDirectoryStream(root).use { stream ->
                val access = DirectoryAccess(root, stream)
                if (ConfigLibrary.files.any { access.exists(it) }) {
                    throw ConfigDirectoryException()
                }
                val created = mutableListOf<String>()
                try {
                    for ((name, bytes) in output) {
                        currentCoroutineContext().ensureActive()
                        val options: Set<OpenOption> = setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS)
                        // CREATE_NEW is atomic and refuses an existing file or symlink, including races.
                        access.open(name, options).use { channel ->
                            created.add(name)
                            Channels.newOutputStream(channel).write(bytes)
                            (channel as? FileChannel)?.force(true)
                        }
                    }
                } catch (failure: Exception) {
                    created.asReversed().forEach { runCatching { access.delete(it) } }
                    throw failure
                }
            }
        }
    }
}

/** Relative handles protect an open directory from replacement on providers that support them. */
private class DirectoryAccess(private val root: Path, stream: DirectoryStream<Path>) {
    private val secure = stream as? SecureDirectoryStream<Path>

    fun attributes(name: String): BasicFileAttributes = secure
        ?.getFileAttributeView(Path.of(name), BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
        ?.readAttributes() ?: Files.readAttributes(root.resolve(name), BasicFileAttributes::class.java, NOFOLLOW_LINKS)

    fun exists(name: String): Boolean = try {
        attributes(name)
        true
    } catch (_: NoSuchFileException) {
        false
    }

    fun open(name: String, options: Set<OpenOption>): java.nio.channels.SeekableByteChannel {
        if (CREATE_NEW in options && root.fileSystem.supportedFileAttributeViews().contains("posix")) {
            val permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            return secure?.newByteChannel(Path.of(name), options, permissions)
                ?: Files.newByteChannel(root.resolve(name), options, permissions)
        }
        return secure?.newByteChannel(Path.of(name), options) ?: Files.newByteChannel(root.resolve(name), options)
    }

    fun delete(name: String) {
        if (secure != null) secure.deleteFile(Path.of(name)) else Files.deleteIfExists(root.resolve(name))
    }
}
