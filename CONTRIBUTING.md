# Contributing

Thanks for considering a contribution to `com.touchque:touchque-android`.

## Setup

You need JDK 17 or later (21 recommended) and the Android SDK with platform 36.
Point Gradle at the SDK with the `ANDROID_HOME` environment variable, or open
the project in Android Studio, which writes `local.properties`. That file holds
a path on your machine: it is ignored by git, so never commit or copy it.

## Running tests

```bash
./gradlew :touchque:testDebugUnitTest
```

These JVM tests check the SDK's signed texts and codes byte for byte against
the shared vectors in `fixtures/` (the server and Touchque's other SDKs use the
same files), the TLS pins against `fixtures/mobile-tls-pins.json`, that the
socket reads nothing outside its encrypted channel, the stable error codes, and
what the React Native and Flutter wrappers receive from `TouchqueBridge`.

## Checking a change the way CI does

```bash
./gradlew :touchque:testDebugUnitTest :touchque:lintRelease :touchque:assembleRelease \
  :example:assembleDebug :touchque:publishReleasePublicationToStagingRepository
```

## Making a change

1. The vectors in `fixtures/` describe Touchque's protocol, and
   `fixtures/mobile-tls-pins.json` the TLS pins the iOS SDK shares. A change
   that needs different fixtures changes the protocol or the pins: open an
   issue first.
2. Add tests. A behaviour change without a test won't be merged.
3. Add a line to `CHANGELOG.md` (Keep a Changelog format) under its top
   section, `## [x.y.z] — Unreleased` or `## [Unreleased]`; add that heading if
   it isn't there.
4. Keep code, comments, docs and error messages in English.
5. Lint must stay free of errors (`./gradlew :touchque:lintRelease`).
6. `example/backend/server.mjs` is a copy of the backend every Touchque mobile
   example uses: change it in a pull request that says so, and it is changed
   for all of them.

## Pull requests

- Describe what changed and why. If it's a breaking change, say so and explain
  the migration.
- CI must pass.

## Releasing

Touchque maintainers publish releases, with Touchque's release tooling; this
repository has no publish workflow. A release is the version in
`touchque/build.gradle.kts`, a `CHANGELOG.md` heading dated
`## [x.y.z] — YYYY-MM-DD`, and a tag named exactly as the version (`1.0.0`, no
`v`). CI checks the version and the CHANGELOG on every push, and on a tag that
the tag names that version and the heading is dated.

The release is signed for Maven Central with the `gpg` command and a key from
the maintainer's GnuPG keyring, named in the environment variable `GPG_KEY_ID`
(only there). The passphrase never goes into Gradle: not as a `-P` option, not
in `gradle.properties`, not as an `ORG_GRADLE_PROJECT_` variable or an
environment variable the build reads. Unlock the key in `gpg-agent` first (the
release tooling does it, or sign any file once with
`gpg --local-user "$GPG_KEY_ID" --detach-sign` and type the passphrase at the
pinentry prompt), then:

```bash
GPG_KEY_ID=<key id or fingerprint> ./gradlew :touchque:centralBundle
```

gpg signs through the agent. This publishes the signed release to
`touchque/build/staging-repo` and zips its version folder (AAR, sources and
javadoc jars, Gradle module and POM, each with its `.asc` signature and
checksums) into `touchque/build/central/touchque-android-<version>-bundle.zip`,
ready for a Central Portal upload. The task refuses to zip unsigned files.

## Reporting a security issue

Please don't open a public issue: see [SECURITY.md](https://github.com/Touchque/touchque-android/blob/main/SECURITY.md).
