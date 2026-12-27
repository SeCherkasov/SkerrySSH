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

    @Test
    fun `Android Lint resolves patched Commons Lang`() {
        assertLintVersionAtLeast("commons-lang3", 3, 18, 0)
    }

    @Test
    fun `Android Lint resolves patched HttpClient`() {
        assertLintVersionAtLeast("httpclient", 4, 5, 13)
    }

    private fun assertLintVersionAtLeast(artifact: String, major: Int, minor: Int, patch: Int) {
        val version = assertNotNull(System.getProperty("skerry.androidLint.$artifact"))
        val (actualMajor, actualMinor, actualPatch) = version.split('.').map(String::toInt)
        assertTrue(
            actualMajor > major || actualMajor == major &&
                (actualMinor > minor || actualMinor == minor && actualPatch >= patch),
            "Expected $artifact $major.$minor.$patch or newer on the Android Lint classpath, found $version",
        )
    }
}
