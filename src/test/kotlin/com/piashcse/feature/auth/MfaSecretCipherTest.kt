package com.piashcse.feature.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MfaSecretCipherTest {
    private val cipher = MfaSecretCipher("unit-test-key-material")

    @Test
    fun `encrypts and decrypts TOTP secrets`() {
        val encrypted = cipher.encrypt("JBSWY3DPEHPK3PXP")
        assertTrue(encrypted.startsWith("enc:v1:"))
        assertTrue(!encrypted.contains("JBSWY3DP"))
        assertEquals("JBSWY3DPEHPK3PXP", cipher.decrypt(encrypted))
    }

    @Test
    fun `supports legacy plaintext secrets`() {
        assertEquals("JBSWY3DPEHPK3PXP", cipher.decrypt("JBSWY3DPEHPK3PXP"))
    }

    @Test
    fun `rotates keys with key id versioning`() {
        val oldCipher = MfaSecretCipher("old-key-material", keyId = "old")
        val encrypted = oldCipher.encrypt("JBSWY3DPEHPK3PXP")
        assertTrue(encrypted.startsWith("enc:v1:old:"))
        val rotated = MfaSecretCipher("new-key-material", keyId = "new", previousKeys = mapOf("old" to "old-key-material"))
        assertEquals("JBSWY3DPEHPK3PXP", rotated.decrypt(encrypted))
        val newEncrypted = rotated.encrypt("JBSWY3DPEHPK3PXP")
        assertTrue(newEncrypted.startsWith("enc:v1:new:"))
    }
}
