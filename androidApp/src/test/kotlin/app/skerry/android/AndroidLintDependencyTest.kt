package app.skerry.android

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AndroidLintDependencyTest {
    @Test
    fun `Android Lint resolves a patched Bouncy Castle provider`() {
        val version = assertNotNull(System.getProperty("skerry.androidLint.bcprov"))
        val (major, minor) = version.split('.').take(2).map(String::toInt)
        assertTrue(major > 1 || major == 1 && minor >= 85, "Expected Bouncy Castle 1.85 or newer, found $version")
    }
}
