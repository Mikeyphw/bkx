package dirpage

import (
	"encoding/json"
	"testing"
)

func TestStructuredPageNameIsNotProtocol(t *testing.T) {
	r := Request{Path: "/alias", SnapshotID: "snap", Hidden: true, Limit: 500, Enabled: true}
	resolved := "/actual. More entries are available"
	for _, tc := range []struct {
		offset, returned, total int
		more                    bool
	}{{0, 500, 500, false}, {0, 500, 501, true}, {500, 1, 501, false}, {0, 0, 0, false}} {
		r.Offset = tc.offset
		p, e := r.Build(resolved, "native", 500, tc.returned, tc.total, tc.more)
		if e != nil || p == nil || p.HasMore != tc.more || p.ResolvedPath != resolved || p.RequestedPath != r.Path || p.Offset != tc.offset {
			t.Fatalf("%+v %v", p, e)
		}
		b, e := json.Marshal(p)
		if e != nil {
			t.Fatal(e)
		}
		var q Page
		if e = json.Unmarshal(b, &q); e != nil || q != *p {
			t.Fatalf("roundtrip %+v %v", q, e)
		}
	}
}
func TestRefusesInconsistentPage(t *testing.T) {
	r := Request{Path: "/a", Limit: 500, Enabled: true}
	for _, tc := range []struct {
		offset, returned, total, limit int
		more                           bool
	}{{0, 500, 500, 500, true}, {0, 500, 501, 500, false}, {0, 499, 501, 500, true}, {500, 0, 500, 500, false}, {501, 0, 500, 500, false}, {0, 0, -1, 500, false}, {0, 500, 500, 501, false}, {-1, 0, 0, 500, false}} {
		r.Offset = tc.offset
		if p, e := r.Build("/a", "native", tc.limit, tc.returned, tc.total, tc.more); e == nil || p != nil {
			t.Fatalf("admitted %+v %+v %v", tc, p, e)
		}
	}
}
func TestLegacyAndRouteBindings(t *testing.T) {
	r := Request{Path: "/a", Limit: 500}
	if p, e := r.Build("/a", "native", 500, 0, 0, false); e != nil || p != nil {
		t.Fatal(p, e)
	}
	r.Enabled = true
	r.MountIdentity = "mount"
	if p, e := r.Build("/a", "native", 500, 0, 0, false); e == nil || p != nil {
		t.Fatal(p, e)
	}
	if p, e := r.Build("/a", "privileged", 500, 0, 0, false); e != nil || p.MountIdentity != "mount" {
		t.Fatal(p, e)
	}
	r.SnapshotID = "snap"
	if p, e := r.Build("/a", "privileged", 500, 0, 0, false); e != nil || p.SnapshotID != "snap" || p.MountIdentity != "mount" {
		t.Fatal(p, e)
	}
	if p, e := r.Build("/different", "privileged", 500, 0, 0, false); e == nil || p != nil {
		t.Fatal(p, e)
	}
	r.MountIdentity = ""
	r.Path = "rclone://r/a"
	if p, e := r.Build(r.Path, "remote", 500, 0, 0, false); e != nil || p.Route != "remote" {
		t.Fatal(p, e)
	}
}

func TestAdaptivePageMetadataShortPageAndProjectionBinding(t *testing.T) {
	r := Request{Path: "/a", SnapshotID: "snap", Limit: 500, Enabled: true, Adaptive: true, Projection: `{"kind":"All","sort":"Size"}`}
	p, e := r.Build("/a", "native", 500, 73, 1000, true)
	if e != nil || p.Version != 2 || p.Projection != r.Projection || p.Returned != 73 {
		t.Fatal(p, e)
	}
	r.Offset = 73
	if _, e = r.Build("/a", "native", 500, 0, 1000, true); e == nil {
		t.Fatal("empty intermediate page accepted")
	}
	if _, e = r.Build("/a", "native", 500, 74, 1000, false); e == nil {
		t.Fatal("false terminal page accepted")
	}
	if _, e = r.Build("/a", "native", 500, 501, 1000, true); e == nil {
		t.Fatal("oversized page accepted")
	}
	r.Adaptive = false
	if _, e = r.Build("/a", "native", 500, 73, 1000, true); e == nil {
		t.Fatal("legacy shortened projection accepted")
	}
}
