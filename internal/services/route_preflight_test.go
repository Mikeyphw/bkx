package services

import (
	"errors"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
	"testing"

	"bkx/internal/berror"
	"bkx/internal/jobstore"
	"bkx/internal/models"
	"bkx/internal/repositorystore"
)

func routeProbe(t *testing.T, d *Dispatcher, op string, p map[string]any) map[string]string {
	t.Helper()
	result, err := d.Dispatch(OperationContext{RequestID: "route-test"}, routePreflightOperation, raw(map[string]any{"operation": op, "payload": p}))
	if err != nil {
		t.Fatal(err)
	}
	if len(result.Artifacts) != 1 || result.Artifacts[0].Label != "storage_route_preflight" {
		t.Fatalf("invalid preflight: %+v", result)
	}
	return result.Artifacts[0].Metadata
}

func TestStorageRouteReadOnlyAndBinding(t *testing.T) {
	d := &Dispatcher{}
	root := t.TempDir()
	src := filepath.Join(root, "source")
	if err := os.Mkdir(src, 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(src, "file"), []byte("payload"), 0644); err != nil {
		t.Fatal(err)
	}
	p := map[string]any{"path": src}
	metadata := routeProbe(t, d, "filesystem.list", p)
	if metadata["decision"] != "local" || len(metadata["binding"]) != 64 {
		t.Fatal(metadata)
	}
	p[routeBindingField] = metadata["binding"]
	if _, err := d.Dispatch(OperationContext{}, "filesystem.list", raw(p)); err != nil {
		t.Fatal(err)
	}
	p["path"] = root
	if _, err := d.Dispatch(OperationContext{}, "filesystem.list", raw(p)); berror.ExitCode(err) != berror.ExitUsage {
		t.Fatalf("stale identity allowed: %v", err)
	}
	dest := filepath.Join(root, "not-created", "child")
	plan := map[string]any{"source": map[string]any{"staged_path": src}, "destination": map[string]any{"staged_directory_path": dest}}
	if m := routeProbe(t, d, "backup.create", plan); m["decision"] != "local" {
		t.Fatal(m)
	}
	if _, err := os.Stat(dest); !os.IsNotExist(err) {
		t.Fatalf("probe mutated destination: %v", err)
	}
}
func TestStorageRouteRefusesInvalidPathsWithoutRoot(t *testing.T) {
	d := &Dispatcher{}
	for _, path := range []string{"content://provider/document/123", "file:///tmp/x", "file:/tmp/x", "/proc/self/status", "relative/path", "/tmp/../etc", "https://example.test/path"} {
		_, err := d.Dispatch(OperationContext{}, routePreflightOperation, raw(map[string]any{"operation": "filesystem.list", "payload": map[string]any{"path": path}}))
		if berror.ExitCode(err) != berror.ExitUsage {
			t.Fatalf("invalid %s: %v", path, err)
		}
	}
	if m := routeProbe(t, d, "filesystem.list", map[string]any{"path": "rclone://remote/folder"}); m["decision"] != "local" {
		t.Fatal(m)
	}
	missing := filepath.Join(t.TempDir(), "missing")
	if _, err := d.Dispatch(OperationContext{}, routePreflightOperation, raw(map[string]any{"operation": "filesystem.list", "payload": map[string]any{"path": missing}})); berror.ExitCode(err) != berror.ExitNotFound {
		t.Fatalf("missing: %v", err)
	}
	if routePermission(syscall.EROFS) || routePermission(syscall.ENOENT) || routePermission(syscall.EIO) || !routePermission(syscall.EACCES) || !routePermission(syscall.EPERM) {
		t.Fatal("invalid escalation classification")
	}
	link := filepath.Join(t.TempDir(), "link")
	if err := os.Symlink("/proc", link); err != nil {
		t.Fatal(err)
	}
	_, _, err := routeLocalPath(routePath{Path: link, Destination: true})
	if berror.ExitCode(err) != berror.ExitUsage {
		t.Fatalf("symlink protected path: %v", err)
	}
	if routeMountBoundary("/storage/ABCD-1234/a/b") != "/storage/ABCD-1234" || routeMountBoundary("/storage/emulated/10/a") != "/storage/emulated/10" {
		t.Fatal("mount boundary")
	}
	if _, err := d.Dispatch(OperationContext{Cancelled: func() bool { return true }}, routePreflightOperation, raw(map[string]any{})); !errors.Is(err, ErrCancelled) {
		t.Fatal(err)
	}
}
func TestStorageRouteSavedIdentityChanges(t *testing.T) {
	root := t.TempDir()
	d := NewWithStores(mustStore(t, filepath.Join(root, "runs.jsonl")), repositorystore.New(filepath.Join(root, "repos.json")), jobstore.New(filepath.Join(root, "jobs.json")))
	src := filepath.Join(root, "source")
	if err := os.Mkdir(src, 0755); err != nil {
		t.Fatal(err)
	}
	spec := models.NewOperationSpecV2("backup.create", map[string]any{"sources": []string{src}, "destination": filepath.Join(root, "out"), "compression": map[string]any{"algorithm": "gzip", "level": 3}, "verify": true, "skip_symlinks": true})
	job := map[string]any{"job_id": "route-job", "name": "Route job", "operation": spec}
	if _, err := d.Dispatch(OperationContext{}, "jobs.create", raw(job)); err != nil {
		t.Fatal(err)
	}
	p := map[string]any{"job_id": "route-job"}
	m := routeProbe(t, d, "jobs.plan", p)
	job["expected_revision"] = 1
	job["name"] = "Updated route job"
	if _, err := d.Dispatch(OperationContext{}, "jobs.update", raw(job)); err != nil {
		t.Fatal(err)
	}
	p[routeBindingField] = m["binding"]
	if _, err := d.Dispatch(OperationContext{}, "jobs.plan", raw(p)); berror.ExitCode(err) != berror.ExitUsage {
		t.Fatalf("changed job accepted: %v", err)
	}
}

// Run a genuine permission denial as a non-root UID, even in root-owned Linux
// qualification containers. Non-root hosts exercise the same code directly.
func TestStorageRoutePermissionFallback(t *testing.T) {
	if child := os.Getenv("BKX_ROUTE_TEST_CHILD"); child != "" {
		if os.Geteuid() == 0 {
			t.Fatal("fixture must not run as root")
		}
		assertDeniedRoute(t, child)
		return
	}
	root, err := os.MkdirTemp("", "bkx-route-uid-")
	if err != nil {
		t.Fatal(err)
	}
	defer os.RemoveAll(root)
	if err := os.Chmod(root, 0755); err != nil {
		t.Fatal(err)
	}
	secret := filepath.Join(root, "hidden")
	if err := os.Mkdir(secret, 0000); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(secret, 0700)
	if os.Geteuid() != 0 {
		assertDeniedRoute(t, root)
		return
	}
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	in, err := os.Open(exe)
	if err != nil {
		t.Fatal(err)
	}
	defer in.Close()
	out, err := os.OpenFile(filepath.Join(root, "testbin"), os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0755)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = io.Copy(out, in); err != nil {
		out.Close()
		t.Fatal(err)
	}
	if err = out.Close(); err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command(out.Name(), "-test.run=^TestStorageRoutePermissionFallback$", "-test.v")
	cmd.SysProcAttr = &syscall.SysProcAttr{Credential: &syscall.Credential{Uid: 65534, Gid: 65534}}
	cmd.Env = append(os.Environ(), "BKX_ROUTE_TEST_CHILD="+root)
	result, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("unprivileged probe: %v\n%s", err, result)
	}
	t.Log(string(result))
	if m := routeProbe(t, &Dispatcher{}, "filesystem.list", map[string]any{"path": secret}); m["decision"] != "local" {
		t.Fatal(m)
	}
}
func assertDeniedRoute(t *testing.T, root string) {
	d := &Dispatcher{}
	secret := filepath.Join(root, "hidden")
	if m := routeProbe(t, d, "filesystem.list", map[string]any{"path": secret}); m["decision"] != "root" {
		t.Fatal(m)
	}
	p := map[string]any{"source": map[string]any{"staged_path": root}, "destination": map[string]any{"staged_directory_path": filepath.Join(root, "out")}, "filters": map[string]any{"include_patterns": []string{"*.txt"}}}
	if m := routeProbe(t, d, "backup.plan", p); m["decision"] != "root" {
		t.Fatal(m)
	}
}
