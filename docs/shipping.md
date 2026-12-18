# Shipping & Carrier

Carrier quotes, label purchase, fulfillment and tracking webhooks.

All endpoints except the tracking webhook require Bearer authentication. A customer may quote and
read shipments for their own order; sellers/admins may purchase labels, record manual shipments and
cancel/void shipments for their shop (admins for any order).

## Endpoints

| Method | Endpoint | Description | Access |
|---|---|---|---|
| <span class="method-badge post">POST</span> | `/api/v1/orders/{id}/shipping-quotes` | Get live carrier rates for an order | Authenticated |
| <span class="method-badge get">GET</span> | `/api/v1/orders/{id}/shipments` | List the order's parcels | Authenticated |
| <span class="method-badge post">POST</span> | `/api/v1/orders/{id}/shipments` | Purchase a label and allocate order lines | Seller / Admin |
| <span class="method-badge post">POST</span> | `/api/v1/orders/{id}/shipments/manual` | Record a manual/tracking-only parcel | Seller / Admin |
| <span class="method-badge get">GET</span> | `/api/v1/shipments/{id}` | Retrieve one shipment | Owner / Seller / Admin |
| <span class="method-badge post">POST</span> | `/api/v1/shipments/{id}/cancel` | Cancel/void a pending or purchased-label shipment | Seller / Admin |
| <span class="method-badge post">POST</span> | `/api/v1/shipments/webhook/{provider}` | Carrier tracking webhook | Public |

---

### 1. Rate quote

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/orders/{id}/shipping-quotes</span>
</div>

```json
{
  "origin": {
    "name": "Dhaka Warehouse",
    "streetAddress": "12 Main St",
    "city": "Dhaka",
    "zipCode": "1207",
    "country": "BD"
  },
  "destination": {
    "name": "Customer",
    "streetAddress": "9 Side Rd",
    "city": "Chattogram",
    "zipCode": "4000",
    "country": "BD"
  },
  "parcels": [
    { "length": 10, "width": 8, "height": 4, "weight": 2, "distanceUnit": "in", "massUnit": "lb" }
  ]
}
```

Response:

```json
[
  {
    "id": "rate_123",
    "carrier": "USPS",
    "service": "Priority Mail",
    "amount": "7.50",
    "currency": "USD",
    "estimatedDays": 2
  }
]
```

---

### 2. Purchase a label

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/orders/{id}/shipments</span>
</div>

```json
{
  "rateId": "rate_123",
  "items": [
    { "orderItemId": "item-uuid", "quantity": 1 }
  ]
}
```

Response (`201 Created`):

```json
{
  "id": "shipment-uuid",
  "orderId": "order-uuid",
  "carrier": "USPS",
  "service": "Priority Mail",
  "trackingNumber": "9400111",
  "labelUrl": "https://labels.example/shipment.pdf",
  "rateAmount": "7.50",
  "currency": "USD",
  "status": "LABEL_PURCHASED",
  "shippedAt": "2026-05-01T10:00:00Z",
  "deliveredAt": null,
  "createdAt": "2026-05-01T10:00:00Z",
  "items": [{ "orderItemId": "item-uuid", "quantity": 1 }]
}
```

Rules:

- The order must be `PAID` (or already partly `SHIPPED`).
- A line cannot ship more than `ordered - already shipped`.
- When every unit is allocated, the order becomes `SHIPPED` and gets the latest tracking number.
- Over-shipping and non-seller callers are rejected.
- `idempotencyKey` is optional; a retry with the same key returns the original label instead of
  buying a second one. The stable provider idempotency key is derived from the shipment row and sent
  to Shippo (`Idempotency-Key` header + transaction metadata).
- Label purchase is crash-safe: a shipment is reserved as `PENDING` before the carrier call. If the
  carrier outcome is ambiguous (timeout/5xx/queued), the shipment stays `PENDING` (never marked
  `FAILED`) and a retry with the same key reconciles the same carrier transaction. A retry never
  returns a `PENDING` row as a successful label; it re-attempts/reconciles it. Only a definitive
  carrier failure marks the row `FAILED` and allows reallocation.
- Partial labels are allowed; per-line allocation cannot exceed ordered minus already allocated.

### Manual shipment / partial fulfillment

`POST /api/v1/orders/{id}/shipments/manual` records a parcel without buying a carrier label:

```json
{
  "trackingNumber": "1Z999AA10123456784",
  "carrier": "MANUAL",
  "service": "Standard",
  "items": [{ "orderItemId": "item-uuid", "quantity": 1 }],
  "idempotencyKey": "manual-1"
}
```

- Omitting `items` fulfills every remaining unit.
- Supports `PAID`, `SHIPPED`, and offline `CONFIRMED` (`COD`/`BANK_TRANSFER`) orders.
- Creates a `shipment` row with `status = IN_TRANSIT` and `shipment_item` allocations, and moves the
  order to `SHIPPED` when all units are allocated.
- `idempotencyKey` prevents duplicate manual rows.

### Cancel / void

`POST /api/v1/shipments/{id}/cancel` (seller/admin or scoped admin with `order:manage`) cancels a
`PENDING` or `LABEL_PURCHASED` shipment. For carrier labels with a provider reference it calls the
carrier void/refund API first; ambiguous carrier failures return `409` and leave the status
unchanged for retry. Cancelled shipments release their order-line allocation. Manual in-transit
shipments (no provider reference) can also be cancelled.

---

### 3. List / retrieve shipments

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/orders/{id}/shipments</span>
</div>

---

## Admin webhook replay

- `GET /api/v1/admin/webhooks?source=CARRIER&status=FAILED`
- `POST /api/v1/admin/webhooks/carriers/{id}/replay`

Stored carrier payloads can be re-applied after fixing a mapping/outage. Replay updates the inbox
row and writes an audit entry; it does not require the original signature.

### 4. Tracking webhook

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/shipments/webhook/{provider}</span>
</div>

- Deliveries are deduplicated by `(provider, event_id)`; the event ID is the SHA-256 of the payload,
  so retries are safe.
- Shipment lookup prefers `provider_reference` and then tracking number, preferring the shipment
  whose carrier matches the webhook provider. A unique partial index on
  `shipment(carrier, tracking_number)` prevents ambiguous tracking lookups.
- Early webhooks whose tracking/reference is not persisted yet are stored as `RECEIVED` (not
  `IGNORED`) and return `5xx` so the carrier retries; admin replay can also retry them. `IGNORED` is
  reserved for terminal/unusable events (missing status or tracking/reference).
- `TRANSIT`/`OUT_FOR_DELIVERY` → `IN_TRANSIT`
- `DELIVERED` → `DELIVERED`; the order becomes `DELIVERED` once every parcel is delivered.
- `RETURNED` → `RETURNED`; `FAILURE`/`EXPIRED` → `FAILED`.
- The signature header is `X-Carrier-Signature` (fallback `X-Webhook-Signature`) containing the
  lowercase hex HMAC-SHA256 of the raw request body using `CARRIER_WEBHOOK_SECRET`. Sending the raw
  shared secret is rejected.

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/shipments/webhook/shippo' \
  -H 'X-Carrier-Signature: <hex-hmac-sha256-of-raw-body>' \
  -H 'Content-Type: application/json' \
  -d '{"event":"track_updated","data":{"tracking_number":"9400111","tracking_status":{"status":"DELIVERED"}}}'
```

---

## Endpoint Details

### 5. Retrieve a shipment

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/shipments/{id}</span>
</div>

Retrieve a shipment

#### Request

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/shipments/6c5078d3-f8e3-4c88-9afe-48b5423c664f' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <access_token>'
```

#### Response

```json
{
  "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "orderId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "carrier": "string",
  "service": "string",
  "trackingNumber": "1Z999AA10123456784",
  "labelUrl": "string",
  "rateAmount": "250.00",
  "currency": "USD",
  "status": "PENDING",
  "shippedAt": "2024-05-06T12:00:00",
  "deliveredAt": "2024-05-06T12:00:00",
  "createdAt": "2024-05-06T12:00:00",
  "items": [
    {
      "orderItemId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "quantity": 1
    }
  ]
}
```

---

## Configuration

| Variable | Description |
|---|---|
| `SHIPPING_PROVIDER` | `manual` (default) or `shippo` |
| `SHIPPO_API_TOKEN` | Shippo token; required when the provider is `shippo` |
| `SHIPPO_BASE_URL` | API base URL (override for tests/proxies) |
| `CARRIER_WEBHOOK_SECRET` | HMAC/shared secret for tracking webhooks |

With `manual`, rate quotes are empty and carrier label purchase is unavailable; sellers can still
record manual shipment rows via `POST /api/v1/orders/{id}/shipments/manual` or ship through the
order route with a manually entered tracking number.

## Shipment status values

| Status | Description |
|---|---|
| `PENDING` | Shipment created but no label yet |
| `LABEL_PURCHASED` | Label bought; awaiting carrier pickup |
| `IN_TRANSIT` | Carrier has the parcel |
| `DELIVERED` | Carrier reported delivery |
| `RETURNED` | Parcel returned to sender |
| `CANCELED` | Shipment canceled |
| `FAILED` | Label or delivery failed |
