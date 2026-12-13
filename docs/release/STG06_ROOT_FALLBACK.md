# STG06 — operation-aware root fallback

The preferred route performs a read-only Go storage-access preflight before the
actual Android storage operation. It resolves native operands rather than
interpreting labels, URI identities, archive members or snapshot filters as paths.
The bridge operation is additive: the frozen protocol-v1 roster is unchanged.

- Ordinary accessible native or remote requests stay local. A native EACCES or
  EPERM, or a known protected read location, can select the already-authorized
  privileged engine. The root engine must independently preflight the same bound
  request before execution. Root Required explicitly chooses root; Disabled never
  requests root and refuses a root-required operation.
- Native file/directory browsing, archive operations, Bakery plan/create and
  restore, transfer, Restic snapshot and repository operations, retention, saved
  jobs and historical replay share this policy. Named definitions and saved job
  revisions are bound to the preflight and compared at actual consumption.
- Preflight never creates a destination, executes Restic/rclone, creates backup
  history, or takes an execution lease. Local checks include existing ancestors,
  mount boundaries, protected paths, read/write/search access and Bakery's exact
  source filters. Unfiltered recursive native input traversal is cancellable.
- Permission failure after dispatch does not trigger replay. Root transport,
  cancellation and progress remain pinned to the original operation or the active
  probe. Existing plan tokens, confirmations and execution leases remain required.
- Missing paths, read-only mounts, unsafe symlink targets, invalid URIs, and
  arbitrary I/O or network failures do not trigger automatic root escalation.
  Provider grants and app-owned SAF output remain separate: a root route cannot
  publish to SAF, or turn a missing URI grant into filesystem access.
- Direct access failures in the picker are Unknown when a separately verified
  root lane exists, not proof of root access. Unmounted and read-only media and
  protected writes remain unavailable. STG07/STG08 add native volume handling.

Scope limits: permissions can change between preflight and execution. Remote
service errors, filtered Restic descendant-specific failures, archive-member or
existing destination descendant-specific failures that are not detectable by the
read-only preflight are reported normally, not retried as root. Root manager,
SELinux and real mounted-volume behavior require device acceptance. No new root
permission is granted by BKX, and no new shell command or provider URI conversion
is introduced. Android Gradle/JVM integration and device tests are hosted/external.
