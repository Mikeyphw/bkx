# STGUI03 — dedicated storage location selector

Private cumulative successor to STGUI01–STGUI02. The existing operation-specific catalog remains authoritative. No storage backend, grant, root authorization or backup execution policy changes.

- The location pane has its own fixed heading and refresh action. Discovered choices are grouped as device, remote, retained Android grants, privileged storage and unavailable volumes. Empty sections are omitted; disabled choices are visible with their reason.
- The selected-location marker requires a successful current listing, an eligible exact longest root, unambiguous identity and current mount evidence. Raw remote paths are preserved; provider URIs are not converted to filesystem paths. Refresh and pending volume verification suppress stale capacity observations and removable-volume activation.
- Free space and per-file limits are shown only from current catalog evidence, with unknown limits explicitly distinguished. Labels and choices are projected from the existing catalog, not synthesized.
- Favorites/recent, compatible external apps and diagnostics have separate subpages. Back returns to the location list; original request-bound navigation, provider, refresh and saved-location events remain unchanged. External app grouping and icons are deferred to STGUI05.
- Host tests cover group eligibility, unavailable rows, provider busy state, exact and ambiguous root matching, stale observations, raw remote identities and destination limits. Compose fixtures cover disabled location rows and exact navigation/refresh events. Hosted compilation, instrumentation and physical-device qualification remain pending.
