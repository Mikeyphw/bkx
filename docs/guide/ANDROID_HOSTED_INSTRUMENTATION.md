# IQ05–IQ08 — Hosted Android instrumentation foundation

This is the execution companion to [the native instrumentation foundation](ANDROID_INSTRUMENTATION_FOUNDATION.md). It is not a production release, physical-device, ARM64 parity, privileged-root or live-provider qualification workflow. No separate Android edition or new device orchestration framework is introduced. Devtool remains the authority for external/physical device execution; this small adapter is deliberately restricted to a fresh hosted AVD.

## Shared producer

The existing `bkx-instrumentation-foundation.yml` is now callable. Manual native foundation dispatch still selects ARM64 and x86_64; its reusable `hosted_x86_only` input selects only x86_64 for the hosted campaign. In one Gradle invocation the producer builds Embedded and Lite debug applications and their instrumentation APKs. All existing ELF, runtime, source-lock, signer, package and negative release-task checks must pass **before** publication of the shared artifact. Production packaging is unchanged.

The artifact `bkx-hosted-pairs-<run_id>-<run_attempt>` contains `embedded/` and `lite/`, each with `app.apk`, `test.apk`, the native foundation `pair.json`, `producer.json`, and the observed Java/Gradle/Go/SDK/NDK/build-tools records in `toolchain/`. APK identities, native member hashes, source tree, run/attempt and toolchain files are rechecked independently by consumers. Both editions must share the exact Go runtime bytes, signer and toolchain, but not application APK bytes. The artifact is not a production signing input. It carries no private signing material. Build logs and failed negative release checks remain in the original foundation evidence artifact.

## Initial hosted campaign

Dispatch `bkx-hosted-instrumentation.yml` on the authorized exact candidate ref. It is also callable for future CI integration; it is deliberately manual-only at this stage until actual hosted qualification has passed. The existing required production CI contexts remain unchanged. A full workflow rerun is required after a failed attempt: partial reruns that would mix old and new run attempts are intentionally refused. No automatic cross-run artifact reuse is admitted yet.

Each edition consumes the shared build on its own isolated Ubuntu x86_64 runner with accessible KVM, sufficient AVD disk, API 36 Google APIs x86_64 system image, Pixel 6 profile, disabled animations, no snapshot and explicit acceleration. The emulator runner revision is the same revision used in the existing HookLab/Cinderbox/MiXplorer workflows. KVM or emulator setup failure is a failing gate, not a skipped passing lane.

The initial campaign has exactly four invocations (two per edition), one explicit method per invocation of `NativeInstrumentationFoundationTest`:

- `nativeAbiAndEditionContract`: extracted executable architecture and SHA-256 equivalence to the installed base APK, actual bclone version/ABI/locked provenance for Embedded, absence of bclone for Lite.
- `nativeProjectionHasArchitectureIndependentResults`: actual Go gateway projected listing with the shared deterministic Unicode fixture and expected page version/order.

This roster is a foundation smoke test; it is **not** the complete IQ09–IQ14 STGUI13M Android suite. A matching ARM64 execution is still needed for parity qualification. No `bkxRootQualification` argument, root approval, cloud credential or physical device is used by this workflow.

## Fail-closed execution and independent review

`scripts/bkx-hosted-instrumentation.py` supports `publish`, `run`, `verify`, and `aggregate`. It verifies a clean exact source and same repository/run/attempt, compares the original APK receipts and byte hashes, re-reads the packaged native member hashes, independently verifies both APK signatures and package/runner identity before installing, refuses nonfresh or physical targets, checks both installed base APK bytes before/after tests, verifies runner registration, and uninstalls only packages absent at admission. Production packages are never installed or removed. No device access occurs in `verify` or `aggregate`.

Each test must have exactly one start (1), one success (0), matching class/method/current/numtests, one terminal result, exactly `OK (1 test)` and `INSTRUMENTATION_CODE: -1`, and transport exit zero. Failure, assumption-skip, ignored tests, unexpected or duplicate identities, missing terminal status, corrupted evidence and cleanup failure cannot pass. The first failed invocation stops that edition; any missing subsequent method remains a failed campaign. Test outputs are retained with SHA-256, bounded to 2 MiB, and truncation cannot pass. Failure logcat evidence is limited to exception class names from the isolated emulator, not complete logs. Initial NOT_RUN state remains available even if emulator startup fails. UI screenshots and UI hierarchy are not required for these nonvisual native tests; add those only to the later UI campaign.

The aggregate requires both build and emulator job success, re-downloads the exact artifact pair and both per-edition execution artifacts, and independently reparses every raw output against the roster. It rejects missing/extra editions and stale artifacts. A nonpassing summary is initialized before checking prerequisites. The output contains explicit false values for physical-device, release, root, live-provider and ARM64 parity qualification.

## Local source checks

```sh
python3 -B scripts/test-bkx-instrumentation-foundation.py
python3 -B scripts/test-bkx-hosted-instrumentation.py
```

The latter uses synthetic APK/ADB fixtures and adversarial output/receipt mutations. These are host contracts only; they do not prove Android compilation, ADB behavior or emulator execution. The real hosted workflow must be executed and any failures corrected before accepting IQ05–IQ08. Do not advance STGUI13N while the STGUI13M production acceptance gates remain open.

## IQ09–IQ14 — STGUI13M campaign

The workflow now accepts a typed `campaign` input (`foundation`, default, or `stgui13m`). Qualify the foundation first. The extended campaign retains its two methods and adds 21 methods per edition: production ViewModel projection/replay and strict file/JSON publication, native listing cancellation while a real backup is active, a real ViewModel-to-Compose search/navigation journey, and existing presentation fixtures for search/filter/sort, pause/restart, selection/recovery, listing errors, navigation history, and row accessibility/action semantics. It does not replace the ARM64 production edition or make an emulator result a root/device result.

The producer runs both debug JVM suites and lint before publishing APK pairs for the extended campaign; the Gradle logs and XML reports are retained. The JVM suite includes the existing legacy runtime projection and downgrade, pagination, cancellation and backend protocol failure cases. Those cases are not proof of execution against a separately packaged historical Go runtime. The 23-method source roster is explicit, unique and identical for the two editions; the verifier binds execution receipts to the selected campaign and refuses partial, reordered, missing, skipped or foreign methods. A foundation receipt cannot qualify the extended campaign. The hosted workflow has not yet executed on this private source.

The new native backup-isolation regression creates a bounded synthetic 128 MiB source and, for the unprivileged lane, 20,000 empty directory entries. It requires live backup progress, native listing progress, cancellation of the exact listing request, a successful backup, archive verification with the same SHA-256, and a subsequent independent listing. If overlap is not observed the test fails; a fast sequential completion is not accepted. The real Compose journey drives the production picker via its existing events and the ViewModel's StateFlow, not fabricated screen state; the other Compose methods remain presentation fixtures.

### Separate privileged acceptance roster (IQ12–IQ13)

These methods belong to `com.mikeyphw.bkx.android.embedded.ProductionDirectoryIntegrationTest`:

- `privilegedBinderProjectionAndReplay`
- `privilegedBinderEarlyCancellationAndIndependentRequest`
- `privilegedBinderActiveCancellationAndQueuedSupersession`
- `privilegedBackupAndQueuedListingIsolation`

Use the already authorized Devtool device workflow with a verified matching ARM64 app/test APK pair, an explicit device lease, and the explicit `bkxRootQualification=true` runner argument. Never install these artifacts over an unrelated or differently signed app, and never request root unattended. A skip or missing method is not a pass. The last case requires actual backup progress in the UID-0 Binder service, supersession of a queued listing before the backup terminates, independent archive verification, and a fresh listing. The app-owned emulator adapter refuses these identities; it never provisions root. The general paired physical-device handoff remains IQ19, real Skybind/storage/provider qualification remains IQ20–IQ23, and live managed Drive is not covered by these synthetic fixtures.

No Android compilation, JVM/lint execution, emulator execution, Binder execution, physical-device or live-provider pass is implied by a passing host contract suite. Fix any discovered failures in this phase before accepting STGUI13M or advancing its dependent implementation milestones.
