package com.piashcse.feature.coupon

import com.piashcse.constants.CouponDiscountType
import com.piashcse.constants.Message
import com.piashcse.database.entities.CouponDAO
import com.piashcse.database.entities.CouponTable
import com.piashcse.database.entities.CouponUsageDAO
import com.piashcse.database.entities.CouponUsageTable
import com.piashcse.database.entities.ProductCategoryTable
import com.piashcse.database.entities.ShopTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.event.AdminAudit
import com.piashcse.model.request.CouponRequest
import com.piashcse.model.response.CouponResponse
import com.piashcse.utils.common.DateTimes
import com.piashcse.utils.common.Money
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.toPaginatedResponse
import com.piashcse.utils.validator.ForbiddenException
import com.piashcse.utils.validator.NotFoundException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.math.BigDecimal
import java.time.LocalDateTime

class CouponRepositoryImpl : CouponRepository {
    private fun auditCoupon(
        actorId: String?,
        action: String,
        couponId: String,
    ) {
        if (actorId.isNullOrBlank()) return
        AdminAudit.publish(actorId, action, "COUPON", couponId)
    }

    override suspend fun createCoupon(
        request: CouponRequest,
        actorId: String?,
    ): CouponResponse =
        query {
            createCouponRecord(
                request,
                request.shopId?.let { it.entityID(ShopTable) },
                actorId,
            )
        }

    override suspend fun updateCoupon(
        couponId: String,
        request: CouponRequest,
        actorId: String?,
    ): CouponResponse =
        query {
            val coupon = CouponDAO.findById(couponId) ?: throw NotFoundException(Message.Coupons.NOT_FOUND)
            updateCouponRecord(coupon, request, actorId, updateShopId = true)
        }

    override suspend fun getCoupons(
        limit: Int,
        offset: Int,
        code: String?,
        active: Boolean?,
    ): PaginatedResponse<CouponResponse> =
        query {
            val query = CouponTable.selectAll()
            code?.takeIf { it.isNotBlank() }?.let { value ->
                query.andWhere { CouponTable.code eq normalizeCode(value) }
            }
            active?.let { enabled ->
                query.andWhere { CouponTable.isActive eq enabled }
            }
            query
                .orderBy(CouponTable.createdAt to SortOrder.DESC)
                .toPaginatedResponse(limit, offset) {
                    CouponDAO.wrapRow(it).toResponse()
                }
        }

    override suspend fun getCouponByCode(code: String): CouponResponse? =
        query {
            val now = currentUtc()
            CouponDAO
                .find {
                    (CouponTable.code eq normalizeCode(code)) and
                        (CouponTable.isActive eq true) and
                        (CouponTable.startDate lessEq now) and
                        (CouponTable.endDate greaterEq now)
                }.firstOrNull()
                ?.toResponse()
        }

    override suspend fun deleteCoupon(couponId: String): Boolean =
        query {
            val coupon = CouponDAO.findById(couponId) ?: return@query false
            retireOrDeleteCoupon(coupon)
        }

    override suspend fun getSellerCoupons(
        shopId: String,
        limit: Int,
        offset: Int,
        active: Boolean?,
    ): PaginatedResponse<CouponResponse> =
        query {
            CouponTable
                .selectAll()
                .andWhere { CouponTable.shopId eq shopId.entityID(ShopTable) }
                .also { query ->
                    active?.let { query.andWhere { CouponTable.isActive eq it } }
                }.orderBy(CouponTable.createdAt to SortOrder.DESC)
                .toPaginatedResponse(limit, offset) { CouponDAO.wrapRow(it).toResponse() }
        }

    override suspend fun createSellerCoupon(
        shopId: String,
        request: CouponRequest,
        actorId: String?,
    ): CouponResponse =
        query {
            createCouponRecord(request, shopId.entityID(ShopTable), actorId)
        }

    override suspend fun updateSellerCoupon(
        shopId: String,
        couponId: String,
        request: CouponRequest,
        actorId: String?,
    ): CouponResponse =
        query {
            val coupon = CouponDAO.findById(couponId) ?: throw NotFoundException(Message.Coupons.NOT_FOUND)
            if (coupon.shopId?.value != shopId) throw ForbiddenException("Coupon belongs to another shop")
            updateCouponRecord(coupon, request, actorId, updateShopId = false)
        }

    override suspend fun deleteSellerCoupon(
        shopId: String,
        couponId: String,
    ): Boolean =
        query {
            val coupon = CouponDAO.findById(couponId) ?: return@query false
            if (coupon.shopId?.value != shopId) throw ForbiddenException("Coupon belongs to another shop")
            retireOrDeleteCoupon(coupon)
        }

    private fun createCouponRecord(
        request: CouponRequest,
        shopId: EntityID<String>?,
        actorId: String?,
    ): CouponResponse {
        val (startDate, endDate) = parseWindow(request)
        return CouponDAO
            .new {
                applyCouponRequest(request, startDate, endDate)
                this.shopId = shopId
            }.toResponse()
            .also { auditCoupon(actorId, "COUPON_CREATED", it.id) }
    }

    private fun updateCouponRecord(
        coupon: CouponDAO,
        request: CouponRequest,
        actorId: String?,
        updateShopId: Boolean,
    ): CouponResponse {
        val (startDate, endDate) = parseWindow(request)
        if (request.usageLimit != null && request.usageLimit < coupon.usageCount) {
            throw ValidationException("Usage limit cannot be lower than the current usage count (${coupon.usageCount})")
        }
        return coupon
            .apply {
                applyCouponRequest(request, startDate, endDate)
                if (updateShopId) this.shopId = request.shopId?.let { it.entityID(ShopTable) }
            }.toResponse()
            .also { auditCoupon(actorId, "COUPON_UPDATED", it.id) }
    }

    private fun retireOrDeleteCoupon(coupon: CouponDAO): Boolean {
        val used = CouponUsageDAO.find { CouponUsageTable.couponId eq coupon.id }.count()
        if (used > 0) {
            // Preserve redemption history; retire the coupon instead of hard-deleting.
            coupon.isActive = false
        } else {
            coupon.delete()
        }
        return true
    }

    private fun parseWindow(request: CouponRequest): Pair<LocalDateTime, LocalDateTime> {
        val startDate = DateTimes.parseFlexible(request.startDate, "startDate")
        val endDate = DateTimes.parseFlexible(request.endDate, "endDate", endOfDay = true)
        validateCouponRequest(request, startDate, endDate)
        return startDate to endDate
    }

    private fun CouponDAO.applyCouponRequest(
        request: CouponRequest,
        startDate: LocalDateTime,
        endDate: LocalDateTime,
    ) {
        code = normalizeCode(request.code)
        discountType = request.discountType
        discountValue = request.discountValue
        minOrderAmount = request.minOrderAmount
        maxDiscountAmount = request.maxDiscountAmount
        this.startDate = startDate
        this.endDate = endDate
        usageLimit = request.usageLimit
        perUserLimit = request.perUserLimit
        categoryId = request.categoryId?.let { it.entityID(ProductCategoryTable) }
        isActive = request.isActive
    }

    private fun normalizeCode(code: String): String = CouponRules.normalize(code)

    private fun validateCouponRequest(
        request: CouponRequest,
        startDate: LocalDateTime,
        endDate: LocalDateTime,
    ) {
        // Basic field constraints are enforced by CouponRequest (Valiktor). Only
        // cross-field and parsed-date rules remain here.
        if (request.discountType == CouponDiscountType.PERCENTAGE &&
            request.discountValue > BigDecimal(100)
        ) {
            throw ValidationException("Percentage discount must be between 0 and 100")
        }
        if (request.discountType == CouponDiscountType.FIXED &&
            request.discountValue.stripTrailingZeros().scale() > 2
        ) {
            throw ValidationException("Fixed discount value must have at most 2 decimal places")
        }
        if (startDate.isAfter(endDate)) {
            throw ValidationException("Coupon startDate must be before or equal to endDate")
        }
    }

    private fun CouponDAO.toResponse() =
        CouponResponse(
            id = id.value,
            code = code,
            discountType = discountType,
            discountValue = Money.str(discountValue),
            minOrderAmount = Money.str(minOrderAmount),
            maxDiscountAmount = maxDiscountAmount?.let { Money.str(it) },
            startDate = startDate.toString(),
            endDate = endDate.toString(),
            usageLimit = usageLimit,
            usageCount = usageCount,
            perUserLimit = perUserLimit,
            shopId = shopId?.value,
            categoryId = categoryId?.value,
            isActive = isActive,
        )
}
