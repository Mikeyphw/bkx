package dirpage

import "testing"

func TestKnownMetadata(t *testing.T) {
	negative, zero, positive := int64(-1), int64(0), int64(42)
	if KnownMetadata(nil) != nil || KnownMetadata(&negative) != nil || KnownMetadata(&zero) != &zero || KnownMetadata(&positive) != &positive {
		t.Fatal("unknown directory metadata was not preserved")
	}
}
