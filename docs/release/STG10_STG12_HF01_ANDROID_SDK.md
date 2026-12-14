# STG10–STG12 HF01 — Android provider recovery SDK compatibility

The push and pull-request CI runs 49186704938 and 49186709980 failed at
`compileEmbeddedDebugKotlin` on the exact STG10–STG12 tree. `O_DIRECTORY`
is not a public Android SDK symbol. This change retains directory `fsync`,
uses no-follow/non-blocking open and descriptor device/inode/type verification,
checks directory identity before and after synchronization, and propagates
all open, sync and close failures without granting publication success.

The SDK 36 API-level database identifies `O_CLOEXEC` as public from API 27.
Durable provider-output selection and recovery therefore fail closed on API
24–26 (Android 7.0–8.0); no undocumented flag value or unsafe fallback is
used. Other storage routes and the app's existing minSdk are unchanged.
Physical device validation, including durability and old-platform behavior,
remains required. The new reference audit covers the STG10–STG12 and HF01
framework additions: Intent grant flags, Context.filesDir, Uri.parse,
Build.VERSION.SDK_INT, the public Os methods/constants and StructStat fields.

## Local API gate (no Gradle)

Run from the repository root using independently verified SDK 36 platform
files and a Kotlin compiler with the coroutines runtime:

```sh
python3 scripts/verify-android-provider-sdk.py \
  --android-jar "$ANDROID_SDK_ROOT/platforms/android-36/android.jar" \
  --sdk-sha256 "$REVIEWED_ANDROID_JAR_SHA256" \
  --api-versions "$ANDROID_SDK_ROOT/platforms/android-36/data/api-versions.xml" \
  --api-sha256 "$REVIEWED_API_VERSIONS_SHA256"
```

For the reviewed SDK 36 r02 distribution, the `android.jar` SHA-256 is
`d9eb9da824d9e247a352f570f01e1169e725b2954bca9e283a71786c59b59f9a`; the API
level database SHA-256 is
`923f7e6367759e127679b6b5a4156ee801100e3cc07dc1d99cb811e791e45435`.
The gate compiles the real provider destination manager, Android recovery
adapter and SAF access adapter against the actual public SDK jar, with the
real core model sources. Only the existing model serialization annotation
fixture is used; no Android APIs are stubbed. The negative control must
reject `O_DIRECTORY`. This is an additional targeted local qualification
check, not a replacement for hosted compilation of both flavors, Android
Lint, JVM tests, CI24 or on-device tests.

Host behavior tests cover successful sync, non-directory and symlink
refusal, descriptor/path replacement, open/sync/close errors, and preserving
the primary error if close fails. The journal test verifies that failed
intent synchronization cannot start provider mutation or erase evidence.
