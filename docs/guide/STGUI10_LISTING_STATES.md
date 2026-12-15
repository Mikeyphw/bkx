# STGUI10 — storage listing states

The shared picker distinguishes opening a directory, loading more entries, waiting for storage observations or identity verification, an unavailable volume, a failed or missing listing, an empty admitted listing, and an empty filtered result. Busy states do not claim access or show an older failure as current. An empty loaded page with a continuation offset still offers pagination. A hidden-file filter or operation-specific eligibility may exclude entries; an empty admitted listing does not prove the underlying directory contains no files.

The status panel is derived from the existing browser state and catalog, not a new storage discovery mechanism. An unobserved or unreadable removable path cannot present stale directory rows, pagination or folder confirmation. For volume failures, choose a location again rather than automatically retrying a historical mount path. Refresh uses the existing request-bound storage-catalog event. Ordinary listing failures offer an explicit retry. Clearing search and kind filters leaves ordering unchanged. A readable read-only mount remains browsable while destination validation continues to deny writes.

The catalog no longer displays its empty message while refreshing. Provider validation retains the existing callback and selection checks. No permission or engine changes, automatic remounts, recursive scans, or new root operations are introduced.

Host cases exercise listing precedence, empty and incomplete results, error recovery actions, unavailable/ambiguous mounts, read-only browsing and stale-row suppression. Android instrumentation fixtures cover status actions and disabled confirmation after failure; hosted Android build and device rendering are separate checks.
