# RMA / Returns & Exchanges

Returns and exchanges for delivered, paid order items.

## Customer endpoints

| Method | Endpoint | Description |
|---|---|---|
| <span class="method-badge post">POST</span> | `/api/v1/rma-requests` | Create a return/exchange request |
| <span class="method-badge get">GET</span> | `/api/v1/rma-requests` | List your RMA requests |
| <span class="method-badge post">POST</span> | `/api/v1/rma-requests/{id}/ship` | Mark an approved RMA as shipped back |
| <span class="method-badge post">POST</span> | `/api/v1/rma-requests/{id}/cancel` | Cancel a pending/approved RMA |

Create body:

```json
{
  "orderId": "order-uuid",
  "orderItemId": "item-uuid",
  "quantity": 1,
  "type": "RETURN",
  "reason": "Item arrived damaged"
}
```

## Seller/Admin endpoints

| Method | Endpoint | Description |
|---|---|---|
| <span class="method-badge get">GET</span> | `/api/v1/seller/rma-requests` | Seller queue |
| <span class="method-badge put">PUT</span> | `/api/v1/seller/rma-requests/{id}/status` | Approve/reject/receive/complete |
| <span class="method-badge get">GET</span> | `/api/v1/admin/rma-requests` | Admin queue (optional `status`) |
| <span class="method-badge put">PUT</span> | `/api/v1/admin/rma-requests/{id}/status` | Admin status update |
| <span class="method-badge post">POST</span> | `/api/v1/admin/rma-requests/bulk/status` | Admin: bulk update RMA status |
| <span class="method-badge get">GET</span> | `/api/v1/admin/rma-requests/export` | Admin: export RMAs CSV |

Status update body:

```json
{
  "status": "COMPLETED",
  "resolution": "REFUND",
  "replacementOrderId": null,
  "note": "Returned item received"
}
```

- Partial/cumulative RMAs are supported: the sum of quantities across non-rejected/non-cancelled RMAs
  (plus standalone refunds not linked to an RMA) cannot exceed the ordered item quantity.
- `REFUND` is a two-phase completion:
  1. The first `COMPLETED` request creates and links a normal `PENDING` refund request for the RMA
     quantity, stores `refundRequestId`, and leaves the RMA at `RECEIVED`.
  2. Once that linked refund settles to `REFUNDED`, a second `COMPLETED` request marks the RMA
     `COMPLETED`. Another live refund for the same item is rejected; only the RMA's own linked refund
     is reused.
- `REPLACEMENT` requires `replacementOrderId` that is a different order belonging to the same customer
  and shop, is not cancelled, is not already linked to another RMA, and contains at least the RMA
  quantity of the same product/variant. Returned stock is restored to the exact original warehouse
  allocations recorded on the order's stock reservations (including inactive warehouses), tracking
  `restoredQuantity` so partial refunds/replacements cannot restore the same units twice. The
  seller's sales total, commission and payout ledger are reversed for the returned units (paid
  payouts create a recoverable balance adjustment).
- `ship` and `cancel` lock the RMA row and re-check status under the lock; concurrent transitions
  fail with a validation/conflict error instead of double-applying.

## Lifecycle

`REQUESTED → APPROVED → IN_TRANSIT → RECEIVED → COMPLETED` (REFUND completion may require a second
`COMPLETED` call after the linked refund is settled), or `REQUESTED/APPROVED → CANCELLED`, or
`REQUESTED → REJECTED`.
## Endpoint Details

### 1. Create return/exchange request

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/rma-requests</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/rma-requests' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <access_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "orderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "orderItemId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "quantity": 1,
  "type": "RETURN",
  "reason": "Policy violation"
}'
```

#### Response

```json
{
  "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "orderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "orderItemId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "quantity": 1,
  "type": "RETURN",
  "status": "APPROVED",
  "reason": "Policy violation",
  "resolution": "REFUND",
  "note": "string",
  "orderNumber": "ORD-20240506-0001-A1B2C3D4",
  "customerEmail": "jane@example.com",
  "productName": "Wireless Headphones",
  "allowedActions": [
    "APPROVE"
  ],
  "trackingNumber": "1Z999AA10123456784",
  "replacementOrderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "refundRequestId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "createdAt": "2024-05-06T12:00:00",
  "resolvedAt": "2024-05-06T12:00:00"
}
```

---

### 2. List my RMAs

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/rma-requests</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/rma-requests?page=1&perPage=20' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <access_token>'
```

#### Response

```json
{
  "data": [
    {
      "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "orderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "orderItemId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "quantity": 1,
      "type": "RETURN",
      "status": "APPROVED",
      "reason": "Policy violation",
      "resolution": "REFUND",
      "note": "string",
      "orderNumber": "ORD-20240506-0001-A1B2C3D4",
      "customerEmail": "jane@example.com",
      "productName": "Wireless Headphones",
      "allowedActions": [
        "APPROVE"
      ],
      "trackingNumber": "1Z999AA10123456784",
      "replacementOrderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "refundRequestId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "createdAt": "2024-05-06T12:00:00",
      "resolvedAt": "2024-05-06T12:00:00"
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

### 3. Mark RMA as shipped

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/rma-requests/{id}/ship</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/rma-requests/6c5078d3-f8e3-4c88-9afe-48b5423c664f/ship' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <access_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "trackingNumber": "1Z999AA10123456784"
}'
```

#### Response

```json
{
  "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "orderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "orderItemId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "quantity": 1,
  "type": "RETURN",
  "status": "APPROVED",
  "reason": "Policy violation",
  "resolution": "REFUND",
  "note": "string",
  "orderNumber": "ORD-20240506-0001-A1B2C3D4",
  "customerEmail": "jane@example.com",
  "productName": "Wireless Headphones",
  "allowedActions": [
    "APPROVE"
  ],
  "trackingNumber": "1Z999AA10123456784",
  "replacementOrderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "refundRequestId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "createdAt": "2024-05-06T12:00:00",
  "resolvedAt": "2024-05-06T12:00:00"
}
```

---

### 4. Cancel RMA

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/rma-requests/{id}/cancel</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/rma-requests/6c5078d3-f8e3-4c88-9afe-48b5423c664f/cancel' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <access_token>'
```

#### Response

```json
{
  "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "orderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "orderItemId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "quantity": 1,
  "type": "RETURN",
  "status": "APPROVED",
  "reason": "Policy violation",
  "resolution": "REFUND",
  "note": "string",
  "orderNumber": "ORD-20240506-0001-A1B2C3D4",
  "customerEmail": "jane@example.com",
  "productName": "Wireless Headphones",
  "allowedActions": [
    "APPROVE"
  ],
  "trackingNumber": "1Z999AA10123456784",
  "replacementOrderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "refundRequestId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "createdAt": "2024-05-06T12:00:00",
  "resolvedAt": "2024-05-06T12:00:00"
}
```

---
### 5. Seller: list RMAs

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/seller/rma-requests</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/seller/rma-requests?page=1&perPage=20&status=PENDING&q=phone&from=2026-05-01&to=2026-05-31' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <seller_token>'
```

#### Response

```json
{
  "data": [
    {
      "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "orderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "orderItemId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "quantity": 1,
      "type": "RETURN",
      "status": "APPROVED",
      "reason": "Policy violation",
      "resolution": "REFUND",
      "note": "string",
      "orderNumber": "ORD-20240506-0001-A1B2C3D4",
      "customerEmail": "jane@example.com",
      "productName": "Wireless Headphones",
      "allowedActions": [
        "APPROVE"
      ],
      "trackingNumber": "1Z999AA10123456784",
      "replacementOrderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "refundRequestId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "createdAt": "2024-05-06T12:00:00",
      "resolvedAt": "2024-05-06T12:00:00"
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

### 6. Seller: update RMA status

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/seller/rma-requests/{id}/status</span>
</div>

```bash
curl -X 'PUT' \
  'http://localhost:8080/api/v1/seller/rma-requests/6c5078d3-f8e3-4c88-9afe-48b5423c664f/status' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <seller_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "status": "APPROVED",
  "resolution": "REFUND",
  "replacementOrderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "note": "string"
}'
```

#### Response

```json
{
  "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "orderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "orderItemId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "quantity": 1,
  "type": "RETURN",
  "status": "APPROVED",
  "reason": "Policy violation",
  "resolution": "REFUND",
  "note": "string",
  "orderNumber": "ORD-20240506-0001-A1B2C3D4",
  "customerEmail": "jane@example.com",
  "productName": "Wireless Headphones",
  "allowedActions": [
    "APPROVE"
  ],
  "trackingNumber": "1Z999AA10123456784",
  "replacementOrderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "refundRequestId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "createdAt": "2024-05-06T12:00:00",
  "resolvedAt": "2024-05-06T12:00:00"
}
```

---

### 7. Admin: list RMAs

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/rma-requests</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/rma-requests?page=1&perPage=20&status=PENDING&q=phone&from=2026-05-01&to=2026-05-31' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "data": [
    {
      "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "orderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "orderItemId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "quantity": 1,
      "type": "RETURN",
      "status": "APPROVED",
      "reason": "Policy violation",
      "resolution": "REFUND",
      "note": "string",
      "orderNumber": "ORD-20240506-0001-A1B2C3D4",
      "customerEmail": "jane@example.com",
      "productName": "Wireless Headphones",
      "allowedActions": [
        "APPROVE"
      ],
      "trackingNumber": "1Z999AA10123456784",
      "replacementOrderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "refundRequestId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "createdAt": "2024-05-06T12:00:00",
      "resolvedAt": "2024-05-06T12:00:00"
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

### 8. Admin: update RMA status

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/admin/rma-requests/{id}/status</span>
</div>

```bash
curl -X 'PUT' \
  'http://localhost:8080/api/v1/admin/rma-requests/6c5078d3-f8e3-4c88-9afe-48b5423c664f/status' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "status": "APPROVED",
  "resolution": "REFUND",
  "replacementOrderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "note": "string"
}'
```

#### Response

```json
{
  "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "orderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "orderItemId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "quantity": 1,
  "type": "RETURN",
  "status": "APPROVED",
  "reason": "Policy violation",
  "resolution": "REFUND",
  "note": "string",
  "orderNumber": "ORD-20240506-0001-A1B2C3D4",
  "customerEmail": "jane@example.com",
  "productName": "Wireless Headphones",
  "allowedActions": [
    "APPROVE"
  ],
  "trackingNumber": "1Z999AA10123456784",
  "replacementOrderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "refundRequestId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "createdAt": "2024-05-06T12:00:00",
  "resolvedAt": "2024-05-06T12:00:00"
}
```

---

### 9. Admin: bulk update RMA status

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/rma-requests/bulk/status</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/admin/rma-requests/bulk/status?status=PENDING' \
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

### 10. Admin: export RMAs CSV

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/rma-requests/export</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/rma-requests/export?status=PENDING&q=phone&from=2026-05-01&to=2026-05-31' \
  -H 'accept: text/csv' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```csv
id,status,amount,currency,createdAt
example-id,PAID,250.00,USD,2024-05-06T12:00:00
```

---
