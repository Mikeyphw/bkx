"""Offline tests of CI gate orchestration, not substitutes for Go/Android tests."""
from __future__ import annotations

import importlib.util
import json
import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


class PhaseTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="bkx-phase-test-")
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.log = self.root / "calls"
        for directory in ("scripts", "cmd/bkx", "internal/bridge", "internal/version",
                          "migration/fixtures/v1", "migration/archive", "bin"):
            (self.root / directory).mkdir(parents=True)
        shutil.copyfile(ROOT / "scripts/validate.sh", self.root / "scripts/validate.sh")
        for directory in ("migration/fixtures/v1", "migration/archive"):
            (self.root / directory / "fixture").write_text("fixture\n")
            import hashlib
            digest = hashlib.sha256(b"fixture\n").hexdigest()
            (self.root / directory / "SHA256SUMS").write_text(f"{digest}  fixture\n")
        (self.root / "internal/version/version.go").write_text('MigrationPhase = "GO20"\n')
        for f in ("cmd/bkx/main.go", "internal/bridge/bridge.go"):
            (self.root / f).write_text("package placeholder\n")
        self.tool("gofmt", "exit 0\n")
        self.tool("go", r'''printf '%s\n' "$*" >> "$BKX_TEST_CALLS"
case "$1" in
  test) exit "${BKX_TEST_GO_TEST_EXIT:-0}" ;;
  vet) exit 0 ;;
  build)
    while [ "$#" -gt 0 ]; do
      if [ "$1" = -o ]; then shift; out="$1"; break; fi
      shift
    done
    printf '#!/bin/sh\nif [ "$1" = --version ]; then echo "INFO: bkx 1.0.0"; fi\n' > "$out" && chmod +x "$out" ;;
  version) printf '\tbuild\tGOOS=android\n\tbuild\tGOARCH=arm64\n' ;;
  *) exit 97 ;;
esac
''')
        # Exercise actual shell control flow and file comparison. These fixtures
        # intentionally do not pretend to compile an ELF or qualify a release.
        (self.root / "scripts/build-go-release.sh").write_text(r'''#!/bin/sh
printf 'release %s\n' "$1" >> "$BKX_TEST_CALLS"
mkdir -p "$1/android/arm64-v8a" || exit 1
python3 - "$1/android/arm64-v8a/libbkxgo.so" <<'INNER'
import sys
from pathlib import Path
Path(sys.argv[1]).write_bytes(b'\0' * 18 + bytes((183, 0)))
INNER
if [ "${BKX_TEST_DIVERGE:-0}" = 1 ] && [ "${1##*/}" = release-b ]; then
  printf x >> "$1/android/arm64-v8a/libbkxgo.so"
fi
(cd "$1" && sha256sum android/arm64-v8a/libbkxgo.so > SHA256SUMS)
''')
        self.env = {**os.environ, "PATH": str(self.root / "bin") + os.pathsep + os.environ["PATH"],
                    "BKX_TEST_CALLS": str(self.log)}

    def tool(self, name, body):
        path = self.root / "bin" / name
        path.write_text("#!/bin/sh\n" + body)
        path.chmod(0o755)

    def run_phase(self, *args, **env):
        result = subprocess.run(["bash", str(self.root / "scripts/validate.sh"), *args],
                                env={**self.env, **env}, capture_output=True, text=True, check=False)
        calls = self.log.read_text().splitlines() if self.log.exists() else []
        self.assertEqual(list(self.root.glob(".bkx-validation.*")), [], "validation scratch leaked")
        return result, calls

    def test_source_only_no_release_build(self):
        p, calls = self.run_phase("--source-only")
        self.assertEqual(p.returncode, 0, p.stderr)
        self.assertEqual(calls.count("test -count=1 ./..."), 1)
        self.assertIn("vet ./...", calls)
        self.assertFalse(any(s.startswith("release ") for s in calls))
        self.assertNotIn("post-migration maintenance baseline passed", p.stdout)

    def test_release_only_no_repeated_suite(self):
        p, calls = self.run_phase("--release-only")
        self.assertEqual(p.returncode, 0, p.stderr)
        self.assertEqual(sum(s.startswith("release ") for s in calls), 2)
        self.assertFalse(any(s.startswith(("test ", "vet ")) for s in calls))
        self.assertNotIn("post-migration maintenance baseline passed", p.stdout)

    def test_default_keeps_both_gates(self):
        p, calls = self.run_phase()
        self.assertEqual(p.returncode, 0, p.stderr)
        self.assertEqual(calls.count("test -count=1 ./..."), 1)
        self.assertEqual(sum(s.startswith("release ") for s in calls), 2)
        self.assertIn("post-migration maintenance baseline passed", p.stdout)

    def test_failed_source_prevents_expensive_default_release(self):
        p, calls = self.run_phase(BKX_TEST_GO_TEST_EXIT="23")
        self.assertEqual(p.returncode, 23)
        self.assertFalse(any(s.startswith("release ") for s in calls))
        self.assertNotIn("baseline passed", p.stdout)

    def test_release_divergence_refuses(self):
        p, _ = self.run_phase("--release-only", BKX_TEST_DIVERGE="1")
        self.assertNotEqual(p.returncode, 0)
        self.assertNotIn("release gate passed", p.stdout)

    def test_unknown_or_extra_arguments_refused_before_tools(self):
        for args in (("--skip-tests",), ("--all", "--release-only")):
            with self.subTest(args=args):
                p, calls = self.run_phase(*args)
                self.assertEqual(p.returncode, 2)
                self.assertEqual(calls, [])


def ci_dispatch_contract(workflow):
    """Require the reviewed trigger/group semantics without a YAML dependency."""
    expected = (
        "on:\n"
        "  push:\n"
        "    branches:\n"
        "      - main\n"
        "  pull_request:\n"
        "  workflow_dispatch:\n"
        "concurrency:\n"
        "  group: ci-${{ github.workflow }}-${{ github.event_name }}-"
        "${{ github.event_name == 'pull_request' && github.ref || github.run_id }}\n"
        "  cancel-in-progress: ${{ github.event_name == 'pull_request' }}\n"
    )
    # Restrict the entire top-level dispatch section (not mere substring presence).
    # Ignore blank lines and full-line comments only. Additional triggers, filters,
    # duplicate keys, expressions, or per-event overrides must be reviewed anew.
    start = workflow.split("\non:\n", 1)
    if len(start) != 2 or start[0].strip() != "name: CI":
        return False
    section = start[1].split("\npermissions:\n", 1)
    if len(section) != 2:
        return False
    canonical = "on:\n" + "".join(
        line + "\n" for line in section[0].splitlines()
        if line.strip() and not line.lstrip().startswith("#")
    )
    if canonical != expected:
        return False
    # A later duplicate top-level key must not override the reviewed section.
    return all(len(re.findall(r"(?m)^" + key + r":", workflow)) == 1
               for key in ("on", "concurrency", "permissions", "jobs"))


class WorkflowTests(unittest.TestCase):
    def test_ci_dispatch_scope_and_concurrency(self):
        ci = (ROOT / ".github/workflows/ci.yml").read_text()
        self.assertTrue(ci_dispatch_contract(ci))

    def test_ci_dispatch_rejects_regressions(self):
        ci = (ROOT / ".github/workflows/ci.yml").read_text()
        for old, new in (
            ("    branches:\n      - main\n", ""),
            ("      - main\n", "      - main\n      - '**'\n"),
            ("  pull_request:\n", "  pull_request:\n    branches: [main]\n"),
            ("  workflow_dispatch:\n", ""),
            ("  workflow_dispatch:\n", "  workflow_dispatch:\n  pull_request_target:\n"),
            ("-${{ github.event_name }}-", "-"),
            ("github.ref || github.run_id", "github.ref || github.ref"),
            ("github.ref || github.run_id", "github.run_id || github.ref"),
            ("cancel-in-progress: ${{ github.event_name == 'pull_request' }}",
             "cancel-in-progress: true"),
            ("cancel-in-progress: ${{ github.event_name == 'pull_request' }}",
             "cancel-in-progress: false"),
            ("\njobs:\n", "\nconcurrency:\n  group: global\njobs:\n"),
        ):
            with self.subTest(old=old, new=new):
                changed = ci.replace(old, new, 1)
                self.assertNotEqual(changed, ci)
                self.assertFalse(ci_dispatch_contract(changed))

    def test_required_contexts_fail_closed(self):
        ci = (ROOT / ".github/workflows/ci.yml").read_text()
        jobs = dict(re.findall(r"(?ms)^  ([a-z][a-z0-9-]+):\n(.*?)(?=^  [a-z][a-z0-9-]+:\n|\Z)", ci.split("\njobs:\n", 1)[1]))
        self.assertEqual(set(jobs), {"source-preflight", "go-production", "android-release-packaging"})
        self.assertIn("validate.sh --source-only", jobs["source-preflight"])
        self.assertIn("validate.sh --release-only", jobs["go-production"])
        self.assertEqual(ci.count("validate.sh --source-only"), 1)
        for job in jobs.values():
            self.assertIn('test "$(git rev-parse HEAD)" = "$GITHUB_SHA"', job)
            self.assertIn("persist-credentials: false", job)
        for name in ("go-production", "android-release-packaging"):
            job = jobs[name]
            self.assertIn("needs: source-preflight", job)
            self.assertIn("if: ${{ always() }}", job)
            guard = re.search(r'^        run: (test "\$BKX_PREFLIGHT_RESULT" = success)$', job, re.MULTILINE)
            self.assertIsNotNone(guard)
            self.assertLess(guard.start(), job.index("actions/checkout"))
            for result in ("success", "failure", "cancelled", "skipped", ""):
                with self.subTest(job=name, result=result):
                    p = subprocess.run(["bash", "-c", guard[1]], env={**os.environ, "BKX_PREFLIGHT_RESULT": result}, check=False)
                    self.assertEqual(p.returncode == 0, result == "success")
        android = jobs["android-release-packaging"]
        for token in ("verifyBkxReleasePackagingSigningNativeRuntimeSeal", "testEmbeddedDebugUnitTest",
                      "testLiteDebugUnitTest", "lintEmbeddedDebug", "lintLiteDebug",
                      "lintEmbeddedRelease", "lintLiteRelease", "BKX_RCLONE_REQUIRE_LOCK: '1'",
                      "config/bclone-android-source.lock", "go-version: '1.27.2'"):
            self.assertIn(token, android)

    def test_required_ci_policy_is_exact_and_not_release_authority(self):
        policy = json.loads((ROOT / "config/delivery-required-ci.json").read_text())
        self.assertEqual(policy, {"schema_version": 1, "repository": "Mikeyphw/bkx",
                                  "base_branch": "main", "event": "pull_request",
                                  "release_qualification": "separate",
                                  "required_workflows": [{"name": "CI", "workflow_id": 228849168}]})
        workflow = (ROOT / ".github/workflows/ci.yml").read_text()
        self.assertRegex(workflow, r"(?m)^name: CI$")
        self.assertRegex(workflow, r"(?m)^  pull_request:$")

    def test_successor_index_preserves_legacy_roster(self):
        spec = importlib.util.spec_from_file_location("rel08_successors", ROOT / "scripts/bkx-rel08-evidence.py")
        index = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(index)
        _, _, original = index.source_manifest()
        self.assertEqual([p["milestone"] for p in original], [f"REL-{i:02d}" for i in range(9)])
        successor = index.tracked_promises(index.SUCCESSOR_FILES)
        self.assertEqual([p["milestone"] for p in successor], [f"REL-{i:02d}" for i in range(9, 14)])
        self.assertTrue(all(p["external_qualification"] == "PENDING" for p in successor))

    def test_historical_evidence_is_not_new_source_qualification(self):
        status = json.loads((ROOT / "docs/release/BKX_RELEASE_ROADMAP_STATUS.json").read_text())
        self.assertTrue(all(v == "PENDING" for v in status["external"].values()))
        for record in status["historical_evidence"]:
            self.assertRegex(record["source_sha"], r"^[0-9a-f]{40}$")
            self.assertFalse(record["current_source_qualified"])
            self.assertFalse(record["release_qualified"])
        self.assertEqual(status["qualification_reuse"]["source_reuse"], "PENDING_REVIEWED_PUBLISHED_POLICY")
        self.assertEqual(status["qualification_reuse"]["ci24"], "PENDING_INDEPENDENT_ADMISSION")


def load_tests(loader, tests, pattern):
    # Keep the existing reviewed CI interpreter invocation. Run REL08/RM16
    # receipt regressions in that same source-preflight and Devtool lane.
    for name, file in (("rel08_phase1_regressions", "test_bkx_rel08_evidence.py"),
                       ("stg16_qualification_regressions", "test_stg16_qualification.py")):
        spec = importlib.util.spec_from_file_location(name, ROOT / "scripts" / file)
        if spec is None or spec.loader is None:
            raise RuntimeError(f"Regression suite unavailable: {file}")
        suite_module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(suite_module)
        tests.addTests(loader.loadTestsFromModule(suite_module, pattern=pattern))
    return tests


if __name__ == "__main__":
    unittest.main()
