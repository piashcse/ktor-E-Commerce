@file:OptIn(io.ktor.utils.io.ExperimentalKtorApi::class)

package com.piashcse.feature.shipping

import com.piashcse.constants.Permission
import com.piashcse.plugin.created
import com.piashcse.plugin.jsonBody
import com.piashcse.plugin.ok
import com.piashcse.plugin.requireAdminPermission
import com.piashcse.plugin.requireRole
import com.piashcse.plugin.standardErrors
import com.piashcse.utils.common.ApiError
import com.piashcse.utils.common.ApiErrorCode
import com.piashcse.utils.extension.currentUserId
import com.piashcse.utils.extension.respondCreated
import com.piashcse.utils.extension.respondMessage
import com.piashcse.utils.extension.respondOk
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.*
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import io.ktor.server.routing.openapi.describe
import org.koin.ktor.ext.inject

/** Order-scoped shipment endpoints: quotes, label purchase and parcel history. */
fun Route.orderShipmentRoutes() {
    val service: ShipmentService by inject()
    requireRole {
        /**
         * Return live carrier rates for the order's destination and parcels.
         */
        post("{id}/shipping-quotes") {
            val body = call.receive<ShipmentQuoteRequest>()
            call.respondOk(service.quote(call.requirePathParameter("id"), call.currentUserId, body))
        }.describe {
            summary = "Get shipping rate quotes"
            requestBody { jsonBody<ShipmentQuoteRequest>() }
            responses {
                ok<List<CarrierRate>>("Carrier rates")
                standardErrors()
            }
        }

        /**
         * List shipments/parcels for an order.
         */
        get("{id}/shipments") {
            call.respondOk(service.list(call.requirePathParameter("id"), call.currentUserId))
        }.describe { summary = "List order shipments" }

        /**
         * Purchase a carrier label and allocate order lines to the parcel.
         */
        post("{id}/shipments") {
            call.requireAdminPermission(Permission.ORDER_MANAGE)
            val body = call.receive<PurchaseShipmentRequest>()
            call.respondCreated(service.purchaseLabel(call.requirePathParameter("id"), call.currentUserId, body))
        }.describe {
            summary = "Purchase a shipping label"
            description = "Omitting items ships every remaining unit; sellers/admins only"
            requestBody { jsonBody<PurchaseShipmentRequest>() }
            responses {
                ok<ShipmentResponse>("Shipment created")
                standardErrors()
            }
        }

        /**
         * Record a manually fulfilled parcel with tracking (no carrier label).
         */
        post("{id}/shipments/manual") {
            call.requireAdminPermission(Permission.ORDER_MANAGE)
            val body = call.receive<ManualShipmentRequest>()
            call.respondCreated(service.createManualShipment(call.requirePathParameter("id"), call.currentUserId, body))
        }.describe {
            summary = "Record a manual shipment"
            description = "Supports partial fulfillment without a carrier label; sellers/admins only"
            requestBody { jsonBody<ManualShipmentRequest>() }
            responses { created<ShipmentResponse>("Manual shipment created") }
        }
    }
}

/** Shipment detail and carrier tracking webhooks. */
fun Route.shipmentRoutes() {
    val service: ShipmentService by inject()

    /**
     * Carrier tracking webhook (public, signature verified).
     */
    post("webhook/{provider}") {
        val provider = call.requirePathParameter("provider")
        val signature =
            call.request.headers["X-Carrier-Signature"]
                ?: call.request.headers["X-Webhook-Signature"]
        val result = service.handleWebhook(provider, call.receiveText(), signature)
        if (result.accepted) {
            call.respondMessage(result.message)
        } else {
            // 5xx tells the carrier to retry; 200 would permanently drop a
            // transient failure.
            call.respond(
                HttpStatusCode.InternalServerError,
                ApiError.of(result.message, ApiErrorCode.INTERNAL_SERVER_ERROR, HttpStatusCode.InternalServerError),
            )
        }
    }.describe {
        summary = "Carrier tracking webhook"
        description = "Verifies the carrier signature and applies tracking status idempotently"
    }

    requireRole {
        /**
         * Retrieve one shipment by ID.
         */
        get("{id}") {
            call.respondOk(service.get(call.requirePathParameter("id"), call.currentUserId))
        }.describe { summary = "Retrieve a shipment" }

        /**
         * Cancel/void a pending or purchased-label shipment (seller/admin).
         */
        post("{id}/cancel") {
            call.requireAdminPermission(Permission.ORDER_MANAGE)
            call.respondOk(service.cancelShipment(call.requirePathParameter("id"), call.currentUserId))
        }.describe { summary = "Cancel or void a shipment" }
    }
}
