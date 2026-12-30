# Workflow version migration safety

## Invariant and failure mode

A workflow in `PUBLISHED` status must have a positive `publishedVersion` that
resolves to a `PUBLISHED` immutable snapshot for the same organization and
workflow. The startup version migration previously persisted the publication
pointer before inserting the legacy v1 snapshot. A failure in between could
leave publication without a valid execution snapshot, and later startup runs
skipped the damaged definition because its status was no longer null.

A version record is historical data, not a copy to reconstruct from the
current draft. In particular, a missing published v1 does not prove that
the draft has remained unchanged since publication.

## Recovery protocol

For an unversioned legacy workflow with an active trigger:

1. Read the highest snapshot version in the workflow's organization scope.
2. If no version history exists, insert v1 using the shared snapshot mapper.
   Do not upsert or replace an existing version.
3. If the previous attempt inserted the legacy migration's v1, reuse it only
   when its type, migration marker and actor metadata agree and its complete
   workflow content still equals the current legacy definition. Reject
   unexpected history or changed content rather than replacing it.
4. Reuse existing trigger registration behavior, using the immutable
   snapshot when missing registration needs to be synchronized.
5. Persist the definition's published pointer and status last. A failed write
   before this step leaves the legacy status unset. On a retry, the original
   migration snapshot is reused and the publication can finish without
   duplicating history.

An existing published workflow is checked without updating its draft,
version history, or trigger registration. A missing, invalid or wrong-type
published snapshot fails startup, including a missing v1 left by the old
migration. Restore the authoritative snapshot from a trusted backup or
reconcile the workflow explicitly before restarting. Never copy its current
draft into a historical version to bypass the failed check. Existing drafts
and temporary draft records are not migrated. Inactive unversioned
workflows continue to migrate to drafts.

The version migration is a required startup step; failures propagate rather
than being swallowed by best-effort cleanup, and application startup must not
report successful migration when this invariant cannot be established.
The existing persistence startup listener now runs before the migration
listener and creates/verifies the required named unique compound MongoDB
index `org_workflow_version_unique` on
`organizationId, workflowDefinitionId, version`. It rejects missing,
non-unique, sparse, partial, mismatched or expiring index definitions and
propagates database/index conflicts; it never drops indexes or deletes data
to make startup pass. Only the unrelated secondary-index setup remains
best-effort. Setting `workflow.persistence.indexes.ensure-on-startup=false`
disables programmatic creation, not verification of the externally
provisioned required index. In-memory test deployments that explicitly
disable the persistence module do not register this MongoDB startup listener.

The unique index prevents concurrent inserts of the same tenant/workflow/
version. An overlapping writer can fail startup and must retry after the
first migration completes; it must not overwrite the winning snapshot.
This is not a distributed migration lock or proof of atomic publication.

## Release and operations

- Back up workflows, version history and trigger registrations before
  migration. Run the migration with a single writer and quiesced workflow
  edits/trigger traffic. A missing/mismatched index or conflicting duplicate
  data blocks startup; reconcile from an authoritative backup with an
  administrator (no automatic deletions). For externally managed indexes
  verify the required exact definition and grant the startup role permission
  to list index metadata before rolling out additional instances.
- Verify that every published pointer resolves in its own tenant, and smoke
  test the registered triggers and workflow execution on a representative
  real MongoDB deployment before enabling production traffic.
- The ordered writes handle the snapshot/pointer failure window, but do not
  make MongoDB, scheduler and external webhook subscription operations one
  transaction. Existing trigger registration is intentionally preserved.
  A connector failure after a registration's partial write still needs
  operator inspection; multi-instance migration locking, bounded resumable
  scans, index/readiness checks, and complete trigger reconciliation are
  separate operational-hardening work.
- Do not expose snapshot or credential content in failure messages or
  operational logs. Snapshot data encryption, secret redaction and retention
  remain separate controls.

## Regression tests

`DataMigrationStartupRunnerTest` covers snapshot insertion failure and retry,
failure before publication pointer storage and retry without another history
record, trigger registration failure and retry, rejection of missing or
wrong-type published snapshots, unchanged valid published/draft records,
rejection of unexpected history and changed legacy content, and successful
idempotent conversion. It also checks persistence order (snapshot, trigger,
publication). Run the focused suite from the backend project:

```sh
mvn -pl services/api -am -Dtest=DataMigrationStartupRunnerTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`PersistenceIndexConfigurationTest` verifies required index creation and
metadata, externally managed index validation, critical failure and conflict
propagation, rejection of incorrect index definitions, and unchanged
best-effort secondary indexes. The migration suite dispatches a real Spring
ApplicationReadyEvent to confirm index creation/verification occurs before
snapshot insertion and a required-index conflict prevents the migration
listener from running.

Mocked tests prove the migration's control flow and failure ordering; they
do not establish database durability or multi-instance correctness.
