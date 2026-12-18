package com.piashcse.feature.promotion

import com.piashcse.constants.PromotionType
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.PromotionDAO
import com.piashcse.database.entities.PromotionTable
import com.piashcse.database.entities.PromotionUsageDAO
import com.piashcse.database.entities.PromotionUsageTable
import com.piashcse.database.entities.ShopTable
import com.piashcse.database.entities.UserTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.utils.common.DateTimes
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.common.Money
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.extension.toPaginatedResponse
import com.piashcse.utils.validator.FieldValidationException
import com.piashcse.utils.validator.FieldViolation
import com.piashcse.utils.validator.ValidationException
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.math.BigDecimal
import java.time.LocalDateTime

@Serializable
data class PromotionRequest(
    val name: String,
    val type: PromotionType,
    @Contextual val value: BigDecimal,
    @Contextual val minOrderAmount: BigDecimal = BigDecimal.ZERO,
    @Contextual val maxDiscountAmount: BigDecimal? = null,
    val startsAt: String,
    val endsAt: String,
    val isActive: Boolean = true,
    val priority: Int = 0,
    val usageLimit: Int? = null,
    /** Null for platform-wide promotions; sellers must set their own shop. */
    val shopId: String? = null,
) {
    init {
        val violations =
            buildList {
                if (name.isBlank()) add(FieldViolation("name", "Promotion name is required"))
                if (value <= BigDecimal.ZERO) add(FieldViolation("value", "Promotion value must be positive"))
                if (type == PromotionType.PERCENTAGE && value > BigDecimal(100)) {
                    add(FieldViolation("value", "Percentage promotion cannot exceed 100"))
                }
                if (minOrderAmount < BigDecimal.ZERO) add(FieldViolation("minOrderAmount", "Minimum order amount cannot be negative"))
                maxDiscountAmount?.let {
                    if (it <= BigDecimal.ZERO) add(FieldViolation("maxDiscountAmount", "Max discount must be positive"))
                }
                usageLimit?.let {
                    if (it < 1) add(FieldViolation("usageLimit", "Usage limit must be at least 1"))
                }
            }
        if (violations.isNotEmpty()) throw FieldValidationException(violations)
    }
}

@Serializable
data class PromotionResponse(
    val id: String,
    val name: String,
    val type: PromotionType,
    val value: String,
    val minOrderAmount: String,
    val maxDiscountAmount: String?,
    val startsAt: String,
    val endsAt: String,
    val isActive: Boolean,
    val priority: Int,
    val usageLimit: Int?,
    val usageCount: Int,
    val shopId: String? = null,
    val createdAt: String?,
)

/** Result of applying the single best automatic promotion. */
data class PromotionMatch(
    val id: String,
    val name: String,
    val type: PromotionType,
    val discount: BigDecimal,
    val freeShipping: Boolean,
    val usageLimit: Int? = null,
    val usageCount: Int = 0,
    val shopId: String? = null,
)

class PromotionService {
    /** Must be called inside a DB transaction (checkout pricing path). */
    fun evaluateTx(
        amountUsd: BigDecimal,
        shopIds: Set<String>? = null,
    ): PromotionMatch? {
        if (amountUsd <= BigDecimal.ZERO) return null
        val now = currentUtc()
        val sellerShopId = shopIds?.takeIf { it.size == 1 }?.first()
        val scopeCondition =
            if (sellerShopId == null) {
                PromotionTable.shopId.isNull()
            } else {
                PromotionTable.shopId.isNull() or
                    (PromotionTable.shopId eq sellerShopId.entityID(ShopTable))
            }
        val promotion =
            PromotionDAO
                .find {
                    (PromotionTable.isActive eq true) and
                        (PromotionTable.startsAt lessEq now) and
                        (PromotionTable.endsAt greaterEq now) and
                        (PromotionTable.minOrderAmount lessEq amountUsd) and
                        scopeCondition
                }.forUpdate()
                .orderBy(PromotionTable.priority to SortOrder.DESC)
                .orderBy(PromotionTable.createdAt to SortOrder.ASC)
                .firstOrNull { promotion -> promotion.usageLimit?.let { limit -> promotion.usageCount < limit } ?: true }
                ?: return null

        val discount =
            when (promotion.type) {
                PromotionType.PERCENTAGE ->
                    Money
                        .percentOf(amountUsd, promotion.value)
                        .let { it.min(promotion.maxDiscountAmount ?: it) }
                PromotionType.FIXED -> promotion.value.min(amountUsd)
                PromotionType.FREE_SHIPPING -> BigDecimal.ZERO
            }
        return PromotionMatch(
            id = promotion.id.value,
            name = promotion.name,
            type = promotion.type,
            discount = Money.scale2(discount),
            freeShipping = promotion.type == PromotionType.FREE_SHIPPING,
            usageLimit = promotion.usageLimit,
            usageCount = promotion.usageCount,
            shopId = promotion.shopId?.value,
        )
    }

    /**
     * Evaluates automatic promotions per shop so multi-shop carts use each
     * shop's eligible seller promotion (or its eligible platform promotion)
     * against that shop's own subtotal. Locks candidate promotion rows.
     */
    fun evaluateForShopsTx(shopSubtotalsUsd: Map<String, BigDecimal>): Map<String, PromotionMatch> =
        shopSubtotalsUsd.entries
            .mapNotNull { (shopId, amountUsd) ->
                if (amountUsd <= BigDecimal.ZERO) {
                    null
                } else {
                    evaluateTx(amountUsd, setOf(shopId))?.let { shopId to it }
                }
            }.toMap()

    /**
     * Preview-safe variant of [evaluateForShopsTx]: suppresses a promotion when
     * its remaining usage cannot cover every matched split order.
     */
    fun evaluatePreviewForShopsTx(shopSubtotalsUsd: Map<String, BigDecimal>): Map<String, PromotionMatch> =
        evaluateForShopsTx(shopSubtotalsUsd)
            .entries
            .groupBy { it.value.id }
            .flatMap { (_, entries) ->
                val limit = entries.first().value.usageLimit
                val used = entries.first().value.usageCount
                if (limit == null || used + entries.size <= limit) entries else emptyList()
            }.associate { it.key to it.value }

    suspend fun evaluate(amountUsd: BigDecimal): PromotionMatch? = query { evaluateTx(amountUsd) }

    /**
     * Atomically reserves usage rows for all split orders. Must be called
     * inside the same DB transaction as the order write. Either every requested
     * usage fits under the limit (counter and rows are written together) or the
     * whole placement is rejected; rows are never inserted without the counter.
     */
    fun markUsedTx(
        promotionId: String,
        userId: String,
        orderIds: List<String>,
        checkoutReference: String,
    ) {
        if (orderIds.isEmpty()) return
        val promotion =
            PromotionDAO
                .find { PromotionTable.id eq promotionId }
                .forUpdate()
                .firstOrNull() ?: return
        val limit = promotion.usageLimit
        if (limit != null && promotion.usageCount + orderIds.size > limit) {
            throw ValidationException("Promotion usage limit reached")
        }
        // Each split order owns one usage row; keep the counter equal to the
        // number of active rows so per-order reversal is exact.
        promotion.usageCount += orderIds.size
        orderIds.forEach { orderId ->
            PromotionUsageDAO.new {
                this.promotionId = promotion.id
                this.userId = userId.entityID(UserTable)
                this.orderId = orderId.entityID(OrderTable)
                this.checkoutReference = checkoutReference
                this.usedAt = currentUtc()
            }
        }
    }

    /** Reserves one usage row per matched split order, grouped per promotion. */
    fun markMatchesUsedTx(
        matchesByShop: Map<String, PromotionMatch>,
        orderIdByShop: Map<String, String>,
        userId: String,
        checkoutReference: String,
    ) {
        matchesByShop.entries
            .groupBy { it.value.id }
            .forEach { (promotionId, entries) ->
                val orderIds = entries.mapNotNull { orderIdByShop[it.key] }
                if (orderIds.isNotEmpty()) {
                    markUsedTx(promotionId, userId, orderIds, checkoutReference)
                }
            }
    }

    suspend fun markUsed(
        promotionId: String,
        userId: String,
        orderIds: List<String>,
        checkoutReference: String,
    ) = query { markUsedTx(promotionId, userId, orderIds, checkoutReference) }

    /** Releases a promotion redemption when any order in the checkout is canceled/refunded. */
    fun reverseForOrderTx(orderId: String) {
        val rows =
            PromotionUsageDAO
                .find {
                    PromotionUsageTable.orderId eq orderId.entityID(OrderTable)
                }.toList()
        rows.filter { it.reversedAt == null }.forEach { row ->
            val promotion = PromotionDAO.findById(row.promotionId.value)
            if (promotion != null) {
                promotion.usageCount = (promotion.usageCount - 1).coerceAtLeast(0)
                row.reversedAt = currentUtc()
            }
        }
    }

    suspend fun list(
        active: Boolean?,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<PromotionResponse> = query { listPage(active, limit, offset) }

    suspend fun create(request: PromotionRequest): PromotionResponse =
        query {
            val (startsAt, endsAt) = parseWindow(request)
            PromotionDAO
                .new {
                    applyRequest(
                        request,
                        startsAt,
                        endsAt,
                        request.shopId?.takeIf { it.isNotBlank() }?.entityID(ShopTable),
                    )
                }.toResponse()
        }

    suspend fun update(
        id: String,
        request: PromotionRequest,
        requiredShopId: String? = null,
    ): PromotionResponse =
        query {
            val promotion = PromotionDAO.findById(id) ?: id.throwNotFound("Promotion")
            if (requiredShopId != null && promotion.shopId?.value != requiredShopId) {
                throw com.piashcse.utils.validator
                    .ForbiddenException("Promotion belongs to another shop")
            }
            val (startsAt, endsAt) = parseWindow(request)
            val resolvedShopId =
                request.shopId?.takeIf { it.isNotBlank() }?.entityID(ShopTable) ?: promotion.shopId
            promotion.apply { applyRequest(request, startsAt, endsAt, resolvedShopId) }.toResponse()
        }

    suspend fun delete(
        id: String,
        requiredShopId: String? = null,
    ): Boolean =
        query {
            val promotion = PromotionDAO.findById(id) ?: return@query false
            if (requiredShopId != null && promotion.shopId?.value != requiredShopId) {
                throw com.piashcse.utils.validator
                    .ForbiddenException("Promotion belongs to another shop")
            }
            // Preserve usage history; retiring is safer than hard delete.
            promotion.isActive = false
            true
        }

    suspend fun listForShop(
        shopId: String,
        active: Boolean?,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<PromotionResponse> = query { listPage(active, limit, offset, shopId) }

    suspend fun createForShop(
        shopId: String,
        request: PromotionRequest,
    ): PromotionResponse = create(request.copy(shopId = shopId))

    suspend fun updateForShop(
        shopId: String,
        id: String,
        request: PromotionRequest,
    ): PromotionResponse = update(id, request.copy(shopId = shopId), requiredShopId = shopId)

    suspend fun deleteForShop(
        shopId: String,
        id: String,
    ): Boolean = delete(id, requiredShopId = shopId)

    private fun listPage(
        active: Boolean?,
        limit: Int,
        offset: Int,
        shopId: String? = null,
    ): PaginatedResponse<PromotionResponse> {
        val query = PromotionTable.selectAll()
        shopId?.let { value ->
            query.andWhere { PromotionTable.shopId eq value.entityID(ShopTable) }
        }
        active?.let { query.andWhere { PromotionTable.isActive eq it } }
        return query
            .orderBy(PromotionTable.priority to SortOrder.DESC)
            .toPaginatedResponse(limit, offset) { PromotionDAO.wrapRow(it).toResponse() }
    }

    private fun parseWindow(request: PromotionRequest): Pair<LocalDateTime, LocalDateTime> {
        val startsAt = DateTimes.parseFlexible(request.startsAt, "startsAt")
        val endsAt = DateTimes.parseFlexible(request.endsAt, "endsAt", endOfDay = true)
        if (startsAt.isAfter(endsAt)) throw ValidationException("startsAt must be before endsAt")
        return startsAt to endsAt
    }

    private fun PromotionDAO.applyRequest(
        request: PromotionRequest,
        startsAt: LocalDateTime,
        endsAt: LocalDateTime,
        shopId: EntityID<String>?,
    ) {
        name = request.name
        type = request.type
        value = request.value
        minOrderAmount = request.minOrderAmount
        maxDiscountAmount = request.maxDiscountAmount
        this.startsAt = startsAt
        this.endsAt = endsAt
        isActive = request.isActive
        priority = request.priority
        usageLimit = request.usageLimit
        this.shopId = shopId
    }

    private fun PromotionDAO.toResponse() =
        PromotionResponse(
            id = id.value,
            name = name,
            type = type,
            value = Money.str(value),
            minOrderAmount = Money.str(minOrderAmount),
            maxDiscountAmount = maxDiscountAmount?.let { Money.str(it) },
            startsAt = startsAt.toUtcString(),
            endsAt = endsAt.toUtcString(),
            isActive = isActive,
            priority = priority,
            usageLimit = usageLimit,
            usageCount = usageCount,
            shopId = shopId?.value,
            createdAt = createdAt.toUtcString(),
        )
}
