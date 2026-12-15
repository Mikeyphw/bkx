package compatfixtures

import (
	"bufio"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// These are deliberately maintained Android release, validation, and test utilities.
// GO20 retired the Python *application*; it did not retire Devtool/Android
// operator tooling. A new Python source file needs an explicit policy review.
var reviewedOperationalPython = map[string]bool{
	// IQ01–IQ23: hosted build validation, emulator/device handoff, host tests.
	"scripts/bkx-device-instrumentation.py":               true,
	"scripts/bkx-hosted-instrumentation.py":               true,
	"scripts/test-bkx-device-instrumentation.py":          true,
	"scripts/test-bkx-hosted-instrumentation.py":          true,
	"scripts/test-bkx-instrumentation-foundation.py":      true,
	"scripts/test-bkx-instrumentation-matrix.py":          true,
	"scripts/verify-bkx-instrumentation-apk-pair.py":      true,
	"scripts/bkx-audit-rm16-receipts.py":                  true,
	"scripts/bkx-devtool-life.py":                         true,
	"scripts/bkx-devtool-release.py":                      true,
	"scripts/bkx-rel07-build-matching-instrumentation.py": true,
	"scripts/bkx-rel07-qualify.py":                        true,
	"scripts/bkx-rel08-evidence.py":                       true,
	// STG16: read-only owner-device evidence collector, not application runtime.
	"scripts/bkx-stg16-device.py":         true,
	"scripts/test_stg16_qualification.py": true,
	// REL14: hosted release and immutable artifact tools only, not application runtime.
	"scripts/bkx_hosted_artifacts.py":                    true,
	"scripts/sign_bkx_hosted_pair.py":                    true,
	"scripts/test_rel14_hosted_artifacts.py":             true,
	"scripts/test_rel14_hosted_signing.py":               true,
	"scripts/bkx_apksigner_certificate.py":               true,
	"scripts/produce-bkx-unsigned-candidates.py":         true,
	"scripts/test-android-editions.py":                   true,
	"scripts/test-bkx-go-android-executable.py":          true,
	"scripts/test-bkx-rel03-gates.py":                    true,
	"scripts/test-bkx-rel0405-producer.py":               true,
	"scripts/test-bkx-rel05-agp-metadata-resolution.py":  true,
	"scripts/test-bkx-rel05-apk-packaging-memory.py":     true,
	"scripts/test-bkx-rel05-dispatch-422.py":             true,
	"scripts/test-bkx-rel05-hf04-native-abi-contract.py": true,
	"scripts/test-bkx-rel06-handoff.py":                  true,
	"scripts/test-bkx-rel07-hf01-termux-signer.py":       true,
	"scripts/test-bkx-rel07-hf02-modern-package-path.py": true,
	"scripts/test-bkx-rel07-qualification.py":            true,
	"scripts/test_bkx_rel08_evidence.py":                 true,
	"scripts/test-bkx-rel08-evidence.py":                 true,
	"scripts/test-bkx-rel09-ci-hf01.py":                  true,
	"scripts/test-bkx-rel09-consolidated.py":             true,
	"scripts/test_rel11_rel13.py":                        true,
	"scripts/verify-android-editions.py":                 true,
	"scripts/verify-android-provider-sdk.py":             true,
	"scripts/verify-bclone-source-lock.py":               true,
	"scripts/verify-bkx-go-android-executable.py":        true,
	"scripts/verify-bkx-rel03-gates.py":                  true,
	"scripts/verify-bkx-rel0405-producer.py":             true,
	"scripts/verify-bkx-rel06-handoff.py":                true,
	"scripts/verify-bkx-rel07-qualification.py":          true,
	"scripts/verify-bkx-rel08-evidence.py":               true,
}

func allowedOperationalPython(rel string) bool {
	return reviewedOperationalPython[rel]
}

// Only these exact build-time calls are reviewed: the source-lock reader is
// restricted to the instrumentation branch by the native foundation contracts.
// Neither command is a runtime dependency of the packaged Android executable.
func reviewedRuntimePythonHook(text string) bool {
	const elf = `python3 "$repo/scripts/verify-bkx-go-android-executable.py" "$tmp" --abi "$abi"`
	const lock = `expected_go=$(python3 "$repo/scripts/verify-bclone-source-lock.py" "$repo/config/bclone-android-source.lock" --field go_version)`
	counts := map[string]int{}
	for _, line := range strings.Split(text, "\n") {
		if strings.Contains(line, "python3") {
			line = strings.TrimSpace(line)
			if line != elf && line != lock {
				return false
			}
			counts[line]++
		}
	}
	return counts[elf] == 1 && counts[lock] == 1
}

// Admit only the five reviewed host-contract CI lines, once each. All other
// Python interpreter references are still rejected by the production seal.
var reviewedCIInvocations = []string{
	"        run: python3 -B scripts/test-bkx-instrumentation-foundation.py",
	"        run: python3 -B scripts/test-bkx-hosted-instrumentation.py",
	"        run: python3 -B scripts/test-bkx-instrumentation-matrix.py",
	"        run: python3 -B scripts/test-bkx-device-instrumentation.py",
	"        run: python3 -B -m unittest scripts/test_rel11_rel13.py scripts/test_rel14_hosted_signing.py scripts/test_rel14_hosted_artifacts.py -v",
}

func reviewedCIPythonHook(text string) (string, bool) {
	lines := strings.Split(text, "\n")
	counts := map[string]int{}
	for i, line := range lines {
		for _, invocation := range reviewedCIInvocations {
			if line == invocation {
				lines[i] = ""
				counts[invocation]++
			}
		}
	}
	remaining := strings.Join(lines, "\n")
	for _, invocation := range reviewedCIInvocations {
		if counts[invocation] != 1 {
			return remaining, false
		}
	}
	return remaining, !strings.Contains(remaining, "python3")
}

func TestReviewedCIPythonHookIsExact(t *testing.T) {
	invocation := strings.Join(reviewedCIInvocations, "\n") + "\n"
	for name, text := range map[string]string{
		"missing": "", "one missing": strings.Replace(invocation, reviewedCIInvocations[0], "", 1),
		"duplicated":    invocation + reviewedCIInvocations[0],
		"extra command": invocation + "        run: python3 other.py\n",
		"modified":      strings.Replace(invocation, " -v", " -v && echo extra", 1),
		"comment":       "#" + invocation,
	} {
		t.Run(name, func(t *testing.T) {
			if _, ok := reviewedCIPythonHook(text); ok {
				t.Fatal("unreviewed CI interpreter invocation accepted")
			}
		})
	}
	if _, ok := reviewedCIPythonHook(invocation); !ok {
		t.Fatal("exact reviewed CI unittests refused")
	}
}

func TestIQOperationalPythonExceptionIsExact(t *testing.T) {
	for _, path := range []string{"scripts/bkx-device-instrumentation.py", "scripts/bkx-hosted-instrumentation.py", "scripts/test-bkx-device-instrumentation.py", "scripts/test-bkx-hosted-instrumentation.py", "scripts/test-bkx-instrumentation-foundation.py", "scripts/test-bkx-instrumentation-matrix.py", "scripts/verify-bkx-instrumentation-apk-pair.py"} {
		if !allowedOperationalPython(path) {
			t.Fatal("reviewed test-only infrastructure refused: " + path)
		}
		if allowedOperationalPython("src/bkx/"+filepath.Base(path)) || allowedOperationalPython(path+".pyc") {
			t.Fatal("runtime or bytecode exception admitted: " + path)
		}
	}
}

func TestProviderSDKValidationExceptionIsExact(t *testing.T) {
	if !allowedOperationalPython("scripts/verify-android-provider-sdk.py") {
		t.Fatal("reviewed SDK-only validation tool refused")
	}
	for _, path := range []string{"src/bkx/verify-android-provider-sdk.py", "scripts/verify-android-provider-sdk-copy.py", "scripts/runtime/verify-android-provider-sdk.py"} {
		if allowedOperationalPython(path) {
			t.Fatalf("unreviewed Python path accepted: %s", path)
		}
	}
}

func TestSTG16OperationalPythonExceptionIsExact(t *testing.T) {
	for _, path := range []string{"scripts/bkx-stg16-device.py", "scripts/test_stg16_qualification.py", "scripts/test_bkx_rel08_evidence.py"} {
		if !allowedOperationalPython(path) {
			t.Fatal("reviewed evidence tool refused: " + path)
		}
	}
	for _, path := range []string{"src/bkx/bkx-stg16-device.py", "scripts/bkx-stg16-device-copy.py", "scripts/runtime/bkx-stg16-device.py", "scripts/verify-stg16-hosted-roster.py"} {
		if allowedOperationalPython(path) {
			t.Fatal("unreviewed Python path accepted: " + path)
		}
	}
}

func TestREL14OperationalPythonExceptionIsExact(t *testing.T) {
	for _, path := range []string{"scripts/bkx_hosted_artifacts.py", "scripts/sign_bkx_hosted_pair.py", "scripts/test_rel14_hosted_artifacts.py", "scripts/test_rel14_hosted_signing.py"} {
		if !allowedOperationalPython(path) {
			t.Fatal("reviewed hosted release tool refused: " + path)
		}
	}
	for _, path := range []string{"src/bkx/sign_bkx_hosted_pair.py", "scripts/sign_bkx_hosted_pair-copy.py", "scripts/runtime/bkx_hosted_artifacts.py", "scripts/test_rel14_extra.py"} {
		if allowedOperationalPython(path) {
			t.Fatal("unreviewed Python path accepted: " + path)
		}
	}
}

func TestRepositoryPythonPurgeSeal(t *testing.T) {
	root := filepath.Clean(filepath.Join("..", ".."))

	forbiddenFiles := map[string]bool{
		"pyproject.toml":     true,
		"setup.cfg":          true,
		"setup.py":           true,
		"mypy.ini":           true,
		"pyrightconfig.json": true,
	}
	skipDirs := map[string]bool{
		".git":                 true,
		".devtool":             true,
		"artifacts":            true,
		"build":                true,
		"dist":                 true,
		".gradle":              true,
		".kotlin":              true,
		".cxx":                 true,
		".externalNativeBuild": true,
		"__pycache__":          true,
		".pytest_cache":        true,
		".mypy_cache":          true,
		".ruff_cache":          true,
		".pyright":             true,
		".venv":                true,
		"venv":                 true,
		// The deterministic GO16 archive is historical evidence, not an active path.
		filepath.ToSlash(filepath.Join("migration", "archive")): true,
	}

	err := filepath.WalkDir(root, func(path string, entry os.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		rel, err := filepath.Rel(root, path)
		if err != nil {
			return err
		}
		rel = filepath.ToSlash(rel)
		if rel == "." {
			return nil
		}
		if entry.IsDir() {
			if skipDirs[rel] || skipDirs[entry.Name()] {
				return filepath.SkipDir
			}
			return nil
		}
		for _, prefix := range []string{"src/bkx/", "tests/", "tools/go_migration/"} {
			if strings.HasPrefix(rel, prefix) {
				t.Errorf("forbidden Python-era active file remains: %s", rel)
			}
		}
		if forbiddenFiles[rel] || forbiddenFiles[entry.Name()] {
			t.Errorf("forbidden Python project file remains active: %s", rel)
		}
		// Refuse Python runtime/application and stray tooling, but allow only
		// the explicitly reviewed Devtool/Android support scripts.
		lower := strings.ToLower(entry.Name())
		if strings.HasSuffix(lower, ".pyc") || (strings.HasSuffix(lower, ".py") && !allowedOperationalPython(rel)) {
			t.Errorf("unreviewed Python source/bytecode remains: %s", rel)
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}

	mustNotContain := map[string][]string{
		".devtool.toml": {
			"bkx_reference",
			"[python]",
			"[python.package]",
			"python = \"python3\"",
		},
		".github/workflows/ci.yml": {
			"setup-python",
			"python3",
			"pip install",
			"pytest",
			"src/bkx",
		},
		"scripts/build-go-release.sh": {
			"python3",
			"PYTHONPATH",
			"src/bkx",
			"pyproject.toml",
		},
		"scripts/build-go-android-runtime.sh": {
			"PYTHONPATH",
			"src/bkx",
			"pyproject.toml",
		},
		"build-logic/android-verification.gradle.kts": {
			"python3",
			"PYTHONPATH",
			"src/bkx",
			"pyproject.toml",
		},
		"android/BKX.Android/app/build.gradle.kts": {
			"python3",
			"PYTHONPATH",
			"src/bkx",
			"pyproject.toml",
		},
	}
	for rel, needles := range mustNotContain {
		data, err := os.ReadFile(filepath.Join(root, filepath.FromSlash(rel)))
		if err != nil {
			t.Fatalf("read %s: %v", rel, err)
		}
		text := string(data)
		if rel == ".github/workflows/ci.yml" {
			var ok bool
			text, ok = reviewedCIPythonHook(text)
			if !ok {
				t.Error("CI must invoke exactly the reviewed infrastructure tests and no other python3 command")
			}
		}
		for _, needle := range needles {
			if strings.Contains(text, needle) {
				t.Errorf("active file %s contains forbidden Python dependency marker %q", rel, needle)
			}
		}
	}

	// Android's verified Go executable needs its strict ELF interpreter/page
	// inspector; do not mistakenly classify this as the retired Python app.
	goBuilder, err := os.ReadFile(filepath.Join(root, "scripts/build-go-android-runtime.sh"))
	if err != nil {
		t.Fatal(err)
	}
	if !reviewedRuntimePythonHook(string(goBuilder)) {
		t.Error("Android Go runtime builder does not use exactly the reviewed ELF verifier and instrumentation lock reader")
	}

	devtool, err := os.Open(filepath.Join(root, ".devtool.toml"))
	if err != nil {
		t.Fatal(err)
	}
	defer devtool.Close()
	scanner := bufio.NewScanner(devtool)
	sawGoTarget := false
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "[targets.bkx]" {
			sawGoTarget = true
		}
	}
	if err := scanner.Err(); err != nil {
		t.Fatal(err)
	}
	if !sawGoTarget {
		t.Fatal("Go production Devtool target [targets.bkx] is missing")
	}
}
