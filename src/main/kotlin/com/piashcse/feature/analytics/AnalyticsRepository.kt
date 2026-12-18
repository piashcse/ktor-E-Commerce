package com.piashcse.feature.analytics

import com.piashcse.constants.AnalyticsEventType
import com.piashcse.constants.Localization
import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.RefundStatus
import com.piashcse.database.entities.AnalyticsEventDAO
import com.piashcse.database.entities.AnalyticsEventTable
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderItemDAO
import com.piashcse.database.entities.OrderItemTable
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.ProductDAO
import com.piashcse.database.entities.ProductTable
import com.piashcse.database.entities.RefundRequestTable
import com.piashcse.database.entities.UserTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.utils.common.DateTimes
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.readQuery
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.select
import java.math.BigDecimal
import java.time.LocalDateTime

data class AnalyticsAttributionOrder(
    val source: String?,
    val medium: String?,
    val campaign: String?,
    val total: BigDecimal,
    val fxRate: BigDecimal,
)

data class AnalyticsProductEvent(
    val productId: String,
    val eventType: AnalyticsEventType,
    val sessionId: String,
)

data class AnalyticsOrderRef(
    val id: String,
    val fxRate: BigDecimal,
    val attributionSessionId: String? = null,
)

data class AnalyticsOrderItem(
    val productId: String,
    val orderId: String,
    val quantity: Int,
    val total: BigDecimal,
    val discountAmount: BigDecimal = BigDecimal.ZERO,
    val orderItemId: String = "",
)

interface AnalyticsRepository {
    suspend fun track(
        userId: String?,
        events: List<AnalyticsEventRequest>,
    ): AnalyticsIngestResponse

    suspend fun funnelSessions(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Map<AnalyticsEventType, Set<String>>

    suspend fun purchaseSessions(
        start: LocalDateTime,
        end: LocalDateTime,
        trackedSessions: Set<String>,
    ): Long

    suspend fun attributionOrders(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<AnalyticsAttributionOrder>

    suspend fun productEvents(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<AnalyticsProductEvent>

    suspend fun completedOrders(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<AnalyticsOrderRef>

    suspend fun orderItems(orderIds: List<String>): List<AnalyticsOrderItem>

    suspend fun refundedByOrderItem(orderIds: List<String>): Map<String, BigDecimal>

    suspend fun productNames(productIds: Set<String>): Map<String, String>
}

class AnalyticsRepositoryImpl : AnalyticsRepository {
    private val currencyPattern = Regex("^[A-Z]{3}$")
    private val maxValue = BigDecimal("1000000000")

    @Suppress("ComplexCondition")
    override suspend fun track(
        userId: String?,
        events: List<AnalyticsEventRequest>,
    ): AnalyticsIngestResponse =
        query {
            val now = currentUtc()
            var accepted = 0
            var rejected = 0
            events.forEach { event ->
                val occurredAt = parseOccurredAt(event.occurredAt, now)
                val valueOk = event.value == null || (event.value >= BigDecimal.ZERO && event.value <= maxValue)
                val rawCurrency =
                    event.currency
                        ?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?.uppercase()
                val currencyOk = rawCurrency == null || currencyPattern.matches(rawCurrency)
                val sessionOk = event.sessionId.isNotBlank() && event.sessionId.length <= 100
                val occurredAtOk =
                    occurredAt != null &&
                        !occurredAt.isAfter(now.plusMinutes(5)) &&
                        !occurredAt.isBefore(now.minusYears(1))
                // Do not let a public caller probe or insert dangling foreign
                // keys: unknown product/order references are rejected quietly.
                val productOk = event.productId == null || ProductDAO.findById(event.productId) != null
                val orderOk = event.orderId == null || OrderDAO.findById(event.orderId) != null
                if (!sessionOk || !occurredAtOk || !valueOk || !currencyOk || !productOk || !orderOk) {
                    rejected++
                    return@forEach
                }
                AnalyticsEventDAO.new {
                    this.sessionId = event.sessionId
                    this.userId = userId?.entityID(UserTable)
                    this.eventType = event.eventType
                    this.productId = event.productId?.entityID(ProductTable)
                    this.orderId = event.orderId?.entityID(OrderTable)
                    this.path = event.path?.take(500)
                    this.referrer = event.referrer?.take(500)
                    this.utmSource = event.utmSource?.take(100)
                    this.utmMedium = event.utmMedium?.take(100)
                    this.utmCampaign = event.utmCampaign?.take(150)
                    this.utmTerm = event.utmTerm?.take(150)
                    this.utmContent = event.utmContent?.take(150)
                    this.locale = event.locale?.let { Localization.normalize(it) }
                    this.value = event.value
                    this.currency = rawCurrency
                    this.metadata = event.metadata?.take(10_000)
                    this.occurredAt = occurredAt!!
                }
                accepted++
            }
            AnalyticsIngestResponse(accepted = accepted, rejected = rejected)
        }

    private fun parseOccurredAt(
        raw: String?,
        now: LocalDateTime,
    ): LocalDateTime? {
        if (raw.isNullOrBlank()) return now
        return runCatching { DateTimes.parseFlexible(raw.trim(), "occurredAt") }.getOrNull()
    }

    override suspend fun funnelSessions(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Map<AnalyticsEventType, Set<String>> =
        readQuery {
            val types =
                listOf(
                    AnalyticsEventType.PAGE_VIEW,
                    AnalyticsEventType.PRODUCT_VIEW,
                    AnalyticsEventType.ADD_TO_CART,
                    AnalyticsEventType.CHECKOUT_START,
                )
            val sessions = types.associateWith { mutableSetOf<String>() }
            AnalyticsEventTable
                .select(AnalyticsEventTable.eventType, AnalyticsEventTable.sessionId)
                .withDistinct()
                .where {
                    (AnalyticsEventTable.occurredAt greaterEq start) and
                        (AnalyticsEventTable.occurredAt lessEq end) and
                        (AnalyticsEventTable.eventType inList types)
                }.forEach { row ->
                    sessions.getValue(row[AnalyticsEventTable.eventType]).add(row[AnalyticsEventTable.sessionId])
                }
            sessions
        }

    private fun completedOrderRange(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Op<Boolean> =
        (OrderTable.paymentStatus eq PaymentStatus.COMPLETED) and
            (OrderTable.status neq OrderStatus.CANCELED) and
            (OrderTable.createdAt greaterEq start) and
            (OrderTable.createdAt lessEq end)

    override suspend fun purchaseSessions(
        start: LocalDateTime,
        end: LocalDateTime,
        trackedSessions: Set<String>,
    ): Long =
        readQuery {
            if (trackedSessions.isEmpty()) {
                return@readQuery 0L
            }
            trackedSessions
                .toList()
                .chunked(500)
                .flatMap { chunk ->
                    OrderTable
                        .select(OrderTable.attributionSessionId)
                        .where {
                            completedOrderRange(start, end) and
                                (OrderTable.attributionSessionId inList chunk)
                        }.mapNotNull { it[OrderTable.attributionSessionId] }
                }.distinct()
                .size
                .toLong()
        }

    override suspend fun attributionOrders(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<AnalyticsAttributionOrder> =
        readQuery {
            OrderTable
                .select(
                    OrderTable.attributionSource,
                    OrderTable.attributionMedium,
                    OrderTable.attributionCampaign,
                    OrderTable.total,
                    OrderTable.fxRate,
                ).where { completedOrderRange(start, end) }
                .map {
                    AnalyticsAttributionOrder(
                        source = it[OrderTable.attributionSource],
                        medium = it[OrderTable.attributionMedium],
                        campaign = it[OrderTable.attributionCampaign],
                        total = it[OrderTable.total],
                        fxRate = it[OrderTable.fxRate],
                    )
                }
        }

    override suspend fun productEvents(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<AnalyticsProductEvent> =
        readQuery {
            AnalyticsEventTable
                .select(
                    AnalyticsEventTable.productId,
                    AnalyticsEventTable.eventType,
                    AnalyticsEventTable.sessionId,
                ).where {
                    (AnalyticsEventTable.occurredAt greaterEq start) and
                        (AnalyticsEventTable.occurredAt lessEq end) and
                        (AnalyticsEventTable.productId.isNotNull())
                }.mapNotNull { row ->
                    row[AnalyticsEventTable.productId]?.value?.let { productId ->
                        AnalyticsProductEvent(
                            productId = productId,
                            eventType = row[AnalyticsEventTable.eventType],
                            sessionId = row[AnalyticsEventTable.sessionId],
                        )
                    }
                }
        }

    override suspend fun completedOrders(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<AnalyticsOrderRef> =
        readQuery {
            OrderTable
                .select(OrderTable.id, OrderTable.fxRate, OrderTable.attributionSessionId)
                .where {
                    completedOrderRange(start, end)
                }.map {
                    AnalyticsOrderRef(
                        id = it[OrderTable.id].value,
                        fxRate = it[OrderTable.fxRate],
                        attributionSessionId = it[OrderTable.attributionSessionId],
                    )
                }
        }

    override suspend fun orderItems(orderIds: List<String>): List<AnalyticsOrderItem> =
        readQuery {
            if (orderIds.isEmpty()) {
                emptyList()
            } else {
                orderIds.distinct().chunked(500).flatMap { chunk ->
                    OrderItemDAO
                        .find { OrderItemTable.orderId inList chunk.map { it.entityID(OrderTable) } }
                        .map {
                            AnalyticsOrderItem(
                                productId = it.productId.value,
                                orderId = it.orderId.value,
                                quantity = it.quantity,
                                total = it.total,
                                discountAmount = it.discountAmount,
                                orderItemId = it.id.value,
                            )
                        }
                }
            }
        }

    override suspend fun refundedByOrderItem(orderIds: List<String>): Map<String, BigDecimal> =
        readQuery {
            if (orderIds.isEmpty()) {
                emptyMap()
            } else {
                val totals = mutableMapOf<String, BigDecimal>()
                orderIds.distinct().chunked(500).forEach { chunk ->
                    RefundRequestTable
                        .select(
                            RefundRequestTable.orderItemId,
                            RefundRequestTable.refundAmount,
                        ).where {
                            (RefundRequestTable.orderId inList chunk.map { it.entityID(OrderTable) }) and
                                (RefundRequestTable.status eq RefundStatus.REFUNDED)
                        }.forEach { row ->
                            val orderItemId = row[RefundRequestTable.orderItemId].value
                            val amount = (row[RefundRequestTable.refundAmount] ?: BigDecimal.ZERO).max(BigDecimal.ZERO)
                            totals[orderItemId] = (totals[orderItemId] ?: BigDecimal.ZERO).add(amount)
                        }
                }
                totals
            }
        }

    override suspend fun productNames(productIds: Set<String>): Map<String, String> =
        readQuery {
            if (productIds.isEmpty()) {
                emptyMap()
            } else {
                productIds
                    .toList()
                    .chunked(500)
                    .flatMap { chunk ->
                        ProductDAO
                            .find { ProductTable.id inList chunk.map { it.entityID(ProductTable) } }
                            .map { it.id.value to it.name }
                    }.toMap()
            }
        }
}
