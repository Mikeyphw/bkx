package dirtext

import (
	"crypto/sha256"
	"encoding/binary"
	"fmt"
	"testing"
	"unicode/utf8"
)

func TestAllUnicodeScalarDisplayPolicyFingerprint(t *testing.T) {
	h := sha256.New()
	var b [6]byte
	for r := rune(0); r <= utf8.MaxRune; r++ {
		if !utf8.ValidRune(r) {
			continue
		}
		folded, n := utf8.DecodeRuneInString(Fold(string(r)))
		if n != len(Fold(string(r))) {
			t.Fatal(r)
		}
		binary.BigEndian.PutUint32(b[:4], uint32(folded))
		b[4], b[5] = 0, 0
		if Alnum(r) || r == '_' || r == '-' {
			b[4] = 1
		}
		if Space(r) {
			b[5] = 1
		}
		h.Write(b[:])
	}
	const expected = "2307c40f243013e68b77abe40406272ddcf543ecf315b736c8eebacf5e2305e5"
	if got := fmt.Sprintf("%x", h.Sum(nil)); got != expected {
		t.Fatal(got)
	}
}
