package com.piashcse.feature.order

import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderTable
import com.piashcse.utils.extension.escapeLike
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.or

/**
 * Shared order lookup used by admin list screens (refunds, RMA, …) that accept
 * a free-text search over order number or contact email.
 */
object OrderSearch {
    /**
     * Resolves a search term to matching order ids.
     * Returns `null` when no search term was supplied, so callers can skip the filter.
     */
    fun matchingOrderIdsTx(search: String?): List<EntityID<String>>? =
        search?.takeIf { it.isNotBlank() }?.let { term ->
            val pattern = likePattern(term)
            OrderDAO.find { orderSearchPredicate(pattern) }.map { it.id }
        }

    /** Shop-scoped variant used by seller consoles. */
    fun matchingOrderIdsTx(
        search: String?,
        shopId: String,
    ): List<EntityID<String>>? =
        search?.takeIf { it.isNotBlank() }?.let { term ->
            val pattern = likePattern(term)
            OrderDAO
                .find {
                    (OrderTable.shopId eq shopId) and orderSearchPredicate(pattern)
                }.map { it.id }
        }

    private fun likePattern(term: String): String = "%${term.trim().lowercase().escapeLike()}%"

    private fun orderSearchPredicate(pattern: String) =
        (OrderTable.orderNumber.lowerCase() like pattern) or
            (OrderTable.contactEmail.lowerCase() like pattern)
}
