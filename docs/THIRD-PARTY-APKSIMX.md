# APKSIMX third-party additions

This file records third-party dependencies added by APKSIMX patches on top of the vendored upstream APKSIM snapshot. Upstream notices remain unchanged in `vendor/upstream-apksim/THIRD-PARTY-NOTICES.md`.

## Apache HttpCore 4.4.16

- Maven coordinate: `org.apache.httpcomponents:httpcore:4.4.16`
- License: Apache License 2.0
- Purpose: provide the optional Android `org.apache.http.legacy` compatibility namespace expected by older APKs.
- Observed failure addressed: `NoClassDefFoundError: org/apache/http/message/BasicNameValuePair` in the supplied Kugou launch logs.
- Packaging: runtime-only dependency, copied into `work/runtime/lib` and included in the APKSIM Docker image.
- Namespace handling: APKSIM's library relocation list does not relocate `org.apache.http`; APK bytecode continues to resolve the expected class names.

This is a targeted compatibility addition. It does not guarantee that every API in Android's optional Apache HTTP legacy library is implemented; subsequent real-APK runs must record any further missing classes or behavioral differences.
