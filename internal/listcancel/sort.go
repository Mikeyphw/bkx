package listcancel

// StableSort sorts in place with bounded auxiliary space and cancellation
// checkpoints in each merge. A cancelled caller must discard the slice; it may
// have been partially reordered. No callback is invoked for unrelated work.
func StableSort[T any](items []T, less func(T, T) bool, check func() error) error {
	if check != nil {
		if e := check(); e != nil {
			return e
		}
	}
	if len(items) < 2 {
		return nil
	}
	scratch := make([]T, len(items))
	src, dst := items, scratch
	swapped := false
	ticks := 0
	step := func() error {
		ticks++
		if check != nil && ticks%256 == 0 {
			return check()
		}
		return nil
	}
	for width := 1; width < len(items); {
		for start := 0; start < len(items); start += 2 * width {
			mid, end := min(start+width, len(items)), min(start+2*width, len(items))
			i, j := start, mid
			for k := start; k < end; k++ {
				if e := step(); e != nil {
					return e
				}
				if i < mid && (j >= end || !less(src[j], src[i])) {
					dst[k] = src[i]
					i++
				} else {
					dst[k] = src[j]
					j++
				}
			}
		}
		src, dst = dst, src
		swapped = !swapped
		if width > len(items)/2 {
			break
		}
		width *= 2
	}
	if swapped {
		for i := range src {
			if e := step(); e != nil {
				return e
			}
			items[i] = src[i]
		}
	}
	if check != nil {
		return check()
	}
	return nil
}
