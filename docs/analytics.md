# Funnel & Attribution Analytics

Track anonymous storefront funnels, UTM attribution and product conversion.

## Endpoints

| Method | Endpoint | Description | Authentication Required |
|--------|----------|-------------|------------------------|
| <span class="method-badge post">POST</span> | `/api/v1/analytics/events` | Ingest storefront analytics events | No |
| <span class="method-badge get">GET</span> | `/api/v1/admin/analytics/funnel` | Conversion funnel report | Yes (Admin) |
| <span class="method-badge get">GET</span> | `/api/v1/admin/analytics/attribution` | UTM/referrer attribution report | Yes (Admin) |
| <span class="method-badge get">GET</span> | `/api/v1/admin/analytics/products` | Product view → cart → purchase conversion | Yes (Admin) |

## Endpoint Details

### 1. Event ingestion

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/analytics/events</span>
</div>

```json
{
  "consent": true,
  "events": [
    {
      "eventType": "PRODUCT_VIEW",
      "sessionId": "sess_123",
      "productId": "product-uuid",
      "path": "/products/phone",
      "referrer": "https://google.com",
      "utmSource": "google",
      "utmMedium": "cpc",
      "utmCampaign": "spring",
      "locale": "en",
      "occurredAt": "2026-05-01T10:00:00"
    }
  ]
}
```

Event types:

- `PAGE_VIEW`
- `PRODUCT_VIEW`
- `SEARCH`
- `ADD_TO_CART`
- `CHECKOUT_START`
- `PURCHASE`
- `SIGNUP`

`sessions` are distinct `sessionId` values, so multiple events from one visitor count once per
funnel stage.

Ingestion is skipped when `consent` is `false` or the request is identified as bot/crawler traffic
(common bot user agents). Rejected events return `{ "accepted": 0, "rejected": N }` so storefronts
can treat this as a successful no-op. Batches are capped at 50 events and 100 KB aggregate metadata.
Each event is validated independently: `sessionId` 1..100 chars, `value` between `0` and
`1,000,000,000`, 3-letter ISO currency, `occurredAt` parseable and within the last year / 5 minutes
of clock skew, and product/order references must exist. Invalid events increment `rejected` without
failing the rest of the batch.

### 2. Funnel

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/analytics/funnel?startDate=2026-05-01&endDate=2026-05-31</span>
</div>

```json
{
  "startDate": "2026-05-01",
  "endDate": "2026-05-31",
  "stages": [
    { "name": "page_view", "sessions": 1000, "conversionFromPrevious": null },
    { "name": "product_view", "sessions": 420, "conversionFromPrevious": 42.0 },
    { "name": "add_to_cart", "sessions": 180, "conversionFromPrevious": 42.86 },
    { "name": "checkout_start", "sessions": 90, "conversionFromPrevious": 50.0 },
    { "name": "purchase", "sessions": 45, "conversionFromPrevious": 50.0 }
  ],
  "overallConversion": 4.5
}
```

Each stage is ordered (session sets are intersected with the prior stage); `purchase` counts paid,
non-canceled orders in the range whose `attributionSessionId` also reached `checkout_start` in the
range, so funnel conversion can never exceed 100%.

### 3. Attribution

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/analytics/attribution?startDate=...&endDate=...</span>
</div>

```json
{
  "startDate": "2026-05-01",
  "endDate": "2026-05-31",
  "rows": [
    {
      "source": "google",
      "medium": "cpc",
      "campaign": "spring",
      "orders": 12,
      "revenue": "1440.00",
      "revenueUsd": "1200.00"
    }
  ],
  "totalOrders": 12,
  "totalRevenueUsd": "1200.00"
}
```

`revenue` is the nominal sum of order totals (orders may span currencies); `revenueUsd` and
`totalRevenueUsd` are normalized to USD via each order's stored FX rate.

### 4. Product conversion

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/analytics/products?startDate=...&endDate=...&limit=20</span>
</div>

- `views` — distinct sessions with `PRODUCT_VIEW`
- `addToCart` — distinct sessions with `ADD_TO_CART`
- `purchases` — units in paid orders
- `conversionRate` — distinct purchasing sessions (by order attribution session, falling back to
  order id) / `views`, capped at 100%
- `revenue` — net paid-order item revenue in USD: `(total − line discount − refunded amount)` using
  the order's stored FX rate (fully refunded orders excluded).

## Checkout attribution

`CheckoutRequest` accepts an optional first-touch attribution block:

```json
{
  "attribution": {
    "sessionId": "sess_123",
    "source": "google",
    "medium": "cpc",
    "campaign": "spring",
    "referrer": "https://google.com"
  }
}
```

The values are stored on the order and returned as `attributionSource`,
`attributionMedium` and `attributionCampaign`.
