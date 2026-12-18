package com.piashcse.feature.loyalty

import com.piashcse.constants.AppConstants
import com.piashcse.constants.GiftCardStatus
import com.piashcse.database.entities.GiftCardDAO
import com.piashcse.database.entities.GiftCardRedemptionDAO
import com.piashcse.database.entities.GiftCardRedemptionTable
import com.piashcse.database.entities.GiftCardTable
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.UserTable
import com.piashcse.event.AdminAudit
import com.piashcse.utils.common.DateTimes
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.common.Money
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.toPaginatedResponse
import com.piashcse.utils.validator.FieldValidationException
import com.piashcse.utils.validator.FieldViolation
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.math.BigDecimal
import java.math.RoundingMode

/** Shared attempt limiter for gift-card lookup/preview/redemption endpoints. */
internal object GiftCardGuard {
    private const val LOOKUP_LIMIT = 20
    private const val LOOKUP_WINDOW_SECONDS = 10 * 60L
    private const val REDEEM_LIMIT = 10
    private const val REDEEM_WINDOW_SECONDS = 15 * 60L

    fun ensureLookupAllowed(userId: String) = check("lookup", userId, LOOKUP_LIMIT, LOOKUP_WINDOW_SECONDS)

    fun ensureRedeemAllowed(userId: String) = check("redeem", userId, REDEEM_LIMIT, REDEEM_WINDOW_SECONDS)

    private data class Window(
        val startedAtMillis: Long,
        val count: Int,
    )

    private val windows = java.util.concurrent.ConcurrentHashMap<String, Window>()

    private fun check(
        action: String,
        actorId: String,
        limit: Int,
        windowSeconds: Long,
    ) {
        val key = "$action:$actorId"
        val now = System.currentTimeMillis()
        val windowMillis = windowSeconds * 1000
        val updated =
            windows.compute(key) { _, current ->
                if (current == null || now - current.startedAtMillis >= windowMillis) {
                    Window(now, 1)
                } else {
                    Window(current.startedAtMillis, current.count + 1)
                }
            }!!
        if (updated.count > limit) {
            throw ValidationException("Too many gift card attempts. Please try again later.")
        }
    }
}

/** Gift card issue, lookup, redemption and voiding. */
class GiftCardService {
    fun redeemGiftCardTx(
        code: String,
        userId: String,
        orderId: String,
        amountUsd: BigDecimal,
    ): BigDecimal {
        if (code.isBlank() || amountUsd <= BigDecimal.ZERO) return BigDecimal.ZERO
        GiftCardGuard.ensureRedeemAllowed(userId)
        val normalized = normalizeGiftCardCode(code)
        val card =
            GiftCardDAO.find { GiftCardTable.code eq normalized }.forUpdate().firstOrNull()
                ?: throw ValidationException("Gift card not found")
        val orderEntity = orderId.entityID(OrderTable)
        val alreadyRedeemed =
            GiftCardRedemptionDAO
                .find {
                    (GiftCardRedemptionTable.giftCardId eq card.id) and
                        (GiftCardRedemptionTable.orderId eq orderEntity) and
                        (GiftCardRedemptionTable.amount greater BigDecimal.ZERO)
                }.any()
        if (alreadyRedeemed) return BigDecimal.ZERO
        if (!card.isUsable()) throw ValidationException("Gift card is not active or has expired")
        if (card.currency != AppConstants.DEFAULT_CURRENCY) throw ValidationException("Only USD gift cards are supported")
        val amount = amountUsd.min(card.balance).setScale(2, RoundingMode.HALF_UP)
        card.balance = card.balance.subtract(amount).setScale(2, RoundingMode.HALF_UP)
        if (card.balance <= BigDecimal.ZERO) card.status = GiftCardStatus.REDEEMED
        GiftCardRedemptionDAO.new {
            this.giftCardId = card.id
            this.orderId = orderEntity
            this.userId = userId.entityID(UserTable)
            this.amount = amount
        }
        return amount
    }

    suspend fun giftCard(
        code: String,
        actorId: String? = null,
    ): GiftCardResponse =
        query {
            actorId?.takeIf { it.isNotBlank() }?.let { GiftCardGuard.ensureLookupAllowed(it) }
            val card =
                GiftCardDAO.find { GiftCardTable.code eq normalizeGiftCardCode(code) }.firstOrNull()
                    ?: throw ValidationException("Gift card not found")
            card.toGiftCardResponse(shouldMask = true)
        }

    suspend fun issueGiftCard(
        issuedBy: String,
        request: GiftCardIssueRequest,
    ): GiftCardResponse =
        query {
            if (request.amount <= BigDecimal.ZERO) {
                throw FieldValidationException(listOf(FieldViolation("amount", "Amount must be positive")))
            }
            if (!request.currency.equals(AppConstants.DEFAULT_CURRENCY, ignoreCase = true)) {
                throw ValidationException("Only USD gift cards are supported")
            }
            val customCode =
                request.code
                    ?.trim()
                    ?.uppercase()
                    ?.takeIf { it.isNotBlank() }
            if (customCode != null && !customCodePattern.matches(customCode)) {
                throw FieldValidationException(
                    listOf(
                        FieldViolation(
                            "code",
                            "Gift card code must be 8-32 uppercase letters, digits or hyphens",
                        ),
                    ),
                )
            }
            val code = customCode ?: uniqueGiftCardCode()
            if (GiftCardDAO.find { GiftCardTable.code eq code }.any()) {
                throw ValidationException("Gift card code already exists")
            }
            val scaledAmount = request.amount.setScale(2, RoundingMode.HALF_UP)
            GiftCardDAO
                .new {
                    this.code = code
                    this.initialBalance = scaledAmount
                    this.balance = scaledAmount
                    this.currency = request.currency.uppercase()
                    this.status = GiftCardStatus.ACTIVE
                    this.issuedBy = issuedBy.entityID(UserTable)
                    this.expiresAt = DateTimes.parseFlexibleOrNull(request.expiresAt, "expiresAt")
                }.also {
                    AdminAudit.publish(
                        issuedBy,
                        "GIFT_CARD_ISSUED",
                        "GIFT_CARD",
                        it.id.value,
                        "${it.initialBalance.toPlainString()} ${it.currency}",
                    )
                }.toGiftCardResponse(shouldMask = false)
        }

    suspend fun listGiftCards(
        limit: Int,
        offset: Int,
    ): PaginatedResponse<GiftCardResponse> =
        query {
            GiftCardTable
                .selectAll()
                .orderBy(GiftCardTable.createdAt to SortOrder.DESC)
                .toPaginatedResponse(limit, offset) { GiftCardDAO.wrapRow(it).toGiftCardResponse(shouldMask = true) }
        }

    suspend fun voidGiftCard(id: String): Boolean = voidGiftCard("system", id)

    suspend fun voidGiftCard(
        actorUserId: String,
        id: String,
    ): Boolean =
        query {
            val card = GiftCardDAO.findById(id) ?: return@query false
            card.status = GiftCardStatus.VOID
            AdminAudit.publish(
                actorUserId,
                "GIFT_CARD_VOIDED",
                "GIFT_CARD",
                id,
                "Card voided",
            )
            true
        }

    private fun uniqueGiftCardCode(): String {
        repeat(10) {
            val code = LoyaltyCodes.random(16)
            if (!GiftCardDAO.find { GiftCardTable.code eq code }.any()) return code
        }
        throw ValidationException("Could not allocate a gift card code")
    }

    private fun normalizeGiftCardCode(code: String): String = code.trim().uppercase()

    private fun maskGiftCardCode(code: String): String {
        val normalized = normalizeGiftCardCode(code)
        if (normalized.length <= 4) return "****"
        return "${normalized.take(2)}****${normalized.takeLast(4)}"
    }

    private fun GiftCardDAO.toGiftCardResponse(shouldMask: Boolean) =
        GiftCardResponse(
            id = id.value,
            code = if (shouldMask) maskGiftCardCode(code) else code,
            initialBalance = Money.str(initialBalance),
            balance = Money.str(balance),
            currency = currency,
            status = status,
            expiresAt = expiresAt?.toUtcString(),
            createdAt = createdAt.toUtcString(),
        )

    private companion object {
        val customCodePattern = Regex("^[A-Z0-9-]{8,32}$")
    }
}
