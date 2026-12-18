package com.piashcse.feature.invoice

import com.piashcse.constants.RefundStatus
import com.piashcse.constants.UserType
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderItemDAO
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.RefundRequestDAO
import com.piashcse.database.entities.RefundRequestTable
import com.piashcse.database.entities.ShopDAO
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.UserTable
import com.piashcse.feature.seller.SellerSchemaSupport
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.common.Money
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.requireOrderAccess
import com.piashcse.utils.extension.throwNotFound
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lowerCase
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.util.Locale

/**
 * Printable order documents. The response is self-contained HTML (plus a
 * dependency-free minimal PDF) so the client can print/convert without a
 * server-side PDF library. Invoice numbers are persisted when the additive
 * invoice table is available and otherwise deterministic per order.
 */
class InvoiceService {
    suspend fun invoice(
        orderId: String,
        callerId: String,
        userType: UserType,
    ): String =
        query {
            val order = loadOrder(orderId, callerId, userType, recordIssuer = callerId)
            renderInvoice(order)
        }

    /** Guest invoice lookup by order number + checkout email (no account required). */
    suspend fun invoiceForGuest(
        orderNumber: String,
        email: String,
    ): String =
        query {
            val order =
                OrderDAO
                    .find {
                        (OrderTable.orderNumber eq orderNumber) and
                            (OrderTable.contactEmail.lowerCase() eq email.trim().lowercase())
                    }.firstOrNull() ?: orderNumber.throwNotFound("Order")
            renderInvoice(order)
        }

    suspend fun invoicePdf(
        orderId: String,
        callerId: String,
        userType: UserType,
    ): ByteArray =
        query {
            val order = loadOrder(orderId, callerId, userType, recordIssuer = callerId)
            simplePdf(invoiceLines(order))
        }

    suspend fun creditNote(
        orderId: String,
        callerId: String,
        userType: UserType,
    ): String =
        query {
            val order = loadOrder(orderId, callerId, userType, recordIssuer = callerId)
            renderCreditNote(order)
        }

    private fun invoiceNumberForTx(
        order: OrderDAO,
        issuedBy: String? = null,
    ): String {
        if (SellerSchemaSupport.tableExists("order_invoice")) {
            val existing =
                OrderInvoiceDAO.find { OrderInvoiceTable.orderId eq order.id }.firstOrNull()
            if (existing != null) return existing.invoiceNumber
            val number = "INV-${order.id.value}"
            OrderInvoiceDAO.new {
                this.orderId = order.id
                this.invoiceNumber = number
                this.issuedBy = issuedBy?.entityID(UserTable)
            }
            return number
        }
        return "INV-${order.id.value}"
    }

    private fun resolveContactEmail(order: OrderDAO): String? = order.contactEmail ?: UserDAO.findById(order.userId.value)?.email

    private fun resolveShopName(order: OrderDAO): String? = order.shopId?.value?.let { ShopDAO.findById(it)?.name }

    private fun renderInvoice(order: OrderDAO): String {
        val invoiceNumber = invoiceNumberForTx(order)
        val items = OrderItemDAO.itemsForOrder(order.id)
        val hasInclusiveTax = items.any { it.taxInclusive }
        val inclusiveTaxTotal =
            items.filter { it.taxInclusive }.fold(BigDecimal.ZERO) { acc, item -> acc.add(item.taxAmount) }
        val exclusiveTaxTotal =
            items.filterNot { it.taxInclusive }.fold(BigDecimal.ZERO) { acc, item -> acc.add(item.taxAmount) }
        val shopName = resolveShopName(order)
        val email = resolveContactEmail(order)
        val taxGroups = taxBreakdown(items)

        return page(
            title = "Invoice $invoiceNumber",
            body =
                """
                    <header>
                      <h1>Invoice</h1>
                      <p class="muted">${escape(
                    invoiceNumber,
                )} · Order ${escape(order.orderNumber)} · ${escape(order.createdAt.toUtcString())}</p>
                    </header>
                    <section class="grid">
                      <div>
                        <h2>Bill to</h2>
                        <p>${escape(order.billingAddress ?: order.shippingAddress ?: "—")}</p>
                        <p>${escape(email ?: "")}</p>
                      </div>
                      <div>
                        <h2>Ship to</h2>
                        <p>${escape(order.shippingAddress ?: "—")}</p>
                      </div>
                      <div>
                        <h2>Details</h2>
                        <p>Shop: ${escape(shopName ?: "—")}</p>
                        <p>Payment: ${escape(order.paymentMethod?.name ?: "—")} (${escape(order.paymentStatus.name)})</p>
                        <p>Status: ${escape(order.status.name)}</p>
                        ${order.trackingNumber?.let { "<p>Tracking: ${escape(it)}</p>" } ?: ""}
                      </div>
                    </section>
                    <table>
                      <thead>
                        <tr><th>Item</th><th>SKU</th><th class="num">Qty</th><th class="num">Unit</th><th class="num">Tax</th><th class="num">Total</th></tr>
                      </thead>
                      <tbody>
                        ${items.joinToString("") { item ->
                    """
                    <tr>
                      <td>${escape(item.productName ?: item.productId.value)}${item.variantName?.let { " (${escape(it)})" } ?: ""}</td>
                      <td>${escape(item.sku ?: "—")}</td>
                      <td class="num">${item.quantity}</td>
                      <td class="num">${escape(Money.str(item.price))}</td>
                      <td class="num">${escape(
                        Money.str(item.taxAmount),
                    )} (${escape(item.taxRate.stripTrailingZeros().toPlainString())}%)</td>
                      <td class="num">${escape(Money.str(item.total))}</td>
                    </tr>
                    """.trimIndent()
                }}
                      </tbody>
                    </table>
                    <section class="totals">
                      <p><span>Subtotal${if (hasInclusiveTax) " (incl. tax)" else ""}</span><span>${escape(
                    Money.str(order.subTotal),
                )} ${escape(order.currency)}</span></p>
                      <p><span>Discount</span><span>-${escape(Money.str(order.discountAmount))} ${escape(order.currency)}</span></p>
                      <p><span>Shipping</span><span>${escape(Money.str(order.shippingCost))} ${escape(order.currency)}</span></p>
                      ${
                    taxGroups.joinToString("") { (rate, amount) ->
                        val label = if (hasInclusiveTax) "Included tax" else "Tax"
                        "<p><span>$label ${escape(rate)}%</span><span>${escape(Money.str(amount))} ${escape(order.currency)}</span></p>"
                    }
                }
                      <p><span>${if (hasInclusiveTax) "Included tax" else "Tax"} total</span><span>${escape(
                    Money.str(order.taxAmount),
                )} ${escape(order.currency)}</span></p>
                      <p class="muted"><span>Net exclusive tax</span><span>${escape(
                    Money.str(exclusiveTaxTotal),
                )} ${escape(order.currency)}</span></p>
                      <p class="muted"><span>Tax already inside item totals</span><span>${escape(
                    Money.str(inclusiveTaxTotal),
                )} ${escape(order.currency)}</span></p>
                      <p class="grand"><span>Total</span><span>${escape(Money.str(order.total))} ${escape(order.currency)}</span></p>
                    </section>
                """.trimIndent(),
        )
    }

    private fun renderCreditNote(order: OrderDAO): String {
        val invoiceNumber = invoiceNumberForTx(order)
        val refunds =
            RefundRequestDAO
                .find {
                    (RefundRequestTable.orderId eq order.id) and
                        (RefundRequestTable.status eq RefundStatus.REFUNDED)
                }.toList()
        val creditNumber = "CN-${invoiceNumber.removePrefix("INV-")}-${refunds.size.coerceAtLeast(1)}"
        val totalRefunded =
            refunds.fold(BigDecimal.ZERO) { acc, refund ->
                acc
                    .add(refund.refundAmount ?: BigDecimal.ZERO)
                    .add(refund.shippingRefund)
                    .add(refund.taxRefund)
            }
        val taxRefunded =
            refunds.fold(BigDecimal.ZERO) { acc, refund -> acc.add(refund.taxRefund) }
        val email = resolveContactEmail(order)
        return page(
            title = "Credit note $creditNumber",
            body =
                """
                    <header>
                      <h1>Credit note</h1>
                      <p class="muted">${escape(creditNumber)} · Invoice ${escape(invoiceNumber)} · Order ${escape(order.orderNumber)}</p>
                    </header>
                    <section class="grid">
                      <div>
                        <h2>Customer</h2>
                        <p>${escape(email ?: "")}</p>
                      </div>
                      <div>
                        <h2>Original document</h2>
                        <p>Invoice ${escape(invoiceNumber)}</p>
                        <p>Issued ${escape(order.createdAt.toUtcString())}</p>
                      </div>
                    </section>
                    <table>
                      <thead><tr><th>Refund</th><th>Status</th><th class="num">Amount</th><th class="num">Tax</th><th class="num">Shipping</th></tr></thead>
                      <tbody>
                        ${refunds.joinToString("") { refund ->
                    """
                    <tr>
                      <td>${escape(refund.id.value)}</td>
                      <td>${escape(refund.status.name)}</td>
                      <td class="num">${escape(Money.str(refund.refundAmount ?: BigDecimal.ZERO))}</td>
                      <td class="num">${escape(Money.str(refund.taxRefund))}</td>
                      <td class="num">${escape(Money.str(refund.shippingRefund))}</td>
                    </tr>
                    """.trimIndent()
                }}
                      </tbody>
                    </table>
                    <section class="totals">
                      <p><span>Refunded merchandise</span><span>${escape(
                    Money.str(totalRefunded.subtract(taxRefunded)),
                )} ${escape(order.currency)}</span></p>
                      <p><span>Tax refunded</span><span>${escape(Money.str(taxRefunded))} ${escape(order.currency)}</span></p>
                      <p class="grand"><span>Total credited</span><span>${escape(
                    Money.str(totalRefunded),
                )} ${escape(order.currency)}</span></p>
                    </section>
                """.trimIndent(),
        )
    }

    private fun taxBreakdown(items: List<OrderItemDAO>): List<Pair<String, BigDecimal>> =
        items
            .filter { it.taxAmount > BigDecimal.ZERO }
            .groupBy { it.taxRate.stripTrailingZeros().toPlainString() }
            .mapValues { (_, rows) -> rows.fold(BigDecimal.ZERO) { acc, item -> acc.add(item.taxAmount) } }
            .toList()
            .sortedBy { it.first.toBigDecimalOrNull() ?: BigDecimal.ZERO }

    suspend fun packingSlip(
        orderId: String,
        callerId: String,
        userType: UserType,
    ): String =
        query {
            val order = loadOrder(orderId, callerId, userType)
            val items = OrderItemDAO.itemsForOrder(order.id)
            val shopName = resolveShopName(order)

            page(
                title = "Packing slip ${order.orderNumber}",
                body =
                    """
                    <header>
                      <h1>Packing slip</h1>
                      <p class="muted">${escape(order.orderNumber)} · ${escape(order.createdAt.toUtcString())}</p>
                    </header>
                    <section class="grid">
                      <div>
                        <h2>Ship to</h2>
                        <p>${escape(order.shippingAddress ?: "—")}</p>
                      </div>
                      <div>
                        <h2>Details</h2>
                        <p>Shop: ${escape(shopName ?: "—")}</p>
                        <p>Shipping: ${escape(order.shippingMethod ?: "—")}</p>
                        ${order.trackingNumber?.let { "<p>Tracking: ${escape(it)}</p>" } ?: ""}
                      </div>
                    </section>
                    <table>
                      <thead><tr><th>Item</th><th>SKU</th><th class="num">Qty</th></tr></thead>
                      <tbody>
                        ${items.joinToString("") { item ->
                        """
                        <tr>
                          <td>${escape(item.productName ?: item.productId.value)}${item.variantName?.let { " (${escape(it)})" } ?: ""}</td>
                          <td>${escape(item.sku ?: "—")}</td>
                          <td class="num">${item.quantity}</td>
                        </tr>
                        """.trimIndent()
                    }}
                      </tbody>
                    </table>
                    """.trimIndent(),
            )
        }

    private fun invoiceLines(order: OrderDAO): List<String> {
        val invoiceNumber = invoiceNumberForTx(order)
        val items = OrderItemDAO.itemsForOrder(order.id)
        val lines = mutableListOf<String>()
        lines += "INVOICE"
        lines += "Invoice number: $invoiceNumber"
        lines += "Order: ${order.orderNumber}"
        lines += "Date: ${order.createdAt.toUtcString()}"
        lines += "Email: ${resolveContactEmail(order).orEmpty()}"
        lines += "Ship to: ${(order.shippingAddress ?: "-").replace('\n', ' ')}"
        lines += "----------------------------------------"
        items.forEach { item ->
            lines +=
                "${item.productName ?: item.productId.value} x${item.quantity} @ ${Money.str(item.price)} = ${Money.str(item.total)}"
            if (item.taxAmount > BigDecimal.ZERO) {
                lines += "  tax ${item.taxRate.stripTrailingZeros().toPlainString()}% = ${Money.str(item.taxAmount)}"
            }
        }
        lines += "----------------------------------------"
        lines += "Subtotal: ${Money.str(order.subTotal)} ${order.currency}"
        lines += "Discount: -${Money.str(order.discountAmount)} ${order.currency}"
        lines += "Shipping: ${Money.str(order.shippingCost)} ${order.currency}"
        taxBreakdown(items).forEach { (rate, amount) ->
            lines += "Tax $rate%: ${Money.str(amount)} ${order.currency}"
        }
        lines += "Tax total: ${Money.str(order.taxAmount)} ${order.currency}"
        lines += "TOTAL: ${Money.str(order.total)} ${order.currency}"
        return lines
    }

    private fun simplePdf(lines: List<String>): ByteArray {
        val sanitized = lines.take(70).map(::pdfEscape)
        val content =
            buildString {
                append("BT\n/F1 10 Tf\n40 810 Td\n14 TL\n")
                sanitized.forEach { line -> append("($line) Tj T*\n") }
                append("ET\n")
            }
        val contentBytes = content.toByteArray(Charsets.ISO_8859_1)
        val objects =
            listOf(
                "<< /Type /Catalog /Pages 2 0 R >>",
                "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
                "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
                "<< /Length ${contentBytes.size} >>\nstream\n$content\nendstream",
            )
        val out = ByteArrayOutputStream()
        out.write("%PDF-1.4\n".toByteArray(Charsets.ISO_8859_1))
        val offsets = mutableListOf<Int>()
        objects.forEachIndexed { index, obj ->
            offsets += out.size()
            out.write("${index + 1} 0 obj\n$obj\nendobj\n".toByteArray(Charsets.ISO_8859_1))
        }
        val xrefStart = out.size()
        out.write(
            buildString {
                append("xref\n0 ${objects.size + 1}\n")
                append("0000000000 65535 f \n")
                offsets.forEach { append(String.format(Locale.ROOT, "%010d 00000 n \n", it)) }
                append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\n")
                append("startxref\n$xrefStart\n%%EOF\n")
            }.toByteArray(Charsets.ISO_8859_1),
        )
        return out.toByteArray()
    }

    private fun pdfEscape(value: String): String =
        value
            .map { ch -> if (ch.code in 32..126) ch else '?' }
            .joinToString("")
            .replace("\\", "\\\\")
            .replace("(", "\\(")
            .replace(")", "\\)")

    private fun loadOrder(
        orderId: String,
        callerId: String,
        userType: UserType,
        recordIssuer: String? = null,
    ): OrderDAO {
        val order = OrderDAO.findById(orderId) ?: orderId.throwNotFound("Order")
        requireOrderAccess(order.userId.value, order.shopId?.value, callerId, userType)
        if (recordIssuer != null) {
            // Ensure the persisted invoice row exists (and records the issuer on first issue).
            invoiceNumberForTx(order, recordIssuer)
        }
        return order
    }

    private fun page(
        title: String,
        body: String,
    ) = """
        <!doctype html>
        <html lang="en">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width, initial-scale=1">
          <title>${escape(title)}</title>
          <style>
            body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; color: #111; margin: 40px; }
            header { border-bottom: 2px solid #111; margin-bottom: 24px; }
            h1 { margin: 0 0 6px; font-size: 28px; }
            h2 { font-size: 14px; text-transform: uppercase; letter-spacing: .08em; margin: 0 0 6px; }
            p { margin: 3px 0; line-height: 1.45; white-space: pre-line; }
            .muted { color: #555; }
            .grid { display: flex; gap: 32px; margin-bottom: 28px; }
            .grid > div { flex: 1; }
            table { width: 100%; border-collapse: collapse; margin: 20px 0; }
            th, td { border-bottom: 1px solid #ddd; padding: 10px 8px; text-align: left; font-size: 14px; }
            th { background: #f5f5f5; }
            .num { text-align: right; }
            .totals { margin-left: auto; width: 320px; }
            .totals p, .totals .grand { display: flex; justify-content: space-between; margin: 6px 0; }
            .grand { font-weight: 700; border-top: 2px solid #111; padding-top: 8px; }
            @media print { body { margin: 16mm; } }
          </style>
        </head>
        <body>
        $body
        </body>
        </html>
        """.trimIndent()

    private fun escape(value: String): String =
        value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")
}
