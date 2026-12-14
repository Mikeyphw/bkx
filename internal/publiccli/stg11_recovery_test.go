package publiccli

import (
	"bytes"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestSTG11RecoveryCommandRefusesTornJournal(t *testing.T) {
	base := filepath.Join(t.TempDir(), "backup.tar")
	if err := os.WriteFile(base, []byte("payload"), 0600); err != nil {
		t.Fatal(err)
	}
	journal := base + ".bkx-publish.json"
	if err := os.WriteFile(journal, []byte("torn"), 0600); err != nil {
		t.Fatal(err)
	}
	for _, flags := range [][]string{{"--json", "--dry-run"}, {"--json"}} {
		var out, errOut bytes.Buffer
		if code := Run(append(flags, "archive", "recover", base), &out, &errOut); code == 0 {
			t.Fatalf("accepted torn journal: %s %s", out.String(), errOut.String())
		}
		if got, e := os.ReadFile(journal); e != nil || string(got) != "torn" {
			t.Fatal("journal mutated", e)
		}
	}
	var out, errOut bytes.Buffer
	if code := Run([]string{"archive", "recover", "--help"}, &out, &errOut); code != 0 || !strings.Contains(out.String(), "archive recover") {
		t.Fatalf("missing help: %d %s", code, out.String())
	}
}
