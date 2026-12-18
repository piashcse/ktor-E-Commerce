package com.piashcse.database.entities

import com.piashcse.constants.AppConstants
import com.piashcse.database.entities.base.BaseEntity
import com.piashcse.database.entities.base.BaseEntityClass
import com.piashcse.database.entities.base.BaseIdTable
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.javatime.datetime

object FxRateTable : BaseIdTable("fx_rate") {
    val baseCurrency = varchar("base_currency", 3).default(AppConstants.DEFAULT_CURRENCY)
    val targetCurrency = varchar("target_currency", 3).index()
    val rate = decimal("rate", 18, 6)
    val effectiveAt = datetime("effective_at")
}

class FxRateDAO(
    id: EntityID<String>,
) : BaseEntity(id, FxRateTable) {
    companion object : BaseEntityClass<FxRateDAO>(FxRateTable, FxRateDAO::class.java)

    var baseCurrency by FxRateTable.baseCurrency
    var targetCurrency by FxRateTable.targetCurrency
    var rate by FxRateTable.rate
    var effectiveAt by FxRateTable.effectiveAt
}

/** Append-only history of published FX rates so past order rates stay auditable. */
object FxRateHistoryTable : BaseIdTable("fx_rate_history") {
    val baseCurrency = varchar("base_currency", 3).default(AppConstants.DEFAULT_CURRENCY)
    val targetCurrency = varchar("target_currency", 3).index()
    val rate = decimal("rate", 18, 6)
    val effectiveAt = datetime("effective_at")
}

class FxRateHistoryDAO(
    id: EntityID<String>,
) : BaseEntity(id, FxRateHistoryTable) {
    companion object : BaseEntityClass<FxRateHistoryDAO>(FxRateHistoryTable, FxRateHistoryDAO::class.java)

    var baseCurrency by FxRateHistoryTable.baseCurrency
    var targetCurrency by FxRateHistoryTable.targetCurrency
    var rate by FxRateHistoryTable.rate
    var effectiveAt by FxRateHistoryTable.effectiveAt
}

/** Supported currencies — checkout validates against this allowlist (USD base). */
object SupportedCurrencies {
    val ALL = setOf(AppConstants.DEFAULT_CURRENCY, "EUR", "GBP", "BDT", "INR")

    fun requireValid(code: String) {
        if (code.uppercase() !in ALL) {
            throw ValidationException("Unsupported currency: $code. Supported: ${ALL.sorted().joinToString()}")
        }
    }
}
