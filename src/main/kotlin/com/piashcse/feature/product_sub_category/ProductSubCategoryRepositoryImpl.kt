package com.piashcse.feature.product_sub_category

import com.piashcse.database.entities.ProductCategoryDAO
import com.piashcse.database.entities.ProductCategoryTable
import com.piashcse.database.entities.ProductDAO
import com.piashcse.database.entities.ProductSubCategoryDAO
import com.piashcse.database.entities.ProductSubCategoryTable
import com.piashcse.database.entities.ProductTable
import com.piashcse.feature.common.CatalogCrud
import com.piashcse.feature.product.CatalogValidation
import com.piashcse.mapper.toProductSubCategoryResponse
import com.piashcse.model.request.ProductSubCategoryRequest
import com.piashcse.model.response.ProductSubCategoryResponse
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.*
import com.piashcse.utils.validator.ConflictException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll

class ProductSubCategoryRepositoryImpl : ProductSubCategoryRepository {
    override suspend fun addProductSubCategory(productSubCategory: ProductSubCategoryRequest): ProductSubCategoryResponse =
        query {
            val cleanName = productSubCategory.name.trim()
            ProductCategoryDAO.findById(productSubCategory.categoryId) ?: productSubCategory.categoryId.throwNotFound("Category")
            CatalogCrud.createUniqueByName(
                name = cleanName,
                validationLabel = "Subcategory",
                conflictLabel = "Subcategory",
                findExisting = {
                    ProductSubCategoryDAO
                        .find {
                            (ProductSubCategoryTable.categoryId eq productSubCategory.categoryId.entityID(ProductCategoryTable)) and
                                (ProductSubCategoryTable.name.lowerCase() eq cleanName.lowercase())
                        }.firstOrNull()
                },
                create = {
                    ProductSubCategoryDAO.new {
                        categoryId = productSubCategory.categoryId.entityID(ProductCategoryTable)
                        name = cleanName
                        image = productSubCategory.image
                    }
                },
                toResponse = { it.toProductSubCategoryResponse() },
            )
        }

    override suspend fun getProductSubCategory(
        categoryId: String,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<ProductSubCategoryResponse> =
        query {
            ProductSubCategoryTable
                .selectAll()
                .andWhere { ProductSubCategoryTable.categoryId eq categoryId.entityID(ProductCategoryTable) }
                .toPaginatedResponse(limit, offset) {
                    ProductSubCategoryDAO.wrapRow(it).toProductSubCategoryResponse()
                }
        }

    override suspend fun updateProductSubCategory(
        id: String,
        name: String,
    ): ProductSubCategoryResponse =
        query {
            val cleanName = name.trim()
            CatalogCrud.renameById(
                id = id,
                name = cleanName,
                validationLabel = "Subcategory",
                notFoundLabel = "Subcategory",
                findById = { ProductSubCategoryDAO.findById(it) },
                rename = { subCategory, newName ->
                    val conflict =
                        ProductSubCategoryDAO
                            .find {
                                (ProductSubCategoryTable.categoryId eq subCategory.categoryId) and
                                    (ProductSubCategoryTable.name.lowerCase() eq cleanName.lowercase()) and
                                    (ProductSubCategoryTable.id neq subCategory.id)
                            }.firstOrNull()
                    if (conflict != null) throw cleanName.throwConflict("Subcategory")
                    subCategory.name = newName
                },
                toResponse = { it.toProductSubCategoryResponse() },
            )
        }

    override suspend fun updateProductSubCategoryImage(
        id: String,
        image: String,
    ): ProductSubCategoryResponse =
        query {
            CatalogValidation.validateImageUrl(image, "image")
            val subCategory = ProductSubCategoryDAO.findById(id) ?: id.throwNotFound("Subcategory")
            subCategory.image = image
            subCategory.toProductSubCategoryResponse()
        }

    override suspend fun deleteProductSubCategory(subCategoryId: String): String =
        query {
            CatalogCrud.deleteById(
                id = subCategoryId,
                notFoundLabel = "Subcategory",
                findById = { ProductSubCategoryDAO.findById(it) },
                guard = {
                    if (!ProductDAO
                            .find {
                                (ProductTable.subCategoryId eq subCategoryId) and ProductTable.deletedAt.isNull()
                            }.empty()
                    ) {
                        throw ConflictException(
                            "Cannot delete subcategory: products still reference it. Reassign or soft-delete products first.",
                        )
                    }
                },
                delete = { it.delete() },
            )
        }
}
