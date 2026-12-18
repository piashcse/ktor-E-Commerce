package com.piashcse.feature.review_rating

import com.piashcse.constants.Message
import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.ProductStatus
import com.piashcse.constants.ReviewStatus
import com.piashcse.constants.ShopStatus
import com.piashcse.database.entities.OrderItemTable
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.ProductDAO
import com.piashcse.database.entities.ProductTable
import com.piashcse.database.entities.ReviewHelpfulVoteDAO
import com.piashcse.database.entities.ReviewHelpfulVoteTable
import com.piashcse.database.entities.ReviewImageDAO
import com.piashcse.database.entities.ReviewImageTable
import com.piashcse.database.entities.ReviewRatingDAO
import com.piashcse.database.entities.ReviewRatingTable
import com.piashcse.database.entities.ShopDAO
import com.piashcse.database.entities.UserTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.event.OutboxAggregate
import com.piashcse.event.OutboxPublisher
import com.piashcse.event.ProductReviewCreatedEvent
import com.piashcse.event.ReviewReplyEvent
import com.piashcse.feature.product.CatalogValidation
import com.piashcse.mapper.toReviewRatingResponse
import com.piashcse.model.request.ReviewRatingRequest
import com.piashcse.model.response.RatingBucket
import com.piashcse.model.response.ReviewRatingResponse
import com.piashcse.model.response.ReviewSummaryResponse
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.*
import com.piashcse.utils.validator.ForbiddenException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.math.BigDecimal

class ReviewRatingRepositoryImpl : ReviewRatingRepository {
    private fun recalculateProductRating(productId: String) {
        val product = ProductDAO.findById(productId) ?: return
        // Single SQL aggregate instead of five per-star count queries.
        val rows =
            ReviewRatingTable
                .select(ReviewRatingTable.rating, ReviewRatingTable.id.count())
                .where {
                    (ReviewRatingTable.productId eq productId) and
                        (ReviewRatingTable.status eq ReviewStatus.ACTIVE)
                }.groupBy(ReviewRatingTable.rating)
                .toList()
        val counts =
            rows.associate { row ->
                row[ReviewRatingTable.rating] to row[ReviewRatingTable.id.count()].toInt()
            }
        val totalReviews = counts.values.sum()
        if (totalReviews == 0) {
            product.rating = BigDecimal.ZERO
            product.totalReviews = 0
        } else {
            val weighted = counts.entries.sumOf { (rating, count) -> rating * count }
            product.rating =
                BigDecimal(weighted)
                    .divide(BigDecimal(totalReviews), 2, java.math.RoundingMode.HALF_UP)
            product.totalReviews = totalReviews
        }
    }

    private fun validateContent(
        review: String,
        title: String?,
    ) {
        if (review.isBlank()) throw ValidationException("Review text must not be blank")
        if (review.length > ReviewRatingRequest.MAX_REVIEW_TEXT_LENGTH) {
            throw ValidationException("Review text must be at most ${ReviewRatingRequest.MAX_REVIEW_TEXT_LENGTH} characters")
        }
        if (title != null) {
            if (title.isBlank()) throw ValidationException("Title must not be blank")
            if (title.length > ReviewRatingRequest.MAX_TITLE_LENGTH) {
                throw ValidationException("Title must be at most ${ReviewRatingRequest.MAX_TITLE_LENGTH} characters")
            }
        }
    }

    override suspend fun getReviewSummary(productId: String): ReviewSummaryResponse =
        query {
            val counts = (1..5).associateWith { 0 }.toMutableMap()
            ReviewRatingTable
                .select(ReviewRatingTable.rating, ReviewRatingTable.id.count())
                .where {
                    (ReviewRatingTable.productId eq productId) and
                        (ReviewRatingTable.status eq ReviewStatus.ACTIVE)
                }.groupBy(ReviewRatingTable.rating)
                .forEach { row ->
                    counts[row[ReviewRatingTable.rating]] = row[ReviewRatingTable.id.count()].toInt()
                }
            val total = counts.values.sum()
            val weighted = counts.entries.sumOf { (rating, count) -> rating * count }
            val average =
                if (total == 0) {
                    0.0
                } else {
                    BigDecimal(weighted)
                        .divide(BigDecimal(total), 2, java.math.RoundingMode.HALF_UP)
                        .toDouble()
                }
            ReviewSummaryResponse(
                productId = productId,
                total = total,
                average = average,
                buckets = (5 downTo 1).map { RatingBucket(it, counts[it] ?: 0) },
            )
        }

    private fun imagesFor(reviewIds: List<EntityID<String>>): Map<String, List<String>> {
        if (reviewIds.isEmpty()) return emptyMap()
        return ReviewImageDAO.find { ReviewImageTable.reviewId inList reviewIds }
            .orderBy(ReviewImageTable.sortOrder to SortOrder.ASC)
            .groupBy { it.reviewId.value }
            .mapValues { (_, rows) -> rows.map { it.imageUrl } }
    }

    private fun ReviewRatingDAO.toResponseWithImages(includeModeration: Boolean = false): ReviewRatingResponse =
        toReviewRatingResponse(imagesFor(listOf(id))[id.value].orEmpty(), includeModeration)

    override suspend fun getReviewRating(
        productId: String,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<ReviewRatingResponse> =
        query {
            val (totalCount, rows) =
                ReviewRatingTable.selectAll()
                    .andWhere { ReviewRatingTable.productId eq productId }
                    .andWhere { ReviewRatingTable.status eq ReviewStatus.ACTIVE }
                    .toPaginatedList(limit, offset) { ReviewRatingDAO.wrapRow(it) }
            val images = imagesFor(rows.map { it.id })
            PaginatedResponse(
                rows.map { it.toReviewRatingResponse(images[it.id.value].orEmpty(), includeUserId = false) },
                com.piashcse.utils.common.PaginationMetadata(totalCount, limit, offset),
            )
        }

    override suspend fun getReviews(
        status: ReviewStatus?,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<ReviewRatingResponse> =
        query {
            val query = ReviewRatingTable.selectAll()
            status?.let { query.andWhere { ReviewRatingTable.status eq it } }
            val (totalCount, rows) =
                query.orderBy(ReviewRatingTable.createdAt to SortOrder.DESC)
                    .toPaginatedList(limit, offset) { ReviewRatingDAO.wrapRow(it) }
            val images = imagesFor(rows.map { it.id })
            PaginatedResponse(
                rows.map { it.toReviewRatingResponse(images[it.id.value].orEmpty(), includeModeration = true) },
                com.piashcse.utils.common.PaginationMetadata(totalCount, limit, offset),
            )
        }

    override suspend fun addReviewRating(
        userId: String,
        reviewRating: ReviewRatingRequest,
    ): ReviewRatingResponse {
        val response =
            query {
                if (reviewRating.rating < 1 || reviewRating.rating > 5) {
                    throw ValidationException(Message.Validation.RATING_OUT_OF_RANGE)
                }
                validateContent(reviewRating.reviewText, reviewRating.title)
                CatalogValidation.validateImageUrls(
                    reviewRating.images,
                    maxCount = ReviewRatingRequest.MAX_IMAGES,
                )
                val product =
                    ProductDAO.findById(reviewRating.productId)
                        ?: reviewRating.productId.throwNotFound("Product")
                if (product.deletedAt != null || product.status != ProductStatus.ACTIVE) {
                    throw ValidationException("Cannot review an inactive product")
                }
                val shopId =
                    product.shopId?.value
                        ?: throw ValidationException("Cannot review a product without an approved shop")
                val shop = ShopDAO.findById(shopId) ?: throw ValidationException("Product's shop was not found")
                if (shop.status != ShopStatus.APPROVED) {
                    throw ValidationException("Cannot review a product from a non-approved shop")
                }
                ReviewRatingDAO.find { ReviewRatingTable.userId eq userId and (ReviewRatingTable.productId eq reviewRating.productId) }
                    .singleOrNull()?.let {
                        throw it.productId.value.throwConflict("Review")
                    } ?: run {
                    // Single EXISTS query across paid, delivered/received orders.
                    val verified =
                        OrderItemTable.innerJoin(OrderTable)
                            .select(OrderItemTable.id)
                            .where {
                                (OrderItemTable.productId eq reviewRating.productId.entityID(ProductTable)) and
                                    (OrderTable.userId eq userId.entityID(UserTable)) and
                                    (OrderTable.paymentStatus eq PaymentStatus.COMPLETED) and
                                    (OrderTable.status inList listOf(OrderStatus.DELIVERED, OrderStatus.RECEIVED))
                            }.limit(1)
                            .any()
                    val review =
                        ReviewRatingDAO.new {
                            this.userId = userId.entityID(UserTable)
                            productId = reviewRating.productId.entityID(ProductTable)
                            reviewText = reviewRating.reviewText.trim()
                            title = reviewRating.title?.trim()?.takeIf { it.isNotBlank() }
                            rating = reviewRating.rating
                            isVerifiedPurchase = verified
                            status = ReviewStatus.ACTIVE
                        }
                    reviewRating.images.forEachIndexed { index, url ->
                        ReviewImageDAO.new {
                            this.reviewId = review.id
                            imageUrl = url
                            sortOrder = index
                        }
                    }
                    recalculateProductRating(reviewRating.productId)
                    val created = review.toResponseWithImages()
                    OutboxPublisher.enqueueTx(
                        OutboxAggregate.PRODUCT,
                        created.productId,
                        ProductReviewCreatedEvent(
                            created.id,
                            created.productId,
                            userId,
                            created.rating,
                            created.reviewText,
                        ),
                    )
                    created
                }
            }
        return response
    }

    override suspend fun updateReviewRating(
        userId: String,
        reviewId: String,
        review: String,
        rating: Int,
        title: String?,
    ): ReviewRatingResponse =
        query {
            if (rating < 1 || rating > 5) {
                throw ValidationException(Message.Validation.RATING_OUT_OF_RANGE)
            }
            validateContent(review, title)
            ReviewRatingDAO.find { ReviewRatingTable.id eq reviewId }
                .singleOrNull()?.let {
                    it.verifyOwnership(userId, "review") { r -> r.userId.value }
                    if (it.status != ReviewStatus.ACTIVE) {
                        throw ValidationException("Only active reviews can be edited")
                    }
                    it.reviewText = review.trim()
                    it.rating = rating
                    if (title != null) it.title = title.trim()
                    recalculateProductRating(it.productId.value)
                    it.toResponseWithImages()
                } ?: reviewId.throwNotFound("Review")
        }

    override suspend fun markHelpful(
        userId: String,
        reviewId: String,
        helpful: Boolean,
    ): ReviewRatingResponse =
        query {
            // Lock the review row so concurrent votes/counter updates serialize.
            val r =
                ReviewRatingDAO.find { ReviewRatingTable.id eq reviewId }
                    .forUpdate()
                    .firstOrNull() ?: reviewId.throwNotFound("Review")
            if (r.status != ReviewStatus.ACTIVE) reviewId.throwNotFound("Review")
            if (r.userId.value == userId) throw ValidationException("You cannot vote on your own review")
            val existingVote =
                ReviewHelpfulVoteDAO.find {
                    (ReviewHelpfulVoteTable.reviewId eq r.id) and (ReviewHelpfulVoteTable.userId eq userId.entityID(UserTable))
                }.firstOrNull()

            if (helpful) {
                if (existingVote == null) {
                    ReviewHelpfulVoteDAO.new {
                        this.reviewId = r.id
                        this.userId = userId.entityID(UserTable)
                        this.helpful = true
                    }
                    r.helpfulCount += 1
                } else if (!existingVote.helpful) {
                    existingVote.helpful = true
                    r.notHelpfulCount = (r.notHelpfulCount - 1).coerceAtLeast(0)
                    r.helpfulCount += 1
                }
            } else {
                // Contract: helpful=false removes the caller's vote.
                existingVote?.let { vote ->
                    if (vote.helpful) {
                        r.helpfulCount = (r.helpfulCount - 1).coerceAtLeast(0)
                    } else {
                        r.notHelpfulCount = (r.notHelpfulCount - 1).coerceAtLeast(0)
                    }
                    vote.delete()
                }
            }
            r.toResponseWithImages()
        }

    override suspend fun updateReviewImages(
        userId: String,
        reviewId: String,
        images: List<String>,
    ): ReviewRatingResponse =
        query {
            val review = ReviewRatingDAO.findById(reviewId) ?: reviewId.throwNotFound("Review")
            review.verifyOwnership(userId, "review") { r -> r.userId.value }
            if (review.status != ReviewStatus.ACTIVE) {
                throw ValidationException("Only active reviews can be edited")
            }
            CatalogValidation.validateImageUrls(images, maxCount = ReviewRatingRequest.MAX_IMAGES)
            ReviewImageDAO.find { ReviewImageTable.reviewId eq review.id }.forEach { it.delete() }
            images.forEachIndexed { index, url ->
                ReviewImageDAO.new {
                    this.reviewId = review.id
                    imageUrl = url
                    sortOrder = index
                }
            }
            review.toResponseWithImages()
        }

    override suspend fun moderateReview(
        reviewId: String,
        status: ReviewStatus,
        reason: String?,
    ): ReviewRatingResponse =
        query {
            if (reason != null && reason.length > 500) {
                throw ValidationException("Moderation reason must be at most 500 characters")
            }
            val review = ReviewRatingDAO.findById(reviewId) ?: reviewId.throwNotFound("Review")
            review.status = status
            review.moderationReason = if (status == ReviewStatus.ACTIVE) null else reason?.takeIf { it.isNotBlank() }
            recalculateProductRating(review.productId.value)
            review.toResponseWithImages(includeModeration = true)
        }

    override suspend fun replyAsSeller(
        userId: String,
        reviewId: String,
        reply: String,
    ): ReviewRatingResponse {
        val trimmed = reply.trim()
        if (trimmed.isBlank()) throw ValidationException("Reply cannot be blank")
        if (trimmed.length > 2000) throw ValidationException("Reply must be at most 2000 characters")
        val response =
            query {
                val review = ReviewRatingDAO.findById(reviewId) ?: reviewId.throwNotFound("Review")
                val product = ProductDAO.findById(review.productId.value) ?: throw ValidationException(Message.Products.NOT_FOUND)
                val shopId = product.shopId?.value ?: throw ForbiddenException("Product has no shop")
                val seller = requireSellerByUserId(userId)
                // Active shop staff resolve to the inviting shop through requireSellerByUserId.
                if (!sellerOwnsShop(seller, shopId)) throw ForbiddenException(Message.Products.NOT_SHOP_OWNER)
                review.sellerReply = trimmed
                review.sellerRepliedAt = currentUtc()
                val response = review.toResponseWithImages()
                response.userId?.let {
                    OutboxPublisher.enqueueTx(
                        OutboxAggregate.PRODUCT,
                        response.productId,
                        ReviewReplyEvent(response.id, it, response.sellerReply.orEmpty()),
                    )
                }
                response
            }
        return response
    }

    override suspend fun deleteReviewRating(
        userId: String,
        reviewId: String,
    ): String =
        query {
            ReviewRatingDAO.find { ReviewRatingTable.id eq reviewId }
                .singleOrNull()?.let {
                    it.verifyOwnership(userId, "review") { r -> r.userId.value }
                    val productId = it.productId.value
                    ReviewHelpfulVoteDAO.find { ReviewHelpfulVoteTable.reviewId eq it.id }.forEach { vote -> vote.delete() }
                    ReviewImageDAO.find { ReviewImageTable.reviewId eq it.id }.forEach { image -> image.delete() }
                    it.delete()
                    recalculateProductRating(productId)
                    reviewId
                } ?: reviewId.throwNotFound("Review")
        }
}
