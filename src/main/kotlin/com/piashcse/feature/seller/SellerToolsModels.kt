package com.piashcse.feature.seller

import com.piashcse.constants.DisputeStatus
import com.piashcse.constants.DisputeType
import com.piashcse.constants.ReviewStatus
import com.piashcse.utils.validator.FieldValidationException
import com.piashcse.utils.validator.FieldViolation
import kotlinx.serialization.Serializable

@Serializable
data class SellerReviewRequest(
    val orderId: String,
    val rating: Int,
    val comment: String? = null,
) {
    init {
        if (rating !in 1..5) throw FieldValidationException(listOf(FieldViolation("rating", "Rating must be 1..5")))
        if (comment != null && comment.length > 5000) {
            throw FieldValidationException(listOf(FieldViolation("comment", "Comment must be at most 5000 characters")))
        }
    }
}

@Serializable
data class SellerReviewStatusRequest(
    val status: ReviewStatus,
    val reason: String? = null,
)

@Serializable
data class SellerReviewResponse(
    val id: String,
    val sellerId: String,
    val shopId: String?,
    val userId: String? = null,
    val orderId: String? = null,
    val rating: Int,
    val comment: String?,
    val status: ReviewStatus,
    val sellerReply: String? = null,
    val sellerRepliedAt: String? = null,
    val moderationReason: String? = null,
    val createdAt: String?,
)

@Serializable
data class DisputeRequest(
    val orderId: String? = null,
    val sellerId: String? = null,
    val type: DisputeType,
    val subject: String,
    val description: String,
) {
    init {
        if (subject.isBlank()) throw FieldValidationException(listOf(FieldViolation("subject", "Subject is required")))
        if (subject.length > 200) {
            throw FieldValidationException(listOf(FieldViolation("subject", "Subject must be at most 200 characters")))
        }
        if (description.isBlank()) {
            throw FieldValidationException(listOf(FieldViolation("description", "Description is required")))
        }
    }
}

@Serializable
data class DisputeUpdateRequest(
    val status: DisputeStatus,
    val resolution: String? = null,
)

@Serializable
data class DisputeMessageRequest(
    val body: String,
    val isInternal: Boolean = false,
    val attachments: List<String> = emptyList(),
)

@Serializable
data class DisputeMessageResponse(
    val id: String,
    val authorId: String,
    val body: String,
    val isInternal: Boolean,
    val createdAt: String?,
    val attachments: List<String> = emptyList(),
)

@Serializable
data class DisputeDetailResponse(
    val dispute: DisputeResponse,
    val messages: List<DisputeMessageResponse>,
)

@Serializable
data class DisputeResponse(
    val id: String,
    val orderId: String?,
    val sellerId: String?,
    val userId: String,
    val type: DisputeType,
    val subject: String,
    val description: String,
    val status: DisputeStatus,
    val resolution: String?,
    val resolvedBy: String?,
    val resolvedAt: String?,
    val createdAt: String?,
)

@Serializable
data class SellerReviewReplyRequest(
    val reply: String,
) {
    init {
        if (reply.isBlank()) throw FieldValidationException(listOf(FieldViolation("reply", "Reply is required")))
        if (reply.length > 2000) {
            throw FieldValidationException(listOf(FieldViolation("reply", "Reply must be at most 2000 characters")))
        }
    }
}
