package com.piashcse.feature.dashboard

import com.piashcse.constants.*
import com.piashcse.database.entities.*
import com.piashcse.model.response.*
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.common.Money
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.readQuery
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.selectAll

/** Admin activity feed and operational work queues. */
internal object AdminDashboardService {
    suspend fun getRecentActivity(limit: Int?) =
        query {
            val max = (limit ?: 20).coerceIn(1, 50)
            val orders =
                OrderTable.selectAll().orderBy(OrderTable.createdAt to SortOrder.DESC).limit(max).map {
                    val dao = OrderDAO.wrapRow(it)
                    RecentActivityResponse(
                        dao.id.value,
                        "order",
                        "Order ${dao.orderNumber} created - \$${Money.str(dao.total)}",
                        dao.status.name.lowercase(),
                        dao.createdAt.toUtcString(),
                    )
                }
            val users =
                UserTable.selectAll().orderBy(UserTable.createdAt to SortOrder.DESC).limit(max).map {
                    val dao = UserDAO.wrapRow(it)
                    RecentActivityResponse(
                        dao.id.value,
                        "user",
                        "New ${dao.userType.name.lowercase()} registered: ${dao.email}",
                        if (dao.isVerified) "verified" else "unverified",
                        dao.createdAt.toUtcString(),
                    )
                }
            (orders + users).sortedByDescending { it.createdAt }.take(max)
        }

    suspend fun getAdminQueues() =
        readQuery {
            fun queue(
                id: String,
                label: String,
                query: org.jetbrains.exposed.v1.jdbc.Query,
                column: org.jetbrains.exposed.v1.core.Column<*>,
                path: String,
            ): WorkQueueItem {
                val count = query.count()
                val oldest =
                    query
                        .orderBy(column to SortOrder.ASC)
                        .limit(1)
                        .firstOrNull()
                        ?.let { row -> (row[column] as? java.time.LocalDateTime)?.toUtcString() }
                return WorkQueueItem(id, label, count, oldest, path)
            }

            WorkQueuesResponse(
                listOf(
                    queue(
                        "shops",
                        "Pending shop approvals",
                        ShopTable.selectAll().where { ShopTable.status eq ShopStatus.PENDING },
                        ShopTable.createdAt,
                        "/admin/shops/status?status=PENDING",
                    ),
                    queue(
                        "kyc",
                        "Pending KYC reviews",
                        SellerTable.selectAll().where { SellerTable.kycStatus eq KycStatus.PENDING },
                        SellerTable.kycSubmittedAt,
                        "/admin/sellers?status=PENDING",
                    ),
                    queue(
                        "payouts",
                        "Requested payouts",
                        PayoutRequestTable.selectAll().where { PayoutRequestTable.status eq PayoutStatus.REQUESTED.name },
                        PayoutRequestTable.createdAt,
                        "/admin/payouts/requests?status=REQUESTED",
                    ),
                    queue(
                        "refunds",
                        "Pending refunds",
                        RefundRequestTable.selectAll().where { RefundRequestTable.status eq RefundStatus.PENDING },
                        RefundRequestTable.createdAt,
                        "/admin/refund-requests?status=PENDING",
                    ),
                    queue(
                        "rmas",
                        "Requested returns",
                        RmaTable.selectAll().where { RmaTable.status eq RmaStatus.REQUESTED },
                        RmaTable.createdAt,
                        "/admin/rma-requests?status=REQUESTED",
                    ),
                    queue(
                        "disputes",
                        "Open disputes",
                        SellerDisputeTable.selectAll().where {
                            SellerDisputeTable.status inList listOf(DisputeStatus.OPEN, DisputeStatus.UNDER_REVIEW)
                        },
                        SellerDisputeTable.createdAt,
                        "/admin/disputes?status=OPEN",
                    ),
                    queue(
                        "chargebacks",
                        "Open chargebacks",
                        ChargebackTable.selectAll().where {
                            ChargebackTable.status inList listOf(ChargebackStatus.OPEN, ChargebackStatus.UNDER_REVIEW)
                        },
                        ChargebackTable.evidenceDueAt,
                        "/admin/chargebacks?status=OPEN",
                    ),
                    queue(
                        "webhooks",
                        "Failed webhooks",
                        PaymentWebhookEventTable.selectAll().where {
                            PaymentWebhookEventTable.status eq WebhookEventStatus.FAILED
                        },
                        PaymentWebhookEventTable.receivedAt,
                        "/admin/webhooks?status=FAILED",
                    ),
                    queue(
                        "outbox",
                        "Dead letters",
                        OutboxDeadLetterTable.selectAll(),
                        OutboxDeadLetterTable.createdAt,
                        "/admin/outbox/dead-letters",
                    ),
                    queue(
                        "inventory",
                        "Low-stock items",
                        InventoryTable.selectAll().where { InventoryTable.status eq InventoryStatus.LOW_STOCK },
                        InventoryTable.updatedAt,
                        "/admin/inventories?lowStock=true",
                    ),
                ),
            )
        }
}
