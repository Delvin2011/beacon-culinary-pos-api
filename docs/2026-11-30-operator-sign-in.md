# Operator sign-in to the vendor portal (T3-1)

OptimumSCS operators sign in to the vendor portal with their Microsoft work accounts (Microsoft Entra ID, OpenID
Connect). This slice is sign-in, access control and the audit log only; customer management is T3-2
(`docs/2026-12-01-customer-management.md`), the portal's screens T3-3.

Code: `src/main/java/com/optimumscs/pos/portal/`. Tests: `src/test/java/com/optimumscs/pos/portal/`.

## 1. The flow

```
Browser                             Backend (the portal's security chain)            Entra ID (OptimumSCS tenant)
  │ GET /api/portal/oauth2/authorization/entra
  │ ──────────────────────────────────▶ a portal session; state, nonce and the PKCE verifier kept in it
  │ ◀── 302 …/oauth2/v2.0/authorize?client_id…&code_challenge…&state…&nonce…
  │ ───────────────────────────────────────────────────────────────────────────▶ sign-in and MFA (Entra's policy)
  │ ◀──────────────────────────────────────────── 302 /api/portal/login/oauth2/code/entra?code…&state…
  │ ──────────────────────────────────▶ state checked; the code swapped for tokens (with the verifier and the
  │                                     client secret); the ID token checked: signature, issuer = our tenant,
  │                                     audience, nonce, expiry; the "Operator" app role required
  │ ◀── 302 https://admin.pos.localhost/            (or the not-authorised page)
  │ GET /api/portal/me, /api/portal/audit (the session cookie); writes also send X-XSRF-TOKEN
```

- **Spring Security's own OAuth2/OIDC login**, `spring-boot-starter-oauth2-client`: no token parsing of our own and no
  other identity library. Authorization code with **PKCE**; the backend is a **confidential client** (it proves itself
  with the client secret when it swaps the code).
- **One tenant.** The app registration accepts only OptimumSCS's own directory, and the backend requires the ID
  token's `iss` to be exactly `https://login.microsoftonline.com/<tenant-id>/v2.0`: a token from any other tenant is
  refused.
- **The Operator app role.** The token's `roles` claim must hold `Operator`; then the operator has `ROLE_OPERATOR`.
  Signed in without it: the frontend's page `https://admin.pos.localhost/portal/not-authorised`, nothing else, and an
  audit row (a token from another tenant lands there too). An account not assigned to the app
  is turned away by Entra itself (`error=access_denied`), which lands on the same page and is audited too.
- **MFA is Entra's job,** not ours: security defaults or a Conditional Access policy that requires MFA for this app
  (section 3). The backend never sees a password or a second factor.
- **No portal screens yet (T3-3).** After sign-in the browser goes to `https://admin.pos.localhost/`, where today's
  frontend shows its "not set up" page; `/api/portal/me` shows who is signed in.

## 2. Where the portal lives

| | Local stack | Azure (later) |
|---|---|---|
| Address | `https://admin.pos.localhost` | `https://admin.pos.optimumscs.com` |
| Portal API | `/api/portal/**` (the gateway removes `/api`; the backend sees `/portal/**`) | the same |

- `app.portal.hosts` lists the portal's address(es). There, `CustomerResolutionFilter` sets **no customer**, and only
  `/portal` and `/portal/**` answer (the API and the sign-in endpoints); everything else, `/health` included, is 404
  with an empty body. At a customer's address (or an unknown one), `/portal/**` is 404 with an empty body
  (`docs/2026-11-25-customer-from-address.md`, section 3).
- The portal has a **security chain of its own** (`PortalSecurityConfig`), ahead of the customer chain, for the
  requests the filter marked as the portal's. The customer chain never sees them, and the portal chain never reads a
  customer's token: a customer's token at the portal is just "not signed in" (401).
- Caddy needs no change: its `*.pos.localhost` site routes `admin.pos.localhost` like every customer address.
- **Reserved names:** no customer can have a name in `CustomerNames.RESERVED` (the one list; `admin` among them), so
  no customer's address can be the portal's. The platform database refuses the same names
  (`CK_tenants_slug_not_reserved`, platform V5 and V6; `PlatformMigrationIntegrationTests` tries each), and the stack's
  scripts keep them in their own list (`_common.ps1`; `devstack.tests.ps1` checks it has every one).

## 3. The Entra setup it expects

Once per environment, in the Microsoft Entra admin center (an administrator of the OptimumSCS tenant):

1. **App registrations → New registration.** Name: `OptimumSCS POS portal (local)` (Azure: a second registration,
   `… (production)`). Supported account types: **Accounts in this organizational directory only**. Redirect URI:
   platform **Web**, `https://admin.pos.localhost/api/portal/login/oauth2/code/entra`.
2. **Authentication:** add a second **Web redirect URI**, `https://admin.pos.localhost/portal/sign-in`, the portal's
   sign-in page, where sign-out returns (Entra only returns to a registered address; it goes in the redirect URI list,
   not in "Front-channel logout URL", which is for Entra telling the app about sign-outs elsewhere). With `HTTPS_PORT` other than 443, both carry the port:
   `https://admin.pos.localhost:<port>/…`.
3. **Certificates & secrets → New client secret.** Copy the value once, into `devstack/stack.env` as
   `SECRET_PORTAL_ENTRA_CLIENT_SECRET` (Azure: Key Vault, T1-0b). Nowhere else: not a ticket, a chat or a file in git.
   Note its expiry date; a new secret goes in the same place.
4. **App roles → Create app role:** display name `Operator`, value `Operator`, allowed member types Users/Groups.
5. **Token configuration → Add optional claim → ID:** `email` and `auth_time` (the recent-sign-in check needs
   `auth_time`; without it, every risky action asks for a fresh sign-in).
6. **Enterprise applications → this app → Properties:** **Assignment required? = Yes.** Then **Users and groups →
   Add user/group:** each operator, role **Operator**.
7. **MFA:** security defaults on for the tenant, or a Conditional Access policy requiring MFA for this app.
8. From the registration's **Overview**: the **Directory (tenant) ID** and the **Application (client) ID** for the
   settings below.

**Adding an operator:** step 6 (assign the user with the Operator role). **Removing one:** remove the assignment (or
the role); their next sign-in is refused. A session already open ends within 30 minutes idle and 8 hours at most
(section 5); to end it at once, restart the backend (sessions are in its memory).

## 4. Settings

| Setting | Environment variable | Local stack (`stack.env`) | Notes |
|---|---|---|---|
| `app.portal.enabled` | `APP_PORTAL_ENABLED` | `PORTAL_ENABLED=true` | Off by default: no portal, no Entra settings needed |
| `app.portal.hosts` | `APP_PORTAL_HOSTS` | (compose: `admin.pos.localhost`) | |
| `app.portal.base-url` | `APP_PORTAL_BASEURL` | (compose: `https://admin.pos.localhost` and the port) | https, no path: the redirect address, the sign-out return and the only CORS origin |
| `app.portal.entra.tenant-id` | `APP_PORTAL_ENTRA_TENANTID` | `PORTAL_ENTRA_TENANT_ID` | Directory (tenant) ID |
| `app.portal.entra.client-id` | `APP_PORTAL_ENTRA_CLIENTID` | `PORTAL_ENTRA_CLIENT_ID` | Application (client) ID |
| the client secret | `SECRET_PORTAL_ENTRA_CLIENT_SECRET` | `SECRET_PORTAL_ENTRA_CLIENT_SECRET` | Read through `SecretResolver` as `portal-entra-client-secret`; never a Spring setting, never logged |
| `app.portal.session.idle-timeout`, `max-age` | | | 30 min, 8 h |
| `app.portal.recent-sign-in` | | | 10 min |

With the portal on, the backend refuses to start if a setting or the secret is missing, naming the setting, never a
value. The Entra endpoints are worked out from the tenant id (no metadata download at start-up).

## 5. The operator session

- **In the backend's memory,** the only sessions the backend has (the customer API stays stateless).
- **Cookie `POS_PORTAL`:** host-only (no Domain), `Secure`, `HttpOnly`, `SameSite=Lax`, `Path=/api/portal`. The
  browser never sends it to a customer's address; even if it were sent, the customer chain reads no session.
- **Idle 30 minutes, maximum 8 hours** from sign-in (`PortalSessionLimits`): past either, the session ends and the
  request is answered 401. Sign-in changes the session id.
- **CSRF on writes:** the `XSRF-TOKEN` cookie (host-only, `Secure`, readable by the portal's pages, `Path=/`, as
  Spring's standard cookie token repository) is set on the first `GET /api/portal/me`; every POST, PUT, PATCH and
  DELETE sends its value as the `X-XSRF-TOKEN` header or a form's `_csrf` field.
- **CORS:** only the portal's own origin. Customer sites are on the same site (`pos.localhost`), so they must not be
  able to read portal answers.
- **Sign-out:** a form `POST /api/portal/logout` with the `_csrf` field (or the header) ends the session, then goes
  through Entra's sign-out and back to the portal's sign-in page, `https://admin.pos.localhost/portal/sign-in`. With
  no session, it goes straight to that page.
- **Recent sign-in (for T3-2):** `RecentSignIn.require(operator)` passes when the operator entered their credentials
  at Entra within 10 minutes (the ID token's `auth_time`); otherwise 401
  `{"error":"Sign in again to do this.","code":"RECENT_SIGN_IN_REQUIRED","details":{"signInUrl":"/api/portal/oauth2/authorization/entra?fresh=true"}}`.
  `?fresh=true` sends `prompt=login`, so Entra asks for the credentials (and MFA, per its policy) again.
- **Back to the same page:** when the refused request came from one of the portal's pages (its `Referer` is at the
  portal's own address), `signInUrl` also carries that page, `&returnTo=%2Fportal%2Fcustomers%2Fabc`, and after the
  sign-in the operator lands back there. Only a relative path starting with `/portal/` and holding nothing but letters,
  digits, `-`, `_` and single slashes is accepted (no scheme, host, `//`, backslash, dot segment, `%` or query);
  anything else lands on the customer list, `/portal` (`PortalReturnPath`, checked when the sign-in starts and again
  when it ends). A sign-in without `returnTo` lands on `/` as before.
- **Restarts and replicas:** a backend restart signs every operator out. In Azure the backend must run as one
  replica, or with sticky sessions, until sessions are stored elsewhere (T1-0b).

## 6. The audit log

`operator_audit` in the platform database (platform migration `V4`), written by `OperatorAudit`:

| Column | Holds |
|---|---|
| `occurred_at` | UTC |
| `operator_object_id`, `operator_name`, `operator_email` | Entra's object id, name and email as the ID token had them; NULL when the sign-in failed before Entra proved an identity |
| `action` | `SIGN_IN`, `SIGN_IN_REFUSED`, `SIGN_IN_FAILED`, `SIGN_OUT`; T3-2: one per portal write (`CUSTOMER_CREATE`, `CUSTOMER_SUSPEND`, `CUSTOMER_REACTIVATE`, `CUSTOMER_ARCHIVE`, `CUSTOMER_UPDATE_DATABASE`, `CUSTOMER_RETRY`, `FIRST_ADMIN_INVITE`), refusals included |
| `target` | What the action was on (a customer's slug, T3-2) |
| `result` | `SUCCEEDED`, `REFUSED`, `FAILED` |
| `reason` | A fixed code, never a message: `NO_OPERATOR_ROLE`, or the OAuth2 error code (`ACCESS_DENIED`, `INVALID_ID_TOKEN`, …) |
| `request_id` | The request's id, as in its log line |
| `detail` | T3-2 (V6): the operator's own reason for a suspend or an archive; never a secret |

Never a secret, a token, an authorisation code or a cookie. `GET /api/portal/audit?page=0&size=50` (operators only)
answers `{items, page, size, hasMore}`, newest first, `size` 1 to 100. There is no operator table: Entra's app-role
assignments are the list of operators. Keeping rows for a set time is a later decision.

## 7. The API

| Request | Answer |
|---|---|
| `GET /api/portal/oauth2/authorization/entra[?fresh=true][&returnTo=/portal/…]` | 302 to Entra (the sign-in starts) |
| `GET /api/portal/login/oauth2/code/entra` | Entra's return: 302 to `/` (or to the `returnTo` page, else `/portal`: section 5), or to the frontend's `/portal/not-authorised` |
| `GET /api/portal/me` | `{name, email, baseDomain}`; sets `XSRF-TOKEN`. `baseDomain` is `app.customers.base-domain` (`pos.localhost`; in Azure `pos.optimumscs.com`), where new customers' addresses go, for the portal's address preview |
| `GET /api/portal/audit` | The audit page (section 6) |
| `POST /api/portal/logout` | Ends the session; 302 to Entra's sign-out, then `/portal/sign-in` |
| `/api/portal/customers…` | T3-2's customer management: `docs/2026-12-01-customer-management.md`, section 1 |

Not signed in: 401 with an empty body (never a redirect). Signed in without the role: there is no session.

## 8. On the local stack

1. Set up the app registration (section 3).
2. In `devstack/stack.env`: `PORTAL_ENABLED=true`, `PORTAL_ENTRA_TENANT_ID`, `PORTAL_ENTRA_CLIENT_ID`,
   `SECRET_PORTAL_ENTRA_CLIENT_SECRET`.
3. Hosts file: add `admin.pos.localhost` to the `127.0.0.1` line (`docs/2026-11-23-local-stack.md`, first-time set-up).
4. `up.ps1`; `status.ps1` then checks the name resolves and that `https://admin.pos.localhost/api/portal/me` answers
   401 (the portal, signed out).
5. Open `https://admin.pos.localhost/api/portal/oauth2/authorization/entra`, sign in (with MFA). Then open
   `https://admin.pos.localhost/api/portal/me`: your name and email.
6. In a private window, sign in with an account that isn't assigned: the not-authorised page.
7. `https://admin.pos.localhost/api/portal/audit` lists both.

## 9. What changes for Azure (T1-0b)

- A second app registration for `https://admin.pos.optimumscs.com` (its own redirect URIs, secret and assignments).
- The client secret in Key Vault as `portal-entra-client-secret`, the same name `SecretResolver` reads today.
- `APP_PORTAL_ENABLED=true`, `APP_PORTAL_HOSTS=admin.pos.optimumscs.com`,
  `APP_PORTAL_BASEURL=https://admin.pos.optimumscs.com`, the tenant and client ids, `COOKIE_PATHPREFIX=/api`.
- One backend replica (or sticky sessions) until operator sessions are stored outside the backend.

## 10. Tests

No real Entra: `MockEntra` is a local stand-in for Entra's token and key endpoints (the JDK's HTTP server, ID tokens
signed with a test key), so `PortalSignInIntegrationTests` runs the real flow end to end: an operator reaches
`/portal/me`; without the role, from another tenant and refused by Entra, each is refused and audited; the portal and
the customers kept apart both ways; the idle and maximum limits; CSRF; sign-out; the audit page; and no client secret,
code or token in any audit row or log line. `RecentSignInTest` covers the recent-sign-in helper,
`OperatorAuditIntegrationTests` the audit log, `CustomerResolutionFilterTest` the portal's address.
