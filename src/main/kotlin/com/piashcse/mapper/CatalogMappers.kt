package com.piashcse.mapper

import com.piashcse.database.entities.BrandDAO
import com.piashcse.database.entities.ProductCategoryDAO
import com.piashcse.database.entities.ProductSubCategoryDAO
import com.piashcse.database.entities.ShopCategoryDAO
import com.piashcse.feature.product.CatalogValidation
import com.piashcse.model.response.BrandResponse
import com.piashcse.model.response.ProductCategoryResponse
import com.piashcse.model.response.ProductSubCategoryResponse
import com.piashcse.model.response.ShopCategoryResponse

fun BrandDAO.toBrandResponse() =
    BrandResponse(
        id = id.value,
        name = name,
        logo = logo,
        slug = CatalogValidation.seoSlug(name, id.value),
    )

fun ProductCategoryDAO.toProductCategoryResponse() = toProductCategoryResponse(subCategories.toList())

fun ProductCategoryDAO.toProductCategoryResponse(subCategories: List<ProductSubCategoryDAO>) =
    ProductCategoryResponse(
        id = id.value,
        name = name,
        subCategories = subCategories.map { it.toProductSubCategoryResponse() },
        image = image,
        slug = CatalogValidation.seoSlug(name, id.value),
    )

fun ProductSubCategoryDAO.toProductSubCategoryResponse() =
    ProductSubCategoryResponse(
        id = id.value,
        categoryId = categoryId.value,
        name = name,
        image = image,
        slug = CatalogValidation.seoSlug(name, id.value),
    )

fun ShopCategoryDAO.toShopCategoryResponse() =
    ShopCategoryResponse(
        id = id.value,
        name = name,
        slug = CatalogValidation.seoSlug(name, id.value),
    )
