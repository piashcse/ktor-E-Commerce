package com.piashcse.feature.invoice

import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.base.BaseEntity
import com.piashcse.database.entities.base.BaseEntityClass
import com.piashcse.database.entities.base.BaseIdTable
import org.jetbrains.exposed.v1.core.dao.id.EntityID

/** Persisted order invoice number (stable across reprints). */
object OrderInvoiceTable : BaseIdTable("order_invoice") {
    val orderId = reference("order_id", OrderTable.id).uniqueIndex()
    val invoiceNumber = varchar("invoice_number", 50).uniqueIndex()
    val issuedBy = reference("issued_by", com.piashcse.database.entities.UserTable.id).nullable()
}

class OrderInvoiceDAO(
    id: EntityID<String>,
) : BaseEntity(id, OrderInvoiceTable) {
    companion object : BaseEntityClass<OrderInvoiceDAO>(OrderInvoiceTable, OrderInvoiceDAO::class.java)

    var orderId by OrderInvoiceTable.orderId
    var invoiceNumber by OrderInvoiceTable.invoiceNumber
    var issuedBy by OrderInvoiceTable.issuedBy
}
