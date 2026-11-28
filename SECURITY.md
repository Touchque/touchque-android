# Security Policy

Touchque is a 2FA/authentication product. We take reports about this SDK
seriously and will respond quickly.

## Reporting a vulnerability

**Do not open a public GitHub issue for a security report.**

Email **security@touchque.com** with:

- A description of the issue and its impact.
- Steps to reproduce (a minimal example is ideal).
- The version affected.

We aim to acknowledge reports within 2 business days and to ship a fix or
mitigation within 90 days of a confirmed report, sooner when the severity
calls for it. We'll credit you in the release notes unless you ask us not to.

## Scope

In scope: this SDK (`com.touchque:touchque-android`) and its published
releases. The enrollment, how secrets are stored on the phone, the signed
approvals, the end-to-end encrypted connection, TLS pinning, offline codes and
the drop-in screens (what they show must be what is signed) are all fair game.

Out of scope: the Touchque API itself, the dashboard and the Touchque app.
Report those to the same address; they are a separate codebase with their own
release cycle.

## Supported versions

We support the latest major version. Fixes for older majors are made at our
discretion, by severity.

## Design notes for reviewers

- The app never holds a Touchque API key. Your backend asks Touchque for a
  one-time enrollment token (`POST /mobile/enrollments`) for a user it signed
  in; the SDK spends it once.
- The approval key (Android 11 and later) is a P-256 key in the Android
  Keystore, in StrongBox when the phone has one. It never leaves the Keystore.
  When the phone supports Key Attestation, the key is attested at enrollment
  with a challenge bound to that enrollment. Phones where the key can't be made
  (Android 10 or older, no screen lock at enrollment) prove an approval with
  the device secret after BiometricPrompt, an HMAC over the request id and the
  time that does not cover the details; `TouchqueEnrollment.hardwareKey` is
  then false for the life of that enrollment.
- **What the 15-second window allows.** The approval key and the offline key
  are time-bound Keystore keys: Android lets them be used for 15 seconds after
  the user last authenticated on the phone with strong biometrics or the screen
  lock. That is any such authentication, including unlocking the phone, not
  only the SDK's BiometricPrompt. The SDK uses the keys only right after its
  own prompt, but other code running in the app's process (a malicious library
  or a hook) could sign an approval or derive offline codes within a window,
  with no prompt of its own. A key that needs a prompt for every signature (a
  BiometricPrompt `CryptoObject`) would need a change of the approval protocol;
  until then, keep untrusted code out of the app.
- An approval signs the request id, its type, the number the user typed and a
  digest of the details exactly as shown. The call context, the answers to
  Second Thought questions and the device posture are signed right after the
  same BiometricPrompt.
- The connection to Touchque: an HMAC-signed join, an X25519 key exchange whose
  answer the server signs over the whole handshake (a man in the middle cannot
  substitute its own key), then AES-256-GCM events whose associated data binds
  the direction, event, session and sequence number. Only `joined`, the signed
  `key_exchange_ack` and `error` are read in plain text; any other event that
  is not encrypted with the current session key (a request, an update, an
  outcome) is dropped, before and after the key exchange.
- **TLS pinning policy.** Connections to `touchque.com` and every subdomain at
  any depth (such as `api.touchque.com`) must chain to one of six root keys:
  the Let's Encrypt (ISRG) roots X1, X2, YE and YR and the Google Trust
  Services roots R1 and R4 (SHA-256 of the SubjectPublicKeyInfo, listed in
  `fixtures/mobile-tls-pins.json`, which the tests check against the code).
  Touchque only moves its certificates between these two certificate
  authorities, so a user-installed or a misissued CA cannot read the traffic.
  A pin failure is the error `tls_pin_mismatch`. A `baseUrl` outside
  `touchque.com` (your own proxy, for example) uses the system's trust only.
  The repository's CI checks every week that the live chain of
  `api.touchque.com` still carries a pinned key.
- The device secret and the enrollment are stored in SharedPreferences
  encrypted with an AES-256-GCM key in the Android Keystore. The app keeps
  them out of backups and device-to-device transfers (the README's backup
  rules).
- `baseUrl` must be `https://`. Only a debuggable build accepts plain `http://`,
  and only to localhost, 127.0.0.1, ::1 and 10.0.2.2: any app on the phone can
  listen on localhost, and the enrollment answer carries the device secret.
  `configure` refuses anything else with `insecure_base_url`.
