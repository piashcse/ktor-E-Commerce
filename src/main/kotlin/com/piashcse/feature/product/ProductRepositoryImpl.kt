package com.piashcse.feature.product

import com.piashcse.constants.InventoryStatus
import com.piashcse.constants.Message
import com.piashcse.constants.ProductStatus
import com.piashcse.constants.ShopStatus
import com.piashcse.database.entities.*
import com.piashcse.mapper.toProductResponse
import com.piashcse.mapper.toProductResponseWithStock
import com.piashcse.model.request.ProductRequest
import com.piashcse.model.request.ProductSearchRequest
import com.piashcse.model.request.ProductWithFilterRequest
import com.piashcse.model.request.UpdateProductRequest
import com.piashcse.model.response.ProductResponse
import com.piashcse.model.response.SearchResponse
import com.piashcse.model.response.SearchSuggestionsResponse
import com.piashcse.model.response.SuggestionItem
import com.piashcse.utils.common.AppClock
import com.piashcse.utils.common.Money
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.common.PaginationMetadata
import com.piashcse.utils.common.emptyPage
import com.piashcse.utils.extension.*
import com.piashcse.utils.validator.ForbiddenException
import com.piashcse.utils.validator.NotFoundException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.math.BigDecimal

private val SKU_CLEAN_REGEX = Regex("[^a-zA-Z0-9]")
private val VISIBLE_PRODUCT_STATUSES = listOf(ProductStatus.ACTIVE, ProductStatus.OUT_OF_STOCK)

@Suppress("TooManyFunctions")
class ProductRepositoryImpl : ProductRepository {
    private fun requireSeller(userId: String): SellerDAO =
        try {
            requireSellerByUserId(userId)
        } catch (e: ForbiddenException) {
            throw NotFoundException(e.message ?: Message.Errors.SELLER_REQUIRED)
        }

    private fun generateSKU(name: String) =
        name.replace(SKU_CLEAN_REGEX, "").take(6).uppercase() +
            AppClock
                .now()
                .toEpochMilli()
                .toString()
                .takeLast(6)

    private fun effectivePriceExpression(): ExpressionWithColumnType<BigDecimal> = coalesce(ProductTable.discountPrice, ProductTable.price)

    private fun activeWarehouseIdsQuery() = WarehouseTable.select(WarehouseTable.id).where { WarehouseTable.isActive eq true }

    private fun activeVariantIdsQuery() =
        ProductVariantTable.select(ProductVariantTable.id).where { ProductVariantTable.status eq ProductStatus.ACTIVE }

    private fun requireProductOwnership(
        product: ProductDAO,
        userId: String,
        seller: SellerDAO,
    ) {
        val owner = product.userId.value == userId || product.shopId?.value?.let { sellerOwnsShop(seller, it) } == true
        if (!owner) throw ForbiddenException(Message.Errors.notOwner("product"))
    }

    private fun validateSubCategoryBelongsToCategory(
        subCategoryId: String,
        categoryId: String,
    ) {
        val subCategory = ProductSubCategoryDAO.findById(subCategoryId) ?: throw ValidationException("Subcategory not found")
        if (subCategory.categoryId.value != categoryId) {
            throw ValidationException("Subcategory does not belong to the selected category")
        }
    }

    private fun validateReferences(
        categoryId: String,
        subCategoryId: String?,
        brandId: String?,
    ) {
        ProductCategoryDAO.findById(categoryId) ?: throw ValidationException("Category not found")
        subCategoryId?.let { validateSubCategoryBelongsToCategory(it, categoryId) }
        if (brandId != null) {
            BrandDAO.findById(brandId) ?: throw ValidationException("Brand not found")
        }
    }

    private fun requireActiveProduct(
        productId: String,
        resourceName: String,
    ): ProductDAO = ProductDAO.findById(productId)?.takeIf { it.deletedAt == null } ?: productId.throwNotFound(resourceName)

    private fun requireVisibleProduct(
        productId: String,
        product: ProductDAO,
    ) {
        if (product.deletedAt != null) productId.throwNotFound("ProductResponse")
        product.shopId?.value?.let { shopId ->
            val shop = ShopDAO.findById(shopId) ?: productId.throwNotFound("ProductResponse")
            if (shop.status != ShopStatus.APPROVED) productId.throwNotFound("ProductResponse")
        }
    }

    private fun activeVariantRows(productId: EntityID<String>): List<ProductVariantDAO> =
        ProductVariantDAO
            .find {
                (ProductVariantTable.productId eq productId) and
                    (ProductVariantTable.status eq ProductStatus.ACTIVE)
            }.orderBy(ProductVariantTable.sortOrder to SortOrder.ASC)
            .toList()

    private fun ProductDAO.toResponseWithVariants(images: List<String>? = null): ProductResponse {
        val variantRows = activeVariantRows(id)
        return toProductResponseWithStock(
            images = images,
            variants = variantResponses(variantRows, stockByVariantIds(variantRows.map { it.id.value })),
        )
    }

    private fun <T> resolveNullable(
        clear: Boolean,
        incoming: T?,
        current: T?,
    ): T? =
        when {
            clear -> null
            incoming != null -> incoming
            else -> current
        }

    private fun resolveNullableText(
        clear: Boolean,
        incoming: String?,
        current: String?,
    ): String? =
        when {
            clear -> null
            incoming != null -> incoming.takeIf { it.isNotBlank() }
            else -> current
        }

    private fun Query.applyProductFilters(filter: ProductWithFilterRequest): Query {
        val effectivePrice = effectivePriceExpression()
        filter.categoryId?.let { andWhere { ProductTable.categoryId eq it.entityID(ProductCategoryTable) } }
        filter.subCategoryId?.let { andWhere { ProductTable.subCategoryId eq it.entityID(ProductSubCategoryTable) } }
        filter.brandId?.let { andWhere { ProductTable.brandId eq it.entityID(BrandTable) } }
        filter.shopId?.let { andWhere { ProductTable.shopId eq it.entityID(ShopTable) } }
        filter.minPrice?.let { andWhere { effectivePrice greaterEq Money.of(it) } }
        filter.maxPrice?.let { andWhere { effectivePrice lessEq Money.of(it) } }
        filter.minRating?.let { andWhere { ProductTable.rating greaterEq BigDecimal.valueOf(it) } }
        filter.freeShipping?.let { andWhere { ProductTable.freeShipping eq it } }
        filter.onSale?.let { onSale ->
            andWhere {
                if (onSale) {
                    ProductTable.discountPrice.isNotNull()
                } else {
                    ProductTable.discountPrice.isNull()
                }
            }
        }
        filter.hotDeal?.let { andWhere { ProductTable.hotDeal eq it } }
        filter.featured?.let { andWhere { ProductTable.featured eq it } }
        if (filter.inStockOnly == true) {
            val variantStockProductIds =
                InventoryTable.select(InventoryTable.productId).where {
                    (InventoryTable.stockQuantity greater 0) and
                        (InventoryTable.variantId inSubQuery activeVariantIdsQuery()) and
                        (InventoryTable.warehouseId inSubQuery activeWarehouseIdsQuery())
                }
            val baseStockProductIds =
                InventoryTable.select(InventoryTable.productId).where {
                    (InventoryTable.stockQuantity greater 0) and
                        InventoryTable.variantId.isNull() and
                        (InventoryTable.warehouseId inSubQuery activeWarehouseIdsQuery())
                }
            val productsWithVariants = ProductVariantTable.select(ProductVariantTable.productId)
            andWhere {
                (ProductTable.status eq ProductStatus.ACTIVE) and
                    (
                        (ProductTable.id inSubQuery variantStockProductIds) or
                            (
                                (ProductTable.id notInSubQuery productsWithVariants) and
                                    (ProductTable.id inSubQuery baseStockProductIds)
                            )
                    )
            }
        }
        val sortOrder = if (filter.sortOrder?.lowercase() == "asc") SortOrder.ASC else SortOrder.DESC
        when (filter.sortBy?.lowercase()) {
            // Effective selling price, not the pre-discount list price.
            "price" -> orderBy(effectivePrice to sortOrder)
            "name" -> orderBy(ProductTable.name to sortOrder)
            "best-selling" -> orderBy(ProductTable.totalSales to sortOrder)
            "top-rated" -> orderBy(ProductTable.rating to sortOrder)
            "relevance" -> applyRelevanceSort(sortOrder)
            else -> orderBy(ProductTable.createdAt to sortOrder)
        }
        return this
    }

    private fun toProductPaginatedResponse(
        query: Query,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<ProductResponse> =
        query.paginateWithPreload(limit, offset, rowMapper = { it }) { rows -> rows.toProductResponses() }

    private fun List<ResultRow>.toProductResponses(): List<ProductResponse> {
        if (isEmpty()) return emptyList()
        val products = map { ProductDAO.wrapRow(it) }
        val imagesMap = ProductImageDAO.imagesForProducts(products.map { it.id })
        val stockMap = productStockByProductIds(products.map { it.id.value })
        return products.map { product ->
            product.toProductResponse(imagesMap[product.id.value], stockQuantity = stockMap[product.id.value] ?: 0)
        }
    }

    private fun Query.applyRelevanceSort(sortOrder: SortOrder): Query =
        orderBy(ProductTable.totalSales to sortOrder)
            .orderBy(ProductTable.viewCount to SortOrder.DESC)
            .orderBy(ProductTable.discountPercentage to SortOrder.DESC)

    override suspend fun createProduct(
        userId: String,
        shopId: String?,
        productRequest: ProductRequest,
    ): ProductResponse =
        query {
            val seller = requireSeller(userId)
            val resolvedShopId =
                shopId ?: seller.shopId?.value
                    ?: throw ValidationException(
                        "Create or get a shop approved before listing products",
                    )
            val shop = ShopDAO.findById(resolvedShopId) ?: resolvedShopId.throwNotFound("Shop")
            if (shop.userId.value != userId && !sellerOwnsShop(seller, resolvedShopId)) {
                throw ForbiddenException(Message.Products.NOT_SHOP_OWNER)
            }
            if (shop.status != ShopStatus.APPROVED) {
                throw ValidationException("Shop must be approved before listing products")
            }
            validateReferences(productRequest.categoryId, productRequest.subCategoryId, productRequest.brandId)
            CatalogValidation.validateImageUrls(productRequest.images)

            ProductDAO
                .new {
                    this.userId = userId.entityID(UserTable)
                    this.shopId = resolvedShopId.entityID(ShopTable)
                    categoryId = productRequest.categoryId.entityID(ProductCategoryTable)
                    subCategoryId = productRequest.subCategoryId?.let { it.entityID(ProductSubCategoryTable) }
                    brandId = productRequest.brandId?.let { it.entityID(BrandTable) }
                    sku = productRequest.productCode?.takeIf { it.isNotBlank() } ?: generateSKU(productRequest.name)
                    barcode = productRequest.barcode?.takeIf { it.isNotBlank() }
                    weight = productRequest.weight?.let { BigDecimal.valueOf(it) }
                    dimensions = productRequest.dimensions?.takeIf { it.isNotBlank() }
                    minOrderQuantity = productRequest.minOrderQuantity.coerceAtLeast(1)
                    name = productRequest.name
                    description = productRequest.description
                    price = Money.scale2(productRequest.price)
                    discountPrice = productRequest.discountPrice?.let { Money.scale2(it) }
                    discountPercentage = Money.discountPercent(productRequest.price, productRequest.discountPrice)
                    videoLink = productRequest.videoLink
                    hotDeal = productRequest.hotDeal
                    featured = productRequest.featured
                    bestSeller = false
                    newProduct = true
                    freeShipping = productRequest.freeShipping
                    isDigital = productRequest.isDigital
                    digitalAssetUrl = productRequest.digitalAssetUrl?.takeIf { it.isNotBlank() }
                    digitalFileName = productRequest.digitalFileName?.takeIf { it.isNotBlank() }
                    status = productRequest.status ?: ProductStatus.ACTIVE
                }.let { product ->
                    product.setImages(productRequest.images)
                    if (!productRequest.isDigital) {
                        val warehouse =
                            WarehouseDAO
                                .find {
                                    (WarehouseTable.shopId eq resolvedShopId.entityID(ShopTable)) and
                                        (WarehouseTable.isActive eq true)
                                }.firstOrNull()
                                ?: WarehouseDAO.new {
                                    this.shopId = resolvedShopId.entityID(ShopTable)
                                    name = "Default"
                                    code = "DEFAULT"
                                }
                        InventoryDAO.new {
                            productId = product.id
                            this.shopId = resolvedShopId.entityID(ShopTable)
                            warehouseId = warehouse.id
                            stockQuantity = productRequest.stockQuantity
                            minimumStockLevel = 10
                            maximumStockLevel = 1000
                            status = InventoryStatus.fromStockLevel(productRequest.stockQuantity, 10)
                        }
                    }
                    product.toProductResponse(stockQuantity = productRequest.stockQuantity)
                }
        }

    @Suppress("CyclomaticComplexMethod")
    private fun ProductDAO.applyUpdate(updateProduct: UpdateProductRequest) {
        val newCategoryId = updateProduct.categoryId ?: categoryId.value
        val newSubCategoryId =
            resolveNullable(updateProduct.clearSubCategoryId, updateProduct.subCategoryId, subCategoryId?.value)
        val newBrandId =
            resolveNullable(updateProduct.clearBrandId, updateProduct.brandId, brandId?.value)
        if (updateProduct.categoryId != null || updateProduct.subCategoryId != null || updateProduct.brandId != null) {
            validateReferences(newCategoryId, newSubCategoryId, newBrandId)
        } else if (newSubCategoryId != null) {
            validateSubCategoryBelongsToCategory(newSubCategoryId, newCategoryId)
        }

        categoryId = newCategoryId.entityID(ProductCategoryTable)
        subCategoryId = newSubCategoryId?.entityID(ProductSubCategoryTable)
        brandId = newBrandId?.entityID(BrandTable)
        updateProduct.name?.let {
            if (it.isBlank()) throw ValidationException("Product name cannot be blank")
            name = it
        }
        updateProduct.description?.let {
            if (it.isBlank()) throw ValidationException("Product description cannot be blank")
            description = it
        }
        updateProduct.productCode?.let { sku = it.takeIf { value -> value.isNotBlank() } ?: sku }
        barcode = resolveNullableText(updateProduct.clearBarcode, updateProduct.barcode, barcode)
        weight =
            when {
                updateProduct.clearWeight -> null
                updateProduct.weight != null -> BigDecimal.valueOf(updateProduct.weight)
                else -> weight
            }
        dimensions = resolveNullableText(updateProduct.clearDimensions, updateProduct.dimensions, dimensions)
        updateProduct.minOrderQuantity?.let {
            if (it < 1) throw ValidationException("minOrderQuantity must be positive")
            minOrderQuantity = it
        }
        val effectivePrice = updateProduct.price?.let { Money.scale2(it) } ?: price
        val effectiveDiscount =
            when {
                updateProduct.clearDiscountPrice -> null
                updateProduct.discountPrice != null -> Money.scale2(updateProduct.discountPrice)
                else -> discountPrice
            }
        if (effectiveDiscount != null && effectiveDiscount >= effectivePrice) {
            throw ValidationException("Discount price must be lower than the regular price")
        }
        price = effectivePrice
        discountPrice = effectiveDiscount
        status = updateProduct.status ?: status
        discountPercentage = Money.discountPercent(price, discountPrice)
        videoLink = resolveNullableText(updateProduct.clearVideoLink, updateProduct.videoLink, videoLink)
        updateProduct.hotDeal?.let { hotDeal = it }
        updateProduct.featured?.let { featured = it }
        freeShipping = updateProduct.freeShipping ?: freeShipping
        isDigital = updateProduct.isDigital ?: isDigital
        digitalAssetUrl =
            resolveNullableText(updateProduct.clearDigitalAssetUrl, updateProduct.digitalAssetUrl, digitalAssetUrl)
        digitalFileName =
            resolveNullableText(updateProduct.clearDigitalFileName, updateProduct.digitalFileName, digitalFileName)
        if (updateProduct.images.isNotEmpty()) {
            CatalogValidation.validateImageUrls(updateProduct.images)
            setImages(updateProduct.images)
        }
    }

    /** Legacy update path kept together for atomic validation. */
    override suspend fun updateProduct(
        userId: String,
        productId: String,
        updateProduct: UpdateProductRequest,
    ): ProductResponse =
        query {
            val seller = requireSeller(userId)
            val product = requireActiveProduct(productId, "Product")
            requireProductOwnership(product, userId, seller)

            product.applyUpdate(updateProduct)
            product.toProductResponseWithStock()
        }

    override suspend fun getProducts(productQuery: ProductWithFilterRequest): PaginatedResponse<ProductResponse> =
        readQuery {
            toProductPaginatedResponse(
                ProductTable
                    .selectAll()
                    .andWhere {
                        (ProductTable.status inList VISIBLE_PRODUCT_STATUSES) and
                            ProductTable.deletedAt.isNull() and
                            (ProductTable.shopId inSubQuery approvedShopIdsQuery())
                    }.applyProductFilters(productQuery),
                productQuery.limit,
                productQuery.offset,
            )
        }

    private fun approvedShopIdsQuery() =
        ShopTable.select(ShopTable.id).where {
            ShopTable.status eq ShopStatus.APPROVED
        }

    override suspend fun getProductsByShop(
        shopId: String,
        productQuery: ProductWithFilterRequest,
    ): PaginatedResponse<ProductResponse> =
        query {
            val shop = ShopDAO.findById(shopId) ?: shopId.throwNotFound("Shop")
            if (shop.status != ShopStatus.APPROVED) {
                return@query emptyPage(productQuery.limit, productQuery.offset)
            }
            toProductPaginatedResponse(
                ProductTable
                    .selectAll()
                    .andWhere {
                        (ProductTable.shopId eq shopId) and
                            (ProductTable.status inList VISIBLE_PRODUCT_STATUSES) and
                            ProductTable.deletedAt.isNull()
                    }.applyProductFilters(productQuery),
                productQuery.limit,
                productQuery.offset,
            )
        }

    override suspend fun getProductsByUser(
        userId: String,
        productQuery: ProductWithFilterRequest,
    ): PaginatedResponse<ProductResponse> =
        query {
            // Active shop staff see the inviting shop's listings as well as their own.
            val staffSeller = findSellerByUserId(userId)
            val staffShopId = staffSeller?.shopId?.value
            toProductPaginatedResponse(
                ProductTable
                    .selectAll()
                    .andWhere {
                        val ownership =
                            if (staffShopId != null) {
                                (ProductTable.userId eq userId.entityID(UserTable)) or
                                    (ProductTable.shopId eq staffShopId.entityID(ShopTable))
                            } else {
                                ProductTable.userId eq userId.entityID(UserTable)
                            }
                        ownership and ProductTable.deletedAt.isNull()
                    }.applyProductFilters(productQuery),
                productQuery.limit,
                productQuery.offset,
            )
        }

    override suspend fun getProductDetail(productId: String): ProductResponse =
        query {
            val product = ProductDAO.findById(productId) ?: productId.throwNotFound("ProductResponse")
            requireVisibleProduct(productId, product)
            product.toResponseWithVariants()
        }

    override suspend fun incrementViewCount(productId: String) =
        query {
            val product =
                ProductDAO
                    .find { ProductTable.id eq productId.entityID(ProductTable) }
                    .forUpdate()
                    .firstOrNull()
                    ?: productId.throwNotFound("ProductResponse")
            requireVisibleProduct(productId, product)
            // Row lock makes the read-modify-write atomic across concurrent requests.
            product.viewCount = product.viewCount + 1
            Unit
        }

    override suspend fun deleteProduct(
        userId: String,
        productId: String,
    ): String =
        query {
            val seller = requireSeller(userId)
            val product = requireActiveProduct(productId, "Product")
            requireProductOwnership(product, userId, seller)
            product.softDelete()
            productId
        }

    override suspend fun deleteProductAsAdmin(productId: String): String =
        query {
            val product = requireActiveProduct(productId, "ProductResponse")
            product.softDelete()
            productId
        }

    override suspend fun curateProduct(
        productId: String,
        request: ProductCurationRequest,
    ): ProductResponse =
        query {
            if (request.hotDeal == null && request.featured == null && request.bestSeller == null && request.status == null) {
                throw ValidationException("At least one curation field is required")
            }
            val product = requireActiveProduct(productId, "ProductResponse")
            request.hotDeal?.let { product.hotDeal = it }
            request.featured?.let { product.featured = it }
            request.bestSeller?.let { product.bestSeller = it }
            request.status?.let { product.status = it }
            product.toResponseWithVariants(images = product.imageUrls)
        }

    override suspend fun searchProduct(productQuery: ProductSearchRequest): SearchResponse =
        query {
            val useFuzzy = productQuery.useFuzzy != false && productQuery.name.trim().length >= 3

            val (productIds, totalCount) = ProductSearchDao.queryIds(productQuery, useFuzzy)

            if (productIds.isEmpty()) {
                val facets = ProductSearchDao.facets(productQuery.name, productQuery, useFuzzy)
                return@query SearchResponse(
                    products = emptyList(),
                    metadata = PaginationMetadata(0, productQuery.limit, productQuery.offset),
                    facets = facets,
                )
            }

            val idEntities = productIds.map { it.entityID(ProductTable) }
            val rows = ProductTable.selectAll().andWhere { ProductTable.id inList idEntities }
            val rowsById = rows.associateBy { it[ProductTable.id].value }
            val orderedRows = productIds.mapNotNull { rowsById[it] }

            val products = orderedRows.toProductResponses()

            val facets = ProductSearchDao.facets(productQuery.name, productQuery, useFuzzy)

            SearchResponse(
                products = products,
                metadata = PaginationMetadata(totalCount.toLong(), productQuery.limit, productQuery.offset),
                facets = facets,
            )
        }

    override suspend fun getSuggestions(
        query: String,
        limit: Int,
    ): SearchSuggestionsResponse =
        query {
            val q = query.trim()
            if (q.isBlank()) return@query SearchSuggestionsResponse(q, emptyList())
            val capped = limit.coerceIn(1, 10)
            val pattern = "%${q.lowercase().escapeLike()}%"

            val products =
                ProductTable
                    .innerJoin(ShopTable)
                    .select(ProductTable.id, ProductTable.name)
                    .where {
                        (ProductTable.status eq ProductStatus.ACTIVE) and
                            ProductTable.deletedAt.isNull() and
                            (ShopTable.status eq ShopStatus.APPROVED) and
                            (ProductTable.name.lowerCase() like pattern)
                    }.orderBy(ProductTable.createdAt to SortOrder.DESC)
                    .limit(capped)
                    .map { SuggestionItem(it[ProductTable.id].value, it[ProductTable.name], "PRODUCT") }

            val categories =
                ProductCategoryTable
                    .select(ProductCategoryTable.id, ProductCategoryTable.name)
                    .where { ProductCategoryTable.name.lowerCase() like pattern }
                    .orderBy(ProductCategoryTable.name to SortOrder.ASC)
                    .limit(capped)
                    .map { SuggestionItem(it[ProductCategoryTable.id].value, it[ProductCategoryTable.name], "CATEGORY") }

            val brands =
                BrandTable
                    .select(BrandTable.id, BrandTable.name)
                    .where { BrandTable.name.lowerCase() like pattern }
                    .orderBy(BrandTable.name to SortOrder.ASC)
                    .limit(capped)
                    .map { SuggestionItem(it[BrandTable.id].value, it[BrandTable.name], "BRAND") }

            SearchSuggestionsResponse(q, (products + categories + brands).take(capped))
        }

    override suspend fun getProductsByCategory(categoryId: String) =
        queryProducts(ProductTable.categoryId eq categoryId, ProductTable.createdAt to SortOrder.DESC)

    override suspend fun getFeaturedProducts() = queryProducts(ProductTable.featured eq true, ProductTable.createdAt to SortOrder.DESC)

    override suspend fun getBestSellingProducts() =
        queryProducts(ProductTable.bestSeller eq true, ProductTable.totalSales to SortOrder.DESC, limit = 10)

    override suspend fun getHotDealProducts() =
        queryProducts(ProductTable.hotDeal eq true, ProductTable.discountPercentage to SortOrder.DESC, limit = 10)

    private suspend fun queryProducts(
        condition: Op<Boolean>,
        orderBy: Pair<Column<*>, SortOrder>,
        limit: Int? = null,
    ): PaginatedResponse<ProductResponse> =
        query {
            val statusCondition =
                condition and
                    (ProductTable.status eq ProductStatus.ACTIVE) and
                    ProductTable.deletedAt.isNull() and
                    (ProductTable.shopId inSubQuery approvedShopIdsQuery())
            val count = ProductDAO.count(statusCondition)
            val products =
                ProductDAO
                    .find(statusCondition)
                    .orderBy(orderBy)
                    .also { if (limit != null) it.limit(limit) }
                    .toList()
            val imagesMap =
                if (products.isNotEmpty()) ProductImageDAO.imagesForProducts(products.map { it.id }) else emptyMap()
            val stockMap = productStockByProductIds(products.map { it.id.value })
            val data =
                products.map {
                    it.toProductResponse(imagesMap[it.id.value], stockQuantity = stockMap[it.id.value] ?: 0)
                }
            PaginatedResponse(data, PaginationMetadata(count, limit ?: data.size, 0))
        }
}
