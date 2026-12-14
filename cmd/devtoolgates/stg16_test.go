package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestSTG16StorageRosterMatchesSource(t *testing.T) {
	root, err := repoRoot()
	if err != nil {
		t.Fatal(err)
	}
	expected, err := storageRosterMatchesSource(root)
	if err != nil || len(expected) != 57 {
		t.Fatalf("unexpected storage test roster: %d %v", len(expected), err)
	}
	ci, err := read(root, ".github/workflows/ci.yml")
	if err != nil || strings.Count(ci, "go run ./cmd/devtoolgates storage-hosted") != 1 {
		t.Fatal("exact hosted storage check missing", err)
	}
}

func TestSTG16HostedRosterRejectsIncompleteOrFailedResults(t *testing.T) {
	expected := map[storageTestID]bool{{"example.Storage", "caseA"}: true, {"example.Storage", "caseB"}: true}
	const a = `<testcase classname="example.Storage" name="caseA"/>`
	const b = `<testcase classname="example.Storage" name="caseB"/>`
	for name, payload := range map[string]string{
		"complete":    a + b,
		"missing":     a,
		"duplicate":   a + a + b,
		"failure":     a + `<testcase classname="example.Storage" name="caseB"><failure/></testcase>`,
		"error":       a + `<testcase classname="example.Storage" name="caseB"><error/></testcase>`,
		"skipped":     a + `<testcase classname="example.Storage" name="caseB"><skipped/></testcase>`,
		"wrong-class": a + strings.ReplaceAll(b, "example.Storage", "other.Storage"),
	} {
		t.Run(name, func(t *testing.T) {
			dir := t.TempDir()
			if err := os.WriteFile(filepath.Join(dir, "TEST-example.xml"), []byte("<testsuite>"+payload+"</testsuite>"), 0600); err != nil {
				t.Fatal(err)
			}
			count, err := verifyStorageResultDir(dir, expected)
			if name == "complete" {
				if err != nil || count != 2 {
					t.Fatalf("valid fixture refused: %d %v", count, err)
				}
			} else if err == nil {
				t.Fatal("invalid fixture accepted")
			}
		})
	}
	t.Run("symlink", func(t *testing.T) {
		dir := t.TempDir()
		p := filepath.Join(t.TempDir(), "actual.xml")
		if err := os.WriteFile(p, []byte("<testsuite>"+a+b+"</testsuite>"), 0600); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink(p, filepath.Join(dir, "TEST-example.xml")); err != nil {
			t.Fatal(err)
		}
		if _, err := verifyStorageResultDir(dir, expected); err == nil {
			t.Fatal("symlink report accepted")
		}
	})
}
