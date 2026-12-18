# Checkout

Shipping addresses, shipping methods, summaries and order placement.

## Consolidated Workflow
All endpoints are under `/api/v1/checkout` and require `CUSTOMER` authentication, except
`POST /api/v1/checkout/guest` which is public and feature-flagged (`guest_checkout`).

### 0. Guest Checkout (feature-flagged)
`POST /api/v1/checkout/guest`

Places an order without an account. A guest order uses or creates an unverified guest
CUSTOMER for the email; if an email belongs to an existing verified or non-guest account the
request is rejected instead of placing orders into someone else's account. The guest account
is only claimed after the customer registers and verifies the OTP for that email. Disabled
when the `guest_checkout` feature flag is off. Duplicate item lines are merged, failed
attempts clean up created guest/address/cart rows, and same-email guest checkouts are
serialized so their temporary carts do not clobber each other.

**Request:**
```json
{
  "email": "guest@example.com",
  "firstName": "Guest",
  "lastName": "Shopper",
  "phoneNumber": "+8801700000000",
  "streetAddress": "12 Main St",
  "city": "Dhaka",
  "country": "BD",
  "postCode": "1207",
  "shippingMethodId": "uuid",
  "paymentMethod": "COD",
  "currency": "USD",
  "items": [{ "productId": "uuid", "quantity": 1 }]
}
```

Returns `201 Created` with the created order(s). The request also accepts optional
`couponCode`, `usePoints`, `walletCredit` (USD) and `giftCardCode`. Points/store credit only
apply when the guest account itself has a balance (normally 0 for new guests); gift cards
are validated and may surface `giftCardError` in `POST /api/v1/checkout/guest/summary`.

### 1. Manage Shipping Address
- `POST /api/v1/checkout/shipping-address`: Add a new address.
- `GET /api/v1/checkout/shipping-address`: List saved addresses.
- `PUT /api/v1/checkout/shipping-address/{id}`: Update address.
- `DELETE /api/v1/checkout/shipping-address/{id}`: Remove address.

### 2. Shipping Methods
- `GET /api/v1/checkout/shipping-method`: Retrieve available shipping options (Standard, Express, etc.).

### 3. Order Summary (Real-time Calculation)
`POST /api/v1/checkout/summary`

Calculate totals, taxes, and apply coupons without creating an order. Use this to show the final price to the customer before they confirm.

**Request:**
```json
{
  "shippingAddressId": "uuid",
  "shippingMethodId": "uuid",
  "couponCode": "DISCOUNT10"
}
```

**Response:**
```json
{
  "subTotal": "100.00",
  "shippingCost": "15.00",
  "taxAmount": "5.00",
  "discountAmount": "10.00",
  "total": "110.00",
  "itemCount": 3
}
```

### 4. Place Order
`POST /api/v1/checkout/place-order`

Finalizes the purchase and creates order records. Send `Idempotency-Key` (or the body
`idempotencyKey`, max 60 characters) to make retries safe; totals are server-validated against
database prices. Concurrent retries with the same key replay the committed orders (even after
the cart was consumed), while reusing a key with a changed checkout payload is rejected with
`409 Conflict`. Order responses include pricing/tax/coupon/shipping/FX snapshots
(`shippingMethodId`, `shippingMethodPrice`, `shippingTaxAmount`, `couponId`,
`couponDiscountAmount`, `promotionId`, `promotionDiscountAmount`, `fxRate`).

**Request:**
```json
{
  "shippingAddressId": "uuid",
  "shippingMethodId": "uuid",
  "paymentMethod": "CREDIT_CARD",
  "notes": "Leave at the door",
  "couponCode": "DISCOUNT10",
  "usePoints": 500,
  "walletCredit": 10.00,
  "giftCardCode": "GIFT1234ABCD",
  "locale": "fr",
  "attribution": {"sessionId":"sess_123","source":"google","medium":"cpc","campaign":"spring"},
  "idempotencyKey": "unique-uuid-per-attempt"
}
```

**Response:**
A list of created orders (split by shop if multi-vendor).

## Guest Checkout

`POST /api/v1/checkout/guest` places an order without an account. It is gated by the `guest_checkout` feature flag (disabled by default; enable via the super-admin feature-flags API).

A guest order creates or reuses an unverified guest CUSTOMER for the checkout email. If the email
already belongs to a verified or non-guest account, guest checkout is rejected (never silently
claimed); after the guest email registers and verifies the OTP, that guest account becomes a
normal account with its order history. Guest orders can be tracked with
`GET /api/v1/orders/track?orderNumber=...&email=...`.

Guest limitations and capabilities:

- Duplicate request items are merged and revalidated against stock; validation failures clean up
  newly created guest/address/cart rows.
- Same-email guest checkouts are serialized in-process to avoid cart clobbering.
- `giftCardCode` is supported and invalid codes are reported in `giftCardError` on the quote.
- `usePoints` / `walletCredit` are passed through but only apply when the guest account has a
  balance (normally 0); customers with wallets should sign in.
- Shipping methods must be active and non-deleted; shop-scoped methods are only accepted when
  the cart belongs to that single shop, and shops must be approved.

Other operations:

- `POST /api/v1/checkout/guest/summary` — Guest checkout quote (coupon per-user usage, eligible
  line discount allocation, shipping tax and gift card errors match placement)
