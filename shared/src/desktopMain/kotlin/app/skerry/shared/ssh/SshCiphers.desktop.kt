package app.skerry.shared.ssh

import com.hierynomus.sshj.transport.cipher.GcmCipher
import com.hierynomus.sshj.transport.cipher.GcmCiphers
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.common.Factory
import net.schmizz.sshj.transport.cipher.Cipher
import java.security.GeneralSecurityException
import java.security.Provider
import java.security.Security
import javax.crypto.Cipher as JceCipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val TRANSFORMATION = "AES/GCM/NoPadding"

/** Leave sshj's availability checks and all other algorithms in place. */
internal actual fun DefaultConfig.tuneCiphers() = preferGcm(Security.getProvider("SunJCE"))

internal fun DefaultConfig.preferGcm(provider: Provider?) {
    if (provider == null) return
    val name = GcmCiphers.AES256GCM().name
    val stock = cipherFactories.singleOrNull { it.name == name } ?: return
    try {
        // Some runtimes list the transformation but reject the SSH key size at init.
        val key = SecretKeySpec(ByteArray(32), "AES")
        val params = GCMParameterSpec(128, ByteArray(12))
        for (mode in listOf(JceCipher.ENCRYPT_MODE, JceCipher.DECRYPT_MODE)) {
            JceCipher.getInstance(TRANSFORMATION, provider).init(mode, key, params)
        }
    } catch (_: GeneralSecurityException) {
        return
    }
    val preferred = object : Factory.Named<Cipher> {
        override fun getName() = stock.name
        override fun create(): Cipher = DesktopGcm(provider)
    }
    cipherFactories = listOf(preferred) + cipherFactories.filterNot { it === stock }
}

/**
 * Select the JDK provider for this connection only. SSHJ still handles packet framing,
 * authentication, nonce progression and rekeying. Its GCM implementation reuses the
 * inherited cipher field when it initializes each subsequent packet.
 */
private class DesktopGcm(private val provider: Provider) : GcmCipher(12, 16, 32, "AES", TRANSFORMATION) {
    override fun initCipher(original: JceCipher, mode: Cipher.Mode, key: ByteArray, iv: ByteArray) {
        cipher = JceCipher.getInstance(TRANSFORMATION, provider)
        super.initCipher(cipher, mode, key, iv)
    }
}
