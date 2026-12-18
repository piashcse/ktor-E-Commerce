# BOPIS, POS & Store Locator

BOPIS pickup, POS sessions and public store discovery.

### 1. Store locator

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/stores?lat=23.81&lng=90.41&radiusKm=10&limit=20</span>
</div>

- With coordinates, results include `distanceKm` (Haversine) and are sorted nearest-first.
- `lat` and `lng` must be supplied together and within valid ranges (`-90..90`, `-180..180`).
- `radiusKm` must be non-negative and filters to stores with a known distance within the radius;
  stores with unknown coordinates are excluded when a radius is supplied.
- `limit` is clamped to `1..100`.

```json
[
  {
    "id": "warehouse-uuid",
    "shopId": "shop-uuid",
    "name": "Dhaka Store",
    "address": "12 Main St",
    "city": "Dhaka",
    "country": "BD",
    "latitude": "23.810300",
    "longitude": "90.412500",
    "phone": "+8801700000000",
    "openingHours": "09:00-21:00",
    "supportsPickup": true,
    "supportsPos": true,
    "distanceKm": 1.2
  }
]
```

Seller warehouse create/update now accepts:

```json
{
  "name": "Dhaka Store",
  "code": "DHAKA-01",
  "address": "12 Main St",
  "city": "Dhaka",
  "country": "BD",
  "latitude": 23.8103,
  "longitude": 90.4125,
  "phone": "+8801700000000",
  "openingHours": "09:00-21:00",
  "supportsPickup": true,
  "supportsPos": true
}
```

## BOPIS (buy online, pick up in store)

Checkout accepts:

```json
{
  "shippingAddressId": "address-uuid",
  "shippingMethodId": "method-uuid",
  "fulfillmentType": "PICKUP",
  "pickupWarehouseId": "warehouse-uuid",
  "paymentMethod": "CREDIT_CARD"
}
```

- The warehouse must be active, support pickup, and belong to the selling shop.
- Pickup orders must contain items from one shop.
- `shippingAddressId`, `shippingMethodId` and shipping cost are no longer required for pickup.
- Stock is checked and decremented at the selected pickup warehouse.
- Pickup readiness/completion requires a paid, non-canceled order.
- Shipping cost is zero and the order shipping method is `PICKUP`.
- A 6-character `pickupCode` and `pickupStatus = PENDING` are stored on the order.
- Order responses expose `fulfillmentType`, `pickupWarehouseId`, `pickupCode`, `pickupStatus` and `pickedUpAt`.

Seller flow:

| Method | Endpoint | Description |
|---|---|---|
| <span class="method-badge get">GET</span> | `/api/v1/seller/pickup-orders` | List pickup orders |
| <span class="method-badge post">POST</span> | `/api/v1/seller/orders/{id}/pickup/ready` | Mark ready for collection |
| <span class="method-badge post">POST</span> | `/api/v1/seller/orders/{id}/pickup/complete` | Verify code and complete |

Complete body:

```json
{ "pickupCode": "ABC123" }
```

Completion sets `pickupStatus = PICKED_UP`, the order status to `RECEIVED`, and records
`pickedUpAt`.

### 2. POS sales

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/seller/pos/sales</span>
</div>

```json
{
  "items": [
    { "productId": "product-uuid", "quantity": 2 }
  ],
  "warehouseId": "warehouse-uuid",
  "paymentMethod": "COD",
  "customerEmail": "walkin@example.com",
  "posSessionId": "session-uuid"
}
```

- Optionally validated against a POS-enabled warehouse owned by the seller.
- All items must belong to the seller’s shop.
- Items may include `variantId`; variant prices and warehouse stock are used.
- Creates a completed order with `fulfillmentType = POS`, `shippingMethod = POS` and zero shipping.
- Tax is calculated from the POS warehouse country and the normal tax rules.
- `idempotencyKey` can be supplied to make retries safe (database-scoped per shop, covering guest
  and customer sales and concurrent retries).
- Stock is decremented at the selected active POS warehouse; the quantity update and immutable
  inventory movement ledger write happen in the same transaction, and catalog cache is invalidated
  after the sale.
- `posSessionId` links the sale to an open cash-drawer session; when omitted, the shop's currently
  open session is linked automatically if one exists. An explicit warehouse must match the open
  session's warehouse. `COD` is treated as cash and other methods as card for drawer reconciliation.
- `idempotencyKey` is unique per shop at the database level for POS orders (partial unique index on
  `"order"(shop_id, idempotency_key) WHERE fulfillment_type = 'POS'`). Concurrent guest/customer
  retries with the same key replay the original sale; an unresolvable collision returns `409`.
- Decrements stock, increments sales counters, records a completed manual payment, grants digital
  entitlements, awards loyalty points and emits the normal payment-completed event (seller payouts,
  commission and notifications).
- Returns `201 Created` with the order.

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/seller/pos/sales</span>
</div>

## POS cash-drawer sessions

| Method | Endpoint | Description |
|---|---|---|
| <span class="method-badge get">GET</span> | `/api/v1/seller/pos/sessions` | List drawer sessions |
| <span class="method-badge post">POST</span> | `/api/v1/seller/pos/sessions/open` | Open a drawer session |
| <span class="method-badge post">POST</span> | `/api/v1/seller/pos/sessions/{id}/close` | Count cash and close |
| <span class="method-badge get">GET</span> | `/api/v1/seller/pos/sales/{id}/receipt` | Printable sale receipt |
| <span class="method-badge get">GET</span> | `/api/v1/seller/pos/sessions/{id}/report` | Printable session/Z report |

Open:

```json
{
  "openingFloat": 100.00,
  "warehouseId": "warehouse-uuid",
  "notes": "Morning shift"
}
```

Close:

```json
{
  "countedCash": 121.00,
  "notes": "Counted by Alice"
}
```

- One open session is allowed per shop.
- Cash sales (`COD`) and card sales are accumulated separately.
- Closing records `expectedCash = openingFloat + cashSales`, `countedCash` and `variance`.
- Sessions remain available for POS history/export.
- Receipts and session reports are returned as printable HTML (`text/html`) and only for the
  seller's own shop.
- Concurrent open attempts collide on the one-open-session partial unique index and return `409`.

## POS limitations

- POS payment methods are limited to `COD` (cash drawer) and `BANK_TRANSFER`; `CREDIT_CARD` and
  `PAYPAL` are rejected because no in-store card/PayPal terminal integration is configured.
- Drawer sessions are single-open per shop and tied to at most one POS-enabled warehouse.
- POS sales create completed orders with zero shipping; POS returns/refunds must go through the
  regular refund/RMA workflow. Manual returns at the counter are not a separate POS flow.
- POS tax uses the POS warehouse country (or `US` fallback) with no region; region-specific tax
  rules are not resolved for in-store sales.
- Receipts and session reports are printable HTML only (no PDF/localization).
## Endpoint Details

### 3. Seller: list pickup orders

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/seller/pickup-orders</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/seller/pickup-orders?page=1&perPage=20' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <seller_token>'
```

#### Response

```json
{
  "data": [
    {
      "orderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "orderNumber": "ORD-20240506-0001-A1B2C3D4",
      "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "subTotal": "250.00",
      "shippingCost": "25.00",
      "taxAmount": "250.00",
      "discountAmount": "250.00",
      "total": "250.00",
      "currency": "USD",
      "status": "PENDING",
      "allowedActions": [
        "APPROVE"
      ],
      "nextStatuses": [
        "SHIPPED"
      ],
      "paymentStatus": "PENDING",
      "couponCode": "SAVE10",
      "paymentMethod": "CREDIT_CARD",
      "notes": "Looks good",
      "contactEmail": "jane@example.com",
      "shippingAddress": "123 Main St",
      "billingAddress": "123 Main St"
    }
  ],
  "metadata": {
    "totalCount": 1,
    "limit": 20,
    "offset": 0,
    "page": 1,
    "perPage": 20,
    "totalPages": 1,
    "hasNext": false,
    "hasPrev": false
  }
}
```

---

### 4. Seller: mark a pickup order ready

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/seller/orders/{id}/pickup/ready</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/seller/orders/6c5078d3-f8e3-4c88-9afe-48b5423c664f/pickup/ready' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <seller_token>'
```

#### Response

```json
{
  "orderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "orderNumber": "ORD-20240506-0001-A1B2C3D4",
  "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "subTotal": "250.00",
  "shippingCost": "25.00",
  "taxAmount": "250.00",
  "discountAmount": "250.00",
  "total": "250.00",
  "currency": "USD",
  "status": "PENDING",
  "allowedActions": [
    "APPROVE"
  ],
  "nextStatuses": [
    "SHIPPED"
  ],
  "paymentStatus": "PENDING",
  "couponCode": "SAVE10",
  "paymentMethod": "CREDIT_CARD",
  "notes": "Looks good",
  "contactEmail": "jane@example.com",
  "shippingAddress": "123 Main St",
  "billingAddress": "123 Main St"
}
```

---

### 5. Seller: verify pickup code and complete collection

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/seller/orders/{id}/pickup/complete</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/seller/orders/6c5078d3-f8e3-4c88-9afe-48b5423c664f/pickup/complete' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <seller_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "pickupCode": "SAVE10"
}'
```

#### Response

```json
{
  "orderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "orderNumber": "ORD-20240506-0001-A1B2C3D4",
  "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "subTotal": "250.00",
  "shippingCost": "25.00",
  "taxAmount": "250.00",
  "discountAmount": "250.00",
  "total": "250.00",
  "currency": "USD",
  "status": "PENDING",
  "allowedActions": [
    "APPROVE"
  ],
  "nextStatuses": [
    "SHIPPED"
  ],
  "paymentStatus": "PENDING",
  "couponCode": "SAVE10",
  "paymentMethod": "CREDIT_CARD",
  "notes": "Looks good",
  "contactEmail": "jane@example.com",
  "shippingAddress": "123 Main St",
  "billingAddress": "123 Main St"
}
```

---
### 6. Seller: list POS cash-drawer sessions

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/seller/pos/sessions</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/seller/pos/sessions?page=1&perPage=20' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <seller_token>'
```

#### Response

```json
{
  "data": [
    {
      "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "warehouseId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "openedBy": "string",
      "status": "OPEN",
      "openingFloat": "2024-05-06T12:00:00",
      "cashSales": "string",
      "cardSales": "string",
      "expectedCash": "string",
      "countedCash": "string",
      "variance": "string",
      "openedAt": "2024-05-06T12:00:00",
      "closedAt": "2024-05-06T12:00:00",
      "notes": "Looks good",
      "closeNotes": "string"
    }
  ],
  "metadata": {
    "totalCount": 1,
    "limit": 20,
    "offset": 0,
    "page": 1,
    "perPage": 20,
    "totalPages": 1,
    "hasNext": false,
    "hasPrev": false
  }
}
```

---

### 7. Seller: open a POS cash-drawer session

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/seller/pos/sessions/open</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/seller/pos/sessions/open' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <seller_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "openingFloat": "2024-05-06T12:00:00",
  "warehouseId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "notes": "Looks good"
}'
```

#### Response

```json
{
  "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "warehouseId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "openedBy": "string",
  "status": "OPEN",
  "openingFloat": "2024-05-06T12:00:00",
  "cashSales": "string",
  "cardSales": "string",
  "expectedCash": "string",
  "countedCash": "string",
  "variance": "string",
  "openedAt": "2024-05-06T12:00:00",
  "closedAt": "2024-05-06T12:00:00",
  "notes": "Looks good",
  "closeNotes": "string"
}
```

---

### 8. Seller: close a POS session and reconcile cash

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/seller/pos/sessions/{id}/close</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/seller/pos/sessions/6c5078d3-f8e3-4c88-9afe-48b5423c664f/close' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <seller_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "countedCash": "string",
  "notes": "Looks good"
}'
```

#### Response

```json
{
  "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "warehouseId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "openedBy": "string",
  "status": "OPEN",
  "openingFloat": "2024-05-06T12:00:00",
  "cashSales": "string",
  "cardSales": "string",
  "expectedCash": "string",
  "countedCash": "string",
  "variance": "string",
  "openedAt": "2024-05-06T12:00:00",
  "closedAt": "2024-05-06T12:00:00",
  "notes": "Looks good",
  "closeNotes": "string"
}
```

---

### 9. Seller: printable POS receipt

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/seller/pos/sales/{id}/receipt</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/seller/pos/sales/6c5078d3-f8e3-4c88-9afe-48b5423c664f/receipt' \
  -H 'accept: text/html' \
  -H 'Authorization: Bearer <seller_token>'
```

#### Response

```html
<!doctype html><html><body>Printable document</body></html>
```

---

### 10. Seller: printable POS session report

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/seller/pos/sessions/{id}/report</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/seller/pos/sessions/6c5078d3-f8e3-4c88-9afe-48b5423c664f/report' \
  -H 'accept: text/html' \
  -H 'Authorization: Bearer <seller_token>'
```

#### Response

```html
<!doctype html><html><body>Printable document</body></html>
```

---
