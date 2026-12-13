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
`android-release-packaging` required job names. One common exact-source gate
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
