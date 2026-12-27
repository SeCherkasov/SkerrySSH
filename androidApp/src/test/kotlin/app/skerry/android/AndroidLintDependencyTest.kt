package app.skerry.android

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AndroidLintDependencyTest {
    @Test
    fun `Android Lint resolves a patched Bouncy Castle provider`() {
        val version = assertNotNull(System.getProperty("skerry.androidLint.bcprov-jdk18on"))
        val (major, minor) = version.split('.').take(2).map(String::toInt)
        assertTrue(major > 1 || major == 1 && minor >= 85, "Expected Bouncy Castle 1.85 or newer, found $version")
    }

    @Test
    fun `Android Lint resolves patched Guava`() {
        val version = assertNotNull(System.getProperty("skerry.androidLint.guava"))
        val (major, minor, patch) = version.substringBefore('-').split('.').map(String::toInt)
        assertTrue(
            major > 33 || major == 33 && (minor > 7 || minor == 7 && patch >= 2),
            "Expected Guava 33.7.2 or newer on the Android Lint classpath, found $version",
        )
    }
}
