# Changelog

All notable changes to this project will be documented in this file. The
format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.0.1] — 2026-12-07

### Fixed
- **No false "call just ended":** a call that ended while the process was frozen or not running is dated to the last moment the SDK saw it going on, not to the next look. Before, any call the SDK had once seen read as `recent` for ten minutes after the process started again, so a later approval with no call at all was moved to a passkey or made provisional. While a call is on and the process runs, the SDK looks every 15 s. Shared vectors: `callState` in `sdks/fixtures/vishing-shield-vectors.json`.

## [1.0.0] — 2026-11-28

First release of the Touchque Mobile SDK for Android (`com.touchque:touchque-android`): your own app approves for your users.

### Added
- **`Touchque`** (Kotlin, minSdk 26): the SDK is a Touchque device inside your app. An HMAC-signed join, an X25519 key exchange the server signs over the handshake, AES-256-GCM events, the Keystore approval signature over exactly what was shown, Vishing Shield context and device posture signed right after the same BiometricPrompt, offline time-based and QR codes, TLS root-key pinning, and secrets encrypted with a Keystore AES key.
- **Encrypted-only socket:** only `joined`, the signed `key_exchange_ack` and `error` are read in plain text; a request, an update or an outcome that is not encrypted with the current session key is dropped, before and after the key exchange.
- **Connection state:** `connectionState` is `CONNECTED` only once the end-to-end encrypted channel is up (the signed key exchange completed), not at the Socket.IO connect. A server refusal on the connection that names no request (for example a refused key exchange) is logged at error level (tag `Touchque`) instead of being dropped silently.
- **TLS pinning** for `touchque.com` and every subdomain at any depth, to the Let's Encrypt (ISRG Root X1, X2, YE, YR) and Google Trust Services (GTS Root R1, R4) root keys of `fixtures/mobile-tls-pins.json`; a pin failure is the error `tls_pin_mismatch`. A `baseUrl` outside `touchque.com` uses the system's trust only.
- **Enrollment:** `enroll(token)` spends the one-time `tqe_` token your backend gets from `POST /mobile/enrollments`, with Key Attestation bound to the enrollment; `unenroll()` for sign-out. Without a Keystore key (Android 10 or older, no screen lock) the enrollment has `hardwareKey` false and approvals use the device-secret proof. `refreshEnrollment()` ends the enrollment only when Touchque says the device is gone, never for a phone clock that is off, a firewall answer or a feature refusal.
- **Push:** `setPushToken` hands your app's FCM token to Touchque, and `handlePush` takes the `touchque` data of the FCM message that Touchque sends with your Firebase service account, or that your backend forwards from the signed `MOBILE_PUSH` webhook. The push token is kept across sign-out for the next enrollment. While your app is in the foreground, requests arrive over the SDK's own connection.
- **Decisions:** `approve` and `reject` (`DECLINE`, `NOT_ME`, `COACHED`), number matching, a code the user received typed back (sealed to the requester), and `reconfirm` / `pendingReconfirmations()` for "Was this you?" after an approval given during a call.
- **Retryable refusals:** `TouchqueOutcome.isRetryable` (public) for `APPROVAL_TOKEN_REQUIRED`, `APPROVE_FAILED`, `BIOMETRIC_ATTESTATION_EXPIRED`, `BIOMETRIC_ATTESTATION_REQUIRED`, `CHALLENGE_REQUIRED`, `DEVICE_SECRET_UNAVAILABLE`, `HARDWARE_SIGNATURE_REQUIRED`, `NOT_AUTHENTICATED`, `NOT_CONNECTED`, `RISK_ENGINE_UNAVAILABLE`, `TIMEOUT` and any refusal the server marks `terminal: false` (`TouchqueOutcome.Refused.terminal`): the request stays open and the drop-in screen shows a line for the user and "Try again".
- **Second Thought questions** of an action type: each with two equal Yes / No buttons and no default; Approve waits until all are answered, and the answers are signed with the approval.
- **`TouchqueApprovalHost`** (Jetpack Compose): drop-in approval, "Was this you?" and offline-code screens in your colours, logo and words (`TouchqueTheme`, `TouchqueStrings`), ending with a small "Secured by Touchque" line (`securedBy` translates it; a text without the name Touchque shows the default).
- **Offline codes** with stable error codes: `offline_not_ready`, `offline_qr_invalid`, `offline_keys_renewed`, `not_for_this_phone`.
- **Feature refusals:** while the Mobile SDK is switched off on Touchque, the SDK's own calls get 403 `feature_off`; your backend's calls can also get `feature_not_in_plan` or `feature_read_only`. `TouchqueException.featureRefusal` says which and `feature` names it.
- **`baseUrl`:** https:// to any host; plain http:// only in a debuggable build and only to localhost, 127.0.0.1, ::1 or 10.0.2.2. Scheme and host are lowercased once; `configure()` throws `insecure_base_url` for anything else.
- **`com.touchque.sdk.bridge`**: one string-keyed API over the SDK and its screens, used by `@touchque/react-native` and `touchque_flutter`. Every refused outcome carries `retryable`, and failures keep the SDK's stable codes.
- The `example/` Demo Shop app and its backend, `example/backend/server.mjs`.

[1.0.1]: https://github.com/Touchque/touchque-android/releases/tag/1.0.1
[1.0.0]: https://github.com/Touchque/touchque-android/releases/tag/1.0.0
