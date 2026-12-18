package com.piashcse.feature.seller

import com.piashcse.database.entities.CommissionRuleDAO
import com.piashcse.database.entities.CommissionRuleTable
import com.piashcse.database.entities.CommissionRuleVersionDAO
import com.piashcse.database.entities.CommissionRuleVersionTable
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderItemDAO
import com.piashcse.database.entities.ProductCategoryTable
import com.piashcse.database.entities.ProductDAO
import com.piashcse.database.entities.ProductTable
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.SellerTable
import com.piashcse.database.entities.ShopTable
import com.piashcse.utils.common.Money
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.requireSellerByUserId
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.extension.toPaginatedResponse
import com.piashcse.utils.validator.FieldValidationException
import com.piashcse.utils.validator.FieldViolation
import com.piashcse.utils.validator.ValidationException
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class CommissionRuleRequest(
    val name: String,
    val sellerId: String? = null,
    val shopId: String? = null,
    val categoryId: String? = null,
    @Contextual val rate: BigDecimal,
    val priority: Int = 0,
    val isActive: Boolean = true,
) {
    init {
        if (name.isBlank()) throw FieldValidationException(listOf(FieldViolation("name", "Name is required")))
        if (name.length > 150) throw FieldValidationException(listOf(FieldViolation("name", "Name is too long")))
        if (rate < BigDecimal.ZERO || rate > BigDecimal("100")) {
            throw FieldValidationException(listOf(FieldViolation("rate", "Rate must be between 0 and 100")))
        }
    }
}

@Serializable
data class CommissionRuleResponse(
    val id: String,
    val name: String,
    val sellerId: String?,
    val shopId: String?,
    val categoryId: String?,
    val rate: String,
    val priority: Int,
    val isActive: Boolean,
    val version: Int = 1,
)

@Serializable
data class EffectiveCommissionResponse(
    val rate: String,
    val source: String,
    val ruleId: String? = null,
    val version: Int? = null,
)

@Serializable
data class OrderCommissionPreview(
    val orderId: String,
    val orderNumber: String,
    val subTotal: String,
    val discountAmount: String,
    val commissionAmount: String,
    val payoutAmount: String,
    val commissionRate: String,
    val currency: String,
)

/** Per-line commission snapshot captured when an order is paid. */
data class CommissionLineBreakdown(
    val orderItemId: String,
    val productId: String,
    val quantity: Int,
    val netAmount: BigDecimal,
    val rate: BigDecimal,
    val commissionAmount: BigDecimal,
)

data class OrderCommissionBreakdown(
    val lines: List<CommissionLineBreakdown>,
    val total: BigDecimal,
    val netTotal: BigDecimal,
)

/**
 * Commission resolution: most specific active rule wins.
 * Specificity: seller (4) > shop (2) > category (1); ties break on priority,
 * then the oldest rule, then rule id for deterministic ordering.
 */
class CommissionService {
    private val versionFallback = ConcurrentHashMap<String, Int>()

    fun resolveRateTx(
        seller: SellerDAO,
        categoryId: String? = null,
    ): BigDecimal =
        resolveRateFromRules(
            seller,
            categoryId,
            CommissionRuleDAO.find { CommissionRuleTable.isActive eq true }.toList(),
        )

    private fun resolveRateFromRules(
        seller: SellerDAO,
        categoryId: String?,
        rules: List<CommissionRuleDAO>,
    ): BigDecimal = matchingRule(seller, categoryId, rules)?.rate ?: seller.commissionRate

    private fun matchingRule(
        seller: SellerDAO,
        categoryId: String?,
        rules: List<CommissionRuleDAO>,
    ): CommissionRuleDAO? =
        rules
            .asSequence()
            .filter { rule ->
                val sellerOk = rule.sellerId == null || rule.sellerId?.value == seller.id.value
                val shopOk = rule.shopId == null || rule.shopId?.value == seller.shopId?.value
                val categoryOk = rule.categoryId == null || rule.categoryId?.value == categoryId
                sellerOk && shopOk && categoryOk
            }.minWithOrNull(
                compareByDescending<CommissionRuleDAO> { specificity(it) }
                    .thenByDescending { it.priority }
                    .thenBy { it.createdAt }
                    .thenBy { it.id.value },
            )

    /** Weighted commission across the order's lines, using each line's product category. */
    fun commissionForOrderTx(
        order: OrderDAO,
        seller: SellerDAO,
    ): BigDecimal = breakdownForOrderTx(order, seller).total

    /**
     * Per-line breakdown used both for the order payout and for persisted
     * snapshots. Discount allocation and tax stripping match [SellerTotals].
     */
    fun breakdownForOrderTx(
        order: OrderDAO,
        seller: SellerDAO,
    ): OrderCommissionBreakdown {
        val items = OrderItemDAO.itemsForOrder(order.id)
        if (items.isEmpty()) {
            return OrderCommissionBreakdown(emptyList(), BigDecimal.ZERO.setScale(2), BigDecimal.ZERO.setScale(2))
        }
        val productIds = items.map { it.productId }.distinct()
        val products = ProductDAO.find { ProductTable.id inList productIds }.associateBy { it.id.value }
        val rules = CommissionRuleDAO.find { CommissionRuleTable.isActive eq true }.toList()
        val inclusiveTax =
            items.fold(BigDecimal.ZERO) { acc, item ->
                if (item.taxInclusive) acc.add(item.taxAmount) else acc
            }
        // Only seller-funded discounts (coupons/promotions) reduce the seller's
        // base. Wallet points/credit and gift cards are platform payment
        // instruments and must not change commission.
        val sellerFundedDiscount = SellerTotals.sellerFundedDiscount(order)
        val netTotal =
            order.subTotal
                .subtract(sellerFundedDiscount)
                .subtract(inclusiveTax)
                .max(BigDecimal.ZERO)
        val lines =
            items.map { item ->
                val discountShare =
                    if (order.subTotal > BigDecimal.ZERO) {
                        Money.proportionalSplit(sellerFundedDiscount, item.total, order.subTotal)
                    } else {
                        BigDecimal.ZERO
                    }
                val netMerchandise =
                    if (item.taxInclusive) item.total.subtract(item.taxAmount) else item.total
                val net = netMerchandise.subtract(discountShare).max(BigDecimal.ZERO)
                val categoryId = products[item.productId.value]?.categoryId?.value
                val rate = resolveRateFromRules(seller, categoryId, rules)
                CommissionLineBreakdown(
                    orderItemId = item.id.value,
                    productId = item.productId.value,
                    quantity = item.quantity,
                    netAmount = Money.scale2(net),
                    rate = rate,
                    commissionAmount = Money.commission(net, rate),
                )
            }
        val total =
            Money
                .scale2(lines.fold(BigDecimal.ZERO) { acc, line -> acc.add(line.commissionAmount) })
                .max(BigDecimal.ZERO)
                .min(netTotal)
        return OrderCommissionBreakdown(lines, total, Money.scale2(netTotal))
    }

    fun commissionForItemTx(
        order: OrderDAO,
        orderItem: OrderItemDAO,
        seller: SellerDAO,
        amount: BigDecimal,
    ): BigDecimal {
        val categoryId = ProductDAO.findById(orderItem.productId.value)?.categoryId?.value
        return Money.commission(amount, resolveRateTx(seller, categoryId))
    }

    suspend fun effectiveRate(
        sellerUserId: String,
        categoryId: String? = null,
    ): EffectiveCommissionResponse =
        query {
            val seller = requireSellerByUserId(sellerUserId)
            val category = categoryId?.takeIf { it.isNotBlank() }
            val rules = CommissionRuleDAO.find { CommissionRuleTable.isActive eq true }.toList()
            val rule = matchingRule(seller, category, rules)
            val rate = rule?.rate ?: seller.commissionRate
            EffectiveCommissionResponse(
                rate = rate.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                source = if (rule != null) "rule" else "seller_default",
                ruleId = rule?.id?.value,
                version = rule?.let { versionForTx(it.id.value) },
            )
        }

    /** Per-order commission breakdown so sellers can reconcile a payout before requesting it. */
    suspend fun orderPreview(
        sellerUserId: String,
        orderId: String,
    ): OrderCommissionPreview =
        query {
            val seller = requireSellerByUserId(sellerUserId)
            val order = OrderDAO.findById(orderId) ?: orderId.throwNotFound("Order")
            if (order.shopId?.value == null || order.shopId?.value != seller.shopId?.value) {
                throw com.piashcse.utils.validator
                    .ForbiddenException("Order belongs to another shop")
            }
            val breakdown = breakdownForOrderTx(order, seller)
            val commission = breakdown.total
            val net = breakdown.netTotal
            val payout = net.subtract(commission).max(BigDecimal.ZERO)
            val rate =
                if (net > BigDecimal.ZERO) {
                    commission.multiply(BigDecimal(100)).divide(net, 2, RoundingMode.HALF_UP)
                } else {
                    BigDecimal.ZERO.setScale(2)
                }
            OrderCommissionPreview(
                orderId = order.id.value,
                orderNumber = order.orderNumber,
                subTotal = Money.str(order.subTotal),
                discountAmount = Money.str(order.discountAmount),
                commissionAmount = Money.str(commission),
                payoutAmount = Money.str(payout),
                commissionRate = rate.toPlainString(),
                currency = order.currency,
            )
        }

    suspend fun list(
        limit: Int,
        offset: Int,
    ): PaginatedResponse<CommissionRuleResponse> =
        query {
            val versions = versionsByRuleTx()
            CommissionRuleTable
                .selectAll()
                .toPaginatedResponse(limit, offset) {
                    CommissionRuleDAO.wrapRow(it).toResponse(versions[it[CommissionRuleTable.id].value] ?: 1)
                }
        }

    suspend fun create(request: CommissionRuleRequest): CommissionRuleResponse =
        query {
            validateRefs(request)
            val rule =
                CommissionRuleDAO.new {
                    name = request.name.trim()
                    sellerId = request.sellerId?.takeIf { it.isNotBlank() }?.entityID(SellerTable)
                    shopId = request.shopId?.takeIf { it.isNotBlank() }?.entityID(ShopTable)
                    categoryId = request.categoryId?.takeIf { it.isNotBlank() }?.entityID(ProductCategoryTable)
                    rate = request.rate
                    priority = request.priority
                    isActive = request.isActive
                }
            setVersionTx(rule.id.value, 1)
            rule.toResponse(1)
        }

    suspend fun update(
        id: String,
        request: CommissionRuleRequest,
    ): CommissionRuleResponse =
        query {
            validateRefs(request)
            val rule = CommissionRuleDAO.findById(id) ?: id.throwNotFound("Commission rule")
            rule.apply {
                name = request.name.trim()
                sellerId = request.sellerId?.takeIf { it.isNotBlank() }?.entityID(SellerTable)
                shopId = request.shopId?.takeIf { it.isNotBlank() }?.entityID(ShopTable)
                categoryId = request.categoryId?.takeIf { it.isNotBlank() }?.entityID(ProductCategoryTable)
                rate = request.rate
                priority = request.priority
                isActive = request.isActive
            }
            val version = (versionForTx(id) ?: 0) + 1
            setVersionTx(id, version)
            rule.toResponse(version)
        }

    suspend fun delete(id: String): Boolean =
        query {
            val rule = CommissionRuleDAO.findById(id) ?: return@query false
            rule.delete()
            versionFallback.remove(id)
            if (SellerSchemaSupport.tableExists("commission_rule_version")) {
                CommissionRuleVersionDAO
                    .find { CommissionRuleVersionTable.ruleId eq id.entityID(CommissionRuleTable) }
                    .forEach { it.delete() }
            }
            true
        }

    private fun versionsByRuleTx(): Map<String, Int> {
        val fallback = versionFallback.toMap()
        if (!SellerSchemaSupport.tableExists("commission_rule_version")) {
            return fallback
        }
        val persisted = CommissionRuleVersionDAO.all().associate { it.ruleId.value to it.version }
        return persisted + fallback
    }

    private fun versionForTx(ruleId: String): Int? {
        val fallback = versionFallback[ruleId]
        if (!SellerSchemaSupport.tableExists("commission_rule_version")) return fallback
        val persisted =
            CommissionRuleVersionDAO
                .find {
                    CommissionRuleVersionTable.ruleId eq ruleId.entityID(CommissionRuleTable)
                }.firstOrNull()
                ?.version
        return fallback ?: persisted
    }

    private fun setVersionTx(
        ruleId: String,
        version: Int,
    ) {
        versionFallback[ruleId] = version
        if (!SellerSchemaSupport.tableExists("commission_rule_version")) return
        val existing =
            CommissionRuleVersionDAO
                .find {
                    CommissionRuleVersionTable.ruleId eq ruleId.entityID(CommissionRuleTable)
                }.firstOrNull()
        if (existing != null) {
            existing.version = version
        } else {
            CommissionRuleVersionDAO.new {
                this.ruleId = ruleId.entityID(CommissionRuleTable)
                this.version = version
            }
        }
    }

    private fun validateRefs(request: CommissionRuleRequest) {
        request.sellerId?.takeIf { it.isNotBlank() }?.let {
            if (SellerDAO.findById(it) == null) throw ValidationException("Seller not found")
        }
        request.shopId?.takeIf { it.isNotBlank() }?.let {
            if (com.piashcse.database.entities.ShopDAO
                    .findById(it) == null
            ) {
                throw ValidationException("Shop not found")
            }
        }
        request.categoryId?.takeIf { it.isNotBlank() }?.let {
            if (ProductCategoryTable.selectAll().where { ProductCategoryTable.id eq it.entityID(ProductCategoryTable) }.count() == 0L) {
                throw ValidationException("Category not found")
            }
        }
    }

    private fun specificity(rule: CommissionRuleDAO): Int =
        (if (rule.sellerId != null) 4 else 0) +
            (if (rule.shopId != null) 2 else 0) +
            (if (rule.categoryId != null) 1 else 0)

    private fun CommissionRuleDAO.toResponse(version: Int = 1) =
        CommissionRuleResponse(
            id = id.value,
            name = name,
            sellerId = sellerId?.value,
            shopId = shopId?.value,
            categoryId = categoryId?.value,
            rate = rate.toPlainString(),
            priority = priority,
            isActive = isActive,
            version = version,
        )
}
