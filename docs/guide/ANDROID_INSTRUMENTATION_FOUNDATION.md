# IQ01–IQ04 — Android instrumentation native foundation

This is an opt-in **debug-only** architecture profile. It adds no production edition and does not change the ARM64 release ABI, signing authority, Go protocol or Embedded/Lite runtime contract.

## Existing and new lanes

| Build | ABI | Go linkage | Application ID | Output |
| --- | --- | --- | --- | --- |
| Existing debug/release | arm64-v8a | Android arm64, CGO disabled | com.mikeyphw.bkx.android | `app/build` |
| Explicit instrumentation debug | x86_64 | Android amd64, CGO enabled for NDK external linking; netgo/osusergo | com.mikeyphw.bkx.android.instrumentation | `app/build-instrumentation-x86_64` |

No application-ID change occurs in the default profile. The test-only suffix prevents accidental replacement of an installed production BKX and separates application-private state. This is not a separate product flavor or a production update candidate.

Both use the same BKX source and module lock. Android/amd64 needs the Android NDK linker; a Linux host executable or an Android/amd64 build using a host glibc linker is not a valid substitute. The x86_64 bclone lane uses the exact existing reviewed source lock, which remains the ARM64 production policy: its `android_arch=arm64` is not changed. The instrumentation builder derives amd64 independently and records its actual architecture, lock hash and runtime hash in the packaged provenance. The Go and NDK version are bound to the reviewed source lock. The bclone installer refuses mutable latest resolution and compiler overrides for x86_64. It does not reuse previously compiled x86_64 bclone binaries. The Go x86_64 build uses a private fresh compiled cache. Downloaded module caches may be shared, with dependency verification; build outputs must not be shared between architectures.

## Hosted build-only qualification

Use the new manually dispatched `bkx-instrumentation-foundation.yml` from an exact candidate ref. It builds both editions and both test APKs on each ABI with the existing SDK, NDK, Gradle and Go version. It verifies actual package identity, runner, matching debug signer, APK hashes, native ELF machine, Android interpreter, 16 KiB segments, Go target/module metadata, bclone reviewed revision/provenance and x86_64 generated runtime byte identity. The existing ARM64 R1 acceptance APK workflow also uses the same pair validator and reviewed runtime lock, without changing the legacy pair manifest or artifact name. Neither workflow installs an APK or declares a device qualified. There is no emulator runner or new standalone device orchestration system in IQ01–IQ04.

The explicit local build command below is intended for a provisioned Linux Android build runner, not an Android/Termux Gradle build. The checkout must be clean, and personal signing configuration must be absent.

```sh
export BKX_BUILD_COMMIT="$(git rev-parse HEAD)"
cd android/BKX.Android
./gradlew --no-daemon -PbkxInstrumentationAbi=x86_64 \
  :app:assembleEmbeddedDebug :app:assembleEmbeddedDebugAndroidTest \
  :app:assembleLiteDebug :app:assembleLiteDebugAndroidTest
```

Only exact debug build/test/lint/connected tasks and the native builders are admitted with the opt-in. Release variants are disabled, release and aggregate task requests fail at configuration, and the release APK verifier remains ARM64-only even if a foreign ELF is renamed to an ARM64 path. The profile refuses personal signing credentials and unsigned production release mode. Production callers continue to omit the property. Do not direct release artifacts or publication tooling at the test-only output directory.

## Functional parity (execution pending)

Use `NativeInstrumentationFoundationTest` on both architectures with the same reviewed source. It verifies extracted native machine identity and executable permission, actual bclone version invocation for Embedded, no bclone for Lite, and identical deterministic Unicode-projected listing results through the production local route and packaged Go engine. Existing local smoke tests fail rather than silently skip if the packaged ABI cannot execute. Root-only and external-provider tests remain opt-in and separate.

The same expected fixture is required on both architectures, but matching build metadata or fixture expectations do not prove runtime parity. IQ05–IQ08 must run the actual API 36 hosted emulator campaign and independently aggregate results; IQ09–IQ14 address STGUI13M production behavior. Physical ARM64, root/Skybind and authenticated Drive qualification remain separate acceptance gates.
