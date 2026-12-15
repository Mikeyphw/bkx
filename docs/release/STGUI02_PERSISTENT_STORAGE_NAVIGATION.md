# STGUI02 — persistent toolbar, breadcrumbs and location navigation

Cumulative private successor to STGUI01, based on the merged REL14 source. The shared browser retains the existing picker events, selection eligibility, provider launch identities and engine routes.

- The navigation bar is outside the directory list. Up, manual path, overflow and horizontally scrollable breadcrumbs remain available when the directory list scrolls. On short browser panes, navigation uses a single row and the manual-path action moves into overflow.
- Breadcrumbs retain exact raw paths. The current crumb is a non-actionable label; earlier crumbs navigate through the existing `NavigateFilesystem` event. The strip scrolls to the current folder on path changes, and long labels ellipsize with exact accessible path descriptions.
- Shared-storage aliases, observed removable roots, privileged mount roots and configured remote boundaries are navigation floors. Breadcrumbs never bypass the existing target policy or guess a disconnected mount. Explicit location switching and manual entry still use the existing policy and engine validation; an eligible location outside the current browse root may be chosen there.
- Manual path entry is a focused dialog; invalid paths cannot be confirmed. Its draft is tied to the request and current path. The overflow menu uses existing hidden-file and volume-refresh events. The STGUI01 Locations/Browse control and expanded location pane remain in place; redesign of the locations content itself is STGUI03.
- Existing pin/replace, provider selection, retry, paging, errors, remote folder creation and confirmation controls are retained. No new route, grant or filesystem operation is introduced.

## Qualification boundaries

Host tests cover exact path identity, root floors, raw remote escapes, managed scope, stale/disconnected and privileged mount observations. Shared picker instrumentation adds scroll persistence, Up and ancestor events, rejection of invalid manual entry, and the existing hidden-file event. Android/Compose compilation, instrumentation execution and real visual qualification remain external; syntax parsing is not a substitute. No carrier, push or remote mutation is authorized.
