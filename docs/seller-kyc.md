# Seller KYC

Seller identity and bank verification required before payouts.

## Endpoints

| Method | Endpoint | Description | Authentication Required |
|---|---|---|---|
| <span class="method-badge get">GET</span> | `/api/v1/seller/kyc` | Current KYC state | Yes (Seller) |
| <span class="method-badge post">POST</span> | `/api/v1/seller/kyc` | Submit business/bank details and document URL | Yes (Seller) |
| <span class="method-badge post">POST</span> | `/api/v1/seller/kyc/document` | Upload a KYC document (multipart PDF/image) | Yes (Seller) |
| <span class="method-badge get">GET</span> | `/api/v1/admin/sellers?status=PENDING` | Admin KYC queue (optional status filter) | Yes (Admin) |
| <span class="method-badge put">PUT</span> | `/api/v1/admin/sellers/{sellerId}/verify` | Verify KYC | Yes (Admin) |
| <span class="method-badge put">PUT</span> | `/api/v1/admin/sellers/{sellerId}/reject` | Reject KYC with a reason | Yes (Admin) |
| <span class="method-badge put">PUT</span> | `/api/v1/admin/sellers/{sellerId}/revoke` | Revoke verified KYC | Yes (Admin) |
| <span class="method-badge post">POST</span> | `/api/v1/admin/sellers/{sellerId}/reverify` | Re-open rejected/not-submitted KYC for review | Yes (Admin) |
| <span class="method-badge post">POST</span> | `/api/v1/admin/sellers/bulk/reject` | Admin: bulk reject KYC | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/admin/sellers/bulk/verify` | Admin: bulk verify KYC | Yes |
| <span class="method-badge get">GET</span> | `/api/v1/admin/sellers/export` | Admin: export KYC submissions CSV | Yes |
| <span class="method-badge get">GET</span> | `/api/v1/admin/sellers/{sellerId}/history` | Admin: KYC decision history | Yes |
| <span class="method-badge get">GET</span> | `/api/v1/seller/kyc/history` | Get my KYC submission history | Yes |

States: `NOT_SUBMITTED → PENDING → VERIFIED` or `PENDING → REJECTED`. `REJECTED` and
`NOT_SUBMITTED` may resubmit; resubmitting while `PENDING` returns `409`. `VERIFIED` is terminal
until an admin revokes it (`VERIFIED → REJECTED`). Admin verify/reject/revoke actions are audited
with the acting admin; transitions row-lock the seller.

### 1. Submit KYC

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/seller/kyc</span>
</div>

```json
{
  "businessName": "ACME Ltd",
  "businessRegistrationNumber": "REG-12345",
  "taxId": "TAX-9988",
  "bankAccountNumber": "0123456789",
  "bankName": "Example Bank",
  "bankRoutingNumber": "110000",
  "documentUrl": "/uploads/kyc/acme.pdf"
}
```

Required: `businessName`, `documentUrl`, `bankName`, `bankAccountNumber`. Business registration,
tax id and routing number are optional. Submitting sets `PENDING` and stores history. `documentUrl`
must be an uploaded `/uploads/kyc/...` or `/uploads/kyc-documents/...` PDF/image path (or HTTPS
PDF/image URL) with a supported extension; upload files first via `POST /api/v1/seller/kyc/document`
(multipart PDF/JPEG/PNG/WebP, max 5 MB, magic-byte checked). Responses mask `taxId` and
`businessRegistrationNumber` (last 4 visible) and never return the bank account number.

### 2. Verify / reject

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/admin/sellers/{sellerId}/verify</span>
</div>

```json
{
  "reason": "Business registration expired"
}
```

Marks the seller `REJECTED` and stores `rejectionReason`, which is returned by
`GET /api/v1/seller/kyc`. Admin history for an unknown seller returns `404`.

```bash
curl -X 'PUT' \
  'http://localhost:8080/api/v1/admin/sellers/seller-1/reject' \
  -H 'Authorization: Bearer <admin_token>' \
  -H 'Content-Type: application/json' \
  -d '{"reason":"Business registration expired"}'
```
## Endpoint Details

### 3. Get my KYC status

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/seller/kyc</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/seller/kyc' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <seller_token>'
```

#### Response

```json
{
  "sellerId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "email": "jane@example.com",
  "businessName": "string",
  "businessRegistrationNumber": "string",
  "taxId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "bankName": "string",
  "kycStatus": "NOT_SUBMITTED",
  "documentUrl": "string",
  "submittedAt": "2024-05-06T12:00:00",
  "verifiedAt": "2024-05-06T12:00:00",
  "rejectionReason": "Policy violation",
  "shopStatus": "ACTIVE"
}
```

---

### 4. Admin: list KYC submissions

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/sellers</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/sellers?page=1&perPage=20&status=PENDING' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "data": [
    {
      "sellerId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "email": "jane@example.com",
      "businessName": "string",
      "businessRegistrationNumber": "string",
      "taxId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "bankName": "string",
      "kycStatus": "NOT_SUBMITTED",
      "documentUrl": "string",
      "submittedAt": "2024-05-06T12:00:00",
      "verifiedAt": "2024-05-06T12:00:00",
      "rejectionReason": "Policy violation",
      "shopStatus": "ACTIVE"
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

### 5. Admin: bulk reject KYC

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/sellers/bulk/reject</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/admin/sellers/bulk/reject' \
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

### 6. Admin: bulk verify KYC

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/sellers/bulk/verify</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/admin/sellers/bulk/verify' \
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

### 7. Admin: export KYC submissions CSV

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/sellers/export</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/sellers/export?status=PENDING' \
  -H 'accept: text/csv' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```csv
id,status,amount,currency,createdAt
example-id,PAID,250.00,USD,2024-05-06T12:00:00
```

---

### 8. Admin: KYC decision history

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/sellers/{sellerId}/history</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/sellers/6c5078d3-f8e3-4c88-9afe-48b5423c664f/history' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
[
  {
    "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
    "status": "PENDING",
    "reason": "Policy violation",
    "actorId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
    "createdAt": "2024-05-06T12:00:00"
  }
]
```

---

### 9. Get my KYC submission history

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/seller/kyc/history</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/seller/kyc/history' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <seller_token>'
```

#### Response

```json
[
  {
    "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
    "status": "PENDING",
    "reason": "Policy violation",
    "actorId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
    "createdAt": "2024-05-06T12:00:00"
  }
]
```

---
### 10. Admin: reject KYC

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/admin/sellers/{sellerId}/reject</span>
</div>

Admin: reject KYC

#### Request

```bash
curl -X 'PUT' \
  'http://localhost:8080/api/v1/admin/sellers/6c5078d3-f8e3-4c88-9afe-48b5423c664f/reject' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "reason": "Policy violation"
}'
```

#### Response

```json
{
  "sellerId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "email": "jane@example.com",
  "businessName": "string",
  "businessRegistrationNumber": "string",
  "taxId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "bankName": "string",
  "kycStatus": "NOT_SUBMITTED",
  "documentUrl": "string",
  "submittedAt": "2024-05-06T12:00:00",
  "verifiedAt": "2024-05-06T12:00:00",
  "rejectionReason": "Policy violation",
  "shopStatus": "ACTIVE"
}
```

---
