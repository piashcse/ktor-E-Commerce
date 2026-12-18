package com.piashcse.feature.brand

import com.piashcse.database.entities.BrandDAO
import com.piashcse.database.entities.BrandTable
import com.piashcse.database.entities.ProductDAO
import com.piashcse.database.entities.ProductTable
import com.piashcse.feature.common.CatalogCrud
import com.piashcse.feature.product.CatalogValidation
import com.piashcse.mapper.toBrandResponse
import com.piashcse.model.response.BrandResponse
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwConflict
import com.piashcse.utils.extension.toPaginatedResponse
import com.piashcse.utils.validator.ConflictException
import com.piashcse.utils.validator.NotFoundException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.selectAll

class BrandRepositoryImpl : BrandRepository {
    override suspend fun createBrand(name: String): BrandResponse =
        query {
            val cleanName = name.trim()
            CatalogCrud.createUniqueByName(
                name = cleanName,
                validationLabel = "Brand",
                conflictLabel = "Brand",
                findExisting = {
                    BrandDAO.find { BrandTable.name.lowerCase() eq cleanName.lowercase() }.firstOrNull()
                },
                create = {
                    BrandDAO.new {
                        this.name = cleanName
                    }
                },
                toResponse = { it.toBrandResponse() },
            )
        }

    override suspend fun getBrands(
        limit: Int,
        offset: Int,
    ): PaginatedResponse<BrandResponse> =
        query {
            BrandTable.selectAll().toPaginatedResponse(limit, offset) {
                BrandDAO.wrapRow(it).toBrandResponse()
            }
        }

    override suspend fun updateBrand(
        brandId: String,
        name: String,
    ): BrandResponse =
        query {
            val cleanName = name.trim()
            CatalogCrud.renameById(
                id = brandId,
                name = cleanName,
                validationLabel = "Brand",
                notFoundLabel = "Brand",
                findById = { BrandDAO.findById(it) },
                rename = { brand, newName ->
                    val conflict =
                        BrandDAO
                            .find {
                                (BrandTable.name.lowerCase() eq cleanName.lowercase()) and
                                    (BrandTable.id neq brand.id)
                            }.firstOrNull()
                    if (conflict != null) throw cleanName.throwConflict("Brand")
                    brand.name = newName
                },
                toResponse = { it.toBrandResponse() },
            )
        }

    override suspend fun updateBrandLogo(
        brandId: String,
        logo: String,
    ): BrandResponse =
        query {
            CatalogValidation.validateImageUrl(logo, "logo")
            val brand = BrandDAO.findById(brandId) ?: throw NotFoundException("Brand not found")
            brand.logo = logo
            brand.toBrandResponse()
        }

    override suspend fun deleteBrand(brandId: String): String =
        query {
            CatalogCrud.deleteById(
                id = brandId,
                notFoundLabel = "Brand",
                findById = { BrandDAO.findById(it) },
                guard = {
                    // Guard vs ON DELETE SET NULL/CASCADE data loss: block while
                    // non-deleted products still reference this brand.
                    if (!ProductDAO
                            .find {
                                (ProductTable.brandId eq brandId) and ProductTable.deletedAt.isNull()
                            }.empty()
                    ) {
                        throw ConflictException(
                            "Cannot delete brand: products still reference it. Reassign or soft-delete products first.",
                        )
                    }
                },
                delete = { it.delete() },
            )
        }
}
