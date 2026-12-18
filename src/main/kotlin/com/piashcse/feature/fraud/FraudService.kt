package com.piashcse.feature.fraud

import com.piashcse.constants.AvsResult
import com.piashcse.constants.BlocklistType
import com.piashcse.constants.CvvResult
import com.piashcse.constants.FraudMetric
import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.RiskAction
import com.piashcse.constants.RiskDecision
import com.piashcse.database.entities.BlocklistEntryDAO
import com.piashcse.database.entities.BlocklistEntryTable
import com.piashcse.database.entities.FraudRuleDAO
import com.piashcse.database.entities.FraudRuleTable
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.PaymentDAO
import com.piashcse.database.entities.PaymentRiskDAO
import com.piashcse.database.entities.PaymentTable
import com.piashcse.database.entities.UserTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.mapper.toPaymentResponse
import com.piashcse.utils.common.DateTimes
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.common.Money
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.extension.toPaginatedResponse
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.math.BigDecimal
import java.math.RoundingMode

class FraudService {
    private data class RuleSnapshot(
        val name: String,
        val metric: FraudMetric,
        val windowMinutes: Int,
        val threshold: BigDecimal,
        val action: RiskAction,
        val priority: Int,
    )

    @Volatile
    private var rulesCache: Pair<Long, List<RuleSnapshot>>? = null

    private fun activeRules(): List<RuleSnapshot> {
        val now = System.currentTimeMillis()
        rulesCache?.let { (loadedAt, rules) ->
            if (now - loadedAt < RULE_CACHE_TTL_MS) return rules
        }
        val rules =
            FraudRuleDAO
                .find { FraudRuleTable.isActive eq true }
                .orderBy(FraudRuleTable.priority to SortOrder.DESC)
                .map {
                    RuleSnapshot(
                        name = it.name,
                        metric = it.metric,
                        windowMinutes = it.windowMinutes,
                        threshold = it.threshold,
                        action = it.action,
                        priority = it.priority,
                    )
                }
        rulesCache = now to rules
        return rules
    }

    /**
     * Evaluates blocklists and active velocity rules. Must run inside a DB transaction.
     * Strength order: BLOCK > REVIEW > REQUIRE_3DS > ALLOW.
     */
    fun evaluate(context: FraudContext): RiskAssessment {
        val reasons = mutableListOf<String>()
        var score = 0
        var decision = RiskDecision.ALLOW
        var requires3ds = false

        val normalizedEmail = context.email?.lowercase()
        val now = currentUtc()
        val candidateValues =
            listOfNotNull(
                context.userId,
                context.ipAddress,
                context.email,
                normalizedEmail,
            ).distinct()
        // Push active/expiry/value filters into SQL instead of scanning the whole
        // blocklist table on every payment attempt.
        val blocklisted =
            BlocklistEntryDAO
                .find {
                    (BlocklistEntryTable.isActive eq true) and
                        (BlocklistEntryTable.expiresAt.isNull() or (BlocklistEntryTable.expiresAt greater now)) and
                        (BlocklistEntryTable.value inList candidateValues)
                }.firstOrNull { entry ->
                    entry.isLive() &&
                        when (entry.type) {
                            BlocklistType.USER -> entry.value == context.userId
                            BlocklistType.EMAIL ->
                                normalizedEmail != null && entry.value.lowercase() == normalizedEmail
                            BlocklistType.IP -> entry.value == context.ipAddress
                        }
                }
        if (blocklisted != null) {
            return RiskAssessment(
                decision = RiskDecision.BLOCK,
                score = 100,
                reasons = listOf("Blocklisted ${blocklisted.type.name.lowercase()}: ${blocklisted.value}"),
            )
        }

        val metricCache = mutableMapOf<Pair<FraudMetric, Int>, BigDecimal>()
        activeRules().forEach { rule ->
            val value =
                metricCache.getOrPut(rule.metric to rule.windowMinutes) {
                    metricValue(rule.metric, rule.windowMinutes, context)
                }
            if (value > rule.threshold) {
                reasons += "${rule.name}: ${rule.metric} $value > ${rule.threshold.toPlainString()}"
                when (rule.action) {
                    RiskAction.BLOCK -> {
                        decision = RiskDecision.BLOCK
                        score = maxOf(score, 90)
                    }
                    RiskAction.REVIEW -> {
                        if (decision != RiskDecision.BLOCK) decision = RiskDecision.REVIEW
                        score = maxOf(score, 50)
                    }
                    RiskAction.REQUIRE_3DS -> {
                        requires3ds = true
                        score = maxOf(score, 25)
                    }
                    RiskAction.ALLOW -> Unit
                }
            }
        }
        return RiskAssessment(decision, score.coerceAtMost(100), reasons, requires3ds)
    }

    /** Must run inside the payment transaction. */
    fun recordRisk(
        payment: PaymentDAO,
        assessment: RiskAssessment,
        avsStatus: AvsResult = assessment.avsStatus,
        cvvStatus: CvvResult = assessment.cvvStatus,
    ) {
        payment.riskScore = assessment.score
        val decision =
            if (cvvStatus == CvvResult.MISMATCH || avsStatus == AvsResult.MISMATCH) {
                if (assessment.decision == RiskDecision.BLOCK) RiskDecision.BLOCK else RiskDecision.REVIEW
            } else {
                assessment.decision
            }
        payment.riskDecision = decision
        payment.threeDsEnforced = assessment.requires3ds
        payment.avsStatus = avsStatus
        payment.cvvStatus = cvvStatus
        PaymentRiskDAO.new {
            this.paymentId = payment.id
            this.score = assessment.score
            this.decision = decision
            this.reasons =
                (
                    assessment.reasons +
                        listOfNotNull(
                            if (cvvStatus == CvvResult.MISMATCH) "CVV mismatch" else null,
                            if (avsStatus == AvsResult.MISMATCH) "AVS mismatch" else null,
                        )
                ).joinToString("; ").takeIf { it.isNotBlank() }
            this.avsStatus = avsStatus
            this.cvvStatus = cvvStatus
            this.requires3ds = assessment.requires3ds
        }
    }

    suspend fun recordRiskResult(
        paymentId: String,
        request: RiskResultRequest,
    ) {
        query {
            val payment = PaymentDAO.findById(paymentId) ?: paymentId.throwNotFound("Payment")
            PaymentRiskDAO.new {
                this.paymentId = payment.id
                this.score = payment.riskScore
                this.decision = payment.riskDecision
                this.reasons = "AVS/CVV updated by admin"
                this.avsStatus = request.avsStatus
                this.cvvStatus = request.cvvStatus
                this.requires3ds = payment.threeDsEnforced
            }
            payment.avsStatus = request.avsStatus
            payment.cvvStatus = request.cvvStatus
            if ((request.cvvStatus == CvvResult.MISMATCH || request.avsStatus == AvsResult.MISMATCH) &&
                payment.riskDecision == RiskDecision.ALLOW
            ) {
                payment.riskDecision = RiskDecision.REVIEW
            }
        }
    }

    suspend fun listRules(): List<FraudRuleResponse> = query { FraudRuleDAO.all().map { it.toResponse() } }

    suspend fun createRule(request: FraudRuleRequest): FraudRuleResponse =
        query {
            FraudRuleDAO.new { applyRequest(request) }.toResponse()
        }.also { rulesCache = null }

    suspend fun updateRule(
        id: String,
        request: FraudRuleRequest,
    ): FraudRuleResponse =
        query {
            val rule = FraudRuleDAO.findById(id) ?: id.throwNotFound("Fraud rule")
            rule
                .apply {
                    applyRequest(request)
                }.toResponse()
        }.also { rulesCache = null }

    private fun FraudRuleDAO.applyRequest(request: FraudRuleRequest) {
        name = request.name
        metric = request.metric
        windowMinutes = request.windowMinutes
        threshold = request.threshold
        action = request.action
        priority = request.priority
        isActive = request.isActive
    }

    suspend fun deleteRule(id: String): Boolean =
        query {
            val rule = FraudRuleDAO.findById(id) ?: return@query false
            rule.delete()
            true
        }.also { rulesCache = null }

    suspend fun listBlocklist(): List<BlocklistResponse> = query { BlocklistEntryDAO.all().map { it.toResponse() } }

    suspend fun createBlocklistEntry(request: BlocklistRequest): BlocklistResponse =
        query {
            val existing =
                BlocklistEntryDAO
                    .find {
                        (BlocklistEntryTable.type eq request.type) and (BlocklistEntryTable.value eq request.value)
                    }.firstOrNull()
            if (existing != null) throw ValidationException("Blocklist entry already exists")
            BlocklistEntryDAO
                .new {
                    type = request.type
                    value = request.value
                    reason = request.reason
                    isActive = request.isActive
                    expiresAt = DateTimes.parseFlexibleOrNull(request.expiresAt, "expiresAt")
                }.toResponse()
        }

    suspend fun deleteBlocklistEntry(id: String): Boolean =
        query {
            val entry = BlocklistEntryDAO.findById(id) ?: return@query false
            entry.delete()
            true
        }

    suspend fun listHighRisk(
        limit: Int,
        offset: Int,
    ): PaginatedResponse<com.piashcse.model.response.PaymentResponse> =
        query {
            PaymentTable
                .selectAll()
                .andWhere { PaymentTable.riskDecision inList HIGH_RISK_DECISIONS }
                .toPaginatedResponse(limit, offset) {
                    PaymentDAO.wrapRow(it).toPaymentResponse().copy(
                        clientSecret = null,
                        nextActionUrl = null,
                    )
                }
        }

    private fun metricValue(
        metric: FraudMetric,
        windowMinutes: Int,
        context: FraudContext,
    ): BigDecimal {
        val since = currentUtc().minusMinutes(windowMinutes.toLong())
        val userId = context.userId.entityID(UserTable)
        return when (metric) {
            FraudMetric.ORDER_COUNT ->
                BigDecimal(
                    OrderDAO
                        .find {
                            (OrderTable.userId eq userId) and
                                (OrderTable.createdAt greaterEq since)
                        }.count(),
                )
            FraudMetric.ORDER_AMOUNT ->
                OrderDAO
                    .find {
                        (OrderTable.userId eq userId) and
                            (OrderTable.createdAt greaterEq since) and
                            (OrderTable.status neq OrderStatus.CANCELED)
                    }.fold(BigDecimal.ZERO) { acc, order ->
                        val usd =
                            if (order.fxRate > BigDecimal.ZERO) {
                                order.total.divide(order.fxRate, 2, RoundingMode.HALF_UP)
                            } else {
                                order.total
                            }
                        acc.add(usd)
                    }
            FraudMetric.PAYMENT_ATTEMPTS ->
                BigDecimal(
                    PaymentDAO
                        .find {
                            (PaymentTable.userId eq userId) and
                                (PaymentTable.createdAt greaterEq since) and
                                (PaymentTable.status neq PaymentStatus.REFUNDED)
                        }.count(),
                )
        }
    }

    private fun FraudRuleDAO.toResponse() =
        FraudRuleResponse(
            id = id.value,
            name = name,
            metric = metric,
            windowMinutes = windowMinutes,
            threshold = Money.str(threshold),
            action = action,
            priority = priority,
            isActive = isActive,
        )

    private fun BlocklistEntryDAO.toResponse() =
        BlocklistResponse(
            id = id.value,
            type = type,
            value = value,
            reason = reason,
            isActive = isActive,
            expiresAt = expiresAt?.toUtcString(),
            createdAt = createdAt.toUtcString(),
        )

    companion object {
        private const val RULE_CACHE_TTL_MS = 30_000L
        private val HIGH_RISK_DECISIONS = listOf(RiskDecision.REVIEW, RiskDecision.BLOCK)
    }
}
