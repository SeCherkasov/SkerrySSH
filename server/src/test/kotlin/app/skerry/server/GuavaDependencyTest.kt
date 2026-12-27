package app.skerry.server

import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GuavaDependencyTest {
    @Test
    fun `server runtime resolves patched Guava`() {
        val path = "META-INF/maven/com.google.guava/guava/pom.properties"
        val properties = Properties()
        assertNotNull(javaClass.classLoader.getResourceAsStream(path), "Missing Guava version metadata")
            .use(properties::load)
        val version = properties.getProperty("version")
        val (major, minor, patch) = version.substringBefore('-').split('.').map(String::toInt)
        assertTrue(
            major > 33 || major == 33 && (minor > 7 || minor == 7 && patch >= 2),
            "Expected Guava 33.7.2 or newer on the server runtime, found $version",
        )
    }
}
