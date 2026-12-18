@file:OptIn(io.ktor.utils.io.ExperimentalKtorApi::class)

package com.piashcse.feature.invoice

import com.piashcse.constants.Permission
import com.piashcse.constants.UserType
import com.piashcse.plugin.requireAdminPermission
import com.piashcse.plugin.requireRole
import com.piashcse.utils.extension.currentUserId
import com.piashcse.utils.extension.requireUserType
import io.ktor.http.ContentType
import io.ktor.server.request.requirePathParameter
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.*
import io.ktor.server.routing.openapi.describe
import org.koin.ktor.ext.inject

/** Printable HTML/PDF documents for orders; clients can print or convert to PDF. */
fun Route.orderDocumentRoutes() {
    val service: InvoiceService by inject()
    requireRole(UserType.CUSTOMER, UserType.SELLER, UserType.ADMIN, UserType.SUPER_ADMIN) {
        get("{id}/invoice") {
            call.requireAdminPermission(Permission.ORDER_MANAGE)
            val html =
                service.invoice(
                    call.requirePathParameter("id"),
                    call.currentUserId,
                    call.requireUserType(),
                )
            call.respondText(html, ContentType.Text.Html)
        }.describe {
            summary = "Printable order invoice"
            description = "HTML invoice for the order owner, shop seller or admin"
        }

        get("{id}/invoice.pdf") {
            call.requireAdminPermission(Permission.ORDER_MANAGE)
            val pdf =
                service.invoicePdf(
                    call.requirePathParameter("id"),
                    call.currentUserId,
                    call.requireUserType(),
                )
            call.respondBytes(pdf, ContentType.Application.Pdf)
        }.describe {
            summary = "Download order invoice PDF"
            description = "Minimal PDF invoice for the order owner, shop seller or admin"
        }

        get("{id}/credit-note") {
            call.requireAdminPermission(Permission.ORDER_MANAGE)
            val html =
                service.creditNote(
                    call.requirePathParameter("id"),
                    call.currentUserId,
                    call.requireUserType(),
                )
            call.respondText(html, ContentType.Text.Html)
        }.describe {
            summary = "Printable order credit note"
            description = "Credit note for refunded amounts on the order"
        }

        get("{id}/packing-slip") {
            call.requireAdminPermission(Permission.ORDER_MANAGE)
            val html =
                service.packingSlip(
                    call.requirePathParameter("id"),
                    call.currentUserId,
                    call.requireUserType(),
                )
            call.respondText(html, ContentType.Text.Html)
        }.describe {
            summary = "Printable packing slip"
            description = "HTML packing slip without prices"
        }
    }
}
