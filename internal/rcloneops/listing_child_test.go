package rcloneops

import "testing"

func TestListingChildURIExactMembership(t *testing.T) {
	got, err := JoinListingChildURI("rclone://drive/folder", " a b ", " a b ")
	if err != nil || got != "rclone://drive/folder/%20a%20b%20" {
		t.Fatal(got, err)
	}
	for _, name := range []string{"../a", "nested/a", ".", "..", "a\\b", "a\x00b"} {
		if _, err := JoinListingChildURI("rclone://drive/folder", name, name); err == nil {
			t.Fatal(name)
		}
	}
	if _, err := JoinListingChildURI("rclone://drive/folder", "a", "b"); err == nil {
		t.Fatal("mismatched listing identity")
	}
}
