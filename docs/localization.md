# Localization & Localized Checkout

Locale negotiation, translated messages, product content and localized checkout.

## Supported locales

| Code | Language | Default currency |
|---|---|---|
| `en` | English | USD |
| `es` | Español | EUR |
| `fr` | Français | EUR |
| `bn` | বাংলা | BDT |
| `hi` | हिन्दी | INR |

## Locale negotiation

Every request can select a locale with, in priority order:

1. `?lang=es`
2. `X-Locale: es`
3. `Accept-Language: es-MX,es;q=0.9,en;q=0.8`

Regional tags fall back to the base language. Unsupported locales fall back to `en`. Responses
carry `Content-Language`.

## Message catalogs

```bash
curl 'http://localhost:8080/api/v1/i18n/messages?locale=es'
```

Returns key → translated value for the catalog. Unknown messages fall back to English. Error
responses translate the top-level `message` when it matches a catalog key or English catalog value
(locale from `?lang=`, `X-Locale` or `Accept-Language`); field-level validation messages and
unmapped messages remain in their supplied English text. (`message` is the only error field;
there is no `title`.)

```bash
curl 'http://localhost:8080/api/v1/i18n/locales'
```

## Localized checkout

`CheckoutRequest` accepts `locale` (defaults to `en`):

```json
{
  "shippingAddressId": "address-uuid",
  "shippingMethodId": "method-uuid",
  "currency": "EUR",
  "locale": "fr",
  "paymentMethod": "CREDIT_CARD"
}
```

- The locale is stored on the order and returned as `order.locale`.
- `OrderResponse.formattedTotal` uses the order currency + locale.
- Checkout summary returns `locale` plus `formattedSubTotal`, `formattedShipping`,
  `formattedTax`, `formattedDiscount` and `formattedTotal`.
- Currency conversion still comes from FX rates; the locale only changes presentation and
  translated content.

## Localized product content

Product detail, product lists, search results and recommendations use the request locale.
Fallback is the default product row.

Admin APIs:

| Method | Endpoint | Description |
|---|---|---|
| <span class="method-badge get">GET</span> | `/api/v1/admin/products/{id}/translations` | List translations |
| <span class="method-badge put">PUT</span> | `/api/v1/admin/products/{id}/translations/{locale}` | Create/update |
| <span class="method-badge delete">DELETE</span> | `/api/v1/admin/products/{id}/translations/{locale}` | Delete |
| <span class="method-badge get">GET</span> | `/api/v1/i18n/locales` | List supported locales |
| <span class="method-badge get">GET</span> | `/api/v1/i18n/messages` | Get translated API message catalog |

```json
{
  "name": "Chaise en bois",
  "description": "Chaise durable en bois massif."
}
```

Only supported locale codes are accepted. Translations are only applied when the code matches the
request locale; missing translations fall back to the product's default name/description.
## Endpoint Details

### 1. List a product's translations

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/products/{id}/translations</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/products/6c5078d3-f8e3-4c88-9afe-48b5423c664f/translations' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
[
  {
    "productId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
    "locale": "en",
    "name": "Example",
    "description": "Looks good"
  }
]
```

---

### 2. Create or update a product translation

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/admin/products/{id}/translations/{locale}</span>
</div>

```bash
curl -X 'PUT' \
  'http://localhost:8080/api/v1/admin/products/6c5078d3-f8e3-4c88-9afe-48b5423c664f/translations/en' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "name": "Example",
  "description": "Looks good"
}'
```

#### Response

```json
{
  "productId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "locale": "en",
  "name": "Example",
  "description": "Looks good"
}
```

---

### 3. Delete a product translation

<div class="endpoint-header">
  <span class="method-badge delete">DELETE</span>
  <span class="endpoint-path">/api/v1/admin/products/{id}/translations/{locale}</span>
</div>

```bash
curl -X 'DELETE' \
  'http://localhost:8080/api/v1/admin/products/6c5078d3-f8e3-4c88-9afe-48b5423c664f/translations/en' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "message": "Operation completed"
}
```

---

### 4. List supported locales

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/i18n/locales</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/i18n/locales' \
  -H 'accept: application/json'
```

#### Response

```json
[
  {
    "code": "SAVE10",
    "language": "string",
    "englishName": "string",
    "defaultCurrency": "USD"
  }
]
```

---

### 5. Get translated API message catalog

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/i18n/messages</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/i18n/messages' \
  -H 'accept: application/json'
```

#### Response

```json
{
  "locale": "en",
  "messages": {}
}
```

---
