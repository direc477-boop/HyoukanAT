package tachiyomi.core.common.preference

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import javax.crypto.KeyGenerator

class PreferenceCryptoTest {

    private fun testKey() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun `encryptWithKey and decryptWithKey round-trip preserves API key`() {
        val key = testKey()
        val secret = "AIzaSy-ExampleSecretKey-1234567890"

        val encrypted = PreferenceCrypto.encryptWithKey(secret, key)
        encrypted shouldStartWith PreferenceCrypto.PREFIX
        encrypted shouldNotBe secret
        PreferenceCrypto.isEncrypted(encrypted) shouldBe true

        val decrypted = PreferenceCrypto.decryptWithKey(encrypted, key)
        decrypted shouldBe secret
    }

    @Test
    fun `encryptWithKey uses random IV so identical inputs produce distinct ciphertexts`() {
        val key = testKey()
        val secret = "sk-live-secret-token"

        val c1 = PreferenceCrypto.encryptWithKey(secret, key)
        val c2 = PreferenceCrypto.encryptWithKey(secret, key)

        c1 shouldNotBe c2
        PreferenceCrypto.decryptWithKey(c1, key) shouldBe secret
        PreferenceCrypto.decryptWithKey(c2, key) shouldBe secret
    }

    @Test
    fun `decryptWithKey returns null for wrong key or tampered payload`() {
        val keyA = testKey()
        val keyB = testKey()
        val encrypted = PreferenceCrypto.encryptWithKey("top-secret", keyA)

        PreferenceCrypto.decryptWithKey(encrypted, keyB) shouldBe null
        PreferenceCrypto.decryptWithKey("${PreferenceCrypto.PREFIX}not_valid_base64!!!", keyA) shouldBe null
    }

    @Test
    fun `legacy plaintext without prefix passes through unchanged`() {
        val key = testKey()
        PreferenceCrypto.decryptWithKey("legacy-plain-key", key) shouldBe "legacy-plain-key"
        PreferenceCrypto.encryptWithKey("", key) shouldBe ""
    }
}
