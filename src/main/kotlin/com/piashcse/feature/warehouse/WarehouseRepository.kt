package com.piashcse.feature.warehouse

import com.piashcse.database.entities.ShopTable
import com.piashcse.database.entities.WarehouseDAO
import com.piashcse.database.entities.WarehouseTable
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.db.isUniqueViolation
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.requireSellerShopId
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.validator.ConflictException
import com.piashcse.utils.validator.ValidationException
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.neq
import java.math.BigDecimal
import java.util.Locale

@Serializable
data class WarehouseRequest(
    val name: String,
    val code: String,
    val address: String? = null,
    val city: String? = null,
    val country: String? = null,
    @Contextual val latitude: BigDecimal? = null,
    @Contextual val longitude: BigDecimal? = null,
    val phone: String? = null,
    val openingHours: String? = null,
    val supportsPickup: Boolean = false,
    val supportsPos: Boolean = false,
)

@Serializable
data class WarehouseResponse(
    val id: String,
    val shopId: String,
    val name: String,
    val code: String,
    val address: String?,
    val city: String?,
    val country: String?,
    val isActive: Boolean,
    val latitude: String? = null,
    val longitude: String? = null,
    val phone: String? = null,
    val openingHours: String? = null,
    val supportsPickup: Boolean = false,
    val supportsPos: Boolean = false,
    val createdAt: String,
)

class WarehouseRepository {
    suspend fun list(sellerUserId: String): List<WarehouseResponse> =
        query {
            val shopId = requireSellerShopId(sellerUserId)
            WarehouseDAO
                .find {
                    (WarehouseTable.shopId eq shopId) and (WarehouseTable.isActive eq true)
                }.orderBy(WarehouseTable.createdAt to SortOrder.ASC)
                .map { it.toResponse() }
        }

    suspend fun create(
        sellerUserId: String,
        request: WarehouseRequest,
    ): WarehouseResponse {
        val validated = validateRequest(request)
        return try {
            query {
                val shopId = requireSellerShopId(sellerUserId)
                val duplicate =
                    WarehouseDAO
                        .find {
                            (WarehouseTable.shopId eq shopId) and (WarehouseTable.code eq validated.code)
                        }.firstOrNull()
                if (duplicate != null) throw ConflictException("Warehouse code already exists")
                WarehouseDAO
                    .new {
                        this.shopId = shopId.entityID(ShopTable)
                        applyValidated(validated, request)
                    }.toResponse()
            }
        } catch (error: Exception) {
            if (error.isUniqueViolation()) throw ConflictException("Warehouse code already exists")
            throw error
        }
    }

    suspend fun update(
        sellerUserId: String,
        warehouseId: String,
        request: WarehouseRequest,
    ): WarehouseResponse {
        val validated = validateRequest(request)
        return try {
            query {
                val shopId = requireSellerShopId(sellerUserId)
                val warehouse = lockWarehouse(shopId, warehouseId)
                val duplicate =
                    WarehouseDAO
                        .find {
                            (WarehouseTable.shopId eq shopId) and
                                (WarehouseTable.code eq validated.code) and
                                (WarehouseTable.id neq warehouse.id)
                        }.firstOrNull()
                if (duplicate != null) throw ConflictException("Warehouse code already exists")
                warehouse.applyValidated(validated, request)
                warehouse.toResponse()
            }
        } catch (error: Exception) {
            if (error.isUniqueViolation()) throw ConflictException("Warehouse code already exists")
            throw error
        }
    }

    suspend fun deactivate(
        sellerUserId: String,
        warehouseId: String,
    ): Boolean =
        query {
            val shopId = requireSellerShopId(sellerUserId)
            val warehouse = lockWarehouse(shopId, warehouseId)
            if (!warehouse.isActive) return@query true
            val others =
                WarehouseDAO
                    .find {
                        (WarehouseTable.shopId eq shopId) and
                            (WarehouseTable.id neq warehouse.id) and
                            (WarehouseTable.isActive eq true)
                    }.count()
            if (others == 0L) throw ValidationException("A shop must keep at least one active warehouse")
            warehouse.isActive = false
            true
        }

    private fun lockWarehouse(
        shopId: String,
        warehouseId: String,
    ): WarehouseDAO =
        WarehouseDAO
            .find {
                (WarehouseTable.id eq warehouseId.entityID(WarehouseTable)) and
                    (WarehouseTable.shopId eq shopId)
            }.forUpdate()
            .firstOrNull() ?: warehouseId.throwNotFound("Warehouse")

    suspend fun ensureDefault(shopId: String): WarehouseDAO =
        query {
            val active =
                WarehouseDAO
                    .find {
                        (WarehouseTable.shopId eq shopId.entityID(ShopTable)) and (WarehouseTable.isActive eq true)
                    }.orderBy(WarehouseTable.createdAt to SortOrder.ASC)
                    .firstOrNull()
            if (active != null) return@query active
            val existing =
                WarehouseDAO
                    .find { WarehouseTable.shopId eq shopId.entityID(ShopTable) }
                    .orderBy(WarehouseTable.createdAt to SortOrder.ASC)
                    .firstOrNull()
            if (existing != null) throw ValidationException("Shop has no active warehouse")
            WarehouseDAO.new {
                this.shopId = shopId.entityID(ShopTable)
                name = "Default"
                code = "DEFAULT"
            }
        }

    private data class ValidatedWarehouse(
        val name: String,
        val code: String,
        val country: String?,
    )

    private fun validateRequest(request: WarehouseRequest): ValidatedWarehouse {
        val name = request.name.trim()
        if (name.isEmpty()) throw ValidationException("Warehouse name and code are required")
        if (name.length > 100) throw ValidationException("Warehouse name cannot exceed 100 characters")
        val code = request.code.trim()
        if (code.isEmpty()) throw ValidationException("Warehouse name and code are required")
        if (code.length > 50) throw ValidationException("Warehouse code cannot exceed 50 characters")
        request.address?.let { if (it.length > 1000) throw ValidationException("Warehouse address is too long") }
        request.city?.let { if (it.trim().length > 100) throw ValidationException("City cannot exceed 100 characters") }
        request.phone?.let { if (it.trim().length > 30) throw ValidationException("Phone cannot exceed 30 characters") }
        request.openingHours?.let {
            if (it.trim().length > 100) throw ValidationException("Opening hours cannot exceed 100 characters")
        }
        validateCoordinates(request.latitude, request.longitude)
        return ValidatedWarehouse(
            name = name,
            code = code.uppercase(Locale.ROOT),
            country = normalizeCountryCode(request.country),
        )
    }

    private fun WarehouseDAO.applyValidated(
        validated: ValidatedWarehouse,
        request: WarehouseRequest,
    ) {
        name = validated.name
        code = validated.code
        address = request.address.trimToNull()
        city = request.city.trimToNull()
        country = validated.country
        latitude = request.latitude
        longitude = request.longitude
        phone = request.phone.trimToNull()
        openingHours = request.openingHours.trimToNull()
        supportsPickup = request.supportsPickup
        supportsPos = request.supportsPos
    }

    private fun String?.trimToNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

    private fun validateCoordinates(
        latitude: BigDecimal?,
        longitude: BigDecimal?,
    ) {
        if ((latitude == null) != (longitude == null)) {
            throw ValidationException("Both latitude and longitude are required when one is provided")
        }
        latitude?.let {
            if (it < BigDecimal("-90") || it > BigDecimal("90")) {
                throw ValidationException("Latitude must be between -90 and 90")
            }
        }
        longitude?.let {
            if (it < BigDecimal("-180") || it > BigDecimal("180")) {
                throw ValidationException("Longitude must be between -180 and 180")
            }
        }
    }

    private fun normalizeCountryCode(raw: String?): String? {
        val cleaned = raw?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        countryAliases[cleaned]?.let { return it }
        if (cleaned.length == 2 && cleaned in isoCountryData.keys) return cleaned
        if (cleaned.length == 3) {
            isoCountriesByIso3[cleaned]?.let { return it }
        }
        if (cleaned.length > 3) {
            isoCountriesByName[cleaned]?.let { return it }
        }
        throw ValidationException("Invalid country code '$raw'; use an ISO 3166-1 alpha-2 code (e.g. US, GB, BD)")
    }

    private data class IsoCountry(
        val iso2: String,
        val iso3: String,
        val name: String,
    )

    private val countryAliases =
        mapOf(
            "USA" to "US",
            "UNITED STATES" to "US",
            "UNITED STATES OF AMERICA" to "US",
            "UK" to "GB",
            "UNITED KINGDOM" to "GB",
            "GREAT BRITAIN" to "GB",
            "CANADA" to "CA",
            "BANGLADESH" to "BD",
            "UAE" to "AE",
            "UNITED ARAB EMIRATES" to "AE",
            "SOUTH KOREA" to "KR",
            "REPUBLIC OF KOREA" to "KR",
            "RUSSIA" to "RU",
        )

    private val isoCountryData: Map<String, IsoCountry> by lazy {
        Locale
            .getISOCountries()
            .mapNotNull { code ->
                runCatching {
                    val locale =
                        Locale
                            .Builder()
                            .setRegion(code)
                            .setLanguage(Locale.ENGLISH.language)
                            .build()
                    IsoCountry(
                        iso2 = code.uppercase(Locale.ROOT),
                        iso3 = locale.getISO3Country().uppercase(Locale.ROOT),
                        name = locale.displayCountry.uppercase(Locale.ROOT),
                    )
                }.getOrNull()
            }.associateBy { it.iso2 }
    }

    private val isoCountriesByIso3: Map<String, String> by lazy {
        isoCountryData.values.associate { it.iso3 to it.iso2 }
    }

    private val isoCountriesByName: Map<String, String> by lazy {
        isoCountryData.values.associate { it.name to it.iso2 }
    }

    private fun WarehouseDAO.toResponse() =
        WarehouseResponse(
            id = id.value,
            shopId = shopId.value,
            name = name,
            code = code,
            address = address,
            city = city,
            country = country,
            isActive = isActive,
            latitude = latitude?.toPlainString(),
            longitude = longitude?.toPlainString(),
            phone = phone,
            openingHours = openingHours,
            supportsPickup = supportsPickup,
            supportsPos = supportsPos,
            createdAt = createdAt.toUtcString(),
        )
}
