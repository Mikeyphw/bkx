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

func TestSnapshotBindingChangesForSameSizeAndMtimeExecutable(t *testing.T) {
	r, _ := fakeRuntime(t)
	before, e := os.Stat(r.Executable)
	if e != nil {
		t.Fatal(e)
	}
	key, e := r.SnapshotBinding("rclone://drive/root")
	if e != nil {
		t.Fatal(e)
	}
	data, e := os.ReadFile(r.Executable)
	if e != nil {
		t.Fatal(e)
	}
	data[len(data)-1] ^= 1
	if e = os.WriteFile(r.Executable, data, 0755); e != nil {
		t.Fatal(e)
	}
	if e = os.Chtimes(r.Executable, before.ModTime(), before.ModTime()); e != nil {
		t.Fatal(e)
	}
	next, e := r.SnapshotBinding("rclone://drive/root")
	if e != nil || next == key {
		t.Fatal("changed executable not detected", e)
	}
}
func TestOversizeConfigRejected(t *testing.T) {
	r, _ := fakeRuntime(t)
	f, e := os.OpenFile(r.Config, os.O_WRONLY, 0600)
	if e != nil {
		t.Fatal(e)
	}
	if e = f.Truncate(maxConfigBytes + 1); e != nil {
		t.Fatal(e)
	}
	f.Close()
	if _, e = r.ConfiguredRemoteNames(); e == nil {
		t.Fatal("oversize config accepted")
	}
	if _, e = r.SnapshotBinding("rclone://drive/root"); e == nil {
		t.Fatal("oversize config snapshot accepted")
	}
}
