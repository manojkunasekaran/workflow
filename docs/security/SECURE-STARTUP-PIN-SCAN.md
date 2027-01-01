# Bounded secure startup workflow pin verification

Secure OAuth and durable-source startup now call a persistence-side
`SecureWorkflowPinVerifier`, not `WorkflowDefinitionRepository.findAll()`.
Explicit isolated DEMO migration retains its existing full-definition migration
path; it is not used for secure startup.

The existing secure check intentionally validates publication authority:
DRAFT without a published pointer is accepted, ephemeral `draft_` node-test
documents are excluded, PUBLISHED requires a positive version pointer and an
actual tenant/workflow/version snapshot with PUBLISHED snapshot type. Its prior
full repository read implicitly deserialized graph payloads but did not explicitly
validate or compare graph contents. The new check reads only exact scalar identity
and pin metadata and does not claim graph-content integrity, schema verification,
or migration of unsupported legacy payloads. Actual execution must continue to
load and verify its exact immutable published snapshot through the existing
runtime resolver; this startup diagnostic never grants execution authority.

The definitions scan uses a single sorted `_id_` hinted cursor with simple
collation, 128-document server pages and an overall document ceiling plus one
sentinel. Unlike offset paging or a `$gt` cursor using one BSON type, the sorted
cursor scans both mapped BSON ObjectId and opaque string IDs. It rejects malformed
or ambiguously mapped 24-hex string IDs rather than trusting a coerced identity.
Only _id, organizationId, status, publishedVersion are fetched. Each PUBLISHED
row uses the existing unique compound version index on organizationId,
workflowDefinitionId and version, with simple collation, a limit of two rows,
and a projection of exact identity/version/type fields. Read values must have
the expected scalar BSON types and equal the requested tenant and workflow ID;
a backup, foreign snapshot, missing snapshot, numeric-coercion alias, duplicate,
or invalid ID fails closed. A missing definitions collection is verified by a
bounded metadata query and is acceptable for a fresh database without writes.

Limits use typed persistence configuration:

- `workflow.persistence.secure-pin-scan.max-documents`: default 100000,
  valid 1 to 1000000.
- `workflow.persistence.secure-pin-scan.max-duration`: default 5 minutes,
  valid 1 ms to 30 minutes. Monotonic application deadline is checked before
  and after cursor progress; server maxTime also bounds the scan.
- `workflow.persistence.secure-pin-scan.query-timeout`: default 5 seconds,
  valid 1 ms to 30 seconds; point lookups and collection metadata reads use the
  smaller of this and the remaining scan deadline.

No ceiling or failure is converted into successful partial verification; cursors
close on completion or exceptions and driver diagnostic payloads are not attached
to startup errors. A missing verifier, bad limits/index, incomplete pin or
exceeded deadline blocks startup before source writes. This is not a strict
network wall-clock timeout: configure bounded Mongo server-selection,
connect and socket timeouts in the deployed Mongo URI. The scan uses primary
majority reads, not a cross-collection snapshot transaction or a distributed
writer fence; deployment must quiesce/coordinately control source writers during
migration and still use normal immutable runtime pin checks.

The existing required version index is now created/verified with simple
collation; external index management must provide the same exact non-sparse,
non-partial, non-TTL unique index. Reconcile an incompatible existing index or
malformed persisted metadata explicitly. Never automatically delete records
or recreate graph history. This change adds no data index beyond the existing
version index and Mongo's mandatory definition _id index.

Synthetic real Mongo QA inserts over one page of mixed IDs, valid and invalid
snapshot metadata, foreign scope, numeric alias, ambiguous raw string ID,
ephemeral test row and draft/published states. It checks fail-closed ceiling,
no implicit collection creation, no modification of source rows, and restoration
of success after the synthetic invalid rows are corrected. The ordinary startup
tests also prove the secure runner invokes the verifier rather than loading all
definitions, and missing verifier blocks startup. These are pin-authority tests,
not a graph parser or production deployment test.
