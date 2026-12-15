package listcancel

import (
	"errors"
	"math/rand"
	"reflect"
	"sort"
	"testing"
)

func TestStableSortParityAndCancellation(t *testing.T) {
	type row struct{ key, id int }
	r := rand.New(rand.NewSource(33))
	for _, n := range []int{0, 1, 2, 3, 255, 256, 10001} {
		a := make([]row, n)
		for i := range a {
			a[i] = row{r.Intn(20), i}
		}
		b := append([]row{}, a...)
		less := func(a, b row) bool { return a.key < b.key }
		sort.SliceStable(b, func(i, j int) bool { return less(b[i], b[j]) })
		if e := StableSort(a, less, nil); e != nil || !reflect.DeepEqual(a, b) {
			t.Fatalf("n=%d %v", n, e)
		}
	}
	a := make([]int, 10000)
	sentinel := errors.New("cancelled")
	calls := 0
	e := StableSort(a, func(a, b int) bool { return a < b }, func() error {
		calls++
		if calls == 3 {
			return sentinel
		}
		return nil
	})
	if !errors.Is(e, sentinel) {
		t.Fatal(e, calls)
	}
}
