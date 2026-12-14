# REL11–REL13: infrastructure and qualification boundaries

## REL11 — native Devtool compatibility

Reviewed runtime: Devtool 3.2.1, `043904c40434879f2ab319a9ee578b33261d0392`,
Git tree `9cb89578f70d07e33db94e6b47c36789b1612715`. Use native Devtool's
wrapper, adoption, delivery and qualification routes, not a BKX-specific
launcher or a replacement authority. The REL08 evidence index includes the
implemented successor milestones. The roadmap separately retains historical
GitHub observations (source, run, attempt and job identity). A historical
signing receipt with `source_attested: false` cannot authorize a new source.
The prior independent release/device gates remain pending. The committed
required-CI policy binds the existing active GitHub workflow `CI`, numeric
ID `228849168`, to pull requests into `main`. This enables native Devtool's
ordinary required-workflow watcher; its authenticated branch rules and exact
run/attempt checks remain mandatory. It is not a CI24 admission or a claim
that branch protection exists.

## REL12 — Skybind compatibility

Reviewed Skybind `ac952fc2b02d8a31440204d1520b42294ab67ef0`: API01's two
native launcher aliases must be identical, must dispatch the separate native
engine, and use the private root configuration. BKX's root-only provider checks
module identity, ancestors, ownership, single-link regular files, alias
consistency and bounded metadata. R1's Android read-only client requires a
root peer before receiving a grant or sending a capability. No fallback into
root, bundled rclone, arbitrary command execution, or API04 mutation is added.
API04 scoped query and mutation authorizations are independent; they are not
inferred from the R1 protocol. Both editions retain their existing device gates.

## REL13 — fresh CI before reuse

The existing `CI` workflow retains the `go-production` and
`android-release-packaging` required job names. Automatic push events are
restricted to `main`; `pull_request` remains unrestricted, and
`workflow_dispatch` permits explicit manual qualification. A normal update
of an open feature PR therefore triggers only its PR run. Concurrency groups
supersede older runs of that same PR, not other PRs or independent main/manual
runs. Main pushes and manual runs keep distinct run IDs so concurrent merges
cannot silently replace a required post-merge observation. The committed
required-CI policy still binds the PR event to workflow ID `228849168`;
manual or main-push results cannot replace that required PR observation. One common exact-source gate
runs the API03/native contracts, compatibility digests, formatting, full Go
suite, vet and frozen contract. Only successful completion permits the two
expensive hosted lanes; a skipped, cancelled or failed preflight causes each
required context to fail, rather than become a green skipped job. Both lanes
check the exact workflow source. The Go release lane retains the two independent
builds and byte comparisons. The Android lane retains both editions' real
packaging, lint and JVM tests, and uses the reviewed bclone lock and toolchain.
`bash scripts/validate.sh` still executes both Go phases by default.
`--source-only` and `--release-only` are individually scoped results, not full
maintenance/release receipts. The native preflight workflow includes the local
infrastructure regression tests. No Gradle run is required for that preflight.

Devtool's source-reuse and generic CI24 evidence receiver require independent
reviewed policy admission. The current published BKX base has neither a reviewed
source-reuse policy nor an admitted CI24 producer/roster. Ordinary GitHub cache
hits, successful historical runs, and a local source index cannot substitute
for that admission. Keep fresh gates mandatory. Review exact dependency,
workflow, environment, action and producer inputs against the published policy
before enabling reuse; then admit the exact reviewed producer/roster through
Devtool and independently verify the source/run/attempt-specific receipts. Do
not fabricate a workflow ID, self-authorize a policy, or assert an admitted
CI24 result without native verification. These native enrollment gates remain
explicitly pending; this source change does not activate them.

REL14/15 are later release and rooted-device milestones. No APK generation,
signing, installation, device authorization or release promotion is implied.

The GO20 Python-purity seal reviews `scripts/test_rel11_rel13.py` as operational
test tooling only. The sole new CI interpreter invocation is the exact
`python3 -B -m unittest scripts/test_rel11_rel13.py -v` command; the seal
retains its other Python-runtime bans and rejects modified or additional calls.

## Phase 1 follow-up audit — REL11–REL13-HF01 (cumulative with CI01)

PR #1 (head `79fdb5ce3db2ba23da0f1b82dee4d6fb946341fb`, merge
`b046ad2b73b35047ab6fa0bbabc94386086d7d0e`) merged after CI run
`49066828703` succeeded. Subsequent storage PR #5 and its merged main
push `2fbed03d53be68e1ac7d0f65d9aea7221a175e08` have successful CI
runs `49213665241` and `49215145166` respectively. These are historical
provider observations, not qualification of this successor tree, source reuse,
CI24, a signed APK, or the device.

### REL11 — receipt contract hardening

The current Devtool main source reviewed for these interfaces is
`848f25f6e25378889c3d449dc382259ef258e8ca` (tree
`77195b562ccd1e0809e9af5af8384993ba059c72`). Its `actions_android_release.py`
retains the explicit two-consumer import/sign batch, distinct unsigned registry
IDs, and exact common producer run/attempt; `actions_unsigned.py` explicitly
returns `source_attested: false` even when GitHub provenance and local LIFE
signature verification succeed. The REL08 index now records the committed tree,
refuses receipt reconciliation in dirty checkouts, refuses duplicate unsigned or
signed registry identities (including unsigned/signed aliasing), and explicitly
labels the LIFE receipt consistency result as not source attestation. The
legacy omitted `source_attested` field cannot imply authority. A true claim is
not admitted by this reviewed native receipt route. The existing source index
and receipt tests remain offline; their entire regression suite now runs through
the existing infrastructure test entry point, including native Devtool
`ci-preflight`. Conservative job input coverage includes the transitive
receipt-source and test dependencies. No new Python application runtime or CI
interpreter invocation is introduced. This is a source-interface review, not
qualification of the current installed Devtool executable or the owner signer.

### REL12 — reviewed API01 launchers

Skybind main remains the exact originally reviewed source
`ac952fc2b02d8a31440204d1520b42294ab67ef0` (tree
`6bb929f82f74f64ada1253adc52b66749b3ab5d3`). The public launcher at
`module/rclone-launcher.sh` has Git blob
`5c07295cc946d5910dadadf0d24c791f981cb17b` and SHA-256
`feb2364d903531f88ad901abfac206c449bbf9a775bba068709552e9990cbcb4`.
The two aliases must now match both each other and those independently reviewed
bytes, rather than merely have identical arbitrary contents. A future upstream
launcher byte change requires another compatibility review (no permissive
fallback or attempt to execute the new script for inspection). This is an
explicit compatibility pin, not full installed ELF provenance or race-free
root-module attestation. API04 and shared-config concurrent writes are separate
Skybind authorization/device qualification obligations. R1 root peer checks,
root-only provider selection and app-private runtime boundaries are unchanged.

### REL13 — native admission remains distinct

Current Devtool source review covers the required-CI policy, QRE26 historical
roots and QRE27 impact planning, CI24 profile admission and current producer
interfaces. The existing workflow ID and `pull_request` policy remain unchanged.
No reviewed BKX source-reuse policy or CI24 producer/roster is committed in the
published base; the existing successful runs lack enrolled source-reuse proof.
CI01 reduces duplicated PR builds without changing the required job bodies.
Before admitting reuse, review an exact complete gate roster, input/dependency,
workflow and producer identities; publish and independently admit the producer
and policy on the base branch; run the direct qualification and retain its
proof/artifacts; then separately review eligible historical roots and the
CI24 producer/roster. The native impact planner must recompute the admission
and select fresh execution on unknown, expired, changed or failed evidence.
A prospective plan cannot authorize skips. No candidate policy, placeholder
root, CI24 result, or unverified reuse receipt has been installed here. Full
runtime enrollment and current-source hosted evidence remain open; do not
mark Phase 1 fully acceptance-qualified until those separate gates close.
