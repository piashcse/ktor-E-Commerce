package com.piashcse.service

import com.piashcse.config.DotEnv
import com.piashcse.constants.AppConstants
import com.piashcse.database.entities.FxRateDAO
import com.piashcse.database.entities.FxRateHistoryDAO
import com.piashcse.database.entities.FxRateTable
import com.piashcse.database.entities.SupportedCurrencies
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.model.response.FxRateResponse
import com.piashcse.utils.common.Money
import com.piashcse.utils.extension.query
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import java.math.BigDecimal
import java.time.Duration

/** Converts base-USD amounts to checkout currency using fx_rate (fail-closed when missing/stale). */
class FxService {
    private val maxAgeHours: Long get() = DotEnv.getInt("FX_MAX_AGE_HOURS", 168).toLong()

    suspend fun rateTo(targetCurrency: String): BigDecimal =
        query {
            SupportedCurrencies.requireValid(targetCurrency)
            val target = targetCurrency.uppercase()
            if (target == AppConstants.DEFAULT_CURRENCY) return@query BigDecimal.ONE
            val rate =
                FxRateDAO
                    .find { FxRateTable.targetCurrency eq target }
                    .firstOrNull() ?: throw ValidationException("FX rate unavailable for $target")
            val ageHours = Duration.between(rate.effectiveAt, currentUtc()).toHours()
            if (maxAgeHours > 0 && ageHours > maxAgeHours) {
                throw ValidationException(
                    "FX rate for $target is stale (${ageHours}h old, max ${maxAgeHours}h)",
                )
            }
            rate.rate
        }

    suspend fun convertUsd(
        amountUsd: BigDecimal,
        targetCurrency: String,
    ): BigDecimal {
        val rate = rateTo(targetCurrency)
        return Money.scale2(amountUsd.multiply(rate))
    }

    suspend fun listRates(): List<FxRateResponse> =
        query {
            FxRateDAO.all().map {
                FxRateResponse(
                    targetCurrency = it.targetCurrency,
                    rate = it.rate.toPlainString(),
                    effectiveAt = it.effectiveAt.toString(),
                )
            }
        }

    /** Append-only history of published rates (newest first), optionally filtered by currency. */
    suspend fun history(targetCurrency: String? = null): List<FxRateResponse> =
        query {
            val filter = targetCurrency?.trim()?.takeIf { it.isNotBlank() }?.uppercase()
            FxRateHistoryDAO
                .all()
                .filter { filter == null || it.targetCurrency == filter }
                .sortedByDescending { it.effectiveAt }
                .map { FxRateResponse(it.targetCurrency, it.rate.toPlainString(), it.effectiveAt.toString()) }
        }

    suspend fun upsertRate(
        targetCurrency: String,
        rate: BigDecimal,
    ): FxRateResponse =
        query {
            SupportedCurrencies.requireValid(targetCurrency)
            if (rate <= BigDecimal.ZERO) throw ValidationException("FX rate must be positive")
            if (rate < BigDecimal("0.0001") || rate > BigDecimal("10000")) {
                throw ValidationException("FX rate is outside the supported range")
            }
            val target = targetCurrency.uppercase()
            val existing =
                FxRateDAO
                    .find {
                        (FxRateTable.baseCurrency eq AppConstants.DEFAULT_CURRENCY) and (FxRateTable.targetCurrency eq target)
                    }.firstOrNull()
            val effectiveAt = currentUtc()
            val dao =
                existing?.apply {
                    this.rate = rate
                    this.effectiveAt = effectiveAt
                } ?: FxRateDAO.new {
                    baseCurrency = AppConstants.DEFAULT_CURRENCY
                    this.targetCurrency = target
                    this.rate = rate
                    this.effectiveAt = effectiveAt
                }
            // Keep every published rate so historical orders remain auditable.
            FxRateHistoryDAO.new {
                baseCurrency = AppConstants.DEFAULT_CURRENCY
                this.targetCurrency = target
                this.rate = rate
                this.effectiveAt = effectiveAt
            }
            FxRateResponse(dao.targetCurrency, dao.rate.toPlainString(), dao.effectiveAt.toString())
        }
}
