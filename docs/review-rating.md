# Review Rating

Product reviews, ratings, helpful votes, images and moderation.

## Authentication

Public review listing and rating summary endpoints (`GET /api/v1/reviews`, `GET /api/v1/reviews/summary`) require no authentication. Customer write endpoints require a customer Bearer token; admin routes require an admin token. Include the access token in the Authorization header:

```
Authorization: Bearer <your_access_token>
```

### Review Rating Endpoints

| Method | Endpoint | Description | Authentication Required |
|--------|----------|-------------|------------------------|
| <span class="method-badge get">GET</span> | `/api/v1/reviews` | Get reviews for a product (public) | No |
| <span class="method-badge post">POST</span> | `/api/v1/reviews` | Create a New Review | Yes |
| <span class="method-badge put">PUT</span> | `/api/v1/reviews/{id}` | Update Review | Yes |
| <span class="method-badge delete">DELETE</span> | `/api/v1/reviews/{id}` | Delete Review | Yes |
| <span class="method-badge put">PUT</span> | `/api/v1/reviews/{id}/images` | Replace review images (max 8) | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/reviews/{id}/helpful` | Vote a review helpful | Yes |
| <span class="method-badge get">GET</span> | `/api/v1/admin/reviews` | Admin: list reviews by status | Yes (Admin) |
| <span class="method-badge put">PUT</span> | `/api/v1/admin/reviews/{id}/status` | Admin: moderate a review | Yes (Admin) |
| <span class="method-badge post">POST</span> | `/api/v1/admin/reviews/bulk/status` | Admin: bulk moderate reviews | Yes |
| <span class="method-badge get">GET</span> | `/api/v1/admin/reviews/export` | Admin: export reviews CSV | Yes |
| <span class="method-badge get">GET</span> | `/api/v1/reviews/summary` | Rating distribution for a product | No |

---

## Endpoint Details

### 1. Get Reviews

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/reviews</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `productId` | string | Yes | UUID of the product to get reviews for |
| `limit` | number | No | Maximum number of reviews to return (default: 20) |
| `offset` | number | No | Number of reviews to skip for pagination (default: 0) |

#### Headers

None. This endpoint is public.

#### Request

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/reviews?productId=cbd630f6-bf9f-48ad-ac51-f806807d99fd&limit=10' \
  -H 'accept: application/json'
```

#### Response

```json
{
  "data": [
    {
      "id": "70ac842b-7a81-4976-9564-d440880d1736",
      "userId": "a67fd0cc-3d92-4259-bbd4-1e0ba49dece4",
      "productId": "cbd630f6-bf9f-48ad-ac51-f806807d99fd",
      "reviewText": "Good product",
      "rating": 2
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

### 2. Create Review

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/reviews</span>
</div>

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `productId` | string | Yes | UUID of the product being reviewed |
| `rating` | number | Yes | Integer 1..5 |
| `reviewText` | string | Yes | Non-blank text, max 500 chars |
| `title` | string | No | Optional review title, max 200 chars |
| `images` | string[] | No | At most 8 valid image URLs/paths (http(s), `/uploads/...` or safe filename) |

#### Headers

| Header | Value | Required |
|--------|-------|----------|
| `Authorization` | `Bearer <access_token>` | Yes |
| `Content-Type` | `application/json` | Yes |

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/reviews' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...' \
  -H 'Content-Type: application/json' \
  -d '{
  "productId": "cbd630f6-bf9f-48ad-ac51-f806807d99fd",
  "rating": 2,
  "reviewText": "Good product"
}'
```

#### Response

```json
{
    "id": "70ac842b-7a81-4976-9564-d440880d1736",
    "userId": "a67fd0cc-3d92-4259-bbd4-1e0ba49dece4",
    "productId": "cbd630f6-bf9f-48ad-ac51-f806807d99fd",
    "reviewText": "Good product",
    "rating": 2
  }
}
```

---

### 3. Update Review

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/reviews/{id}</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `id` | string | Yes | Unique identifier of the review to update |

#### Body or Query Parameters

`PUT /api/v1/reviews/{id}` accepts a JSON body `{ "review": "...", "rating": 4, "title": "..." }` or legacy query params `review`, `rating`, optional `title`.

#### Validation

- Review text must be non-blank and at most 500 characters; title at most 200 characters; rating 1..5.
- Only reviews with status `ACTIVE` can be edited or have images replaced; hidden/flagged (moderated) reviews reject edits with `400`.
- Adding a review requires an active, non-deleted product from an approved shop.
- Review images are validated (max 8, safe URLs/paths).


#### Headers

| Header | Value | Required |
|--------|-------|----------|
| `Authorization` | `Bearer <access_token>` | Yes |

#### Request

```bash
curl -X 'PUT' \
  'http://localhost:8080/api/v1/reviews/70ac842b-7a81-4976-9564-d440880d1736?review=Product%20review%20edited&rating=5' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...'
```

#### Response

```json
{
    "id": "70ac842b-7a81-4976-9564-d440880d1736",
    "userId": "a67fd0cc-3d92-4259-bbd4-1e0ba49dece4",
    "productId": "cbd630f6-bf9f-48ad-ac51-f806807d99fd",
    "reviewText": "Product review edited",
    "rating": 5
  }
}
```

---

### 4. Delete Review

<div class="endpoint-header">
  <span class="method-badge delete">DELETE</span>
  <span class="endpoint-path">/api/v1/reviews/{id}</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `id` | string | Yes | Unique identifier of the review to delete |

#### Headers

| Header | Value | Required |
|--------|-------|----------|
| `Authorization` | `Bearer <access_token>` | Yes |

#### Request

```bash
curl -X 'DELETE' \
  'http://localhost:8080/api/v1/reviews/70ac842b-7a81-4976-9564-d440880d1736' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...'
```

#### Response

```json
{
  "message": "Review deleted successfully"
}
```

---

### 5. Vote Review Helpful

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/reviews/{id}/helpful</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/reviews/6c5078d3-f8e3-4c88-9afe-48b5423c664f/helpful?helpful=true' \
  -H 'Authorization: Bearer <access_token>'
```

Returns the updated review with its counters. `helpful=true` creates or updates the caller's
helpful vote; `helpful=false` **removes** the caller's vote. Counter updates are serialized on the
review row so concurrent votes cannot lose increments.

### 6. Replace Review Images

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/reviews/{id}/images</span>
</div>

```json
{
  "images": [
    "/uploads/review-images/front.png",
    "/uploads/review-images/side.png"
  ]
}
```

Only the review owner can replace images.

### 7. Admin Review Moderation

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/reviews?status=FLAGGED</span>
</div>

```json
{ "status": "HIDDEN" }
```

Setting a review to `HIDDEN` or `FLAGGED` removes it from public product review lists and recalculates
the product rating with a single SQL aggregate. Setting it back to `ACTIVE` clears `moderationReason`.
Moderation reason max length is 500 chars. Seller replies require non-blank text (max 2000 chars) and
are limited to the product's shop owner or active shop staff.

---

### 8. Admin: bulk moderate reviews

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/reviews/bulk/status</span>
</div>

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/admin/reviews/bulk/status?status=HIDDEN' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "ids": [
    "6c5078d3-f8e3-4c88-9afe-48b5423c664f"
  ],
  "reason": "Policy violation"
}'
```

#### Response

```json
{
  "requested": 1,
  "succeeded": 1,
  "failed": []
}
```

---

### 9. Admin: export reviews CSV

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/reviews/export</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/reviews/export?status=FLAGGED' \
  -H 'accept: text/csv' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```csv
id,user_id,product_id,rating,status,title,created_at
example-id,user-id,product-id,5,ACTIVE,Great product,2024-05-06T12:00:00
```

---

### 10. Rating distribution for a product

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/reviews/summary</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/reviews/summary' \
  -H 'accept: application/json'
```

#### Response

```json
{
  "productId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "total": 1,
  "average": 250.0,
  "buckets": [
    {
      "stars": 1,
      "count": 1
    }
  ]
}
```

---

### 11. Admin: moderate a review

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/admin/reviews/{id}/status</span>
</div>

Admin: moderate a review

#### Request

```bash
curl -X 'PUT' \
  'http://localhost:8080/api/v1/admin/reviews/6c5078d3-f8e3-4c88-9afe-48b5423c664f/status' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "status": "ACTIVE",
  "reason": "Policy violation"
}'
```

#### Response

```json
{
  "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "productId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "reviewText": "Looks good",
  "rating": 1,
  "title": "Example",
  "isVerifiedPurchase": true,
  "helpfulCount": 1,
  "notHelpfulCount": 1,
  "images": [
    "https://example.com/image.jpg"
  ],
  "status": "ACTIVE",
  "sellerReply": "Looks good",
  "sellerRepliedAt": "2024-05-06T12:00:00",
  "moderationReason": "Policy violation",
  "createdAt": "2024-05-06T12:00:00"
}
```

---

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
