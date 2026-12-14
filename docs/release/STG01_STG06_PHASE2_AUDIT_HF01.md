# STG01–STG06 — Phase 2 storage boundary audit (HF01)

The six original merged milestones are retained. This source-only successor is cumulative with CI01 and REL11–REL13-HF01. It adds no transport, grant, root permission, wire field, or saved-job migration.

| Milestone | Review and correction |
|---|---|
| STG01 | Endpoint constructors enforce exact tree-root versus document identity. Tree-scoped documents remain documents; generic content URIs from compatible handlers remain supported. Existing tri-state capability evidence is unchanged. |
| STG02 | File selection requires a unique matching file in the current successful listing. Repeated or contradictory rows (including a file/symlink conflict) refuse selection rather than using the first favorable observation. Current folder, operation and editor binding remain unchanged. |
| STG03 | New SAF grant requests and staged/streamed source records validate URI kind immediately. Lease validation accepts only the exact direct child of the private lease or its spelling through the owning cache root, never a sibling lease alias, dot traversal or symlink target. The original lease expiry/marker checks, bounded staging, and persisted grant rechecks remain mandatory. |
| STG04 | Writable-tree identity remains strict. The unchanged output publisher retains real persisted read/write grants, one-use private lease, exact archive inventory/hash, reopen verification, cancellation boundary, and ownership-limited rollback/recovery. No automatic replay. |
| STG05 | Standard and explicitly selected external picker routes retain the operation-specific action and grant policy; transient imports do not become new persistent grants. Added malformed tree and tree-scoped document refusal checks for destination routes. |
| STG06 | Reviewed native/root preflight, root availability and source binding, provider isolation, cancellation and single execution. No privilege expansion or fallback after dispatch. Existing behavior matrix and downstream integration cases run unchanged. |

Scope excludes STG16, REL14/15, new picker features, and native enrollment. Host tests exercise the production pure Kotlin code and annotation-only compile fixtures; the pinned public Android SDK check compiles the existing provider/recovery/SAF and volume adapters. Hosted Android compilation, actual Lint/JUnit, Android lifecycle and grant behavior, installed MiXplorer, root-manager behavior, media operations and release/device acceptance remain separate. No full Android Gradle build is executed locally.
