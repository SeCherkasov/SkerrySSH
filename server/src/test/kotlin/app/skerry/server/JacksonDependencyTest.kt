package app.skerry.server

import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JacksonDependencyTest {
    @Test
    fun `server runtime resolves patched Jackson core and databind`() {
        for (artifact in listOf("jackson-core", "jackson-databind")) {
            val path = "META-INF/maven/com.fasterxml.jackson.core/$artifact/pom.properties"
            val properties = Properties()
            assertNotNull(javaClass.classLoader.getResourceAsStream(path), "Missing $artifact version metadata")
                .use(properties::load)
            val version = properties.getProperty("version")
            val (major, minor, patch) = version.split('.').take(3).map(String::toInt)
            assertTrue(
                major > 2 || major == 2 && (minor > 22 || minor == 22 && patch >= 3),
                "Expected $artifact 2.22.3 or newer on the server runtime, found $version",
            )
        }
    }
}
