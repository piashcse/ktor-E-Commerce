@file:OptIn(io.ktor.utils.io.ExperimentalKtorApi::class)

@file:Suppress("MatchingDeclarationName")

package com.piashcse.feature.seller

import com.piashcse.constants.DisputeStatus
import com.piashcse.constants.ReviewStatus
import com.piashcse.plugin.adminWriteRateLimit
import com.piashcse.plugin.created
import com.piashcse.plugin.customerOnlyAuth
import com.piashcse.plugin.jsonBody
import com.piashcse.plugin.ok
import com.piashcse.plugin.requireRole
import com.piashcse.plugin.sellerWriteRateLimit
import com.piashcse.plugin.standardErrors
import com.piashcse.utils.extension.currentUserId
import com.piashcse.utils.extension.pageRequest
import com.piashcse.utils.extension.parseEnum
import com.piashcse.utils.extension.requireUserType
import com.piashcse.utils.extension.respondCreated
import com.piashcse.utils.extension.respondDeleted
import com.piashcse.utils.extension.respondOk
import com.piashcse.utils.validator.NotFoundException
import io.ktor.server.request.receive
import io.ktor.server.request.requirePathParameter
import io.ktor.server.routing.*
import io.ktor.server.routing.openapi.describe
import org.koin.ktor.ext.inject

/** Public seller review listings. */
fun Route.sellerPublicRoutes() {
    val service: SellerToolsService by inject()
    get("{id}/reviews") {
        val (limit, offset) = call.pageRequest()
        call.respondOk(service.reviewsForSeller(call.requirePathParameter("id"), limit, offset))
    }.describe { summary = "List active reviews for a seller" }
}

/** Customer creates a seller review after delivery. */
fun Route.sellerReviewRoutes() {
    val service: SellerToolsService by inject()
    get {
        val (limit, offset) = call.pageRequest()
        val shopId =
            call.request.queryParameters["shopId"]?.takeIf { it.isNotBlank() }
                ?: throw com.piashcse.utils.validator
                    .ValidationException("shopId is required")
        call.respondOk(service.reviewsForShop(shopId, limit, offset))
    }.describe {
        summary = "List active seller reviews for a shop"
        description = "Public shop reputation; requires shopId"
    }

    customerOnlyAuth {
        get("mine") {
            val (limit, offset) = call.pageRequest()
            call.respondOk(service.reviewsForUser(call.currentUserId, limit, offset))
        }.describe { summary = "List my seller reviews" }

        post {
            call.respondCreated(service.createReview(call.currentUserId, call.receive<SellerReviewRequest>()))
        }.describe {
            summary = "Review a seller after delivery"
            requestBody { jsonBody<SellerReviewRequest>() }
            responses {
                created<SellerReviewResponse>("Review created")
                standardErrors()
            }
        }
    }
}

/** Seller reads reviews received by their shop. */
fun Route.sellerOwnReviewRoutes() {
    val service: SellerToolsService by inject()
    val reviewRatingRepo: com.piashcse.feature.review_rating.ReviewRatingRepository by inject()
    get {
        val (limit, offset) = call.pageRequest()
        call.respondOk(service.reviewsForSellerUser(call.currentUserId, limit, offset))
    }.describe { summary = "Seller: list reviews received" }

    sellerWriteRateLimit {
        post("products/{id}/reply") {
            val body = call.receive<SellerReviewReplyRequest>()
            val response =
                reviewRatingRepo.replyAsSeller(call.currentUserId, call.requirePathParameter("id"), body.reply)
            com.piashcse.event.AdminAudit.publish(
                actorUserId = call.currentUserId,
                action = "PRODUCT_REVIEW_REPLIED",
                resourceType = "PRODUCT_REVIEW",
                resourceId = response.id,
                details = response.sellerReply?.take(200),
            )
            call.respondOk(response)
        }.describe {
            summary = "Seller: reply to a product review"
            requestBody { jsonBody<SellerReviewReplyRequest>() }
        }

        post("{id}/reply") {
            val body = call.receive<SellerReviewReplyRequest>()
            call.respondOk(service.replyToSellerReview(call.currentUserId, call.requirePathParameter("id"), body.reply))
        }.describe {
            summary = "Seller: reply to a seller review"
            requestBody { jsonBody<SellerReviewReplyRequest>() }
        }
    }
}

/** Admin moderation of seller reviews. */
fun Route.sellerReviewAdminRoutes() {
    val service: SellerToolsService by inject()
    get {
        val (limit, offset) = call.pageRequest()
        val status = call.request.queryParameters["status"]?.parseEnum<ReviewStatus>("review status")
        call.respondOk(service.adminReviews(status, limit, offset))
    }.describe { summary = "Admin: list seller reviews" }

    adminWriteRateLimit {
        put("{id}/status") {
            val id = call.requirePathParameter("id")
            val body = call.receive<SellerReviewStatusRequest>()
            call.respondOk(service.updateReviewStatus(id, body.status, body.reason))
        }.describe {
            summary = "Admin: moderate a seller review"
            requestBody { jsonBody<SellerReviewStatusRequest>() }
            responses { ok<SellerReviewResponse>("Review updated") }
        }
    }
}

/** Buyer/seller dispute creation and history. */
fun Route.disputeRoutes() {
    val service: SellerToolsService by inject()
    requireRole {
        get {
            val (limit, offset) = call.pageRequest()
            call.respondOk(service.myDisputes(call.currentUserId, limit, offset))
        }.describe { summary = "List my disputes" }

        get("{id}") {
            call.respondOk(service.disputeDetail(call.currentUserId, call.requireUserType(), call.requirePathParameter("id")))
        }.describe { summary = "Get a dispute with its message thread" }

        post {
            call.respondCreated(service.createDispute(call.currentUserId, call.receive<DisputeRequest>()))
        }.describe {
            summary = "Open a dispute"
            requestBody { jsonBody<DisputeRequest>() }
            responses {
                created<DisputeResponse>("Dispute created")
                standardErrors()
            }
        }

        post("{id}/messages") {
            call.respondOk(
                service.addDisputeMessage(
                    call.currentUserId,
                    call.requireUserType(),
                    call.requirePathParameter("id"),
                    call.receive<DisputeMessageRequest>(),
                ),
            )
        }.describe {
            summary = "Add a message or evidence to a dispute"
            requestBody { jsonBody<DisputeMessageRequest>() }
        }
    }
}

/** Admin dispute resolution. */
fun Route.disputeAdminRoutes() {
    val service: SellerToolsService by inject()
    get {
        val (limit, offset) = call.pageRequest()
        val status = call.request.queryParameters["status"]?.parseEnum<DisputeStatus>("dispute status")
        call.respondOk(service.adminDisputes(status, limit, offset))
    }.describe { summary = "Admin: list disputes" }

    adminWriteRateLimit {
        put("{id}") {
            val id = call.requirePathParameter("id")
            call.respondOk(service.updateDispute(id, call.currentUserId, call.receive<DisputeUpdateRequest>()))
        }.describe {
            summary = "Admin: resolve/update a dispute"
            requestBody { jsonBody<DisputeUpdateRequest>() }
            responses {
                ok<DisputeResponse>("Dispute updated")
                standardErrors()
            }
        }
    }
}

/** Admin commission-rule management. */
fun Route.commissionAdminRoutes() {
    val service: CommissionService by inject()
    get {
        val (limit, offset) = call.pageRequest()
        call.respondOk(service.list(limit, offset))
    }.describe { summary = "List commission rules" }

    adminWriteRateLimit {
        post {
            call.respondCreated(service.create(call.receive<CommissionRuleRequest>()))
        }.describe {
            summary = "Create a commission rule"
            requestBody { jsonBody<CommissionRuleRequest>() }
            responses { created<CommissionRuleResponse>("Commission rule created") }
        }

        put("{id}") {
            call.respondOk(
                service.update(call.requirePathParameter("id"), call.receive<CommissionRuleRequest>()),
            )
        }.describe {
            summary = "Update a commission rule"
            requestBody { jsonBody<CommissionRuleRequest>() }
            responses { ok<CommissionRuleResponse>("Commission rule updated") }
        }

        delete("{id}") {
            val id = call.requirePathParameter("id")
            if (!service.delete(id)) throw NotFoundException("Commission rule not found")
            call.respondDeleted("Commission rule deleted")
        }.describe { summary = "Delete a commission rule" }
    }
}

/** Seller's effective commission rate. */
fun Route.commissionSellerRoutes() {
    val service: CommissionService by inject()
    get {
        call.respondOk(
            service.effectiveRate(
                call.currentUserId,
                call.request.queryParameters["categoryId"],
            ),
        )
    }.describe { summary = "Seller: get my effective commission rate" }

    get("orders/{orderId}") {
        call.respondOk(service.orderPreview(call.currentUserId, call.requirePathParameter("orderId")))
    }.describe { summary = "Seller: per-order commission and payout preview" }
}
