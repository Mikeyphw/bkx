# STG09 — provider-to-Go streaming streaming bridge

STG09 is distinct from filesystem size/capability policy (STG10). The app-owned engine now uses admitted provider descriptors directly for Bakery
backup preview/create and archive info/browse/verify. STG05–STG08 routes remain
available.

## Transport contract

The Go engine is a separate executable, so Android fd numbers and content URIs
cannot be used as Go paths. The Go `providerstream.Offer` owns a random abstract
Unix socket, independent 256-bit nonce, 10-second expiry, exact local UID and
single-use acceptance. The Android sender must verify the server UID and pass
one read-only descriptor using `SCM_RIGHTS` on protocol version byte 1, followed
by the fixed 32-byte nonce. The Go receiver validates peer credentials, nonce,
ancillary count, descriptor access mode, seekability, regular-file type and the
byte budget before acknowledging with byte 1. It owns and closes the duplicate;
Android closes its original descriptor. Error paths do not reuse offers.
Offers must never be persisted or included in diagnostic logs or saved jobs.

`Document.Reader` exposes only the admitted byte range using positional reads.
`Document.CopyTo` uses a 64 KiB buffer and rejects truncation, growth, short
writes and cooperative cancellation. Same-size mutable content is not proven
immutable; ordinary archive verification and destination publication checks
still apply. Cancellation cannot be guaranteed during a blocked provider read.
The Android sender only returns Unsupported for demonstrably nonregular or
nonseekable descriptors; authentication, permission, transport, size and
cancellation failures propagate instead of silently retrying another route.

## Integrated routes and boundaries

The persistent Go bridge admits exact request-bound rosters and closes the
entire batch on completion, cancellation, release, session close or timeout.
Only local Bakery operations can consume a typed provider operand. Preview
binds the selected content digest; creation rechecks it and rejects same-size
mutations. Mixed native and provider sources share the existing archive name,
filter, collision, verification and destination publication controls. Archives
are inspected using bounded positional reads, not temporary procfs paths.
No selection URI or descriptor number is sent to Go, and historical provider
backups require reselection instead of replaying expired handles.

The picker chooses a seekable regular document for direct operations when the
local engine is eligible. Nonseekable documents, trees, Restic, root-only
operations and restore use the existing bounded staging route. Explicit staging
is available from backup and archive screens; authentication/integrity errors do
not silently fall back. SAF destination publication retains verified reopening.
Single-document streaming does not acquire sibling multipart archive parts;
multipart provider restoration remains unsupported. Blocked provider reads may
only observe cooperative cancellation once the read returns. App-owned Android
SELinux descriptor exchange and provider interoperability require hosted and
physical-device acceptance; host tests cannot attest them.
