# Dashboard Analytics

Admin and seller statistics for revenue, orders, users, products and activity.

## Revenue definition

All revenue endpoints (admin summary, admin revenue range/daily, top products and seller dashboard)
share one net revenue basis: paid, non-canceled orders converted to USD using each order's stored
`fxRate`, minus partial refunds (merchandise + shipping + tax) on orders that remain `COMPLETED`.
Fully refunded orders (`paymentStatus=REFUNDED`) are excluded once and never double-subtracted.
Top-product revenue uses the same completed-order detection plus per-line refund subtraction.
Seller dashboards, readiness and payout balances resolve the seller scope through active shop
memberships and net seller debt from the shared payout balance service.

## Authentication

Admin dashboard endpoints require an admin role with dashboard permission; seller dashboard and
readiness routes require a seller or active shop member.

### Dashboard Endpoints

| Method | Endpoint | Description | Authentication Required |
|--------|----------|-------------|------------------------|
| <span class="method-badge get">GET</span> | `/api/v1/admin/dashboard` | Get dashboard summary | Yes (Admin) |
| <span class="method-badge get">GET</span> | `/api/v1/admin/dashboard/revenue` | Get revenue analytics | Yes (Admin) |
| <span class="method-badge get">GET</span> | `/api/v1/admin/dashboard/orders` | Get order statistics | Yes (Admin) |
| <span class="method-badge get">GET</span> | `/api/v1/admin/dashboard/users` | Get user growth trends | Yes (Admin) |
| <span class="method-badge get">GET</span> | `/api/v1/admin/dashboard/top-products` | Get top selling products | Yes (Admin) |
| <span class="method-badge get">GET</span> | `/api/v1/admin/dashboard/activity` | Get recent activity feed | Yes (Admin) |
| <span class="method-badge get">GET</span> | `/api/v1/seller/dashboard` | Seller-scoped revenue, orders and top products | Yes (Seller) |
| <span class="method-badge get">GET</span> | `/api/v1/admin/queues` | Admin work queues | Yes |
| <span class="method-badge get">GET</span> | `/api/v1/seller/readiness` | Seller readiness | Yes |

---

## Endpoint Details

### 1. Get Dashboard Summary

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/dashboard</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/dashboard' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "revenue": { "total": "15420.50", "today": "1250.00" },
  "orders": { "total": 342, "today": 15, "PENDING": 8 },
  "users": { "total": 1250, "today": 5, "sellers": 45 },
  "products": { "total": 3200, "outOfStock": 12, "lowStock": 28 },
  "shops": { "total": 89, "pendingApproval": 3 }
}
```

---

### 2. Get Revenue Stats

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/dashboard/revenue</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `startDate` | string | No | Start date (YYYY-MM-DD) |
| `endDate` | string | No | End date (YYYY-MM-DD) |

#### Request

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/dashboard/revenue?startDate=2024-01-01&endDate=2024-12-31' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "totalRevenue": "15420.50",
  "totalOrders": 342,
  "averageOrderValue": "45.09",
  "dailyRevenue": [
    { "date": "2024-01-01", "revenue": "520.00" },
    { "date": "2024-01-02", "revenue": "380.00" }
  ],
  "currency": "USD"
}
```

---

### 3. Get Order Stats

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/dashboard/orders</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `status` | string | No | Filter by order status (e.g., `PENDING`, `PAID`) |

#### Request

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/dashboard/orders?status=PENDING' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "statusDistribution": {
    "PENDING": 8, "CONFIRMED": 15, "paid": 120,
    "delivered": 180, "CANCELED": 10, "received": 9
  },
  "recentOrders": [
    {
      "orderNumber": "ORD-20240707-0001-ABC123",
      "status": "PENDING",
      "total": "99.99",
      "createdAt": "2024-07-07T10:30:00"
    }
  ]
}
```

---

### 4. Get User Growth

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/dashboard/users</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `days` | int | No | Number of days to look back (default: 30) |

#### Request

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/dashboard/users?days=30' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "totalUsers": 1250,
  "newUsersInPeriod": 45,
  "periodDays": 30,
  "byUserType": { "customer": 1100, "seller": 45, "admin": 5, "super_admin": 1 },
  "dailySignups": [
    { "date": "2024-06-07", "count": 3 },
    { "date": "2024-06-08", "count": 1 }
  ]
}
```

---

### 5. Get Top Products

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/dashboard/top-products</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `limit` | int | No | Number of top products to return (default: 10) |

#### Request

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/dashboard/top-products?limit=10' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
[
  {
    "productId": "uuid",
    "name": "Galaxy S24",
    "sku": "SAMSUNG-S24-BLK",
    "totalSales": 150,
    "totalRevenue": "149985.00",
    "stockQuantity": 50,
    "rating": "4.50",
    "status": "active"
  }
]
```

---

### 6. Get Recent Activity

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/dashboard/activity</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `limit` | int | No | Number of activities to return (default: 20) |

#### Request

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/dashboard/activity?limit=20' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
[
  {
    "id": "uuid",
    "type": "order",
    "summary": "Order ORD-20240707-0001-ABC123 created - $99.99",
    "status": "PENDING",
    "createdAt": "2024-07-07T10:30:00"
  },
  {
    "id": "uuid",
    "type": "user",
    "summary": "New seller registered: seller@example.com",
    "status": "verified",
    "createdAt": "2024-07-07T09:15:00"
  }
]
```

### 7. Seller dashboard

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/seller/dashboard</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/seller/dashboard' \
  -H 'Authorization: Bearer <seller_token>'
```

---

### 8. Admin work queues

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/queues</span>
</div>

#### Request

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/queues' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "queues": [
    {
      "key": "pending-orders",
      "label": "Pending orders",
      "count": 1,
      "oldestAt": "2024-05-06T12:00:00",
      "path": "/admin/orders"
    }
  ]
}
```

---

### 9. Seller readiness

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/seller/readiness</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/seller/readiness' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <seller_token>'
```

#### Response

```json
{
  "shopStatus": "ACTIVE",
  "kycStatus": "VERIFIED",
  "payoutEligible": true,
  "payoutBlockedReason": "Policy violation",
  "availablePayout": "25.00",
  "currency": "USD",
  "missingRequirements": [
    "VERIFIED_EMAIL"
  ],
  "nextAction": "CAPTURE",
  "shopRejectionReason": "Policy violation",
  "shopSuspendedReason": "Policy violation",
  "kycRejectionReason": "Policy violation"
}
```

---

## Error Handling

| Status Code | Description |
|-------------|-------------|
| `400` | Bad Request |
| `401` | Unauthorized |
| `403` | Forbidden |
