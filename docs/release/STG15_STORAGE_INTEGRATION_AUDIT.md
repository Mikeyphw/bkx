# STG15 — storage integration audit and corrective changes

Cumulative on STG14, STG13 and HF01, based on PR #5 head `727d1cf43f116c92568fba668eab33ff31b7f70a`. STG10–STG12 are already in that base. User deferred operator delivery. This document records a source integration review, not hosted, device, or release acceptance.

## Integration review

| Scope | Boundary examined | Disposition |
|---|---|---|
| STG01–02 | Typed endpoints, target restrictions, picker catalog and selection | Require a unique current observation for volume-shaped paths; preserve explicitly observed secondary native storage. |
| STG03–05 | Provider staging, retained SAF grants, external picker and destination publication | Keep opaque grant identities and current route restrictions; no additional provider access granted. |
| STG06–08 | Root-aware routing, public volume and privileged mount observations | Retain privilege and mount-identity gates; do not infer an unobserved mount. |
| STG09 | Provider descriptor protocol and native session transport | Retain scoped app-owned descriptor route; no descriptor or protocol changes. |
| STG10 | Native filesystem limits and storage guard | Preserve capability and filesystem constraints; absence of positive permission evidence is not proof of permission. |
| STG11/HF01 | Publication and recovery directory durability | Retain journal and public SDK-guarded directory synchronization. |
| STG12 | Saved paths, UUID identities and app/native gateway | Use fresh catalog, align UTF-8 bound and reserved staging namespace, reject empty URI query/fragment markers in native validation; reject legacy transient paths before dispatch. |
| STG13 | Discovery-to-trigger bridge, authorization and mount recheck | Reject explicitly denied capabilities, require observed metadata, and confirm actual directory readability/traversal/writability at the attachment boundary. |
| STG14 | Favorites, recent locations and diagnostics | Preserve bounded durable identities; fence uncertain preference commits; retain redacted export and explicit replacement. |

## Regression controls

* Production capability discovery with unknown positive permissions, explicit denial and missing mount; existing attachment/revision/claim guards unchanged.
* Relocated UUID with stale disconnected rows excluded from saved selection; unobserved and ambiguous roots denied; explicitly discovered non-removable roots remain browsable.
* Both languages reject transient directory roots and descendants, while ordinary folders named requests remain valid; native URI syntax rejects empty query/fragment markers.
* Failed or exceptional preference commit fences subsequent reads and writes in the same process; no automatic destructive reset.
* Real SDK gate checks the additional reviewed API members (including preference, clipboard and traversal methods); retains unsupported `O_DIRECTORY` negative control and API-27 guard.

## Limits and next stage

Targeted Kotlin host and Go race tests and the real public SDK adapter gate are local evidence. This is not a complete Android app compilation, Compose integration, Gradle/lint or physical-device acceptance. No new authorization, publication, signed carrier or remote mutation is implied. Full cumulative qualification, native continuation and delivery remain pending by owner instruction. STG16 owns exhaustive regression and device qualification, and REL14/REL15 remain outstanding.
