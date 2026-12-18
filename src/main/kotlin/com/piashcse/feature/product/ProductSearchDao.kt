package com.piashcse.feature.product

import com.piashcse.constants.ProductStatus
import com.piashcse.model.request.ProductSearchRequest
import com.piashcse.model.response.FacetCount
import com.piashcse.model.response.SearchFacets
import com.piashcse.utils.db.bindParams
import com.piashcse.utils.extension.escapeLike
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.sql.Connection

/**
 * PostgreSQL full-text/trigram search and facet queries.
 *
 * Kept out of the Exposed repository so raw JDBC stays isolated and the
 * search SQL has a single place to evolve.
 */
internal object ProductSearchDao {
    private const val RELEVANCE_FORMULA =
        "((COALESCE(p.total_sales, 0) * 0.4) + (COALESCE(p.view_count, 0) * 0.3) + " +
            "(COALESCE(p.discount_percentage, 0) * 0.3)) %s"
    private const val EFFECTIVE_PRICE = "COALESCE(p.discount_price, p.price)"
    private const val TRIGRAM_THRESHOLD = 0.15

    private fun likePattern(term: String) = "%${term.trim().escapeLike()}%"

    private fun activeVariantStockSql(status: String) =
        """
        EXISTS (
            SELECT 1 FROM inventory i
            WHERE i.product_id = p.id AND i.variant_id IS NOT NULL AND i.stock_quantity > 0
              AND i.warehouse_id IN (SELECT id FROM warehouse WHERE is_active = TRUE)
              AND i.variant_id IN (
                  SELECT v.id FROM product_variant v WHERE v.product_id = p.id AND v.status = '$status'
              )
        )
        """.trimIndent()

    private fun baseStockSql() =
        """
        (
            NOT EXISTS (SELECT 1 FROM product_variant v WHERE v.product_id = p.id)
            AND EXISTS (
                SELECT 1 FROM inventory i
                WHERE i.product_id = p.id AND i.variant_id IS NULL AND i.stock_quantity > 0
                  AND i.warehouse_id IN (SELECT id FROM warehouse WHERE is_active = TRUE)
            )
        )
        """.trimIndent()

    private fun stockConditionSql() = "(${activeVariantStockSql(ProductStatus.ACTIVE.name)} OR ${baseStockSql()})"

    private fun trigramMatchSql() =
        "(similarity(p.name, ?) > ? OR similarity(COALESCE(p.description, ''), ?) > ? " +
            "OR p.search_vector @@ websearch_to_tsquery('english', ?) " +
            "OR EXISTS (SELECT 1 FROM product_translation pt WHERE pt.product_id = p.id " +
            "AND (similarity(pt.name, ?) > ? OR similarity(COALESCE(pt.description, ''), ?) > ?)))"

    private fun trigramMatchParams(name: String): List<Any> =
        listOf<Any>(name, TRIGRAM_THRESHOLD, name, TRIGRAM_THRESHOLD, name, name, TRIGRAM_THRESHOLD, name, TRIGRAM_THRESHOLD)

    private fun substringMatchSql() =
        "(p.name ILIKE ? OR p.description ILIKE ? OR p.search_vector @@ websearch_to_tsquery('english', ?) " +
            "OR EXISTS (SELECT 1 FROM product_translation pt WHERE pt.product_id = p.id " +
            "AND (pt.name ILIKE ? OR pt.description ILIKE ?)))"

    private fun substringMatchParams(name: String): List<Any> {
        val pattern = likePattern(name)
        return listOf<Any>(pattern, pattern, name, pattern, pattern)
    }

    fun queryIds(
        request: ProductSearchRequest,
        useTrigram: Boolean,
    ): Pair<List<String>, Int> {
        val dir = if (request.sortOrder?.lowercase() == "asc") "ASC" else "DESC"
        val name = request.name.trim()

        // Sold-out products stay discoverable so shoppers can request a restock
        // alert; `inStockOnly` narrows the listing to purchasable rows.
        val whereClauses = mutableListOf<String>()
        val whereParams = mutableListOf<Any>()
        if (request.inStockOnly == true) {
            whereClauses.add("p.status = ?")
            whereParams.add(ProductStatus.ACTIVE.name)
            whereClauses.add(stockConditionSql())
        } else {
            whereClauses.add("p.status IN (?, ?)")
            whereParams.add(ProductStatus.ACTIVE.name)
            whereParams.add(ProductStatus.OUT_OF_STOCK.name)
        }
        whereClauses.add("p.deleted_at IS NULL")
        whereClauses.add("p.shop_id IN (SELECT id FROM shop WHERE status = 'APPROVED')")

        if (useTrigram) {
            whereClauses.add(trigramMatchSql())
            whereParams.addAll(trigramMatchParams(name))
        } else {
            whereClauses.add(substringMatchSql())
            whereParams.addAll(substringMatchParams(name))
        }

        if (!request.categoryId.isNullOrEmpty()) {
            whereClauses.add("p.category_id = ?")
            whereParams.add(request.categoryId)
        }
        if (!request.subCategoryId.isNullOrEmpty()) {
            whereClauses.add("p.sub_category_id = ?")
            whereParams.add(request.subCategoryId)
        }
        if (!request.brandId.isNullOrEmpty()) {
            whereClauses.add("p.brand_id = ?")
            whereParams.add(request.brandId)
        }
        if (request.minPrice != null) {
            whereClauses.add("$EFFECTIVE_PRICE >= ?")
            whereParams.add(request.minPrice)
        }
        if (request.maxPrice != null) {
            whereClauses.add("$EFFECTIVE_PRICE <= ?")
            whereParams.add(request.maxPrice)
        }
        if (request.minRating != null) {
            whereClauses.add("p.rating >= ?")
            whereParams.add(request.minRating)
        }
        val whereSql = whereClauses.joinToString(" AND ")

        val sortKey = request.sortBy?.lowercase()
        val isRelevance =
            sortKey !in listOf("price", "name", "newest", "createdat", "created_at", "best-selling", "top-rated")
        val orderClause =
            when (sortKey) {
                "price" -> "$EFFECTIVE_PRICE $dir, p.id ASC"
                "name" -> "p.name $dir, p.id ASC"
                "newest", "createdat", "created_at" -> "p.created_at $dir, p.id ASC"
                "best-selling" -> "p.total_sales $dir, p.id ASC"
                "top-rated" -> "p.rating $dir, p.id ASC"
                else -> {
                    val composite = RELEVANCE_FORMULA.format(dir)
                    if (useTrigram) {
                        "ts_rank_cd(p.search_vector, websearch_to_tsquery('english', ?)) DESC, " +
                            "GREATEST(similarity(p.name, ?), similarity(COALESCE(p.description, ''), ?)) DESC, $composite, p.id ASC"
                    } else {
                        "ts_rank_cd(p.search_vector, websearch_to_tsquery('english', ?)) DESC, $composite, p.id ASC"
                    }
                }
            }
        val orderParams =
            if (!isRelevance) {
                emptyList<Any>()
            } else if (useTrigram) {
                listOf<Any>(name, name, name)
            } else {
                listOf<Any>(name)
            }

        val countSql = "SELECT COUNT(*) FROM product p WHERE $whereSql"
        val dataSql = "SELECT p.id FROM product p WHERE $whereSql ORDER BY $orderClause LIMIT ? OFFSET ?"

        val conn = TransactionManager.current().connection.connection as Connection
        var totalCount = 0

        conn.prepareStatement(countSql).use { stmt ->
            stmt.bindParams(whereParams)
            val rs = stmt.executeQuery()
            if (rs.next()) totalCount = rs.getInt(1)
        }

        val ids = mutableListOf<String>()
        conn.prepareStatement(dataSql).use { stmt ->
            var nextIdx = stmt.bindParams(whereParams)
            nextIdx = stmt.bindParams(orderParams, nextIdx)
            stmt.setInt(nextIdx, request.limit)
            stmt.setInt(nextIdx + 1, request.offset)
            val rs = stmt.executeQuery()
            while (rs.next()) ids.add(rs.getString("id"))
        }

        return ids to totalCount
    }

    fun facets(
        term: String,
        request: ProductSearchRequest,
        useTrigram: Boolean,
    ): SearchFacets {
        val statusName = ProductStatus.ACTIVE.name
        val trimmedTerm = term.trim()

        val matchClause =
            if (useTrigram && trimmedTerm.length >= 3) {
                trigramMatchSql()
            } else {
                substringMatchSql()
            }
        val matchParams =
            if (useTrigram && trimmedTerm.length >= 3) {
                trigramMatchParams(trimmedTerm)
            } else {
                substringMatchParams(trimmedTerm)
            }

        // Facets are disjunctive: keep price/rating/stock narrowing but ignore
        // the currently selected category/brand/subcategory so users can switch
        // facets without losing the counts of sibling values.
        val extraClauses = mutableListOf<String>()
        val extraParams = mutableListOf<Any>()
        if (request.minPrice != null) {
            extraClauses.add("$EFFECTIVE_PRICE >= ?")
            extraParams.add(request.minPrice)
        }
        if (request.maxPrice != null) {
            extraClauses.add("$EFFECTIVE_PRICE <= ?")
            extraParams.add(request.maxPrice)
        }
        if (request.minRating != null) {
            extraClauses.add("p.rating >= ?")
            extraParams.add(request.minRating)
        }

        val extraSql = if (extraClauses.isNotEmpty()) " AND ${extraClauses.joinToString(" AND ")}" else ""
        val statusSql =
            if (request.inStockOnly == true) {
                "p.status = '$statusName' AND ${stockConditionSql()}"
            } else {
                "p.status IN ('$statusName', '${ProductStatus.OUT_OF_STOCK.name}')"
            }
        val baseWhere =
            "$statusSql AND p.deleted_at IS NULL " +
                "AND p.shop_id IN (SELECT id FROM shop WHERE status = 'APPROVED') AND $matchClause$extraSql"

        val categorySql =
            """
            SELECT c.id, c.name, COUNT(p.id) as cnt
            FROM product p
            JOIN category c ON c.id = p.category_id
            WHERE $baseWhere
            GROUP BY c.id, c.name
            ORDER BY cnt DESC
            LIMIT 20
            """.trimIndent()
        val brandSql =
            """
            SELECT b.id, b.name, COUNT(p.id) as cnt
            FROM product p
            JOIN brand b ON b.id = p.brand_id
            WHERE $baseWhere AND p.brand_id IS NOT NULL
            GROUP BY b.id, b.name
            ORDER BY cnt DESC
            LIMIT 20
            """.trimIndent()

        val categories = mutableListOf<FacetCount>()
        val brands = mutableListOf<FacetCount>()
        val conn = TransactionManager.current().connection.connection as Connection
        val allParams = matchParams + extraParams

        fun executeFacetQuery(sql: String): List<FacetCount> {
            val results = mutableListOf<FacetCount>()
            conn.prepareStatement(sql).use { stmt ->
                stmt.bindParams(allParams)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        results.add(FacetCount(rs.getString("id"), rs.getString("name"), rs.getLong("cnt")))
                    }
                }
            }
            return results
        }

        return SearchFacets(executeFacetQuery(categorySql), executeFacetQuery(brandSql))
    }
}
