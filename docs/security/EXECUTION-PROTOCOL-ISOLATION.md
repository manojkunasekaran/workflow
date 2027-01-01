# Legacy and native execution isolation

## Threat

The workflow execution collection contains historical and native records. Status
and execution ID alone do not prove which engine owns a root. A stale legacy
Rabbit delivery or gRPC call must not claim a new native root and bypass the
native worker's admission, immutable graph, quota, audit, or lease checks.

## Identity

New explicit legacy API/DEMO roots and legacy Rabbit/gRPC envelopes carry
`LEGACY_V1`. The legacy worker requires the transport tag and an exact,
scalar, tenant-bearing legacy root. The same Mongo predicate protects the
initial read, atomic claim, worker re-read, and FORM/human continuation. Reads
and writes reject native-only admission, graph, worker, and slot data even if
the root is incorrectly tagged legacy. The legacy continuation changes only
the still-paused root for the observed organization and step before dispatch.
The legacy path must never re-label a root or reinterpret a different worker's
delivery. The native root tag is `NATIVE_DURABLE_V1`; it is not a substitute
for any of the native worker's existing acceptance and lease evidence.

The discriminator is internal metadata, not an authorization credential.
Network access control for worker transports, secure tenant ingress, and native
session/source coordination remain independent controls. This slice does not
enable any native route, consumer, deployment, or data migration.

## Cutover gate

1. Plan a coordinated producer/consumer cutover; do not run worker binaries that
   predate the protocol gate alongside tagged native roots. Old legacy workers
   do not understand or enforce either discriminator.
2. Quiesce new legacy admissions and inventory already queued and paused roots,
   live gRPC callers, Rabbit messages, and the delayed continuation queue.
3. Drain supported legacy jobs before switching, or quarantine and reconcile
   them from verified provenance. Untagged roots remain history-readable; old
   untagged messages and untagged roots never auto-upgrade or fall back. No bulk
   tagging from status, ID format, or absence of a native marker is safe.
   Startup no longer reassigns stored execution ownership, including orphaned
   and default-organization rows; reconcile verified history separately.
4. Switch legacy producers and consumers together where legacy DEMO remains
   enabled. Verify both a tagged DEMO job and denial of a native root through
   legacy adapters; route permanent rejects to operator-approved quarantine.
   This change is not a production cutover run.
5. Do not enable native execution until old writers and consumers have been
   drained and all independent publication, worker, key, and operator gates
   are verified. Do not roll back to pre-gate workers on a shared collection
   that can contain native roots.

The isolated Mongo integration test checks actual repository queries and
compares denied rows before and after. A transport regression verifies that
invalid envelopes never reach the engine and incompatible roots do not loop
through Rabbit retries. The E2E harness keeps intentional tagged demo
execution scenarios; it does not substitute for the real Mongo gate.
