# Touchque Mobile SDK for Android

Your own app approves for your users. A bank, a shop, a telecom operator, a
hospital, a game, a loyalty app: the customer confirms a sign-in, a new
delivery address, a payment or an AI agent's request **inside your app**, in
your brand, with BiometricPrompt. They never install another app.

Under the hood your app becomes a Touchque device: the same end-to-end
encrypted connection (X25519 + AES-256-GCM), the same Android Keystore
signature over exactly what was shown, number matching, Vishing Shield
(call-aware), Second Thought, device posture and offline codes as the Touchque
app.

- `com.touchque.sdk.Touchque`: the headless core.
- `com.touchque.sdk.ui`: drop-in Jetpack Compose screens.
- `com.touchque.sdk.bridge.TouchqueBridge`: the string-keyed API that the
  [React Native](https://github.com/Touchque/touchque-react-native) and
  [Flutter](https://github.com/Touchque/touchque-flutter) wrappers use.
  The iOS SDK: [Touchque/touchque-ios](https://github.com/Touchque/touchque-ios).

Documentation: <https://support.touchque.com/docs>

## Requirements

- Android 8.0 (API 26) or later. Approvals are signed by a Keystore key from
  Android 11 (API 30); older phones prove an approval with the device secret
  after BiometricPrompt. Offline codes need Android 12 (API 31).
- `compileSdk` 36 or later, Kotlin 2.1 or later (the SDK is built with Kotlin
  2.2, Java 11 bytecode).
- Your activity is a `FragmentActivity` (`AppCompatActivity` is one):
  BiometricPrompt needs it.
- A screen lock on the phone: BiometricPrompt needs it to approve, and the
  Keystore key is made at enrollment only when there is one (see
  [3. Enrol a signed-in user](#3-enrol-a-signed-in-user)).
- **The Mobile SDK enabled for your Touchque workspace** (see
  [Before you start](#before-you-start-the-mobile-sdk-must-be-enabled)).

The SDK brings OkHttp, Tink, AndroidX (biometric, fragment, lifecycle),
kotlinx-coroutines and Jetpack Compose. Its R8/ProGuard rules ship in the AAR.

## Before you start: the Mobile SDK must be enabled

The Mobile SDK is a feature of your Touchque workspace. Your backend needs a
workspace API key ([Touchque dashboard](https://dashboard.touchque.com) →
2FA API → API keys); the key never goes into the app.

While the feature is not available, Touchque answers with HTTP 403 and
`{ "error": <code>, "feature": "mobile_sdk", "message": … }`:

- **Your backend's calls** (`POST /mobile/enrollments`, `PUT /mobile/settings`,
  `DELETE /mobile/devices/{deviceId}`…) can get any of the three codes below.
- **The SDK's own calls** (`POST /mobile/enroll`, `GET /mobile/me`,
  `POST /mobile/me/unenroll`) get only `feature_off`, while the Mobile SDK is
  switched off on Touchque: `enroll` throws it, and the enrollment check
  (`refreshEnrollment`) leaves the enrollment as it is.

| Code | Meaning | What to do |
|---|---|---|
| `feature_off` | The Mobile SDK is switched off on Touchque's side. | Ask Touchque to enable it ([support.touchque.com](https://support.touchque.com)). |
| `feature_not_in_plan` | It is not in your workspace's plan. | An owner or admin adds it in the Touchque dashboard. |
| `feature_read_only` | It is being turned off: for 14 days reads work and changes are refused, so your backend gets no new enrollment tokens (a token issued before can still be spent). | Check the feature in the Touchque dashboard. |

In the app this is a `TouchqueException` whose `featureRefusal` is set (`OFF`;
`TouchqueFeatureRefusal.of(code)` also reads your backend's answers:
`NOT_IN_PLAN`, `READ_ONLY`). Treat it as "approvals in the app are not
available yet": keep your existing second factor and don't offer the feature.
A refusal never ends an enrollment that is already on the phone.

```kotlin
try {
    Touchque.enroll(token)
} catch (e: TouchqueException) {
    if (e.featureRefusal != null) hideInAppApprovals() else showError(e.message)
}
```

## 1. Install

From Maven Central:

```kotlin
// build.gradle.kts
dependencies {
    implementation("com.touchque:touchque-android:1.0.0")
}
```

Keep the SDK's data out of backups **and** device-to-device transfers. Its
secrets are encrypted with a Keystore key that never leaves the phone: a copy
on another phone can't be decrypted and would only bring stale state (such as
old "Was this you?" questions). From Android 12, `android:allowBackup="false"`
stops cloud backups but not device-to-device transfers, so add both rule files
(or merge their `exclude` lines into yours):

```xml
<!-- AndroidManifest.xml -->
<application
    android:dataExtractionRules="@xml/data_extraction_rules"
    android:fullBackupContent="@xml/backup_rules"
    ...>
```

```xml
<!-- res/xml/data_extraction_rules.xml: Android 12 and later -->
<data-extraction-rules>
    <cloud-backup>
        <exclude domain="sharedpref" path="touchque_sdk.xml" />
        <exclude domain="sharedpref" path="touchque_sdk_coaching.xml" />
        <exclude domain="sharedpref" path="touchque_sdk_second_thought.xml" />
        <exclude domain="sharedpref" path="touchque_sdk_time.xml" />
        <exclude domain="file" path="touchque_sdk_logo" />
    </cloud-backup>
    <device-transfer>
        <!-- the same five exclude lines -->
    </device-transfer>
</data-extraction-rules>
```

```xml
<!-- res/xml/backup_rules.xml: Android 11 and lower -->
<full-backup-content>
    <!-- the same five exclude lines -->
</full-backup-content>
```

The [sample app](https://github.com/Touchque/touchque-android/tree/main/example)
has both files in full.

## 2. Configure once

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Touchque.configure(this, Touchque.Config())   // https://api.touchque.com, TLS root-key pinned
    }
}
```

`baseUrl` must be `https://` (any host). Only a debuggable build may also use
plain `http://`, and only to your computer: `localhost`, `127.0.0.1`, `::1`
(`adb reverse`) or `10.0.2.2` (the emulator). Anything else (another computer
on your network included: use an https tunnel) makes `configure` throw a
`TouchqueException` with code `insecure_base_url`. The scheme and host are
compared without case and lowercased once, in `configure`; the connection uses
`wss://` for `https://` and `ws://` for a debug build's `http://`.

## 3. Enrol a signed-in user

Your **backend** asks Touchque for a one-time token for the user it just
signed in (never put your API key in the app):

```http
POST /mobile/enrollments
{ "externalUsername": "ada@example.com" }
→ 201 { "enrollmentToken": "tqe_…", "expiresAt": "…" }
```

Every Touchque server SDK has this call: `createEnrollment` (Node.js, PHP,
Java; `tq.mobile.createEnrollment({ externalUsername })` in `@touchque/node`),
`create_enrollment` (Python, Ruby), `Mobile.CreateEnrollment` (Go),
`Mobile.CreateEnrollmentAsync` (.NET). The token works once and expires after
10 minutes by default (`ttlSeconds`, 60–86400, or the workspace's
`enrollTtlSeconds`).

The app hands the token over:

```kotlin
lifecycleScope.launch { Touchque.enroll(tokenFromYourBackend) }
```

The SDK creates its Keystore key (Android 11 and later, in StrongBox when there
is one), attests it with Key Attestation when the phone can, and becomes the
user's approver in one call. Sign-out: `Touchque.unenroll()`.

A user who already approves from another phone needs `"replace": true` on the
backend call (409 `already_enrolled` otherwise); so does a user whose approvals
are frozen after a "This wasn't me" (409 `account_frozen`). `replace` makes
whoever spends the token the user's approver and stops the other phone: ask
the user first ("Another phone approves for you. Move approvals to this
phone?"), and check them again (a fresh sign-in or a step-up) before your
backend asks for it.

**Without the Keystore key.** When the key can't be made (Android 10 or older,
no screen lock at that moment, a Keystore error), `enroll` still succeeds:
`TouchqueEnrollment.hardwareKey` is `false`, and for as long as that enrollment
lasts an approval is proved with the device secret after BiometricPrompt, an
HMAC over the request id and the time that does not cover the details. Your
backend sees the same on `GET /mobile/devices/{deviceId}`
(`hardwareKey.registered`). To move such a user to the Keystore key, have them
set a screen lock and enrol again (`unenroll()`, then a new token), or keep
your sensitive actions to users whose enrollment has `hardwareKey`.

## 4. Ask for approvals (backend)

```http
POST /login/request
{ "externalUsername": "ada@example.com", "type": "CHANGE_ADDRESS",
  "details": [{ "label": "New delivery address", "value": "12 Harbour Road, Springfield" }] }
```

Any action type works. Poll `GET /login/status/{id}` or wait for the webhook,
as with the Touchque app.

## 5. Push

Each request needs a push to reach a phone whose app is in the background.
Choose who sends it:

- **Touchque sends it.** Give Touchque your Firebase service account once: on
  the Push tab of the Touchque dashboard's Mobile SDK page (Customer products →
  Mobile SDK), or with `PUT /mobile/settings` and `fcm.serviceAccount` from
  your backend. It is stored sealed and never returned. Touchque then sends the
  FCM message itself: a notification Android shows while your app is in the
  background, plus the `touchque` data.
- **Your backend sends it.** Without a push key, Touchque sends a signed
  `MOBILE_PUSH` webhook for every request to your workspace's webhook URL
  (2FA API → Webhooks), with `pushToken`, `alert` and `data`. Verify the
  signature, then send `data` unchanged in an FCM message to `pushToken`. The
  `alert` is only a suggested English text: send your own notification text.
  The server SDKs read the webhook for you: `mobilePushFromWebhook` (Node.js),
  `mobile_push_from_webhook` (Python), `MobilePushFromWebhook` (Go),
  `Mobile::pushFromWebhook` (PHP), `Mobile.pushFromWebhook` (Java),
  `Mobile.push_from_webhook` (Ruby), `MobileResource.PushFromWebhook` (.NET).

Either way, in the app:

```kotlin
class Messaging : FirebaseMessagingService() {
    override fun onNewToken(token: String) = Touchque.setPushToken(token)
    override fun onMessageReceived(message: RemoteMessage) {
        if (Touchque.handlePush(message.data)) showYourNotification(message)   // opens your app
    }
}
```

The push carries no secret, no details and no number: the SDK reads the request
over its encrypted connection. While your app is in the foreground it is
connected and requests arrive without a push.

## 6. Show requests

```kotlin
setContent {
    TouchqueApprovalHost(TouchqueTheme(accent = Brand, logo = painterResource(R.drawable.logo), displayName = "Demo Shop")) {
        YourApp()
    }
}
```

It shows who asks and what (the details exactly as signed), where from, a fake
site warning (approve disabled), a call warning, risk reasons, number matching,
a code to type back, then BiometricPrompt. After an approval given during a
call it asks "Was this you?" once the call ends (Second Thought). When Touchque
can't take an answer yet (a retryable refusal, below), the request stays on
screen with a line for the user from `TouchqueStrings.refused` (never the
server's developer text) and the Approve button reads "Try again"
(`tryAgain`). `TouchqueApprovalScreen`, `TouchqueReconfirmScreen` and
`TouchqueOfflineCodeScreen` can also be placed yourself. Every text is in
`TouchqueStrings` (English by default). Every screen ends with a small "Secured
by Touchque" line in your theme's colours. You may translate it (`securedBy`),
but it always names Touchque: a text without the name shows the English
default.

Headless, with your own UI:

```kotlin
Touchque.requests                        // StateFlow<List<TouchqueRequest>>, newest first
Touchque.approve(activity, request, number = "42")          // BiometricPrompt + Keystore signature
Touchque.reject(request, TouchqueRejectReason.NOT_ME)       // DECLINE / NOT_ME / COACHED
Touchque.dueReconfirmation               // "Was this you?"
Touchque.reconfirm(activity, item, yes = true)
val codes = Touchque.offlineCodeGenerator(activity)          // codes.code().formatted
val challenge = Touchque.openOfflineQR(scanned)              // a Touchque offline QR
Touchque.offlineQRCode(activity, challenge, pick)
```

`approve` and `reject` return a `TouchqueOutcome`: `Approved(provisional)`,
`Rejected`, or `Refused(code, message, terminal)` with Touchque's code
(`CHALLENGE_MISMATCH`, `REQUEST_EXPIRED`, `VISHING_SUSPECTED`…). `message` is
the server's developer text: show your own words.

`outcome.isRetryable` is true when nothing was decided and the user can try
again: the request stays in `Touchque.requests` until it is answered or
expires. That is a refusal with one of these codes (the same set on iOS):
`APPROVAL_TOKEN_REQUIRED`, `APPROVE_FAILED`, `BIOMETRIC_ATTESTATION_EXPIRED`,
`BIOMETRIC_ATTESTATION_REQUIRED`, `CHALLENGE_REQUIRED`,
`DEVICE_SECRET_UNAVAILABLE`, `HARDWARE_SIGNATURE_REQUIRED`,
`NOT_AUTHENTICATED`, `NOT_CONNECTED`, `RISK_ENGINE_UNAVAILABLE`, `TIMEOUT`
(`NOT_CONNECTED` and `TIMEOUT` come from the SDK: no secure connection, no
answer within 25 seconds), and any refusal the server marks `terminal: false`.
Every other refusal is final.

## Errors

`TouchqueException.code` is stable (`status` holds the HTTP status of a server
answer):

| Code | When |
|---|---|
| `insecure_base_url` | `configure`: a `baseUrl` it refuses (see [2. Configure once](#2-configure-once)). |
| `not_enrolled` | The call needs an enrollment and there is none. |
| `already_enrolled` | `enroll` while this app is enrolled (`unenroll` first), or Touchque's 409 when another phone approves for the user. |
| `authentication_cancelled` | BiometricPrompt was cancelled or failed, or the phone has no screen lock. |
| `hardware_key_unavailable` | The Keystore key could not sign. Try again. |
| `invalid_number`, `invalid_code`, `unanswered_questions` | `approve` without the number shown on the other screen, with a code of the wrong form, or before every Second Thought question has an answer. |
| `phishing_site` | `approve` on a request from a fake site (Mirror Alarm): it can't be approved. |
| `call_active` | `reconfirm(yes = true)` during a call. |
| `offline_not_ready` | No usable offline key: Android 11 or older, the app not yet opened with an internet connection since the enrollment, or the key invalidated because the screen lock was removed. |
| `offline_qr_invalid` | Not a Touchque offline QR, a malformed one, or a version this SDK does not read. |
| `offline_keys_renewed` | The QR was made for security keys this phone has since renewed (or not synced yet): open the app once with an internet connection, then scan a new code. |
| `not_for_this_phone` | The QR is for another phone or account, or was altered. It may be fake: do not approve. |
| `tls_pin_mismatch` | The certificate of `touchque.com` (or a subdomain) did not chain to a pinned root key: something is intercepting the connection. |
| `network` | No connection to Touchque. |
| `feature_off` | See [Before you start](#before-you-start-the-mobile-sdk-must-be-enabled) (`featureRefusal` is set). |
| a server code | Touchque refused the call, for example `attestation_invalid` at `enroll`; `http_<status>` when the answer had no code. |

While the connection to Touchque fails a pin check, it keeps retrying; an
`approve` or `reject` made meanwhile ends in `TIMEOUT` (retryable).

## Production checklist

With `PUT /mobile/settings` on your backend (or the Mobile SDK page of the
Touchque dashboard):

- `androidPackages`: your package names. Only these apps may enrol, and Key
  Attestation is checked against them.
- `androidCerts`: the SHA-256 of each app's signing certificate (the Play app
  signing key; your upload key while you test). A repackaged copy keeps your
  package name but not your key.
- `attestation: "required"` once your released app sends evidence: an app that
  cannot prove itself cannot enrol (the default, `optional`, checks and records
  the evidence when it is sent).

## Security

- **One-time enrollment tokens.** Your backend asks for them; the app never
  holds an API key.
- **Approvals signed over what was shown.** The Keystore key signs the request,
  its type, the number the user typed and the details exactly as shown; the
  call context, the Second Thought answers and the posture are signed right
  after the same BiometricPrompt.
- **The 15-second key window.** The Keystore approval key (and the offline key)
  is time-bound: Android lets it sign for 15 seconds after the user last
  authenticated on the phone with strong biometrics or the screen lock. That
  includes unlocking the phone, not only the SDK's own prompt. The SDK signs
  only right after its prompt, but code running inside your app's process
  could use the key during such a window, so keep untrusted code out of your
  app. A key that needs a prompt for every signature would need a change of the
  approval protocol.
- **Encrypted end to end.** A join signed with the device secret, an X25519 key
  exchange whose answer the server signs over the whole handshake, then
  AES-256-GCM events. The SDK reads only `joined`, the signed
  `key_exchange_ack` and `error` in plain text: a request, an update or an
  outcome that is not encrypted with the current session key is dropped.
- **TLS pinning.** Connections to `touchque.com` and every subdomain are
  pinned to the root keys of Let's Encrypt (ISRG Root X1, X2, YE, YR) and
  Google Trust Services (GTS Root R1, R4); Touchque only moves its certificates
  between these two certificate authorities. A `baseUrl` outside `touchque.com`
  uses the system's trust only.
- **Secrets at rest** are encrypted with a Keystore AES key.

Details and how to report a vulnerability:
[SECURITY.md](https://github.com/Touchque/touchque-android/blob/main/SECURITY.md).

## Sample app

[`example/`](https://github.com/Touchque/touchque-android/tree/main/example)
is Demo Shop, a store app whose sensitive changes are approved inside the app.
Its backend, `example/backend/server.mjs`, holds your Touchque API key: one
Node.js file to run on your computer against a separate test workspace. Its
README lists the routes, the settings and how a phone reaches it.

## Development

```bash
./gradlew :touchque:testDebugUnitTest
```

The unit tests check the protocol texts and codes against the shared vectors in
`fixtures/`, the TLS pins against `fixtures/mobile-tls-pins.json`, the
encrypted-only socket, the offline codes and what the wrappers receive from
`TouchqueBridge`. See
[CONTRIBUTING.md](https://github.com/Touchque/touchque-android/blob/main/CONTRIBUTING.md).

## License

MIT. See [LICENSE](https://github.com/Touchque/touchque-android/blob/main/LICENSE).
