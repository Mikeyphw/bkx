package models

import (
	"strings"
	"testing"
)

func TestSavedStorageIdentityPolicy(t *testing.T) {
	good := NewOperationSpecV2("backup.create", map[string]any{"sources": []string{"content://documents/document/a", "bkx-volume://1234-abcd/photos/a b"}, "destination": "content://documents/tree/output"})
	refs, err := SavedStorageReferences(good)
	if err != nil || len(refs) != 3 || refs[1].UUID != "1234-abcd" || refs[1].Relative != "photos/a b" || !refs[2].Destination {
		t.Fatalf("%+v %v", refs, err)
	}
	for _, value := range []string{"bkx-volume://abc/../x", "bkx-volume://abc/x//y", "bkx-volume://ABC/x", "bkx-volume://abc/%2e%2e", "CONTENT://documents/a", "content://", "content://documents/a?x=1", "content://documents/a?", "content://documents/a#", "bkx-volume://abc/" + strings.Repeat("é", 3000)} {
		op := NewOperationSpecV2("backup.create", map[string]any{"sources": []string{value}})
		if _, err := SavedStorageReferences(op); err == nil {
			t.Errorf("accepted %q", value)
		}
	}
	for _, op := range []OperationSpecV2{
		NewOperationSpecV2("backup.snapshot", map[string]any{"sources": []string{"content://documents/document/a"}}),
		NewOperationSpecV2("transfer.run", map[string]any{"sources": []string{"content://documents/document/a"}, "direction": map[string]any{"x": 1}}),
		NewOperationSpecV2("backup.create", map[string]any{"destination": "content://documents/document/a"}),
		NewOperationSpecV2("backup.create", map[string]any{"sources": []string{"bkx-volume://abc/x", "bkx-volume://abc/x"}}),
	} {
		if _, err := SavedStorageReferences(op); err == nil {
			t.Errorf("accepted %+v", op)
		}
	}
}
