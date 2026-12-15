package services

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestPrivilegedMountCatalog(t *testing.T) {
	const table = `10 1 8:1 / /mnt/media_rw/Card\040One rw,nosuid - exfat /dev/block/sda1 rw
11 1 8:2 / /mnt/media_rw/ReadOnly rw - vfat /dev/block/sdb1 ro
12 10 8:1 /inner /mnt/media_rw/Card\040One/nested rw - ext4 /dev/block/sda1 rw
13 1 8:3 / /mnt/media_rw/stack rw - ext4 /dev/block/sdc1 rw
14 1 8:4 / /mnt/media_rw/stack rw - ext4 /dev/block/sdd1 rw
15 1 0:44 / /mnt/media_rw/fake rw - tmpfs tmpfs rw
16 1 8:5 /sub /mnt/media_rw/bind rw - ext4 /dev/block/sde1 rw
17 1 8:6 / /storage/public rw - vfat /dev/block/sdf1 rw
`
	rows, err := parseMountInfo(strings.NewReader(table))
	if err != nil {
		t.Fatal(err)
	}
	mounts := mediaMounts(rows)
	if len(mounts) != 2 || mounts[0].path != "/mnt/media_rw/Card One" || mounts[0].readOnly || !mounts[1].readOnly {
		t.Fatalf("unexpected catalog: %+v", mounts)
	}
	if _, err = observedMediaMount(rows, mounts[0].path+"/nested/file"); err == nil {
		t.Fatal("nested mount admitted")
	}
	if _, err = observedMediaMount(rows, mounts[0].path+"other"); err == nil {
		t.Fatal("prefix escape admitted")
	}
	if _, err = observedMediaMount(rows, mounts[0].path+"/file"); err != nil {
		t.Fatal(err)
	}
	a := mountIdentity("mnt:[1]", mounts[0])
	changed := mounts[0]
	changed.id = "99"
	if len(a) != 64 || a == mountIdentity("mnt:[2]", mounts[0]) || a == mountIdentity("mnt:[1]", changed) {
		t.Fatal("identity did not bind mount and namespace")
	}
	changed = mounts[0]
	changed.readOnly = true
	if a == mountIdentity("mnt:[1]", changed) {
		t.Fatal("identity did not bind access mode")
	}
	for _, bad := range []string{"", strings.ReplaceAll(table, `\040`, `\999`), table + strings.Split(table, "\n")[0] + "\n", strings.ReplaceAll(table, "rw,nosuid", "rw,ro"), strings.ReplaceAll(table, "8:1", "bad"), strings.ReplaceAll(table, "/mnt/media_rw/Card", "/mnt/media_rw/../Card")} {
		if _, err := parseMountInfo(strings.NewReader(bad)); err == nil {
			t.Fatalf("admitted invalid table %q", bad)
		}
	}
}

func TestPrivilegedMountDescriptorBoundary(t *testing.T) {
	dir := t.TempDir()
	real, err := filepath.EvalSymlinks(dir)
	if err != nil {
		t.Fatal(err)
	}
	dir = real
	file := filepath.Join(dir, "file")
	if err = os.WriteFile(file, []byte("payload"), 0600); err != nil {
		t.Fatal(err)
	}
	if err = os.Mkdir(filepath.Join(dir, "folder"), 0700); err != nil {
		t.Fatal(err)
	}
	if err = os.Symlink("/proc", filepath.Join(dir, "escape")); err != nil {
		t.Fatal(err)
	}
	f, err := os.Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	id, err := descriptorMountID(int(f.Fd()))
	f.Close()
	if err != nil {
		t.Fatal(err)
	}
	raw, err := os.Open("/proc/self/mountinfo")
	if err != nil {
		t.Fatal(err)
	}
	rows, err := parseMountInfo(raw)
	raw.Close()
	if err != nil {
		t.Fatal(err)
	}
	var m mountRecord
	for _, r := range rows {
		if r.id == id {
			m = r
			break
		}
	}
	if m.id == "" {
		t.Fatal("missing actual descriptor mount")
	}
	m.path = dir
	for _, path := range []string{dir, file, filepath.Join(dir, "folder")} {
		f, e := openMediaPath(path, m, false)
		if e != nil {
			t.Fatal(e)
		}
		entry, e := descriptorEntry(f, path)
		f.Close()
		if e != nil || entry.Path != path {
			t.Fatalf("descriptor entry: %v %v", entry, e)
		}
	}
	for _, path := range []string{filepath.Join(dir, "escape"), filepath.Join(dir, "escape", "self"), dir + "/../other", dir + "/missing"} {
		f, e := openMediaPath(path, m, false)
		if e == nil {
			f.Close()
			t.Fatalf("admitted %s", path)
		}
	}
	changed := m
	changed.id = fmt.Sprint("9999999999")
	if f, e := openMediaPath(file, changed, false); e == nil {
		f.Close()
		t.Fatal("replacement mount admitted")
	}
	if f, e := openMediaPath(file, m, true); e == nil {
		f.Close()
		t.Fatal("file admitted as directory")
	}
}

func TestPrivilegedSnapshotTopologyBinding(t *testing.T) {
	m := mountRecord{id: "1", path: "/mnt/media_rw/card", device: "8:1"}
	nested := mountRecord{id: "2", parent: "1", path: m.path + "/nested", device: "8:1"}
	unrelated := mountRecord{id: "3", path: "/other"}
	original := privilegedTopology("identity", m, []mountRecord{m, nested, unrelated})
	if original != privilegedTopology("identity", m, []mountRecord{nested, m}) {
		t.Fatal("ordering or unrelated mounts change binding")
	}
	if original == privilegedTopology("identity", m, []mountRecord{m}) {
		t.Fatal("removed nested mount ignored")
	}
	nested.id = "4"
	if original == privilegedTopology("identity", m, []mountRecord{m, nested}) {
		t.Fatal("replaced nested mount ignored")
	}
}
