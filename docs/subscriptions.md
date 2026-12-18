# Subscriptions & Digital Goods

Recurring plans, invoices and digital download entitlements.

## Plans

A plan is attached to a digital product and bills monthly or yearly.

```json
{
  "name": "Pro Monthly",
  "description": "Monthly access to the Pro pack",
  "productId": "product-uuid",
  "interval": "MONTH",
  "price": 9.99,
  "currency": "USD",
  "trialDays": 0,
  "isActive": true
}
```

Public: `GET /api/v1/subscription-plans?productId=...`

Admin CRUD:

- `GET /api/v1/admin/subscription-plans`
- `POST /api/v1/admin/subscription-plans`
- `PUT /api/v1/admin/subscription-plans/{id}`
- `DELETE /api/v1/admin/subscription-plans/{id}` — deactivates

## Endpoints

| Method | Endpoint | Description | Authentication Required |
|--------|----------|-------------|------------------------|
| <span class="method-badge post">POST</span> | `/api/v1/subscriptions` | Subscribe to a plan | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/admin/subscriptions/run-billing` | Create renewal invoices for due subscriptions | Yes (Admin) |
| <span class="method-badge post">POST</span> | `/api/v1/admin/subscriptions/{id}/activate` | Admin: mark a pending subscription invoice paid and activate | Yes (Admin) |
| <span class="method-badge get">GET</span> | `/api/v1/library` | List my digital purchases | Yes |
| <span class="method-badge get">GET</span> | `/api/v1/library/{token}/download` | Redeem a digital download | Yes |

## Endpoint Details

### 1. Subscribing

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/subscriptions</span>
</div>

```json
{
  "planId": "plan-uuid",
  "paymentReference": "pay_123",
  "paymentMethodReference": "pm_123",
  "providerCustomerReference": "cus_123"
}
```

- Subscribing always creates a `PENDING` subscription and a `PENDING` invoice, even when a
  `paymentReference` is supplied. Client-supplied references never self-activate a subscription.
- Activation happens only through `POST /api/v1/admin/subscriptions/{id}/activate` or a verified
  provider webhook (`PAYMENT_SUCCEEDED`); the pending invoice is marked paid, the period advances,
  and access is granted.
- `paymentMethodReference` / `providerCustomerReference` are **provider tokens**, not card data.
  Both must be supplied together, are verified with the provider (Stripe REST lookup) as belonging
  to the customer, and cannot be reused by another account. They enable off-session renewal charges
  with `PAYMENT_PROVIDER=stripe`; reject unverifiable tokens (including when `PAYMENT_PROVIDER=manual`).
  Never send raw card numbers.
- With `trialDays`, the trial is free; the first paid billing period and initial invoice period start
  when the trial ends. `currentPeriodEnd` covers the end of the first paid period.
- Grants a digital entitlement when the plan’s product is digital and payment is confirmed.
- Rejects duplicate live (pending/active/past-due) subscriptions for the same plan.
- Unactivated `PENDING` subscriptions older than 24 hours are cancelled and their pending invoices
  failed by the billing run, so they no longer block re-subscription.

Other endpoints:

- `GET /api/v1/subscriptions`
- `GET /api/v1/subscriptions/{id}/invoices`
- `POST /api/v1/subscriptions/{id}/cancel` — marks `cancelAtPeriodEnd`

### 2. Renewal billing

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/subscriptions/run-billing</span>
</div>

- with a verified stored payment method and `PAYMENT_PROVIDER=stripe` → charges the saved payment
  method off-session. A successful charge extends the period, records a `PAID` invoice, resets
  dunning, sends a receipt email through the outbox, and refreshes the entitlement. A
  `requires_action`/`processing` charge stays pending.
- without a payment method (or with the manual provider) → enters `PAST_DUE` with
  `graceUntil = now + graceDays`, creates/keeps a `PENDING` invoice for manual collection, and only
  expires after the grace period has actually elapsed (never immediately).
- failed charges record the attempt, failure reason, next retry and notify the customer, and keep
  the subscription `PAST_DUE` during the 3-day grace period. After the configured attempts or grace
  period it becomes `EXPIRED` and digital access is revoked.

Returns:

```json
{ "invoicesCreated": 1, "canceled": 0, "paid": 1, "failed": 0, "expired": 0, "pendingExpired": 0 }
```

Invoice responses include `attemptCount`, `failureReason`, `nextRetryAt` and a `receiptNumber` once
paid. The background billing worker retries failed runs with backoff and jitters its daily schedule.

Provider renewal webhooks (Stripe `payment_intent.*`) are matched by the
`subscription_invoice_id` metadata and applied idempotently; a successful webhook also marks the
invoice paid and activates the subscription.

Confirm a renewal payment manually and reactivate:

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/subscriptions/{id}/activate</span>
</div>

```json
{ "paymentReference": "pay_renewal" }
```

Marks the pending/failed invoice paid, advances the period, sets the subscription `ACTIVE`, resets
dunning, and refreshes the digital entitlement expiry.

## Digital goods

Products can be marked digital:

```json
{
  "isDigital": true,
  "digitalAssetUrl": "https://downloads.example/pack.zip",
  "digitalFileName": "pack.zip"
}
```

Digital-only orders have **zero shipping cost** and the order shipping method is stored as
`DIGITAL`. When payment completes, an entitlement is created for each digital product in the order.

### 3. Library

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/library</span>
</div>

```json
[
  {
    "entitlementId": "ent-uuid",
    "productId": "product-uuid",
    "productName": "Pro Pack",
    "fileName": "pack.zip",
    "downloadToken": "tok-uuid",
    "downloadCount": 0,
    "maxDownloads": 5,
    "remainingDownloads": 5,
    "expiresAt": "2027-05-01T00:00:00Z",
    "active": true,
    "grantedByOrder": "order-uuid",
    "grantedBySubscription": null
  }
]
```

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/library/{token}/download</span>
</div>

- Rejects expired/exhausted downloads.
- Increments the download count and returns a short-lived signed
  `/api/v1/library/asset?...` URL plus its expiry and remaining count.
- The raw asset URL is never returned in JSON; the signed endpoint validates the HMAC/expiry and
  redirects to the asset.

Subscription entitlements have a higher download limit (50) per paid period and are refreshed on
renewal. They expire at the end of the current paid period, except that `PAST_DUE` subscriptions
keep grace access until `graceUntil` (and the library shows them active during grace). Canceled/
expired subscriptions lose access and their subscription entitlements are removed on cancellation/
expiry. One-off order entitlements allow 5 downloads and expire after one year. Order cancellation/
full refund revokes order-based entitlements immediately.

Other operations:

- `GET /api/v1/admin/subscriptions` — List all subscriptions
