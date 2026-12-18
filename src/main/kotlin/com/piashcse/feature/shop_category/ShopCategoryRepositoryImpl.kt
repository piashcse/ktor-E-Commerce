package com.piashcse.feature.shop_category

import com.piashcse.database.entities.ShopCategoryDAO
import com.piashcse.database.entities.ShopCategoryTable
import com.piashcse.database.entities.ShopDAO
import com.piashcse.database.entities.ShopTable
import com.piashcse.feature.common.CatalogCrud
import com.piashcse.mapper.toShopCategoryResponse
import com.piashcse.model.response.ShopCategoryResponse
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwConflict
import com.piashcse.utils.extension.toPaginatedResponse
import com.piashcse.utils.validator.ConflictException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.selectAll

class ShopCategoryRepositoryImpl : ShopCategoryRepository {
    override suspend fun createCategory(name: String): ShopCategoryResponse =
        query {
            val cleanName = name.trim()
            CatalogCrud.createUniqueByName(
                name = cleanName,
                validationLabel = "ShopCategory",
                conflictLabel = "Category",
                findExisting = {
                    ShopCategoryDAO.find { ShopCategoryTable.name.lowerCase() eq cleanName.lowercase() }.firstOrNull()
                },
                create = {
                    ShopCategoryDAO.new {
                        this.name = cleanName
                    }
                },
                toResponse = { it.toShopCategoryResponse() },
            )
        }

    override suspend fun getCategories(
        limit: Int,
        offset: Int,
    ): PaginatedResponse<ShopCategoryResponse> =
        query {
            ShopCategoryTable.selectAll().toPaginatedResponse(limit, offset) {
                ShopCategoryDAO.wrapRow(it).toShopCategoryResponse()
            }
        }

    override suspend fun updateCategory(
        categoryId: String,
        name: String,
    ): ShopCategoryResponse =
        query {
            val cleanName = name.trim()
            CatalogCrud.renameById(
                id = categoryId,
                name = cleanName,
                validationLabel = "ShopCategory",
                notFoundLabel = "Category",
                findById = { ShopCategoryDAO.findById(it) },
                rename = { category, newName ->
                    val conflict =
                        ShopCategoryDAO
                            .find {
                                (ShopCategoryTable.name.lowerCase() eq cleanName.lowercase()) and
                                    (ShopCategoryTable.id neq category.id)
                            }.firstOrNull()
                    if (conflict != null) throw cleanName.throwConflict("Category")
                    category.name = newName
                },
                toResponse = { it.toShopCategoryResponse() },
            )
        }

    override suspend fun deleteCategory(categoryId: String): String =
        query {
            CatalogCrud.deleteById(
                id = categoryId,
                notFoundLabel = "Category",
                findById = { ShopCategoryDAO.findById(it) },
                guard = {
                    if (!ShopDAO.find { ShopTable.categoryId eq categoryId }.empty()) {
                        throw ConflictException("Cannot delete shop category: shops still reference it.")
                    }
                },
                delete = { it.delete() },
            )
        }
}
