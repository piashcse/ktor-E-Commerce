@file:OptIn(io.ktor.utils.io.ExperimentalKtorApi::class)

package com.piashcse.feature.wishlist

import com.piashcse.model.request.WishlistRequest
import com.piashcse.plugin.customerOnlyAuth
import com.piashcse.plugin.generalRateLimit
import com.piashcse.plugin.writeRateLimit
import com.piashcse.utils.extension.currentUserId
import com.piashcse.utils.extension.pageRequest
import com.piashcse.utils.extension.respondCreated
import com.piashcse.utils.extension.respondOk
import io.ktor.server.request.*
import io.ktor.server.routing.*
import io.ktor.server.routing.openapi.describe
import org.koin.ktor.ext.inject

/**
 * Customer wishlist management routes.
 */
fun Route.wishlistRoutes() {
    val wishlistRepo: WishlistRepository by inject()
    customerOnlyAuth {
        writeRateLimit {
            /**
             * Add a product to the authenticated user's wishlist
             */
            post {
                call.respondCreated(wishlistRepo.addToWishlist(call.currentUserId, call.receive<WishlistRequest>().productId))
            }.describe { summary = "Add a product to the authenticated user's wishlist" }

            /**
             * Move a wishlist product into the shopping cart
             */
            post("move-to-cart") {
                val productId = call.requireQueryParameter("productId")
                val quantity =
                    call.request.queryParameters["quantity"]?.let {
                        it.toIntOrNull() ?: throw com.piashcse.utils.validator
                            .ValidationException("quantity must be an integer")
                    } ?: 1
                val variantId = call.request.queryParameters["variantId"]
                call.respondCreated(wishlistRepo.moveToCart(call.currentUserId, productId, quantity, variantId))
            }.describe {
                summary = "Move a wishlist product to the cart"
                description = "Adds the product to the cart and removes it from the wishlist"
            }

            delete("remove") {
                val productId = call.requireQueryParameter("productId")
                call.respondOk(wishlistRepo.removeFromWishlist(call.currentUserId, productId))
            }.describe { summary = "Remove from wishlist" }
        }

        /**
         * Retrieve all items in the user's wishlist
         */
        generalRateLimit {
            get {
                val (limit, offset) = call.pageRequest()
                call.respondOk(wishlistRepo.getWishlist(call.currentUserId, limit, offset))
            }.describe {
                summary = "List wishlist"
                description = "Products with preloaded images"
            }

            /**
             * Check if a specific product is in the user's wishlist
             */
            get("check") {
                val productId = call.requireQueryParameter("productId")
                call.respondOk(wishlistRepo.isProductInWishlist(call.currentUserId, productId))
            }.describe { summary = "Check if a specific product is in the user's wishlist" }

            /**
             * Batched wishlist state for product grids.
             */
            get("ids") {
                call.respondOk(wishlistRepo.productIds(call.currentUserId))
            }.describe {
                summary = "List wishlisted product IDs"
                description = "One call to hydrate wishlist buttons across a product grid"
            }
        }
    }
}
