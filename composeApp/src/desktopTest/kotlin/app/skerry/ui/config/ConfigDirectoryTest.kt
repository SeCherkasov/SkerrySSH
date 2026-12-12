package app.skerry.ui.config

import app.skerry.shared.config.ConfigLibrary
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CancellationException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame

class ConfigDirectoryTest {
    private val files = ConfigLibrary.files.associateWith { "# configuration\n" }

    @Test
    fun cancellationKeepsItsIdentity() = runTest {
        val cancellation = CancellationException("cancelled")
        assertSame(cancellation, assertFailsWith<CancellationException> {
            configOperation<Unit> { throw cancellation }
        })
    }

    @Test
    fun streamingHandlesTinyReadsAndStrictUtf8WithoutLeakingInput() = runTest {
        val text = "# π configuration\n"
        val bytes = text.encodeToByteArray()
        var index = 0
        assertEquals(text, configRead { buffer ->
            if (index == bytes.size) -1 else {
                buffer[0] = bytes[index++]
                1
            }
        })
        val failure = assertFailsWith<ConfigDirectoryException> {
            configOperation { configRead { throw IllegalStateException("private input") } }
        }
        assertEquals("Configuration directory operation failed", failure.message)
        assertNull(failure.cause)
    }

    @Test
    fun roundTripAndRefuseOverwrite() = runTest {
        val root = Files.createTempDirectory("config-directory-test")
        try {
            Files.writeString(root.resolve("unrelated.txt"), "keep")
            val directory = DesktopConfigDirectory(root)
            directory.write(files)
            assertEquals(files, directory.read())
            assertFailsWith<ConfigDirectoryException> { directory.write(files) }
            assertEquals("keep", Files.readString(root.resolve("unrelated.txt")))
            assertEquals(files, directory.read())
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun incompleteInvalidAndOversizedInputFailClosed() = runTest {
        val root = Files.createTempDirectory("config-directory-test")
        try {
            val directory = DesktopConfigDirectory(root)
            assertFailsWith<ConfigDirectoryException> { directory.read() }
            directory.write(files)
            val first = root.resolve(ConfigLibrary.files.first())
            Files.write(first, byteArrayOf(0xc3.toByte(), 0x28))
            assertFailsWith<ConfigDirectoryException> { directory.read() }
            Files.write(first, ByteArray(ConfigLibrary.MAX_FILE_BYTES + 1))
            assertFailsWith<ConfigDirectoryException> { directory.read() }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun validateAllOutputBeforeCreatingFiles() = runTest {
        val root = Files.createTempDirectory("config-directory-test")
        try {
            val directory = DesktopConfigDirectory(root)
            val invalid = files + (ConfigLibrary.files.last() to "x".repeat(ConfigLibrary.MAX_FILE_BYTES + 1))
            assertFailsWith<ConfigDirectoryException> { directory.write(invalid) }
            assertFalse(Files.list(root).use { it.findAny().isPresent })
            assertFailsWith<ConfigDirectoryException> { directory.write(files + ("../escape" to "bad")) }
            assertFalse(Files.list(root).use { it.findAny().isPresent })
            val multibyte = files + (ConfigLibrary.files.last() to "π".repeat(ConfigLibrary.MAX_FILE_BYTES))
            assertFailsWith<ConfigDirectoryException> { directory.write(multibyte) }
            assertFalse(Files.list(root).use { it.findAny().isPresent })
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun refuseSymbolicLinksWithoutTouchingTarget() = runTest {
        val root = Files.createTempDirectory("config-directory-test")
        val outside = Files.createTempFile("config-outside-test", ".txt")
        try {
            Files.writeString(outside, "keep")
            Files.createSymbolicLink(root.resolve(ConfigLibrary.files.first()), outside)
            val directory = DesktopConfigDirectory(root)
            assertFailsWith<ConfigDirectoryException> { directory.read() }
            assertFailsWith<ConfigDirectoryException> { directory.write(files) }
            assertEquals("keep", Files.readString(outside))
        } finally {
            root.toFile().deleteRecursively()
            Files.deleteIfExists(outside)
        }
    }
}
