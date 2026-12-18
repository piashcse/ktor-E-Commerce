package com.piashcse.feature.kyc

import com.piashcse.utils.validator.ValidationException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KycDocumentValidationTest {
    @Test
    fun `accepts uploaded kyc document paths and https image urls`() {
        assertTrue(KycDocumentStorage.isValidDocumentUrl("/uploads/kyc/acme.pdf"))
        assertTrue(KycDocumentStorage.isValidDocumentUrl("/uploads/kyc-documents/passport.png"))
        assertTrue(KycDocumentStorage.isValidDocumentUrl("https://cdn.example.com/kyc/id.jpg"))
    }

    @Test
    fun `rejects unsafe document urls and unsupported types`() {
        assertFalse(KycDocumentStorage.isValidDocumentUrl("javascript:alert(1)"))
        assertFalse(KycDocumentStorage.isValidDocumentUrl("/uploads/kyc/../secret.pdf"))
        assertFalse(KycDocumentStorage.isValidDocumentUrl("/etc/passwd"))
        assertFalse(KycDocumentStorage.isValidDocumentUrl("http://example.com/kyc.pdf"))
        assertFalse(KycDocumentStorage.isValidDocumentUrl("/uploads/kyc/script.exe"))
        assertFailsWith<ValidationException> {
            KycDocumentStorage.store("fake.pdf", "application/pdf", "not-a-pdf".toByteArray())
        }
    }
}
