# Demo Shop (sample app)

A store app whose sensitive changes are approved inside the app with the
Touchque Mobile SDK, in the shop's brand: the customer turns approvals on for
the phone, then confirms a new delivery address with BiometricPrompt.

> **Use a separate test workspace.** The demo backend's sign-in takes any e-mail
> address and nothing else, so anyone who can reach it can ask enrollment tokens
> and approvals. Run it with an API key of a Touchque workspace that has no real
> users, and keep it on your computer: it listens on 127.0.0.1 unless you set
> `HOST`.

## What it needs

- A Touchque workspace for testing, with the Mobile SDK enabled, and an API key
  of it ([Touchque dashboard](https://dashboard.touchque.com) → 2FA API → API
  keys). The key stays in the backend; the app never holds it.
- Node.js 22 or later for the backend, [`backend/server.mjs`](https://github.com/Touchque/touchque-android/blob/main/example/backend/server.mjs):
  one file, nothing to install. It creates the action types it asks approvals
  for (`DEMO_SHOP_CHANGE_ADDRESS`, `DEMO_SHOP_PAYMENT`) in the workspace on the
  first approval.
- An emulator or a phone with a screen lock, and JDK 17 or later with the
  Android SDK (platform 36) to build the app.

## Run it

1. Start the backend on your computer:

   ```bash
   TQ_API_KEY=<API key> TQ_API_SECRET=<its secret> node example/backend/server.mjs
   ```

   It prints the address it listens on (`http://127.0.0.1:4600` by default).
2. Build and install the app, pointed at the backend:

   ```bash
   ./gradlew :example:installDebug -PdemoShopBackendUrl=http://10.0.2.2:4600
   ```

   `10.0.2.2` is the emulator's address for your computer. On a phone over USB,
   run `adb reverse tcp:4600 tcp:4600` and use `http://localhost:4600`. Any other
   address must be `https://` (see [Reaching it from a phone](#reaching-it-from-a-phone)).
3. Sign in with any e-mail address, tap **Approve sensitive changes in this
   app**, then change the delivery address: the approval opens in the app. The
   address change asks for number matching; the shop shows the number to type.

   Both demo action types are critical, and Touchque refuses a critical
   approval from an emulator ("This phone cannot approve critical actions:
   emulator"). A critical approval needs a real phone. To try the whole flow on
   an emulator, start the backend with `DEMO_NONCRITICAL=1`; it makes both types
   non-critical, for emulator tries only.

`-PtouchqueApiUrl=…` points the SDK at another Touchque API address (default
`https://api.touchque.com`). Both properties can also go in
`~/.gradle/gradle.properties`. A release build accepts only `https://`
addresses; a debug build also plain `http://` to your computer (`10.0.2.2`,
`localhost`, `127.0.0.1`), which is what `src/debug` allows.

When another phone already approves for the customer, the backend answers 409
`already_enrolled` and the app asks "Another phone approves for you. Move
approvals to this phone?". Only after a yes does it ask for `replace: true`,
which makes this phone the approver and stops the other one. A production app
checks the customer again first (a fresh sign-in or a step-up); the demo
backend accepts `replace` only within 5 minutes of the sign-in.

The app calls the backend's first four routes (below): `POST /demo/session`,
`POST /demo/mobile/enroll`, `POST /demo/address` and
`GET /demo/requests/{requestId}`. The Touchque server SDKs make the partner
calls behind them for a real backend; see <https://support.touchque.com/docs>.

The sections below describe the backend, [`backend/server.mjs`](https://github.com/Touchque/touchque-android/blob/main/example/backend/server.mjs).

## Environment

| Variable | Required | Default | What it is |
|---|---|---|---|
| `TQ_API_KEY` | yes | | An API key of your test workspace: [Touchque dashboard](https://dashboard.touchque.com) → 2FA API → API keys. |
| `TQ_API_SECRET` | yes | | That key's secret, shown once when the key is made. |
| `TQ_WEBHOOK_SECRET` | for webhooks | | The workspace's webhook signing secret: **Signing secret** under 2FA API → Webhooks (owners and admins can reveal it). It is not the API key's secret. Without it, the backend refuses every webhook (503). |
| `TQ_API_URL` | no | `https://api.touchque.com` | The Touchque API. https only; plain http only for a loopback address. |
| `HOST` | no | `127.0.0.1` | The address it listens on. Any address that is not a loopback address prints a warning: use `0.0.0.0` only on a network you trust. |
| `PORT` | no | `4600` | The port it listens on. |
| `DEMO_NONCRITICAL` | no | | `1` makes both demo action types non-critical, for tries on a simulator or emulator only: Touchque refuses critical approvals from those ("This phone cannot approve critical actions: emulator"). Touchque then asks for a number only when the workspace's policy or its risk checks ask for one. A critical approval needs a real phone. |

## Routes

The example apps call the first four. Requests and answers are JSON; after
sign-in, send `Authorization: Bearer <session>`.

| Route | Request | Answer | What the backend does |
|---|---|---|---|
| `POST /demo/session` | `{ "email" }` | `200 { "session", "email" }` | The shop's own sign-in. A demo: any e-mail address, nothing else. |
| `POST /demo/mobile/enroll` | `{ "replace"?: true }` | `201 { "enrollmentToken", "expiresAt" }` | `POST /mobile/enrollments` for the signed-in customer: a one-time token the app hands to the SDK's enroll. `409 already_enrolled` when another phone approves for the customer; `replace: true` is taken only within 5 minutes of the sign-in (else `403 sign_in_again`). |
| `POST /demo/address` | `{ "address" }` (1 to 120 characters) | `200 { "requestId", "number" }` | `POST /login/request` with the action type `DEMO_SHOP_CHANGE_ADDRESS` and the detail "New delivery address". `number` is the number to show for number matching, or `null`. |
| `GET /demo/requests/{requestId}` | | `200 { "requestId", "status" }` | `GET /login/status/{requestId}`, for a request this backend asked for the signed-in customer. `status`: `PENDING`, `CONFIRMED`, `REJECTED`, `EXPIRED`. |
| `GET /demo/mobile/devices` | | `200 { "devices": [{ "deviceId", "platform", "status", "enrolledAt", "lastSeenAt" }] }` | `GET /mobile/devices?externalUsername=...`: the phones that approve for the signed-in customer (a signed call with a query string). |
| `GET /` | | the shop's web page | A checkout: sign in with an e-mail address, pay, approve in the app. |
| `POST /demo/web/checkout` | `{}` | `200 { "requestId", "number" }` | `POST /login/request` with the action type `DEMO_SHOP_PAYMENT` (merchant, amount, items) for the signed-in customer. |
| `POST /webhooks/touchque` | a Touchque webhook | `200 { "ok": true }` | Checks the signature, the time and the `jti`, then logs the event. `401` when it is not from Touchque or is too old, `503` without `TQ_WEBHOOK_SECRET`. |

The demo signs its Touchque calls itself (HMAC-SHA256 over
`METHOD:PATH_WITH_QUERY:TIMESTAMP:NONCE:SHA256(BODY)`) so that it needs nothing
installed. A real backend uses a Touchque server SDK, which signs for it; the
enrollment token is `createEnrollment` (Node, PHP, Java), `create_enrollment`
(Python, Ruby), `Mobile.CreateEnrollment` (Go) or `Mobile.CreateEnrollmentAsync`
(.NET).

The backend's own errors are `{ "code", "error" }`:

| Status | `code` | When |
|---|---|---|
| 400 | `invalid_json`, `invalid_email`, `invalid_address` | The body is not what the route takes. |
| 401 | `not_signed_in` | No session, or an unknown or expired one. Sessions last 12 hours and live in memory: a restart signs everyone out. |
| 403 | `sign_in_again` | `replace: true` more than 5 minutes after the sign-in. |
| 404 | `not_found` | No such route, or not a request of this customer (also after a restart). |
| 413 | `body_too_large` | A body over 64 KB. |
| 415 | `unsupported_media_type` | A POST without `Content-Type: application/json`. |
| 429 | `rate_limited` | More than 10 approvals for one customer, or 30 from one network address, in 10 minutes. `Retry-After` says when to try again. |
| 500 | `internal_error` | The backend failed; its log says where. |
| 502 | `touchque_unavailable` | Touchque could not be reached, or refused the shop's own API key; the log says why. |

Touchque's refusals about the customer are passed on with Touchque's status and
its `code`, `error` and `message`, for example:

- `403` with `error` `feature_off`, `feature_not_in_plan` or `feature_read_only`:
  the Mobile SDK is not on for the workspace (`feature_off` while Touchque has
  not made it available). The example apps then say that approving in the app
  is not available yet.
- `409` `already_enrolled`: another phone approves for the customer. The
  example apps ask "Another phone approves for you. Move approvals to this
  phone?" and only then send `replace: true`.
- `409` `account_frozen`: the customer reported a request as not theirs;
  `replace: true` after checking who they are.
- `404` `device_not_linked`: no phone approves for the customer yet.
- `403` `blocked`, `423` `frozen`, `429` `rate_limited`: Touchque refused this
  approval.

## Safety

- **Its own customers only.** Every customer is `demo-shop:<e-mail>` at Touchque
  (the `externalUsername` of every call), so the demo cannot act on another user
  of the workspace. Its action types are `DEMO_SHOP_CHANGE_ADDRESS` and
  `DEMO_SHOP_PAYMENT`, both critical (number matching); the first approval
  creates them in the workspace. Touchque refuses a critical approval from a
  simulator or emulator, so a critical approval needs a real phone;
  `DEMO_NONCRITICAL=1` makes both types non-critical for simulator and emulator
  tries only.
- **Loopback by default.** It listens on 127.0.0.1 unless `HOST` is set, and
  warns when `HOST` is not a loopback address.
- **Moving approvals to a new phone.** `replace: true` makes whoever spends the
  token the customer's approver and stops the old phone. The backend takes it
  only within 5 minutes of the sign-in. A production app checks the customer
  again (a fresh sign-in or a step-up) before it asks Touchque for `replace`.
- **Push limits.** An approval needs a signed-in customer: at most 10 per
  customer and 30 per network address in 10 minutes.
- **Webhooks** are checked over the raw body: the HMAC-SHA256 signature with
  `TQ_WEBHOOK_SECRET` (a timing-safe comparison), the signed `timestamp` within
  300 seconds of now, and each `jti` only once (remembered for 600 seconds).
- **Little to leak.** Bodies over 64 KB are refused, clients get generic errors,
  and the log shows ids and masked addresses (`a***@example.com`), never
  secrets, push tokens or whole e-mail addresses.
- **The customer's address.** The `clientIp` the backend sends to Touchque is the
  address of the connection. Behind a reverse proxy or a tunnel that is the
  proxy's address; a real shop takes the customer's address from the header its
  own proxy sets, never from a header any client can send.

## Reaching it from a phone

`PORT` below is 4600 unless you set it.

- **iOS simulator:** `http://localhost:PORT` (the simulator shares your Mac's
  network).
- **Android emulator:** `http://10.0.2.2:PORT`, the emulator's address for your
  computer's loopback.
- **Android phone on USB:** `adb reverse tcp:PORT tcp:PORT`, then
  `http://localhost:PORT` on the phone. The backend stays on 127.0.0.1.
- **A real phone:** either start the backend with `HOST=0.0.0.0` on a network
  you trust and use your computer's address on that network, or keep the
  default `HOST` and reach it through an https tunnel to 127.0.0.1.

Plain http works only where the app allows it (each example's README says
where); release builds need https.

## Webhooks

The apps work without webhooks: while an app is open, requests reach it over the
SDK's own encrypted connection. To see what Touchque sends (`MOBILE_PUSH` when
a request needs a push, `DEVICE_LINKED`, each decision):

1. Give the backend an https address, for example an https tunnel to
   127.0.0.1: Touchque sends webhooks only to https URLs.
2. In the Touchque dashboard, under 2FA API → Webhooks, set the callback URL to
   `https://<that address>/webhooks/touchque`. A workspace has one webhook URL,
   so this replaces the one it had: one more reason for a separate test
   workspace.
3. On the same page, reveal the **Signing secret** and start the backend with
   it as `TQ_WEBHOOK_SECRET`.

The backend only logs each event. A real shop turns `MOBILE_PUSH` into a
notification with its own APNs or FCM key (its `alert` is a suggested English
text: send your own; the server SDKs' push helper reads the webhook:
`mobilePushFromWebhook` in Node, `mobile_push_from_webhook` in Python,
`MobilePushFromWebhook` in Go, `Mobile::pushFromWebhook` in PHP,
`Mobile.pushFromWebhook` in Java, `Mobile.push_from_webhook` in Ruby,
`Mobile.PushFromWebhook` in .NET), or adds its push key to the workspace's Mobile
SDK settings (the Mobile SDK page of the Touchque dashboard) so that Touchque
sends the push itself.

## End-to-end tests on an emulator

Start the backend with `DEMO_NONCRITICAL=1` for these: Touchque refuses a
critical approval from an emulator.

Debug builds also read launch extras (release builds ignore them):

```bash
adb shell am start -n com.example.demoshop/.MainActivity \
  -e demoBackend <url> -e touchqueURL <url> -e simulateCall active
```

`simulateCall` (`active` or `recent`) simulates a phone call for Vishing Shield.

## Push

The sample has no Firebase project, so requests arrive while the app is open.
A real app wires FCM as the
[SDK's README](https://github.com/Touchque/touchque-android#5-push) shows.

## Backups

The manifest keeps the SDK's data out of backups and device-to-device
transfers (`res/xml/data_extraction_rules.xml` for Android 12 and later,
`res/xml/backup_rules.xml` before): the rules the SDK's README asks of every app.
