# STGUI01 — adaptive full-screen storage picker

Private source milestone based on the merged REL14 tree. STGUI01 changes only shared storage picker presentation; it does not replace the existing typed storage routes, request identities, catalog policy or validation. The prior hosted signed release is historical evidence, not acceptance of this successor.

## Behavior

* A full-window Material 3 dialog replaces the narrow AlertDialog and its fixed 480 dp scrolling cap. The modal window retains system back cancellation and cannot dismiss by outside touch. Safe drawing insets are consumed within the dialog, including IME and system bars.
* On compact viewports, an existing current path opens directly into the directory pane; an unresolved remote path opens locations first. The header switches between browsing and locations/tools. The body alone scrolls. The confirmation bar only offers current-folder selection when the folder is visible and the original target/listing eligibility permits it. The path is shown in the confirmation bar when vertical space permits and remains readable in the browse list.
* At 840 dp safe width and 360 dp safe height or more, locations and browsing appear side-by-side with independently scrolling lists. The safe measured viewport, not physical screen orientation, determines the mode. Scroll state is retained while switching panes; a new request or directory does not reuse a different directory's list state.
* Existing storage choices, SAF and external-picker intents and result flags, diagnostics, manual path entry, saved locations, pin/replace/remove, volume refresh, paging, file and folder selection, remote folder creation, hidden files, errors and cancel remain available. The existing picker instance registers activity-result launchers even when closed, and the volume watcher still follows its request lifecycle.
* Detailed breadcrumbs and toolbar icons, provider grouping, directory row design, favorites design, search and sorting, deeper accessibility and performance work remain later STGUI overlays.

## Qualification boundaries

Pure Kotlin viewport behavior tests cover compact/expanded breakpoints, short landscapes, and action visibility. Hosted Compose instrumentation fixtures cover switching between compact panes, stable actions, exact folder callbacks and stale-listing refusal. These do not substitute for Android compilation or real visual/device observation. No local Gradle run, hosted dispatch, APK generation, release acceptance or operator delivery is authorized for this private overlay.
