# Authentication

Registration, login, OTP, password reset, refresh tokens, MFA and passkeys.

### Auth Endpoints

| Method | Endpoint | Description | Authentication Required |
|--------|----------|-------------|------------------------|
| <span class="method-badge post">POST</span> | `/api/v1/auth/login` | Authenticate user and receive access + refresh tokens | No |
| <span class="method-badge post">POST</span> | `/api/v1/auth/register` | Register a new user account | No |
| <span class="method-badge post">POST</span> | `/api/v1/auth/otp-verification` | Verify OTP for account activation | No |
| <span class="method-badge post">POST</span> | `/api/v1/auth/forgot-password` | Request password reset verification code | No |
| <span class="method-badge post">POST</span> | `/api/v1/auth/reset-password` | Reset password using verification code | No |
| <span class="method-badge post">POST</span> | `/api/v1/auth/refresh-token` | Refresh access token using refresh token | No |
| <span class="method-badge post">POST</span> | `/api/v1/auth/logout` | Logout and revoke refresh token | Yes |
| <span class="method-badge put">PUT</span> | `/api/v1/auth/change-password` | Change password for authenticated user | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/auth/mfa/setup` | Start TOTP MFA setup and get the secret | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/auth/mfa/enable` | Enable TOTP MFA after verifying a code | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/auth/mfa/disable` | Disable TOTP MFA after verifying a code | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/auth/mfa/recovery-codes` | Regenerate MFA recovery codes (password step-up) | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/auth/social/google` | Google social login with an ID token | No |
| <span class="method-badge post">POST</span> | `/api/v1/auth/passkeys/login/options` | Start passkey login | No |
| <span class="method-badge post">POST</span> | `/api/v1/auth/passkeys/login` | Finish passkey login | No |
| <span class="method-badge get">GET</span> | `/api/v1/auth/passkeys` | List my passkeys | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/auth/passkeys/register/options` | Start passkey registration | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/auth/passkeys/register` | Finish passkey registration | Yes |
| <span class="method-badge delete">DELETE</span> | `/api/v1/auth/passkeys/{id}` | Delete a passkey | Yes |
| <span class="method-badge put">PUT</span> | `/api/v1/admin/auth/{userId}/change-user-type` | Change user's account type | Yes (Admin + `user:manage`) |
| <span class="method-badge put">PUT</span> | `/api/v1/admin/auth/{userId}/deactivate` | Deactivate user account | Yes (Admin + `user:manage`) |
| <span class="method-badge put">PUT</span> | `/api/v1/admin/auth/{userId}/activate` | Activate user account | Yes (Admin + `user:manage`) |
| <span class="method-badge get">GET</span> | `/api/v1/admin/users` | Admin: search users | Yes |
| <span class="method-badge get">GET</span> | `/api/v1/admin/users/{id}` | Admin: user detail | Yes |
| <span class="method-badge put">PUT</span> | `/api/v1/admin/users/{id}/activate` | Admin: activate a user | Yes |
| <span class="method-badge put">PUT</span> | `/api/v1/admin/users/{id}/deactivate` | Admin: deactivate a user | Yes |
| <span class="method-badge get">GET</span> | `/api/v1/admin/users/{id}/login-attempts` | Admin: inspect login/OTP lockouts | Yes |
| <span class="method-badge put">PUT</span> | `/api/v1/admin/users/{id}/type` | Admin: change a user's role | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/admin/users/{id}/unlock` | Admin: clear login and OTP lockouts | Yes |
| <span class="method-badge post">POST</span> | `/api/v1/admin/users/{id}/mfa/reset` | Admin: reset a user's MFA and revoke sessions | Yes |

---

## Authorization model

`user_type` is the **account kind**:

- `CUSTOMER`
- `SELLER`
- `ADMIN`

Platform roles and permissions are stored in the database and resolved on every request:

- `ADMIN` alone grants console entry, not permissions.
- An admin with no role has no effective permissions.
- `SUPER_ADMIN` is a legacy enum value mapped to the `platform:super_admin` role.
- Effective permissions are returned by `GET /api/v1/me/permissions`.
- See [Users, Roles & Permissions](rbac.md) for roles, scopes and endpoints.

---

## Endpoint Details

### 1. User Login

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/login</span>
</div>

#### Request Parameters

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `email` | string | Yes | User's email address |
| `password` | string | Yes | User's password |
| `userType` | string | Yes | Type of user (`customer`, `seller`, `admin`) |
| `mfaCode` | string | Conditional | 6-digit TOTP code. Required when MFA is enabled for the account |

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/auth/login' \
  -H 'accept: application/json' \
  -H 'Content-Type: application/json' \
  -d '{
    "email": "customer@gmail.com",
    "password": "Password123!",
    "userType": "customer"
  }'
```

#### Response

**Status: 200 OK**

```json
{
  "user": {
    "id": "ce563774-d3d5-442e-ad1a-b884bb0a53f0",
    "email": "customer@gmail.com",
    "userType": "customer"
  },
  "accessToken": "eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...",
  "refreshToken": "a1b2c3d4-e5f6-7890-abcd-ef1234567890",
  "expiresIn": 900
}
```

#### Error Responses

**Invalid Credentials (401):**
```json
{
  "message": "Invalid email or password. 3 attempts remaining."
}
```

**Account Locked (400):**
```json
{
  "message": "Account locked due to too many failed login attempts. Try again in 30 minutes."
}
```

---

### 2. User Registration

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/register</span>
</div>

#### Key Features
- Multiple user types supported for self-registration (customer, seller)
- Same email can be used for different user types
- Automatic email verification process
- Password strength validation enforced

#### Request Parameters

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `email` | string | Yes | User's email address |
| `password` | string | Yes | User's password (min 8 chars, uppercase, lowercase, digit, special char) |
| `userType` | string | Yes | Type of user (`customer`, `seller`) |

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/auth/register' \
  -H 'accept: application/json' \
  -H 'Content-Type: application/json' \
  -d '{
    "email": "piash@gmail.com",
    "password": "Str0ng!Pass",
    "userType": "customer"
  }'
```

#### Response

**Status: 201 Created**

```json
{
  "id": "f48ec4f9-5482-4a23-9e49-e69f97bd20a6",
  "email": "piash@gmail.com"
}
```

---

### 3. OTP Verification

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/otp-verification</span>
</div>

#### Request Body

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `userId` | string | Yes | User ID received during registration |
| `otp` | string | Yes | OTP code sent to user's email |

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/auth/otp-verification' \
  -H 'accept: application/json' \
  -H 'Content-Type: application/json' \
  -d '{
    "userId": "3842e19b-2608-40f8-98bd-6a6b43939fec",
    "otp": "560674d"
  }'
```

#### Response

**Status: 200 OK**

```json
true
```

---

### 4. Forgot Password

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/forgot-password</span>
</div>

#### Request Body

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `email` | string | Yes | User's email address |
| `userType` | string | Yes | Specify user type (`customer`, `seller`, `admin`) |

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/auth/forgot-password' \
  -H 'accept: application/json' \
  -H 'Content-Type: application/json' \
  -d '{
    "email": "piash@gmail.com",
    "userType": "customer"
  }'
```

#### Response

**Status: 200 OK**

```json
{
  "message": "Verification code sent to your email"
}
```

---

### 5. Reset Password

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/reset-password</span>
</div>

#### Request Body

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `email` | string | Yes | User's email address |
| `verificationCode` | string | Yes | Verification code from email |
| `newPassword` | string | Yes | New password (min 8 chars, uppercase, lowercase, digit, special char) |
| `userType` | string | Yes | Specify user type if multiple accounts exist |

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/auth/reset-password' \
  -H 'accept: application/json' \
  -H 'Content-Type: application/json' \
  -d '{
    "email": "piash@gmail.com",
    "verificationCode": "9889",
    "newPassword": "Str0ng!NewPass",
    "userType": "customer"
  }'
```

#### Response

**Status: 200 OK**

```json
{
  "message": "Password reset successful"
}
```

---

### 6. Refresh Token

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/refresh-token</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `refreshToken` | string | Yes | Refresh token received during login |

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/auth/refresh-token' \
  -H 'accept: application/json' \
  -H 'Content-Type: application/json' \
  -d '{
    "refreshToken": "a1b2c3d4-e5f6-7890-abcd-ef1234567890"
  }'
```

#### Response

**Status: 200 OK**

```json
{
  "accessToken": "eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...",
  "refreshToken": "b2c3d4e5-f6g7-8901-bcde-fg2345678901",
  "expiresIn": 900
}
```

#### Error Responses

**Invalid/Expired/Revoked Token (401):**
```json
{
  "message": "Invalid or expired refresh token"
}
```

---

### 7. Logout

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/logout</span>
</div>

| Header | Value | Required |
|--------|-------|----------|
| `Authorization` | `Bearer <access_token>` | Yes |
| `Content-Type` | `application/json` | Yes |

#### Request Body

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `refreshToken` | string | No | Specific refresh token to revoke. If omitted/empty, logout-all revokes every refresh token and bumps `tokenVersion` (all access tokens become invalid). |

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/auth/logout' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...' \
  -H 'Content-Type: application/json' \
  -d '{
    "refreshToken": "a1b2c3d4-e5f6-7890-abcd-ef1234567890"
  }'
```

#### Response

**Status: 200 OK**

```json
{
  "message": "Logged out successfully"
}
```

---

### 8. Change Password

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/auth/change-password</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `oldPassword` | string | Yes | Current password |
| `newPassword` | string | Yes | New password |

#### Headers

| Header | Value | Required |
|--------|-------|----------|
| `Authorization` | `Bearer <access_token>` | Yes |
| `Content-Type` | `application/json` | Yes |

#### Request

```bash
curl -X 'PUT' \
  'http://localhost:8080/api/v1/auth/change-password' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...' \
  -H 'Content-Type: application/json' \
  -d '{
    "oldPassword": "Password123!",
    "newPassword": "NewPassword123!"
  }'
```

#### Response

**Status: 200 OK**

```json
"Password has been changed"
```

---

### 9. Change User Type

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/admin/auth/{userId}/change-user-type</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `userId` | string | Yes | Unique identifier of the user to update |

#### Query Parameters

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `userType` | string | Yes | New account type (`CUSTOMER`, `SELLER`, `ADMIN`; `SUPER_ADMIN` is legacy) |

#### Headers

| Header | Value | Required |
|--------|-------|----------|
| `accept` | `application/json` | Yes |
| `Authorization` | `Bearer <access_token>` | Yes (Admin + `user:manage`) |

#### Request

```bash
curl -X 'PUT' \
  'http://localhost:8080/api/v1/admin/auth/a67fd0cc-3d92-4259-bbd4-1e0ba49dece4/change-user-type?userType=ADMIN' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...'
```

#### Response

**Status: 200 OK**

```json
"User type changed successfully to ADMIN"
```

---

### 10. Deactivate User

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/admin/auth/{userId}/deactivate</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `userId` | string | Yes | Unique identifier of the user to deactivate |

#### Headers

| Header | Value | Required |
|--------|-------|----------|
| `accept` | `application/json` | Yes |
| `Authorization` | `Bearer <access_token>` | Yes (Admin + `user:manage`) |

#### Request

```bash
curl -X 'PUT' \
  'http://localhost:8080/api/v1/admin/auth/a67fd0cc-3d92-4259-bbd4-1e0ba49dece4/deactivate' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...'
```

#### Response

```json
"User deactivated successfully"
```

---

### 11. Activate User

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/admin/auth/{userId}/activate</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `userId` | string | Yes | Unique identifier of the user to activate |

#### Headers

| Header | Value | Required |
|--------|-------|----------|
| `accept` | `application/json` | Yes |
| `Authorization` | `Bearer <access_token>` | Yes (Admin + `user:manage`) |

#### Request

```bash
curl -X 'PUT' \
  'http://localhost:8080/api/v1/admin/auth/a67fd0cc-3d92-4259-bbd4-1e0ba49dece4/activate' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...'
```

#### Response

```json
"User activated successfully"
```

---

### 12. Start MFA Setup

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/mfa/setup</span>
</div>

| Header | Value | Required |
|--------|-------|----------|
| `Authorization` | `Bearer <access_token>` | Yes |

Password re-authentication is required.

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/auth/mfa/setup' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...' \
  -H 'Content-Type: application/json' \
  -d '{ "password": "current-password" }'
```

#### Response

**Status: 200 OK**

```json
{
  "secret": "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP",
  "otpauthUrl": "otpauth://totp/Ktor%20E-Commerce:customer@gmail.com?secret=JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP&issuer=Ktor%20E-Commerce&digits=6&period=30"
}
```

---

### 13. Enable MFA

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/mfa/enable</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `code` | string | Yes | 6-digit TOTP code from the authenticator app |
| `password` | string | Yes | Current account password (step-up) |

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/auth/mfa/enable' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...' \
  -H 'Content-Type: application/json' \
  -d '{ "code": "123456", "password": "current-password" }'
```

#### Response

**Status: 200 OK**

```json
{ "message": "MFA enabled", "recoveryCodes": ["ABCD-EFGH", "..."] }
```

---

### 14. Disable MFA

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/mfa/disable</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `code` | string | Yes | 6-digit TOTP code from the authenticator app |
| `password` | string | Yes | Current account password (step-up) |

#### Request

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/auth/mfa/disable' \
  -H 'Authorization: Bearer eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9...' \
  -H 'Content-Type: application/json' \
  -d '{ "code": "123456", "password": "current-password" }'
```

#### Response

**Status: 200 OK**

```json
{ "message": "MFA disabled" }
```

---

### 15. Social login

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/social/google</span>
</div>

```json
{ "idToken": "google-id-token", "mfaCode": "123456" }
```

`mfaCode` is required when the linked account has TOTP MFA enabled.

The server verifies the token signature against Google's JWKS (cached) or, for opaque/test tokens,
through Google's `tokeninfo` endpoint, and checks:

- `iss` is `accounts.google.com` or `https://accounts.google.com`
- `aud` matches `GOOGLE_CLIENT_ID`
- `azp` (when present) matches `GOOGLE_CLIENT_ID`
- `email_verified = true`
- `exp` is in the future

Existing customers are matched by email; new verified customer accounts are created automatically and
the Google `sub` is linked as the social identity. The response is the same token payload as password
login.

## Passkeys (WebAuthn)

Passkeys enable passwordless login with platform authenticators.

1. Start registration (authenticated):

```bash
curl -X POST 'http://localhost:8080/api/v1/auth/passkeys/register/options' \
  -H 'Authorization: Bearer <token>'
```

2. Finish registration with the authenticator result:

```json
{
  "credentialId": "base64url-credential-id",
  "clientDataJson": "base64url-client-data",
  "publicKey": "base64-spki-public-key",
  "name": "Laptop",
  "transports": ["internal"],
  "password": "current-password",
  "authenticatorData": "base64url-authenticator-data",
  "attestationObject": "base64url-attestation-object"
}
```

Passkey registration and deletion require step-up re-authentication. Supply the current password,
or the current TOTP `mfaCode` when MFA is enabled. Accounts with MFA must supply a valid MFA code.

3. Start login (public):

```json
{ "email": "customer@example.com", "userType": "customer" }
```

4. Finish login with the assertion:

```json
{
  "email": "customer@example.com",
  "userType": "customer",
  "credentialId": "base64url-credential-id",
  "clientDataJson": "base64url-client-data",
  "authenticatorData": "base64url-authenticator-data",
  "signature": "base64url-signature",
  "mfaCode": "123456"
}
```

Validation:

- registration requires authenticator proof (`attestationObject`, or `authenticatorData` when
  attestation is not supplied); `rpIdHash`, UP/UV flags and attested credential ID/COSE P-256
  public key are parsed and matched against the request, and supported attestation statements
  (`none`, `packed`) are verified
- challenge is single-use and expires after 5 minutes
- ceremony type (`webauthn.create` / `webauthn.get`) and origin must match
- ES256 signatures are verified against the stored P-256 SPKI public key before MFA step consumption
- credentials are scoped to the owning user
- when `WEBAUTHN_REQUIRE_UV=true`, the authenticator must assert user verification (UV)
- passkey changes require recent password/MFA re-authentication

Configuration:

```bash
GOOGLE_CLIENT_ID=
WEBAUTHN_RP_ID=localhost
WEBAUTHN_RP_NAME=Ktor E-Commerce
WEBAUTHN_ORIGIN=http://localhost:3000
WEBAUTHN_REQUIRE_UV=false
```

Delete a passkey with a step-up body:

```bash
curl -X DELETE 'http://localhost:8080/api/v1/auth/passkeys/<id>' \
  -H 'Authorization: Bearer <token>' \
  -H 'Content-Type: application/json' \
  -d '{"password":"current-password"}'
```

Passkey login returns the same access/refresh token pair as password login. When the account has
TOTP MFA enabled, `mfaCode` (or a recovery code) is required and shares the same failure lockout as
password login. The authenticator RP-ID hash, user-presence/user-verification flags and signature
counter are validated, and the assertion is verified before the MFA step is consumed; a counter
regression is rejected. Unknown emails receive a synthetic challenge with an empty
`allowCredentials` list to avoid account enumeration (login remains email-first).

---

## Administrative Auth Endpoints

### Administrative Auth Endpoints Table

| Method | Endpoint | Description | Authentication Required |
|--------|----------|-------------|------------------------|
| <span class="method-badge put">PUT</span> | `/api/v1/admin/auth/{userId}/change-user-type` | Change user's account type | Yes (Admin + `user:manage`) |
| <span class="method-badge put">PUT</span> | `/api/v1/admin/auth/{userId}/deactivate` | Deactivate user account | Yes (Admin + `user:manage`) |
| <span class="method-badge put">PUT</span> | `/api/v1/admin/auth/{userId}/activate` | Activate user account | Yes (Admin + `user:manage`) |

---

### 16. Start passkey login

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/passkeys/login/options</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/auth/passkeys/login/options' \
  -H 'accept: application/json' \
  -H 'Content-Type: application/json' \
  -d '{
  "email": "jane@example.com",
  "userType": "CUSTOMER"
}'
```

#### Response

```json
{
  "challenge": "string",
  "rpId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "timeout": 1,
  "allowCredentials": [
    {
      "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "type": "CUSTOMER",
      "transports": [
        "string"
      ]
    }
  ],
  "userVerification": "string"
}
```

---

### 17. Finish passkey login

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/passkeys/login</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/auth/passkeys/login' \
  -H 'accept: application/json' \
  -H 'Content-Type: application/json' \
  -d '{
  "email": "jane@example.com",
  "userType": "CUSTOMER",
  "credentialId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "clientDataJson": "string",
  "authenticatorData": "string",
  "signature": "string",
  "mfaCode": "SAVE10"
}'
```

#### Response

```json
{
  "user": {
    "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
    "email": "jane@example.com",
    "isVerified": true,
    "userType": "CUSTOMER",
    "isActive": true,
    "mfaEnabled": false,
    "createdAt": "2024-05-06T12:00:00",
    "updatedAt": "2024-05-06T12:00:00"
  },
  "accessToken": "token-value",
  "refreshToken": "token-value",
  "expiresIn": 1,
  "tokenType": "CUSTOMER"
}
```

---

### 18. List my passkeys

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/auth/passkeys</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/auth/passkeys' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <access_token>'
```

#### Response

```json
[
  {
    "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
    "credentialId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
    "name": "Example",
    "transports": "string",
    "signCount": 1,
    "createdAt": "2024-05-06T12:00:00",
    "lastUsedAt": "2024-05-06T12:00:00"
  }
]
```

---

### 19. Start passkey registration

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/passkeys/register/options</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/auth/passkeys/register/options' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <access_token>'
```

#### Response

```json
{
  "challenge": "string",
  "rpId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "rpName": "string",
  "userId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "userName": "string",
  "userDisplayName": "string",
  "timeout": 1,
  "excludeCredentials": [
    {
      "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "type": "CUSTOMER",
      "transports": [
        "string"
      ]
    }
  ],
  "userVerification": "string"
}
```

---

### 20. Finish passkey registration

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/auth/passkeys/register</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/auth/passkeys/register' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <access_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "credentialId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "clientDataJson": "string",
  "publicKey": "string",
  "name": "Example",
  "transports": [
    "string"
  ],
  "password": "string",
  "mfaCode": "SAVE10"
}'
```

#### Response

```json
{
  "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "credentialId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "name": "Example",
  "transports": "string",
  "signCount": 1,
  "createdAt": "2024-05-06T12:00:00",
  "lastUsedAt": "2024-05-06T12:00:00"
}
```

---

### 21. Delete a passkey

<div class="endpoint-header">
  <span class="method-badge delete">DELETE</span>
  <span class="endpoint-path">/api/v1/auth/passkeys/{id}</span>
</div>

```bash
curl -X 'DELETE' \
  'http://localhost:8080/api/v1/auth/passkeys/6c5078d3-f8e3-4c88-9afe-48b5423c664f' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <access_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "password": "string",
  "mfaCode": "SAVE10"
}'
```

#### Response

```json
{
  "message": "Operation completed"
}
```

---

### 22. Admin: search users

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/users</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/users?page=1&perPage=20&userType=CUSTOMER&active=true&query=phone' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "data": [
    {
      "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "email": "jane@example.com",
      "userType": "CUSTOMER",
      "isVerified": true,
      "isActive": true,
      "mfaEnabled": false,
      "isGuest": false,
      "createdAt": "2024-05-06T12:00:00"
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

### 23. Admin: user detail

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/users/{id}</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/users/6c5078d3-f8e3-4c88-9afe-48b5423c664f' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "user": {
    "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
    "email": "jane@example.com",
    "userType": "CUSTOMER",
    "isVerified": true,
    "isActive": true,
    "mfaEnabled": false,
    "isGuest": false,
    "createdAt": "2024-05-06T12:00:00"
  },
  "sellerId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "shopId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "shopStatus": "PENDING",
  "kycStatus": "NOT_SUBMITTED",
  "orderCount": 1
}
```

---

### 24. Admin: activate a user

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/admin/users/{id}/activate</span>
</div>

```bash
curl -X 'PUT' \
  'http://localhost:8080/api/v1/admin/users/6c5078d3-f8e3-4c88-9afe-48b5423c664f/activate' \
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

### 25. Admin: deactivate a user

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/admin/users/{id}/deactivate</span>
</div>

```bash
curl -X 'PUT' \
  'http://localhost:8080/api/v1/admin/users/6c5078d3-f8e3-4c88-9afe-48b5423c664f/deactivate' \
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

### 26. Admin: inspect login/OTP lockouts

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/users/{id}/login-attempts</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/users/6c5078d3-f8e3-4c88-9afe-48b5423c664f/login-attempts' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
[
  {
    "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
    "email": "jane@example.com",
    "userType": "CUSTOMER",
    "ipAddress": "123 Main St",
    "attemptCount": 1,
    "lockedUntil": "2024-05-06T12:00:00",
    "isLocked": true
  }
]
```

---

### 27. Admin: change a user's role

<div class="endpoint-header">
  <span class="method-badge put">PUT</span>
  <span class="endpoint-path">/api/v1/admin/users/{id}/type</span>
</div>

```bash
curl -X 'PUT' \
  'http://localhost:8080/api/v1/admin/users/6c5078d3-f8e3-4c88-9afe-48b5423c664f/type' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "userType": "CUSTOMER"
}'
```

#### Response

```json
{
  "message": "Operation completed"
}
```

---

### 28. Admin: clear login and OTP lockouts

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/users/{id}/unlock</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/admin/users/6c5078d3-f8e3-4c88-9afe-48b5423c664f/unlock' \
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

### 29. List API keys

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/api-keys</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/api-keys' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <access_token>'
```

#### Response

```json
[
  {
    "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
    "name": "Example",
    "prefix": "string",
    "scopes": [
      "string"
    ],
    "isActive": true,
    "lastUsedAt": "2024-05-06T12:00:00",
    "expiresAt": "2024-05-06T12:00:00",
    "createdAt": "2024-05-06T12:00:00"
  }
]
```

---

### 30. Create API key

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/api-keys</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/api-keys' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <access_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "name": "Example",
  "scopes": [
    "string"
  ],
  "expiresAt": "2024-05-06T12:00:00"
}'
```

#### Response

```json
{
  "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "name": "Example",
  "prefix": "string",
  "scopes": [
    "string"
  ],
  "key": "pending-orders",
  "createdAt": "2024-05-06T12:00:00"
}
```

---

### 31. Revoke API key

<div class="endpoint-header">
  <span class="method-badge delete">DELETE</span>
  <span class="endpoint-path">/api/v1/api-keys/{id}</span>
</div>

```bash
curl -X 'DELETE' \
  'http://localhost:8080/api/v1/api-keys/6c5078d3-f8e3-4c88-9afe-48b5423c664f' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <access_token>'
```

#### Response

```json
{
  "message": "Operation completed"
}
```

---

## Error Handling

This API follows industry-standard error handling patterns (Stripe, GitHub, OpenAI):

### Success Responses
- **HTTP status code indicates success** (200, 201, 204)
- **Response body contains data directly** (no wrapper object)
- No `isSuccess` or `statusCode` fields needed

### Error Responses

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
    {"field": "password", "message": "Password must be at least 8 characters with uppercase, lowercase, digit, and special character"}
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
| `429` | Too Many Requests | `"Rate limit exceeded. Try again later."` |
| `500` | Internal Server Error | `"Internal server error"` |

All error messages are centralized and consistent across all endpoints.

---

## Security Features

### Rate Limiting
Auth/security endpoints are rate-limited per zone (defaults, configurable via `RATE_LIMIT_*`):
auth endpoints (`5/10m`), OTP verification/registration (`10/10m`), refresh-token (`10/10m`),
ordinary writes (`30/1m`), search (`60/1m`), and admin writes (`100/1m`). Exceeding a limit returns
`429 Too Many Requests`.

### Account Lockout
After **5 consecutive failed login attempts per account** (and per IP), the account is locked for
**30 minutes**. Failed MFA/recovery-code attempts count toward the same lockout across password,
Google social login and passkey login. Login responses include the remaining attempts count until
the lockout is triggered. Timed-out locks decay and reset rather than staying saturated.

### Password Strength
All passwords must meet the following criteria:
- Minimum 8 characters
- At least one uppercase letter
- At least one lowercase letter
- At least one digit
- At least one special character

### Multi-Factor Authentication (TOTP)
- RFC 6238 TOTP with SHA-1, 6 digits and a 30-second period
- One time step of clock drift is accepted in either direction
- The secret is stored AES-GCM encrypted with key-id versioning (`MFA_ENCRYPTION_KEY`, optional
  `MFA_ENCRYPTION_KEY_ID` and `MFA_ENCRYPTION_PREVIOUS_KEYS` for rotation); when no dedicated key is
  configured a warning is logged and a fallback is derived from `JWT_SECRET`
- `mfa/setup`, `mfa/enable` and `mfa/disable` require the current password for step-up
- A TOTP time step can only be used once, enforced atomically at login/social/passkey/re-auth
- When MFA is enabled, login must include `mfaCode` (6-digit TOTP or a single-use recovery code)
- Missing code returns `401 MFA_REQUIRED`; an incorrect code returns `401 INVALID_MFA_CODE`
- Failed MFA attempts count toward the same 5-attempt lockout as bad passwords
- Enabling MFA returns one-time recovery codes; `POST /api/v1/auth/mfa/recovery-codes` regenerates
  them after password step-up. Administrators can reset a user's MFA via
  `POST /api/v1/admin/users/{id}/mfa/reset`, which revokes that user's sessions and API keys.

### Refresh Token Security
- Refresh tokens are hashed before storage (SHA-256)
- Tokens expire after 7 days
- Each refresh rotates the token within a session family; reusing an already-rotated token revokes
  only that family. Explicitly revoked tokens (logout) are rejected without killing sibling
  sessions.
- Refresh reuse detection commits its revocation before returning `401`
- Logout with a `refreshToken` revokes that user's matching refresh token only (and the current
  access token is blacklisted); logout without a body is logout-all: every refresh token is revoked
  and `tokenVersion` is bumped so all access tokens are rejected. Machine API keys are not
  deactivated by logout-all.
- Access-token blacklist rows are purged after expiry and inserted conflict-safely.

## Administrative User Management Guidelines

### Role Management
- Admin endpoints require both an `ADMIN` account and the relevant permission.
- User type changes update the linked platform role assignment in the same transaction and revoke existing sessions/API keys.
- Deactivated users cannot log in but their data remains intact.
- Activation restores account access; roles remain assigned.
- Role and permission management lives under `/api/v1/admin/rbac/*`; see [RBAC](rbac.md).

### Security Considerations
- Changing user types should be done carefully to maintain system security
- Deactivation should be used for temporary account suspension
- Regular monitoring of user type changes helps maintain security

## API Keys

API keys are scoped to a subset of the owner's **effective permissions** and are shown once at creation. Send them as `Authorization: Bearer ek_...`.

| Method | Endpoint | Description |
|---|---|---|
| <span class="method-badge get">GET</span> | `/api/v1/api-keys` | List your API keys (metadata only) |
| <span class="method-badge post">POST</span> | `/api/v1/api-keys` | Create a key (`name`, optional `scopes`, `expiresAt`) |
| <span class="method-badge delete">DELETE</span> | `/api/v1/api-keys/{id}` | Revoke a key |

Scopes accept permission codes (`order:manage`, `inventory:manage`) or legacy enum names
(`ORDER_MANAGE`, `INVENTORY_MANAGE`). Keys are re-checked against the owner's current effective
permissions at authentication, so a role change narrows an existing key.

Feature flags require `feature_flag:manage`; see [RBAC](rbac.md).
