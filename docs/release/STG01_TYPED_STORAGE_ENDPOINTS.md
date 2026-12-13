# STG01 — typed storage identities and capability discovery

Baseline: merged REL11–REL13 (`b046ad2b73b35047ab6fa0bbabc94386086d7d0e`).

## Contract

StorageEndpoint distinguishes native and privileged paths, SAF documents and trees, current removable-volume observations, rclone locations, and the operator-approved Skybind R1 metadata scope. No provider URI is converted into a fabricated filesystem path. An identity does not authorize an operation. No token, password or broker grant is stored in an endpoint. Existing wire strings, settings, saved jobs, staging leases and repository serialization remain unchanged. Existing path restrictions and native routing still control execution.

StorageCapabilityReport contains explicit Available, Unavailable, or Unknown evidence for reading, listing, metadata, writing, seeking, renaming, deletion, free space, metadata preservation and atomic publication. Missing observations stay Unknown. A positive permission predicate is not proof of successful I/O; a configured remote is not proof of reachability. Android volume UUIDs are optional observations, not stable unattended job bindings. USB versus SD remains Unknown until an authoritative transport classification is available. No mount probing or write test is performed by discovery. A mount disappearing or a required route being unavailable makes its observed operations unavailable. Protected writes remain denied. Root-only paths are not probed from the ordinary app process.

The Android inventory combines current storage volumes, actual persisted Android URI grants, parsed rclone remote names and an optional explicit Skybind scope. It runs off the UI thread on browser entry and backend readiness refresh; stale responses cannot populate a closed or newer browser. Successful directory listings provide point-in-time evidence only for the current listed location. SAF staging records retain the original provider identity independently of the engine path; staging evidence is historical, not proof of a current grant. SAF destination operations remain unsupported. Skybind is read-only metadata and continues to require the existing approved process and scope, with no implicit fallback.

Existing backup, archive, restore, transfer, repository, and provider selection models expose typed projections; old request formats are retained. Invalid or unsupported legacy locations do not gain new typed authority. The existing rclone screen distinguishes configured remotes from verified access. No new picker or storage execution transport is enabled in this milestone.

## Qualification boundaries

StorageEndpointBehaviorCases runs production Kotlin identity and capability code on a standalone JVM and through hosted JUnit. StorageEndpointProjectionTest covers existing model projections and browser evidence binding in hosted Android JVM tests. Existing Go/R1 security and maintenance gates are unchanged. Android compilation, Android lint, hosted JUnit and actual USB/SD/SAF/root device observations are separate acceptance gates. No local Gradle execution or device acceptance is implied.

STG02 is implemented by the cumulative successor; STG03–STG16 remain explicit successors, including additional SAF selections, SAF writes, privileged fallback, USB lifecycle, streaming, filesystem limits, disconnect recovery, persistent identity and release parity. REL14/REL15 remain release closure after storage implementation.
