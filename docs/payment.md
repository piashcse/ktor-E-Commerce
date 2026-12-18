# Payment

Payment intents, provider webhooks, risk review and refunds.

## Authentication

All Payment endpoints require Bearer token authentication. Include the access token in the Authorization header:

```
Authorization: Bearer <your_access_token>
```
### Payment Endpoints

| Method | Endpoint | Description | Authentication Required |
|--------|----------|-------------|------------------------|
| <span class="method-badge post">POST</span> | `/api/v1/payments` | Create a payment intent for an order (server-owned status) | Yes (Customer) |
| <span class="method-badge post">POST</span> | `/api/v1/admin/payments/{id}/confirm` | Confirm a pending payment as completed | Yes (Admin) |
| <span class="method-badge post">POST</span> | `/api/v1/payments/webhook/{provider}` | Provider webhook with signature verification (public) | No |
| <span class="method-badge get">GET</span> | `/api/v1/admin/payments` | Admin - List payments | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/admin/payments/{id}/risk` | Record AVS/CVV results for a payment | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/admin/payments/reconcile` | Admin: idempotent payment/refund reconciliation sweep | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/admin/webhooks/bulk/replay` | Admin: bulk replay webhooks | Yes |
| <span class="method-badge get">GET</span> | `/api/v1/admin/webhooks/{id}` | Admin: inspect a webhook payload | Yes |

---

## Endpoint Details

### 1. Create Payment

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/payments</span>
</div>

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `amount` | number | Yes | Payment amount; must match the order total |
| `orderId` | string | Yes | UUID of the order to pay for |
| `paymentMethod` | string | Yes | Payment method (e.g., "CREDIT_CARD", "BANK_TRANSFER", "PAYPAL", "COD") |
| `transactionId` | string | No | Provider transaction id / idempotency reference |

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/payments' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...' \
  -H 'Content-Type: application/json' \
  -d '{
  "amount": 500,
  "orderId": "7e49b2a1-fa0c-4aac-b996-91f2411f14b7",
  "paymentMethod": "BANK_TRANSFER"
}'
```

#### Response

```json
{
    "id": "4b68917d-4452-4d18-9012-47e843f05c15",
    "orderId": "7e49b2a1-fa0c-4aac-b996-91f2411f14b7",
    "amount": 500,
    "status": "PENDING",
    "paymentMethod": "BANK_TRANSFER"
}
```

---

### 2. Get Payment by ID

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/payments/{id}</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `id` | string | Yes | Unique identifier of the payment |

#### Headers

| Header | Value | Required |
|--------|-------|----------|
| `Authorization` | `Bearer <access_token>` | Yes |

#### Request

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/payments/4b68917d-4452-4d18-9012-47e843f05c15' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...'
```

#### Response

```json
{
    "id": "4b68917d-4452-4d18-9012-47e843f05c15",
    "orderId": "7e49b2a1-fa0c-4aac-b996-91f2411f14b7",
    "amount": 500,
    "status": "PENDING",
    "paymentMethod": "BANK_TRANSFER"
}
```

---

### 3. Get Payments by Order

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/payments/order/{orderId}</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `orderId` | string | Yes | UUID of the order |

#### Headers

| Header | Value | Required |
|--------|-------|----------|
| `Authorization` | `Bearer <access_token>` | Yes |

#### Request

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/payments/order/7e49b2a1-fa0c-4aac-b996-91f2411f14b7' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...'
```

#### Response

**Status: 200 OK**

```json
[
  {
    "id": "4b68917d-4452-4d18-9012-47e843f05c15",
    "orderId": "7e49b2a1-fa0c-4aac-b996-91f2411f14b7",
    "amount": 500,
    "status": "COMPLETED",
    "paymentMethod": "BANK_TRANSFER",
    "transactionId": "TXN123456"
  }
]
```

#### Notes

- Payments are returned in descending order by creation date (newest first)
- This endpoint validates that the authenticated user owns the order
- Payment amount is validated against order total during creation

---

### 4. Admin - List payments

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/payments</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/payments?page=1&perPage=20&status=PENDING' \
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
      "amount": "250.00",
      "currency": "USD",
      "status": "PENDING",
      "paymentMethod": "CREDIT_CARD",
      "transactionId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "createdAt": "2024-05-06T12:00:00",
      "provider": "MANUAL",
      "providerReference": "pi_123456789",
      "clientSecret": null,
      "nextActionUrl": "https://example.com/next",
      "scaStatus": "NOT_REQUIRED",
      "providerStatus": "succeeded",
      "riskScore": 1,
      "riskDecision": "ALLOW",
      "avsStatus": "MATCH",
      "cvvStatus": "MATCH",
      "threeDsEnforced": true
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

> Admin list and high-risk responses never expose `clientSecret` (it is always `null` there);
> only `POST /api/v1/payments` and `GET /api/v1/payments/{id}` return the client confirmation secret.

---

### 5. Record AVS/CVV results for a payment

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/payments/{id}/risk</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/admin/payments/6c5078d3-f8e3-4c88-9afe-48b5423c664f/risk' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "avsStatus": "MATCH",
  "cvvStatus": "MATCH"
}'
```

#### Response

```json
{
  "message": "Operation completed"
}
```

---

### 6. Admin: bulk replay webhooks

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/webhooks/bulk/replay</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/admin/webhooks/bulk/replay' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "source": "PAYMENT",
  "ids": [
    "6c5078d3-f8e3-4c88-9afe-48b5423c664f"
  ]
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

### 7. Admin: inspect a webhook payload

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/webhooks/{id}</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/webhooks/6c5078d3-f8e3-4c88-9afe-48b5423c664f' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "source": "PAYMENT",
  "provider": "stripe",
  "eventId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "eventType": "CUSTOMER",
  "status": "RECEIVED",
  "error": "None",
  "payload": "{}",
  "receivedAt": "2024-05-06T12:00:00",
  "processedAt": "2024-05-06T12:00:00"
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

### 8. Confirm Payment (Admin)

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/payments/{id}/confirm</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/admin/payments/4b68917d-4452-4d18-9012-47e843f05c15/confirm' \
  -H 'Authorization: Bearer <admin_token>'
```

Admin confirmation is only allowed for `MANUAL` payments (COD and bank transfer). Provider-backed
payments (`STRIPE`, etc.) must be confirmed by a signature-verified provider webhook; attempting to
confirm them administratively returns `400`. Confirming a payment for an order already settled by a
different completed payment is also rejected so an order keeps a single `COMPLETED` payment model.

Partial captures are not enabled: a payment intent must settle the full remaining order amount.

### 8.1 Reconcile payment/refund state drift

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/payments/reconcile</span>
</div>

Idempotent repair sweep that completes orders whose confirmed payments already cover the total,
fails lingering pending provider intents on canceled/received orders, replays successful provider
refunds that were not locally applied, and reports failed webhook and pending refund counts.

---

### 9. Provider Webhook

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/payments/webhook/{provider}</span>
</div>

- Stripe signature tolerance defaults to 300 seconds and can be tuned with `STRIPE_WEBHOOK_TOLERANCE_SECONDS`.
- Other adapters can use `X-Webhook-Signature`.
- Deliveries are deduplicated by `(provider, event_id)`, so retries are safe.
- Payloads over 1 MB are rejected (`400`); platform-level rate limiting should be applied at the edge.
- `payment_intent.succeeded` completes the payment and marks the order `PAID` once the total is
  covered; `payment_intent.payment_failed` marks it `FAILED`.
- A captured payment for a canceled/received/refunded order, or a duplicate capture for an order
  already settled by another payment, is auto-refunded through the provider with a deterministic
  idempotency key before the event is acknowledged as processed.
- An amount or currency mismatch never silently succeeds or becomes `IGNORED`: the webhook row is
  stored as `FAILED`, the payment is flagged for risk `REVIEW` (with a `payment_risk` record and
  `webhook_review:*` provider status), an alert is logged, and the API returns a review message.
- `refund.updated` reconciles the provider refund id/status onto the refund request. If the
  provider refund id is not visible locally yet, the event stays `RECEIVED` and the API returns
  `500` so the provider retries instead of dropping it.
- Provider dispute events (`charge.dispute.*`) create/update the matching chargeback idempotently
  by `provider_dispute_id`.

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/payments/webhook/stripe' \
  -H 'Stripe-Signature: t=1700000000,v1=<signature>' \
  -H 'Content-Type: application/json' \
  -d '{"id":"evt_1","type":"payment_intent.succeeded","data":{"object":{"id":"pi_1","status":"succeeded"}}}'
```

Invalid signatures return `400`; duplicate deliveries return `200`. Processing failures and
incomplete/unmatched deliveries (missing payment/refund/order) return a 5xx so the provider retries
rather than the event being permanently dropped. Admin replay of a stored payment webhook runs
through this same live processor (including refund reconciliation and auto-refunds) and records its
audit event through the transactional outbox.

---

## Provider configuration

| Variable | Description |
|---|---|
| `PAYMENT_PROVIDER` | `manual` (COD and bank transfer, default) or `stripe` |
| `STRIPE_SECRET_KEY` | Stripe secret key; required when the provider is `stripe` |
| `STRIPE_WEBHOOK_SECRET` | Signing secret used to verify webhooks |
| `STRIPE_BASE_URL` | API base URL (override for tests/proxies) |
| `STRIPE_WEBHOOK_TOLERANCE_SECONDS` | Maximum accepted clock skew for webhook signatures |

`POST /api/v1/payments` also accepts `returnUrl` (where the customer returns after 3DS). Responses
include `provider`, `providerReference`, `clientSecret`, `nextActionUrl`, `scaStatus` and
`providerStatus`. A payment remains `PENDING` while `scaStatus` is `REQUIRED`/`PENDING`. Manual
COD/bank-transfer payments stay `PENDING` until an admin confirms collection/clearing.

Money amounts are stored as `DECIMAL(12,2)` and API amounts are two-decimal strings. Stripe
conversion is currency-aware: zero-decimal currencies (e.g. JPY/KRW) use scale 0, three-decimal
currencies (e.g. KWD/BHD) use scale 3, and all others use 2 when calling Stripe and parsing its
minor-unit amounts.

When a refund is marked `REFUNDED` with `refundMethod=ORIGINAL` and the order has a completed
online provider payment, the API issues the refund through the matching provider gateway and stores
`providerRefundId`/`providerRefundStatus` on the refund request. Failed provider refunds stay
retryable/reissuable. Manual/COD/bank-transfer payments are excluded from provider refund selection:
they have no provider step and are settled out-of-band (for example bank transfer). If an online
payment exists but the configured gateway/reference cannot refund it, the request fails
validation instead of being locally marked `REFUNDED`.

---

### 10. Release a risk review

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/payments/{id}/risk/approve</span>
</div>

### 11. Webhook inspection and replay

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/webhooks?source=PAYMENT&status=FAILED</span>
</div>

Stored payment webhooks include `RECEIVED` (retryable), `PROCESSED`, `IGNORED` (terminal unsupported
events) and `FAILED` (reviewable errors such as amount/currency mismatches or invalid stored
payloads). Payment replay endpoints are `POST /api/v1/admin/webhooks/payments/{id}/replay` and
`POST /api/v1/admin/webhooks/bulk/replay`.

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/webhooks/carriers/{id}/replay</span>
</div>

## Payment Status Values

### Common Payment Status Values

| Status | Description |
|--------|-------------|
| `PENDING` | Payment has been initiated but not yet processed |
| `COMPLETED` | Payment has been successfully processed |
| `FAILED` | Payment processing failed |
| `REFUNDED` | Payment has been refunded |

---

## Payment Methods

### Supported Payment Methods

| Method | Description |
|--------|-------------|
| `CREDIT_CARD` | Credit/debit card payment |
| `PAYPAL` | PayPal payment |
| `BANK_TRANSFER` | Direct bank transfer |
| `COD` | Cash on delivery |
