package dirtext

import "testing"

func TestValidJSONScalarsEscapedAndLiteralUnicode(t *testing.T) {
	for _, raw := range []string{`{"name":"ordinary"}`, `{"name":"𐐀"}`, `{"name":"\ud801\udc00"}`, `{"name":"\\ud800"}`, `{"name":"\\\\\u0041"}`, `{"name":"a\"b"}`} {
		if !ValidJSONScalars(raw) {
			t.Fatalf("valid scalars refused: %q", raw)
		}
	}
	for _, raw := range []string{`{"name":"\ud800"}`, `{"name":"\udc00"}`, `{"name":"\ud800\u0041"}`, `{"name":"\u00xx"}`, "\xff", "abc\\"} {
		if ValidJSONScalars(raw) {
			t.Fatalf("malformed scalars accepted: %q", raw)
		}
	}
}
