package rcloneops

import (
	"context"
	"io"
	"os"
	"strings"
	"testing"
)

func TestSnapshotBufferDoesNotBypassLimitThroughIOCopy(t *testing.T) {
	b := snapshotBuffer{limit: 4}
	_, err := io.Copy(&b, strings.NewReader("12345"))
	if err == nil || !b.overflow || b.buffer.Len() > 4 {
		t.Fatal(err, b.overflow, b.buffer.Len())
	}
}
func TestRemoteSnapshotRejectsOversizedAndMalformedArray(t *testing.T) {
	r, _ := fakeRuntime(t)
	for _, body := range []string{`[{"Name":"a","Path":"a"},{"Name":"b","Path":"b"}]`, `[{"Name":"a","Path":"a"}] false`, `null`} {
		if err := os.WriteFile(r.Executable, []byte("#!/bin/sh\nprintf '%s\\n' '"+body+"'\n"), 0755); err != nil {
			t.Fatal(err)
		}
		if rows, err := r.ListSnapshot(context.Background(), "rclone://drive/root", 1); err == nil || rows != nil {
			t.Fatal(body, rows, err)
		}
	}
}
