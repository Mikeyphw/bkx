//go:build linux

package main

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"

	"bkx/internal/bridge"
)

// Actual concurrent NDJSON process, dispatcher, rclone child cancellation and
// backup.create. The remote executable is a deterministic local fixture, not
// a claim of live Drive or Android Binder qualification.
func TestDirectorySessionCancellationAndBackupIsolation(t *testing.T) {
	root := t.TempDir()
	write := func(name, value string, mode os.FileMode) string {
		t.Helper()
		p := filepath.Join(root, name)
		if e := os.WriteFile(p, []byte(value), mode); e != nil {
			t.Fatal(e)
		}
		return p
	}
	marker := filepath.Join(root, "listing-started")
	runtime := write("rclone", "#!/bin/sh\ncase \"$1\" in\nlsjson) : > \"$BKX_TEST_LIST_STARTED\"; printf '[{\"Name\":\"fixture\",\"Path\":\"fixture\"},'; exec sleep 60;;\n*) exit 9;;\nesac\n", 0700)
	config := write("rclone.conf", "[drive]\ntype = local\n", 0600)
	source := write("source.txt", "verified backup payload", 0600)
	dest := filepath.Join(root, "archives")
	if e := os.Mkdir(dest, 0700); e != nil {
		t.Fatal(e)
	}
	exe, e := os.Executable()
	if e != nil {
		t.Fatal(e)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, exe, "-test.run=^TestProviderSessionHelper$")
	cmd.Env = append(os.Environ(), "BKX_TEST_PROVIDER_SESSION=1", "BKX_TEST_PROVIDER_RUNS="+filepath.Join(root, "runs.jsonl"), "HOME="+root, "XDG_STATE_HOME="+filepath.Join(root, "state"), "BKX_STATE_DIR="+filepath.Join(root, "bkx-state"), "BKX_RCLONE_PATH="+runtime, "BKX_RCLONE_CONFIG="+config, "BKX_TEST_LIST_STARTED="+marker)
	in, e := cmd.StdinPipe()
	if e != nil {
		t.Fatal(e)
	}
	out, e := cmd.StdoutPipe()
	if e != nil {
		t.Fatal(e)
	}
	cmd.Stderr = os.Stderr
	if e = cmd.Start(); e != nil {
		t.Fatal(e)
	}
	defer func() { _ = in.Close(); _ = cmd.Process.Kill(); _ = cmd.Wait() }()
	encoder, decoder := json.NewEncoder(in), json.NewDecoder(out)
	send := func(id, entry, requestID, op string, p map[string]any) {
		t.Helper()
		command := map[string]any{"id": id, "entrypoint": entry, "request_id": requestID}
		if entry == "execute" {
			command["request"] = map[string]any{"protocol_version": 1, "request_id": requestID, "operation": op, "payload": p}
		}
		if e := encoder.Encode(command); e != nil {
			t.Fatal(e)
		}
	}
	receive := func() (string, bridge.Result) {
		t.Helper()
		var reply struct {
			ID    string        `json:"id"`
			Value bridge.Result `json:"value"`
		}
		if e := decoder.Decode(&reply); e != nil {
			t.Fatal(e)
		}
		if reply.Value.ProtocolVersion != 1 {
			t.Fatalf("invalid reply: %+v", reply)
		}
		return reply.ID, reply.Value
	}
	p := map[string]any{"sources": []any{map[string]any{"staged_path": source}}, "destination": map[string]any{"path": dest}, "archive": map[string]any{"archive_name": "isolated", "compression": "gzip", "verification": map[string]any{"verify_after_create": true}}}
	send("plan", "execute", "plan", "backup.plan", p)
	id, plan := receive()
	if id != "plan" || plan.Status != "success" || len(plan.Artifacts) == 0 || plan.Artifacts[0].SHA256 == nil {
		t.Fatal(id, plan)
	}
	p["plan_request_id"] = "plan"
	p["plan_token"] = *plan.Artifacts[0].SHA256
	listing := map[string]any{"path": "rclone://drive/root", "limit": 64, "offset": 0, "directory_snapshot_id": "00000000-0000-4000-8000-000000000094", "directory_page_metadata": true, "directory_adaptive_pages": true}
	send("listing", "execute", "listing", "filesystem.list", listing)
	deadline := time.Now().Add(10 * time.Second)
	for {
		if _, e := os.Stat(marker); e == nil {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("remote child never started")
		}
		time.Sleep(10 * time.Millisecond)
	}
	// Require the production dispatcher to observe a decoded remote row, not
	// just the generic bridge preparing state or the child's launch marker.
	for {
		send("progress", "progress", "listing", "", nil)
		var reply struct {
			ID    string           `json:"id"`
			Value *bridge.Progress `json:"value"`
		}
		if e := decoder.Decode(&reply); e != nil {
			t.Fatal(e)
		}
		if reply.ID != "progress" {
			t.Fatal(reply.ID)
		}
		if reply.Value != nil && reply.Value.Phase == "remote-listing" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("No decoded remote row progress")
		}
		time.Sleep(10 * time.Millisecond)
	}
	send("create", "execute", "create", "backup.create", p)
	send("stop", "cancel", "listing", "", nil)
	results := map[string]bridge.Result{}
	for i := 0; i < 3; i++ {
		id, r := receive()
		if _, exists := results[id]; exists {
			t.Fatal("duplicate reply", id)
		}
		results[id] = r
	}
	if results["stop"].RequestID != "listing" || results["stop"].Status != "success" || results["listing"].RequestID != "listing" || results["listing"].Status != "cancelled" || len(results["listing"].Artifacts) != 0 {
		t.Fatal(results)
	}
	created := results["create"]
	if created.RequestID != "create" || created.Status != "success" || len(created.Artifacts) != 1 || created.Artifacts[0].SHA256 == nil {
		t.Fatal(created)
	}
	if _, e := os.Stat(created.Artifacts[0].Path); e != nil {
		t.Fatal(e)
	}
	// Verify the same live runtime still executes adaptive paging and replay.
	native := filepath.Join(root, "rows")
	if e := os.Mkdir(native, 0700); e != nil {
		t.Fatal(e)
	}
	for i := 0; i < 131; i++ {
		if e := os.WriteFile(filepath.Join(native, fmt.Sprintf("item-%03d.zip", i)), nil, 0600); e != nil {
			t.Fatal(e)
		}
	}
	listing["path"] = native
	listing["directory_snapshot_id"] = "00000000-0000-4000-8000-000000000095"
	listing["directory_projection"] = `{"query":"zip","kind":"Files","sort":"Name","descending":true}`
	offset := 0
	for _, count := range []int{64, 64, 3} {
		listing["offset"] = offset
		requestID := fmt.Sprintf("page-%d", offset)
		send(requestID, "execute", requestID, "filesystem.list", listing)
		id, r := receive()
		if id != requestID || r.RequestID != requestID || r.Status != "success" || r.DirectoryPage == nil || r.DirectoryPage.Version != 2 || r.DirectoryPage.Offset != offset || r.DirectoryPage.Total != 131 || r.DirectoryPage.HasMore != (offset+count < 131) || len(r.Artifacts) != count {
			t.Fatal(id, r)
		}
		for i, a := range r.Artifacts {
			if filepath.Base(a.Path) != fmt.Sprintf("item-%03d.zip", 130-offset-i) {
				t.Fatal(a)
			}
		}
		offset += count
	}
	listing["offset"] = 0
	listing["directory_replay"] = true
	send("replay", "execute", "replay", "filesystem.list", listing)
	id, r := receive()
	if id != "replay" || r.Status != "success" || len(r.Artifacts) != 64 || filepath.Base(r.Artifacts[0].Path) != "item-130.zip" {
		t.Fatal(id, r)
	}
}
