package services

import (
	"bkx/internal/jobstore"
	"bkx/internal/repositorystore"
	"bkx/internal/runstore"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestSavedStorageRevisionAndRouteBinding(t *testing.T) {
	root := t.TempDir()
	d := NewWithStores(mustStore(t, filepath.Join(root, "runs.jsonl")), repositorystore.New(filepath.Join(root, "repos.json")), jobstore.New(filepath.Join(root, "jobs.json")))
	lease := filepath.Join(root, "bkx", "provider-staging", "item-1-"+strings.Repeat("a", 32))
	if err := os.MkdirAll(lease, 0700); err != nil {
		t.Fatal(err)
	}
	file := filepath.Join(lease, "photo.txt")
	if err := os.WriteFile(file, []byte("content"), 0600); err != nil {
		t.Fatal(err)
	}
	dest := filepath.Join(root, "out")
	if err := os.Mkdir(dest, 0700); err != nil {
		t.Fatal(err)
	}
	uri := "content://documents/document/a"
	_, err := d.Dispatch(OperationContext{}, "jobs.create", raw(map[string]any{"job_id": "photo", "name": "photo", "enabled": true, "operation": map[string]any{"schema_version": 2, "operation": "backup.create", "parameters": map[string]any{"sources": []string{uri}, "destination": dest, "engine": "bakery", "compression": map[string]any{"algorithm": "gzip", "level": 3}, "verify": true}}}))
	if err != nil {
		t.Fatal(err)
	}
	p := map[string]any{"job_id": "photo", "expected_revision": 1, savedStorageResolutionField: map[string]any{uri: map[string]any{"path": file}}}
	ctx := OperationContext{Owner: "android"}
	if _, err = d.Dispatch(OperationContext{}, "jobs.plan", raw(p)); err == nil {
		t.Fatal("non-app resolution accepted")
	}
	if _, err = d.Dispatch(ctx, "jobs.plan", raw(p)); err == nil {
		t.Fatal("unbound resolution accepted")
	}
	probe := func(op string) string {
		r, e := d.Dispatch(ctx, "storage.route_preflight", raw(map[string]any{"operation": op, "payload": p}))
		if e != nil {
			t.Fatal(e)
		}
		return r.Artifacts[0].Metadata["binding"]
	}
	p[routeBindingField] = probe("jobs.plan")
	if _, err = d.Dispatch(ctx, "jobs.plan", raw(p)); err != nil {
		t.Fatal(err)
	}
	delete(p, routeBindingField)
	p[routeBindingField] = probe("jobs.run")
	result, err := d.Dispatch(OperationContext{Owner: "android", RequestID: "saved-photo-run"}, "jobs.run", raw(p))
	if err != nil || result.Status != StatusSuccess || len(result.Artifacts) != 1 {
		t.Fatalf("backup: %+v %v", result, err)
	}
	record, err := d.RunStore.Get("saved-photo-run")
	if err != nil || record == nil || len(record.SourcePaths) != 1 || record.SourcePaths[0] != uri || runstore.IsReplayable(*record) {
		t.Fatalf("history: %+v %v", record, err)
	}
	delete(p, routeBindingField)
	p[routeBindingField] = probe("jobs.plan")
	if err = os.Rename(file, file+".old"); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(file, []byte("other"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err = d.Dispatch(ctx, "jobs.plan", raw(p)); err == nil {
		t.Fatal("replaced lease accepted")
	}
	delete(p, routeBindingField)
	p["expected_revision"] = 2
	if _, err = d.Dispatch(ctx, "storage.route_preflight", raw(map[string]any{"operation": "jobs.plan", "payload": p})); err == nil {
		t.Fatal("stale revision accepted")
	}
}

func TestSavedProviderDestinationIsStageOnly(t *testing.T) {
	root := t.TempDir()
	d := NewWithStores(mustStore(t, filepath.Join(root, "runs.jsonl")), repositorystore.New(filepath.Join(root, "repos.json")), jobstore.New(filepath.Join(root, "jobs.json")))
	source := filepath.Join(root, "photo.txt")
	if err := os.WriteFile(source, []byte("photo"), 0600); err != nil {
		t.Fatal(err)
	}
	dest := filepath.Join(root, "bkx-provider-output", "export-"+strings.Repeat("b", 32))
	if err := os.MkdirAll(dest, 0700); err != nil {
		t.Fatal(err)
	}
	uri := "content://documents/tree/a"
	_, err := d.Dispatch(OperationContext{}, "jobs.create", raw(map[string]any{"job_id": "export", "name": "export", "enabled": true, "operation": map[string]any{"schema_version": 2, "operation": "backup.create", "parameters": map[string]any{"sources": []string{source}, "destination": uri, "engine": "bakery", "compression": map[string]any{"algorithm": "gzip", "level": 3}, "verify": true}}}))
	if err != nil {
		t.Fatal(err)
	}
	p := map[string]any{"job_id": "export", "expected_revision": 1, savedStorageResolutionField: map[string]any{uri: map[string]any{"path": dest}}}
	ctx := OperationContext{Owner: "android", RequestID: "saved-export-run"}
	probe, err := d.Dispatch(ctx, "storage.route_preflight", raw(map[string]any{"operation": "jobs.run", "payload": p}))
	if err != nil {
		t.Fatal(err)
	}
	p[routeBindingField] = probe.Artifacts[0].Metadata["binding"]
	result, err := d.Dispatch(ctx, "jobs.run", raw(p))
	if err != nil || result.Status != StatusSuccess || len(result.Artifacts) != 1 || result.Artifacts[0].Metadata["saf_stage_only"] != "true" {
		t.Fatalf("stage result: %+v %v", result, err)
	}
	record, err := d.RunStore.Get("saved-export-run")
	if err != nil || record != nil {
		t.Fatalf("unpublished stage recorded as run: %+v %v", record, err)
	}
}

func TestSavedStoragePrivateNamespacesAndAliases(t *testing.T) {
	for _, p := range []string{"/data/user/0/app/cache/bkx/provider-staging", "/data/user/0/app/files/bkx-provider-output", "/data/user/0/app/files/bkx/requests", "/data/user/0/app/files/bkx/requests/x", "/data/user/0/app/cache/bkx/a/../provider-staging", "/storage/USB/photos", "/mnt/media_rw"} {
		if !legacyUnstableSavedPath(p) {
			t.Errorf("accepted unstable path %q", p)
		}
	}
	for _, p := range []string{"/storage/emulated/0/Documents/requests", "/storage/emulated/0/Documents/provider-staging", "/storage/emulated/0/Documents/bkx-provider-output-old", "/storage/SDCARD0/photos"} {
		if legacyUnstableSavedPath(p) {
			t.Errorf("rejected ordinary path %q", p)
		}
	}
}
