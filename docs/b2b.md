# B2B Quotes, Purchase Orders & Net Terms

Wholesale accounts, quotes, purchase orders, credit limits and net-term invoices.

## Endpoints

| Method | Endpoint | Description | Authentication Required |
|--------|----------|-------------|------------------------|
| <span class="method-badge post">POST</span> | `/api/v1/b2b/account` | Apply for or update a B2B account | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/b2b/quotes` | Request a B2B quote | Yes |
| <span class="method-badge put">PUT</span> | `/api/v1/seller/b2b/quotes/{id}` | Seller: price and send/reject a quote | Yes (Seller) |
| <span class="method-badge post">POST</span> | `/api/v1/b2b/quotes/{id}/accept` | Accept a quote and create a purchase order | Yes |

## Endpoint Details

### 1. Accounts

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/b2b/account</span>
</div>

```json
{
  "companyName": "Acme Wholesale",
  "taxId": "TAX-123",
  "contactName": "Alice",
  "phone": "+123456789"
}
```

- New accounts start `PENDING`.
- Re-submitting updates company/contact details without changing approval state.
- `GET /api/v1/b2b/account` returns credit limit, terms and status.

Admin approval:

```json
{
  "status": "APPROVED",
  "creditLimit": 5000.00,
  "paymentTermsDays": 30
}
```

### 2. Quotes

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/b2b/quotes</span>
</div>

```json
{
  "items": [
    { "productId": "product-a", "quantity": 10 },
    { "productId": "product-b", "quantity": 5 }
  ],
  "notes": "Please quote wholesale pricing",
  "validDays": 14
}
```

- Requires an `APPROVED` B2B account.
- All items must belong to one seller/shop; duplicate product lines in a quote request are rejected.
- Initial prices use the product price/discount price converted with the FX rate when `currency`
  is not USD (supported currency codes are validated; unsupported/stale FX fails closed).
- `validDays` sets `validUntil`; overdue quotes are marked `EXPIRED` by the expiry sweep or when an
  accept attempt finds the quote expired (the expiry status is committed before returning `400`).

Seller response:

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/seller/b2b/quotes/{id}</span>
</div>

```json
{
  "status": "SENT",
  "items": [
    { "productId": "product-a", "quantity": 10, "unitPrice": 8.50 },
    { "productId": "product-b", "quantity": 5, "unitPrice": 12.00 }
  ],
  "validUntil": "2026-06-15T00:00:00"
}
```

`status` may be `SENT` or `REJECTED`. Only the quote's seller can respond. Duplicate product lines
are rejected. An optional `taxRate` (0-1) is applied to the re-priced subtotal and stored as
`taxAmount`; `total = subtotal + taxAmount`.

Other endpoints:

- `GET /api/v1/b2b/quotes`
- `GET /api/v1/b2b/quotes/{id}`
- `GET /api/v1/seller/b2b/quotes`

### 3. Purchase orders and net terms

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/b2b/quotes/{id}/accept</span>
</div>

- Available credit = `creditLimit - open purchase orders - unpaid (PENDING/OVERDUE) invoices`.
  Accounts with a non-positive credit limit cannot accept quotes.
- Creates an `OPEN` purchase order with a unique PO number.
- Sets `dueDate = now + paymentTermsDays`.
- Marks the quote `ACCEPTED`; repeating accept on an already accepted quote returns the existing PO.

Buyer:

- `GET /api/v1/b2b/purchase-orders`
- `GET /api/v1/b2b/purchase-orders/{id}`

Seller:

- `GET /api/v1/seller/b2b/purchase-orders`
- `POST /api/v1/seller/b2b/purchase-orders/{id}/fulfill` — creates the buyer order, decrements
  stock, links the PO to the order and sets `FULFILLED`

Admin:

- `GET /api/v1/admin/b2b/accounts?status=APPROVED`
- `PUT /api/v1/admin/b2b/accounts/{userId}`
- `GET /api/v1/admin/b2b/purchase-orders`

PO statuses: `OPEN` → `FULFILLED`; sellers may cancel an `OPEN` PO (`CANCELED`), which returns
the accepted quote to `SENT` so the buyer can accept it again. The PO response includes the
generated `orderId` and `invoiceId` after fulfillment. Fulfillment carries the quote tax amount into
the generated order.

## Invoices and dunning

Fulfilling a PO creates a net-terms invoice (`PENDING`) with a unique invoice number and the PO
due date.

Buyer / seller / admin:

- `GET /api/v1/b2b/invoices`
- `GET /api/v1/seller/b2b/invoices`
- `GET /api/v1/admin/b2b/invoices`

Admin actions:

- `POST /api/v1/admin/b2b/invoices/run-dunning` — marks due invoices `OVERDUE`, increments the
  reminder count and schedules the next reminder in 7 days. Returns `{ "reminded": N }`.
- `POST /api/v1/admin/b2b/invoices/{id}/pay?providerReference=wire-123` — records settlement,
  marks the invoice `PAID`, and marks the linked order payment `COMPLETED` (and `PAID` while it is
  still `PENDING`/`CONFIRMED`).

Invoice statuses: `PENDING` → `OVERDUE` → `PAID` with `VOID` for unpaid cancellation/credit
flows. A background `B2bWorker` runs dunning reminders and quote-expiry sweeps every few hours; the
admin endpoints remain available for manual runs (`POST /api/v1/admin/b2b/quotes/expire`).
Credit, currency and tax notes: `amount`/`taxAmount` are stored in the quote currency; net-terms
orders use the quote currency and no FX conversion is re-applied at fulfillment.

## Limits

- Quote items must be positive quantities.
- Unit prices must be positive.
- Credit limit cannot be negative; terms must be positive.
- The platform tracks net-terms invoices and reminders but does not auto-charge bank transfers;
  settlement remains an accounting/ERP integration.

Other operations:

- `POST /api/v1/admin/b2b/invoices/{id}/void` — Admin: void an unpaid B2B invoice
- `POST /api/v1/seller/b2b/purchase-orders/{id}/cancel` — Seller: cancel an open purchase order
