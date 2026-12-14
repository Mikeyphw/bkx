# REL14 — dedicated GitHub-hosted signing

The owner explicitly replaced the local LIFE release-signing route with a new BKX-specific JKS signing identity. The old unsigned workflow and local LIFE tools remain available for historical receipt verification; they are not prerequisites of the hosted release path. Never try to satisfy a LIFE gate with a hosted manifest.

## Required configuration

Repository Actions secrets: `BKX_KEYSTORE_BASE64` (base64 of JKS, no line wrapping), `BKX_KEYSTORE_PASSWORD`, `BKX_KEY_PASSWORD`, `BKX_KEY_ALIAS`. Repository variable `BKX_SIGNER_SHA256` is the lowercase 64-character SHA-256 of the DER certificate exported by `keytool -exportcert`. The fingerprint is public. Set it separately from the private key; do not derive the expected signer from the workflow's secret. Keep the original keystore and passwords in a secure offline backup. Protect main and restrict workflow changes to trusted maintainers. Repository secrets can be accessed by workflows authored by repository writers; a protected GitHub environment with main-only deployment and approved reviewers is recommended for a stronger boundary (environment setup is an owner operation).

New certificate means normal Android updates from the old LIFE-signed installation will be rejected. Back up application data before any owner-approved uninstall/reinstall. The new pipeline does not uninstall, install, rotate keys, publish a GitHub Release, or change device state.

## Production

After merge and the exact main push CI success, use the checked-out, clean main commit. Inspect existing runs before dispatching, especially if recovering an interrupted command. Do not dispatch while an existing matching run is queued/in progress, or if an existing successful run can be recovered. The workflow enforces exact `expected_sha`, main-only manual dispatch, current-source successful push CI, a pinned certificate, and first attempt. Both editions build in one Gradle invocation using the existing unsigned producer (reusable workflow from the same source). Signing secrets exist only in the isolated signing step; no signing secret is passed to the compiler or verification job. The signed pair is uploaded atomically as one artifact, not two independently accepted packages. A separate no-secret job re-downloads both originals and the signed pair by exact artifact IDs, checks archive hashes against metadata and producer outputs, verifies both APK signatures, package/version, 16 KiB ZIP alignment, edition content and unchanged APK member payloads. Original native ELF gates are retained in the unsigned producer. Only a successful entire run is recoverable as the reviewed candidate. Failed or interrupted attempts remain evidence; after inspecting failure, start a fresh dispatch rather than rerunning selected jobs with stale artifact names.

```zsh
repo=Mikeyphw/bkx
sha=$(gh api "repos/$repo/git/ref/heads/main" --jq .object.sha) &&
gh run list --repo "$repo" --workflow bkx-android-signed-dual-release.yml --commit "$sha" --limit 30
```

If no matching usable run exists, manually dispatch once:

```zsh
gh workflow run bkx-android-signed-dual-release.yml --repo "$repo" --ref main -f expected_sha="$sha"
```

Record the run ID shown in Actions. Recover a successful exact run without dispatching again:

```zsh
pin=$(gh variable get BKX_SIGNER_SHA256 --repo "$repo" --json value --jq .value) &&
python3 -I -B scripts/bkx_hosted_artifacts.py recover --run-id "$run_id" --expected-sha "$sha" --signer-sha256 "$pin" --output "$HOME/Downloads/bkx-signed-$run_id"
```

The recovery script validates authenticated run metadata, exact signed archive SHA-256, bounded and safe ZIP entries, APK digests, public signer pin, and the unsigned artifact references. Recovery works without local LIFE or Android SDK; it does not claim an independent local signature verification. The hosted no-secret verification job supplies that signature check. Preserve the manifest, recovery receipt and both APKs. GitHub artifacts expire; archive the bytes and receipts while available.

## Acceptance separation

REL14 source implementation, actual GitHub build, signed pair verification and owner recovery are distinct. Device/storage qualification and REL15 require the real signed pair. Legacy REL07 LIFE-receipt entry points are historical; the future device campaign must consume the hosted run and recovery evidence without masquerading as LIFE enrollment, and must arrange matching instrumentation signatures through the new GitHub signer. No production APK, device or release acceptance is claimed by this source overlay.
