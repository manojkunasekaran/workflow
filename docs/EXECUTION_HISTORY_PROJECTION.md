# Execution history projection and release gate

The existing authenticated `GET /executions` history route now returns the closed `ExecutionListSummary` contract, rather than `WorkflowExecution`. Mongo includes only row metadata: execution/workflow identifiers, version, trigger, state, start/end time and current/next task identifiers, and each task summary's definition identifier and status. The list does not need trigger inputs, task outputs, tenant IDs, raw task records or task-execution identifiers. Trigger/detail endpoints are unchanged and must be reviewed separately. The overview still performs no background fetch.

History is restricted to the existing server-derived organization and full-root predicate. Explicit BSON scalar checks reject malformed array matches. The list accepts only startTime sort (ascending or descending), adds a same-direction _id tiebreaker, clamps pages to 100 rows and rejects offsets above 100,000. The smaller contract retains per-task status metadata to preserve existing progress semantics; this does not bound task counts below Mongo's document limit. A follow-up should use bounded computed progression metadata and keyset pagination.

## Managed index

Before deploying this change, provision and verify the named non-sparse, simple-collation index on the workflow executions collection:

```javascript
db.getCollection("WorkflowExecutions").createIndex(
  { organizationId: 1, targetTaskId: 1, startTime: -1, _id: -1 },
  { name: "execution_history_org_root_start_id", collation: { locale: "simple" } }
)
```

The collection name is the current `CollectionNames.WORKFLOW_EXECUTIONS` value; the entity annotation records the same desired index. The repository explicitly hints the named index. Missing or incompatible index must fail the query rather than silently scan broadly. Verify the exact key order/collation, no sparse/partial/hidden option, and query plans for both directions and representative data cardinality. Verify scalar field shapes before migration so unexpected multikey indexes do not introduce blocking sorts. The startup verifier checks index metadata via IndexInfo; that abstraction does not establish query-plan or multikey state. The release operator must additionally inspect the raw listIndexes entry for hidden state and run explain for the exact hinted scalar query, accepting only the named non-multikey IXSCAN without a blocking SORT or collection scan. Treat a hidden or multikey index as a release blocker rather than relying on a fallback scan. A hidden index cannot be used by the explicit repository hint. Do not create indexes on the request path.

## Authorization and audit limitations

This replaces data on an existing access path; no route or permission is added. It retains server-context organization authorization and metadata-only request logging as configured, and returns no-store on successful responses. It does not introduce a new audit event, source authority, or production activation. Current legacy authorization is not a coordinated durable fence. Before certifying enterprise release or adding an automated overview read, use verified session membership and the canonical audited-read transaction/outbox with source-writer coordination described in OVERVIEW_RECENT_EXECUTION_READINESS.md. Confirm request audit coverage and fixed error response/no-store behavior, and complete real access/revocation/concurrency and deployment plan tests. Existing detail and workflow-definition endpoints can still disclose larger authorized payloads; no blanket privacy certification is implied.
