# Third-party notices — MAL development branch

## Cefrium 0.23.0

This branch adds the following Cefrium modules for its ARM64 development build:

- `com.cefrium:cefrium-sdk-core:0.23.0`
- `com.cefrium:cefrium-native-libre-arm64-v8a:0.23.0`

Cefrium is licensed under **LGPL-3.0-or-later**. The underlying Chromium and CEF projects are distributed under their respective BSD-style licences. The `libre` ARM64 engine is selected; the optional H.264/AAC codec module is not bundled.

The release-specific third-party licence notice and SBOM are published by Cefrium:

- [Cefrium 0.23.0 NOTICE](https://codeberg.org/cefrium/cef-android/releases/download/v0.23.0/cefrium-sdk-0.23.0-NOTICE.txt)
- [Cefrium 0.23.0 SBOM](https://codeberg.org/cefrium/cef-android/releases/download/v0.23.0/cefrium-sdk-0.23.0.spdx.json)
- [Signed release checksums and verification instructions](https://cefrium.com/verify/)

Before any public or customer distribution, the release package must include the exact upstream NOTICE and LGPL licence text, retain copyright and licence notices, and satisfy the applicable LGPL source/relinking requirements. Cefrium is pre-1.0 public beta software; its public API may change between minor releases.

This development branch does not create a public release or distribute a production-signed APK.
