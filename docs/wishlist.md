# Wishlist

Save products, check membership and move items to the cart.

## Authentication

All Wishlist endpoints require Bearer token authentication. Include the access token in the Authorization header:

```
Authorization: Bearer <your_access_token>
```

### Wishlist Endpoints

| Method | Endpoint | Description | Authentication Required |
|--------|----------|-------------|------------------------|
| <span class="method-badge post">POST</span> | `/api/v1/wishlists` | Add a product to wishlist | Yes |
| <span class="method-badge get">GET</span> | `/api/v1/wishlists` | Retrieve user's wishlist items (Paginated) | Yes |
| <span class="method-badge get">GET</span> | `/api/v1/wishlists/check` | Check if a product is in wishlist | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/wishlists/move-to-cart` | Move a wishlist product into the cart | Yes |
| <span class="method-badge delete">DELETE</span> | `/api/v1/wishlists/remove` | Remove a product from wishlist | Yes |
| <span class="method-badge get">GET</span> | `/api/v1/wishlists/ids` | List wishlisted product IDs | Yes |

---

## Endpoint Details

### 1. Add Product to Wishlist

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/wishlists</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `productId` | string | Yes | UUID of the product to add to wishlist |

#### Headers

| Header | Value | Required |
|--------|-------|----------|
| `Authorization` | `Bearer <access_token>` | Yes |
| `Content-Type` | `application/json` | Yes |

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/wishlists' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...' \
  -H 'Content-Type: application/json' \
  -d '{
  "productId": "5b24d429-c981-47c8-9318-f4d61dd2c1a4"
}'
```

#### Response

```json
{
    "product": {
      "id": "5b24d429-c981-47c8-9318-f4d61dd2c1a4",
      "categoryId": "58f5c085-d04a-47de-beab-1d476b6ce432",
      "name": "Polo T Shirt",
      // ... product details
    }
  }
}
```

---

### 2. Get Wishlist Items

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/wishlists</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `limit` | number | No | Maximum number of items to return (default: 20) |
| `offset` | number | No | Number of items to skip for pagination (default: 0) |

#### Headers

| Header | Value | Required |
|--------|-------|----------|
| `Authorization` | `Bearer <access_token>` | Yes |

#### Request

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/wishlists?page=1&limit=10' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...'
```

#### Response

```json
{
  "data": [
    {
      "id": "5b24d429-c981-47c8-9318-f4d61dd2c1a4",
      "name": "Polo T Shirt"
      // ... product details
    }
  ],
  "metadata": {
    "totalCount": 1,
    "limit": 10,
    "offset": 0
  }
}
```

---

### 3. Check Product in Wishlist

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/wishlists/check</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `productId` | string | Yes | UUID of the product to check |

#### Request

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/wishlists/check?productId=5b24d429-c981-47c8-9318-f4d61dd2c1a4' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <token>'
```

#### Response

```json
true
```

---

### 4. Move Product to Cart

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/wishlists/move-to-cart</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `productId` | string | Yes | UUID of the wishlist product to move |
| `quantity` | number | No | Quantity to add (default: 1) |

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/wishlists/move-to-cart?productId=6c5078d3-f8e3-4c88-9afe-48b5423c664f&quantity=1' \
  -H 'Authorization: Bearer <access_token>'
```

Returns the updated cart summary (`201 Created`).

---

### 5. Remove Product from Wishlist

<div class="endpoint-header">
  <span class="method-badge delete">DELETE</span>
  <span class="endpoint-path">/api/v1/wishlists/remove</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `productId` | string | Yes | UUID of the product to remove from wishlist |

#### Headers

| Header | Value | Required |
|--------|-------|----------|
| `Authorization` | `Bearer <access_token>` | Yes |

#### Request

```bash
curl -X 'DELETE' \
  'http://localhost:8080/api/v1/wishlists/remove?productId=5b24d429-c981-47c8-9318-f4d61dd2c1a4' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...'
```

#### Response

```json
{
      "id": "5b24d429-c981-47c8-9318-f4d61dd2c1a4",
      "name": "Polo T Shirt",
      // ... product details
  }
}
```

---

### 6. List wishlisted product IDs

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/wishlists/ids</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/wishlists/ids' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <access_token>'
```

#### Response

```json
[
  "6c5078d3-f8e3-4c88-9afe-48b5423c664f"
]
```

---

## Wishlist behavior notes

- Add, list and move-to-cart only accept/return products from `APPROVED` shops; products from
  pending/rejected/suspended shops are rejected on add/move-to-cart and hidden from list results.
- `addToWishlist` requires an ACTIVE, non-deleted product from an approved shop.
- `moveToCart` also validates the same shop/status rules and stock before removing the wishlist row.
- Wishlist mutations invalidate the caller's personalized recommendation cache so recommendations
  immediately reflect the saved/cart state.
- Wishlist product cards report variant-aware effective stock and `inStock`.

## Error Handling

This API follows industry-standard error handling patterns (Stripe, GitHub, OpenAI):

### Success Responses
- **HTTP status code indicates success** (200, 201, 204)
- **Response body contains data directly** (no wrapper object)
- No `isSuccess` or `statusCode` fields needed

#### Error Responses

**Standard Error (400/401/403/404/500):**
```json
{
  "message": "Error description"
}
```

**Validation Error (400):**
```json
{
  "message": "Validation failed",
  "errors": [
    {"field": "email", "message": "Invalid email format"},
    {"field": "password", "message": "Password must be at least 8 characters"}
  ]
}
```

### Common Error Codes

| Status Code | Description | Example Message |
|-------------|-------------|-----------------|
| `400` | Bad Request | `"Invalid email or password"` |
| `401` | Unauthorized | `"Authentication required"` |
| `403` | Forbidden | `"Insufficient permissions"` |
| `404` | Not Found | `"Product not found"` |
| `409` | Conflict | `"User already exists with this email"` |
| `500` | Internal Server Error | `"Internal server error"` |

All error messages are centralized and consistent across all endpoints.

---
