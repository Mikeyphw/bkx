# STGUI13A — Complete directory-local search and sorting

Applying a filename query, kind filter, custom sort, or folders-first ordering loads all remaining 500-entry pages automatically. The ordinary unfiltered original-order view retains manual pagination. The final search and custom ordering run on a background dispatcher. While a complete view is being prepared, the picker hides provisional rows and disables its confirmation actions. Pause stops scheduling further pages; an already-dispatched page may finish. Resume continues the current listing, and paused results are explicitly marked incomplete.

Each next-page request includes picker request identity, path, hidden-file setting, published listing revision and offset. The ViewModel revalidates the request against the current picker, existing path policy and current removable-volume observations. It checks the engine's existing count-bearing `filesystem.list` summaries for expected page length, advancing offset, consistent totals and required continuation markers. Duplicate admitted paths reject the listing rather than silently dropping ambiguous rows. Existing permission, root-route, managed remote, and volume verification rules remain authoritative.

Rclone enumeration now resolves case-folded ordering ties with exact names and paths so unchanged results have consistent offset ordering even when the provider returns tied rows in another order.

## Limits

- Scope is one directory, with the active hidden-entry setting and existing route/boundary policy; it is not recursive search.
- All pages loaded means all pages reported by the engine were processed, not an atomic filesystem snapshot. Count changes and repeated admitted identities cause an explicit retry error; equal-count mutations can still escape detection. STGUI13B will address snapshot-backed pagination.
- Native and remote services still re-enumerate on each offset request. Very large or remote directories can take time and memory. No arbitrary silent truncation is used.
- Pausing prevents new requests, not cancellation of an engine operation already dispatched. End-to-end cancellation is STGUI13C.
