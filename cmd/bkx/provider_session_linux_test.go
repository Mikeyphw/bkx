//go:build linux

package main

import (
	"bufio"
	"encoding/hex"
	"encoding/json"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"bkx/internal/bridge"
	"bkx/internal/providerstream"
	"bkx/internal/runstore"
)

func TestProviderSessionHelper(t *testing.T) {
	if os.Getenv("BKX_TEST_PROVIDER_SESSION") != "1" {
		return
	}
	os.Exit(runInternal([]string{"android-runtime", "bridge-session", os.Getenv("BKX_TEST_PROVIDER_RUNS")}))
}

func TestProviderSessionArchiveRoundTrip(t *testing.T) {
	root := t.TempDir()
	history := filepath.Join(root, "runs.jsonl")
	dest := filepath.Join(root, "archives")
	if err := os.Mkdir(dest, 0700); err != nil {
		t.Fatal(err)
	}
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command(exe, "-test.run=^TestProviderSessionHelper$")
	cmd.Env = append(os.Environ(), "BKX_TEST_PROVIDER_SESSION=1", "BKX_TEST_PROVIDER_RUNS="+history, "HOME="+root, "XDG_STATE_HOME="+filepath.Join(root, "state"), "BKX_STATE_DIR="+filepath.Join(root, "bkx-state"))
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
	decoder := json.NewDecoder(bufio.NewReader(out))
	seq := 0
	call := func(entry, id string, request any) json.RawMessage {
		t.Helper()
		seq++
		command := map[string]any{"id": strconv.Itoa(seq), "entrypoint": entry, "request_id": id, "request": request}
		data, e := json.Marshal(command)
		if e != nil {
			t.Fatal(e)
		}
		if _, e = in.Write(append(data, '\n')); e != nil {
			t.Fatal(e)
		}
		var r struct {
			ID    string          `json:"id"`
			Value json.RawMessage `json:"value"`
		}
		if e = decoder.Decode(&r); e != nil {
			t.Fatal(e)
		}
		if r.ID != strconv.Itoa(seq) {
			t.Fatal("bad reply identity")
		}
		return r.Value
	}
	execute := func(id, op string, p map[string]any) bridge.Result {
		t.Helper()
		data := call("execute", id, map[string]any{"protocol_version": 1, "request_id": id, "operation": op, "payload": p})
		var r bridge.Result
		if e := json.Unmarshal(data, &r); e != nil {
			t.Fatal(e)
		}
		if r.RequestID != id {
			t.Fatalf("unexpected result: %s", data)
		}
		return r
	}
	offer := func(id, op, path string, ref providerstream.Ref) {
		t.Helper()
		data := call("provider.offer", id, map[string]any{"operation": op, "ref": ref})
		var offer providerstream.OfferReply
		if e := json.Unmarshal(data, &offer); e != nil || offer.SocketName == "" {
			t.Fatalf("offer refused %s %v", data, e)
		}
		c, e := net.DialUnix("unix", nil, &net.UnixAddr{Name: "@" + offer.SocketName, Net: "unix"})
		if e != nil {
			t.Fatal(e)
		}
		defer c.Close()
		_ = c.SetDeadline(time.Now().Add(5 * time.Second))
		nonce, e := hex.DecodeString(offer.Nonce)
		if e != nil {
			t.Fatal(e)
		}
		f, e := os.Open(path)
		if e != nil {
			t.Fatal(e)
		}
		_, _, e = c.WriteMsgUnix([]byte{providerstream.ProtocolVersion}, syscall.UnixRights(int(f.Fd())), nil)
		_ = f.Close()
		if e != nil {
			t.Fatal(e)
		}
		if _, e = c.Write(nonce); e != nil {
			t.Fatal(e)
		}
		ack := []byte{0}
		if _, e = io.ReadFull(c, ack); e != nil || ack[0] != 1 {
			t.Fatalf("ack %v %v", ack, e)
		}
	}
	src := filepath.Join(root, "private-provider-source")
	native := filepath.Join(root, "native.txt")
	if e = os.WriteFile(src, []byte("hello"), 0600); e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(native, []byte("world"), 0600); e != nil {
		t.Fatal(e)
	}
	ref := providerstream.Ref{ID: strings.Repeat("1", 32), Name: "provider.txt", Size: 5}
	p := map[string]any{"sources": []any{map[string]any{"provider_document": ref}, map[string]any{"staged_path": native}}, "destination": map[string]any{"path": dest}, "archive": map[string]any{"archive_name": "direct", "compression": "gzip", "verification": map[string]any{"verify_after_create": true}}}
	pre := execute("preflight", "storage.route_preflight", map[string]any{"operation": "backup.plan", "payload": p})
	if pre.Status != "success" {
		t.Fatalf("preflight: %+v", pre)
	}
	if r := execute("unadmitted", "backup.plan", p); r.Status == "success" {
		t.Fatal("unadmitted provider ref accepted")
	}
	offer("preview", "backup.plan", src, ref)
	plan := execute("preview", "backup.plan", p)
	if plan.Status != "success" || plan.Metrics == nil || *plan.Metrics.FilesTotal != 2 || *plan.Metrics.BytesTotal != 10 {
		t.Fatalf("plan %+v", plan)
	}
	p["plan_request_id"] = "preview"
	p["plan_token"] = *plan.Artifacts[0].SHA256
	if e = os.WriteFile(src, []byte("HELLO"), 0600); e != nil {
		t.Fatal(e)
	}
	offer("stale", "backup.create", src, ref)
	if r := execute("stale", "backup.create", p); r.Status == "success" {
		t.Fatal("mutated source accepted")
	}
	if _, e = os.Stat(filepath.Join(dest, "direct.bakery")); !os.IsNotExist(e) {
		t.Fatal("stale preview created output")
	}
	if e = os.WriteFile(src, []byte("hello"), 0600); e != nil {
		t.Fatal(e)
	}
	offer("create", "backup.create", src, ref)
	created := execute("create", "backup.create", p)
	if created.Status != "success" || len(created.Artifacts) != 1 {
		t.Fatalf("create %+v", created)
	}
	archive := created.Artifacts[0].Path
	st, e := os.Stat(archive)
	if e != nil {
		t.Fatal(e)
	}
	aref := providerstream.Ref{ID: strings.Repeat("2", 32), Name: "direct.bakery", Size: st.Size()}
	a := map[string]any{"archive": map[string]any{"archive_id": "provider-selection", "provider_document": aref}, "page": map[string]any{"page_size": 10}}
	for _, op := range []string{"archive.info", "archive.browse", "archive.verify"} {
		offer(op, op, archive, aref)
		r := execute(op, op, a)
		if r.Status != "success" {
			t.Fatalf("%s: %+v", op, r)
		}
		if op == "archive.browse" && (len(r.Artifacts) != 2 || r.Artifacts[0].Path != "native.txt" || r.Artifacts[1].Path != "provider.txt") {
			t.Fatalf("browse %+v", r)
		}
		if op == "archive.verify" && *r.Artifacts[0].SHA256 != *created.Artifacts[0].SHA256 {
			t.Fatal("digest changed")
		}
	}
	if r := execute("replay-ref", "archive.info", a); r.Status == "success" {
		t.Fatal("descriptor replay accepted")
	}
	if r := execute("restore-ref", "restore.preview", a); r.Status == "success" {
		t.Fatal("direct provider restore accepted")
	}
	if e = in.Close(); e != nil {
		t.Fatal(e)
	}
	if e = cmd.Wait(); e != nil {
		t.Fatal(e)
	}
	store, e := runstore.New(history, 100, false)
	if e != nil {
		t.Fatal(e)
	}
	rows, e := store.List(20, "")
	if e != nil {
		t.Fatal(e)
	}
	found := false
	for _, row := range rows {
		if row.RunID == "create" {
			found = true
			if runstore.IsReplayable(row) {
				t.Fatal("provider backup replayable without reselection")
			}
		}
	}
	if !found {
		t.Fatal("missing run history")
	}
}
