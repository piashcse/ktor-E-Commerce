package com.piashcse.feature.b2b

import com.piashcse.constants.B2bQuoteStatus
import com.piashcse.utils.validator.FieldValidationException
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertFailsWith

class B2bQuoteValidationTest {
    @Test
    fun `priced quote items reject non-positive values`() {
        assertFailsWith<FieldValidationException> {
            QuotePricedItem(productId = "p-1", quantity = 0, unitPrice = BigDecimal("10.00"))
        }
        assertFailsWith<FieldValidationException> {
            QuotePricedItem(productId = "p-1", quantity = 1, unitPrice = BigDecimal.ZERO)
        }
    }

    @Test
    fun `quote requests reject duplicate product lines`() {
        assertFailsWith<FieldValidationException> {
            QuoteRequest(
                items = listOf(QuoteItemRequest("p-1", 1), QuoteItemRequest("p-1", 2)),
            )
        }
        assertFailsWith<FieldValidationException> {
            QuoteRespondRequest(
                status = B2bQuoteStatus.SENT,
                items =
                    listOf(
                        QuotePricedItem("p-1", 1, BigDecimal("10.00")),
                        QuotePricedItem("p-1", 2, BigDecimal("9.00")),
                    ),
            )
        }
    }

    @Test
    fun `quote tax rate must be a fraction`() {
        assertFailsWith<FieldValidationException> {
            QuoteRespondRequest(status = B2bQuoteStatus.SENT, taxRate = BigDecimal("15"))
        }
    }
}
