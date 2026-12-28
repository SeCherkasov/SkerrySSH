package app.skerry.shared.ssh

import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.common.SSHRuntimeException
import net.schmizz.sshj.transport.cipher.Cipher
import java.security.Security
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class DesktopSshCiphersTest {
    private val name = "aes256-gcm@openssh.com"

    @Test
    fun unavailableProviderPreservesTheOriginalFactories() {
        ensureCryptoProvider()
        val config = DefaultConfig()
        val original = config.cipherFactories
        config.preferGcm(null)
        assertSame(original, config.cipherFactories)
        config.preferGcm(object : java.security.Provider("Empty", "1", "No ciphers") {})
        assertSame(original, config.cipherFactories)
    }

    @Test
    fun onlyAnExistingGcmFactoryIsPromoted() {
        ensureCryptoProvider()
        val config = DefaultConfig()
        val original = config.cipherFactories.toList()
        val providers = Security.getProviders()
        config.tuneCiphers()
        if (Security.getProvider("SunJCE") == null || original.none { it.name == name }) {
            assertEquals(original, config.cipherFactories)
            return
        }
        assertEquals(name, config.cipherFactories.first().name)
        assertEquals(original.filterNot { it.name == name }, config.cipherFactories.drop(1))
        assertContentEquals(providers, Security.getProviders())
        config.cipherFactories = original.filterNot { it.name == name }
        val restricted = config.cipherFactories
        config.tuneCiphers()
        assertSame(restricted, config.cipherFactories)
    }

    @Test
    fun sshjCanExchangeConsecutivePacketsWithThePlatformProvider() {
        ensureCryptoProvider()
        val config = DefaultConfig()
        val stock = config.cipherFactories.singleOrNull { it.name == name } ?: return
        config.tuneCiphers()
        val platform = config.cipherFactories.single { it.name == name }
        for ((writer, reader) in listOf(stock to platform, platform to stock)) {
            val encrypt = writer.create()
            val decrypt = reader.create()
            val key = ByteArray(32) { it.toByte() }
            val nonce = ByteArray(12) { it.toByte() }
            encrypt.init(Cipher.Mode.Encrypt, key, nonce)
            decrypt.init(Cipher.Mode.Decrypt, key, nonce)
            val header = byteArrayOf(0, 0, 0, 32)
            repeat(3) { index ->
                val data = ByteArray(32) { (it + index).toByte() }
                val packet = data.copyOf(data.size + encrypt.authenticationTagSize)
                encrypt.updateAAD(header)
                encrypt.update(packet, 0, data.size)
                decrypt.updateAAD(header)
                if (index == 2) {
                    packet[packet.lastIndex]++
                    assertFailsWith<SSHRuntimeException> { decrypt.update(packet, 0, data.size) }
                } else {
                    decrypt.update(packet, 0, data.size)
                    assertContentEquals(data, packet.copyOf(data.size))
                }
            }
        }
    }
}
