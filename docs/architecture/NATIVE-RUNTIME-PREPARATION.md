# Native runtime preparation: managed HMAC and broker lifecycle

## Default-off and release gate

Core continues to refuse `workflow.native-dispatch.enabled=true` (or `WORKFLOW_NATIVE_DISPATCH_ENABLED=true`). An optional valid mounted payload key inventory and admission HMAC key are **not** sufficient to enable it. No Spring native Rabbit listener, poll scheduler, queue declaration, route binding, automatic reconnect/retry, production marker provisioning, root publication or deployment is introduced. The independent legacy consumer remains separate.

The concrete fixed-route publisher and serial manual-pull adapter have been exercised only by the existing isolated Mongo replica-set/Rabbit fixture, with explicit synthetic topology, source guards, key files and synthetic access policy. These are real product implementations, not evidence of production activation.

## Immutable admission HMAC key

Stable admission HMAC identities differ fundamentally from rotating content-encryption KEKs. Admission IDs, idempotency fingerprints, canonical quota bucket IDs, source graph proofs and audit operation keys depend on the same historical 32-byte HMAC key. Generating a new process key, changing/relabeling a mounted version, or trying several versions silently would split historical identity and could admit duplicate roots or miscount quota. This slice intentionally implements **no HMAC rotation/migration**. Any transition requires independently approved migration, dual-read/identity semantics, backup/restore and old-writer drain before a new deployment.

Core's optional managed mount loads one versioned, exactly 32-byte raw random key from the same private POSIX regular-file boundary as mounted payload keys. No Base64, environment secret value, symlink, inline key, reused tenant KEK, or all-zero placeholder is supported. Example operator configuration (illustrative only):

```yaml
workflow:
  native-dispatch:
    enabled: false
    admission-hmac:
      enabled: true
      version: stable-v1
      file: /run/wap-private-secrets/admission-hmac-v1.bin
```

`WORKFLOW_NATIVE_ADMISSION_HMAC_ENABLED` defaults false. The actual key can be an operator-provisioned immutable protected regular-file mount (permissions 0400/0440/0600/0640, trusted nonwritable ancestors, no symlink or path alias). The operator must generate distinct material from credential encryption, external share HMAC, connector/service identity keys and all other domains. When both optional managed native inventories are configured, Core checks and rejects any identical HMAC/tenant payload KEK material, including retired payload versions, without exporting keys. Unsupported platforms or invalid inventory fail the explicitly enabled configuration. The provider implements the exact prior length-framed UTF-8 HMAC-SHA-256 digest, with bounded internal inputs and a distinct HMAC identity-binding domain. The raw key never leaves the owner object; closing denies later digests and clears owned bytes best-effort (no JVM/JCE zeroization guarantee).

The native manual admission, publication, quota accounting, dispatch outbox and worker constructors now support a single shared managed process identity. Managed paths require the exact externally prepared `managed-native-admission-hmac-preparation-v1` row in the existing admission schema collection: state PREPARATION_SCHEMA, schemaVersion 1, the exact immutable keyVersion and domain-separated HMAC keyBinding. Nothing in the runtime writes or repairs it. A missing or mismatched marker denies before admission/claim mutation; a relabeled same-version replacement cannot be accepted. The worker also checks the marker during effect/terminal/duplicate decisions; the outbox checks its marker before each point-CAS. Existing raw-key constructors remain only for dormant isolated fixtures and cannot pass the runtime preparation inspection. The marker is a preparation identity comparison, not a READY token, source proof, or protection against an operator changing topology/markers concurrently. Freeze administrative changes and drain all old writers before any future cutover.

## Broker lifecycle

The native publisher uses exactly exchange `workflow.native.v1.exchange`, route `workflow.native.v1.execute`, generation zero, canonical UUID root identity and the existing mandatory persistent JSON publish/confirm adapter. Each publish has its own private confirm channel. Unroutable mandatory return, NACK, unknown confirm or channel/connection failure stops that publisher instance; no resending or fallback. A fresh instance requires explicit operator-controlled reconciliation. The publisher never creates roots or claims work itself; the durable outbox's PENDING/CLAIMED/PUBLISHING/SENT/blocked/uncertain transitions remain authoritative.

The pull worker owns its dedicated channel. It passively checks expected exchange and queue presence, refuses registered push consumers, sets QoS 1, and explicitly uses serial `basicGet(queue,false)`. BasicGet ignores consumer prefetch; therefore the lifecycle has a nonqueued one-operation guard including same-thread recursion. Concurrent invocation returns BUSY, never a second delivery. IDLE has no message or handler call. ACK_SENT means the actual single ACK call returned after confirmed database terminal evidence; it is not a broker confirmation. Failed, malformed or ambiguous delivery/effect/ACK stops the lifecycle and aborts the channel, leaving unacknowledged delivery to broker requeue semantics. Escaping fatal handler errors also stop it. There is no automatic reopen, retry, NACK, reject or legacy routing. Connections are separately owned by the operator, must disable automatic and topology recovery, have bounded RPC/socket/heartbeat behavior, and be closed explicitly. Production publisher and worker identities require separate least-privilege broker credentials/channels.

Passive AMQP declarations only confirm named exchange/queue presence and currently reported push-consumer count; they cannot enumerate direct bindings, alternate exchanges, policies, queue type, durability, routing to additional queues or ACLs. Mandatory confirm proves at least one route, not that exactly the expected queue received the message. Before activation an independently verified operator/IaC/management-plane inventory must prove durable direct exchange, exact one intended durable queue binding, no alternate/extra binding or unsafe policies, correct queue type/durability/size/backpressure and role ACLs. Freeze topology changes through cutover. The current closed wire parser rejects all unexpected properties and headers; quorum-queue broker-added redelivery metadata needs a separately reviewed broker-owned metadata contract before choosing that topology. The fixture proves the distinction: named resources without binding cause actual mandatory UNROUTABLE and a stopped publisher, then the synthetic exact binding is provisioned explicitly.

## Read-only preparation inspection

The persistence preparation inspector validates managed/open/distinct key inventories, exact HMAC identity marker, actual source PREPARATION_SCHEMA marker and native claim/result/terminal/publication/dispatch schema/index checks through the same Mongo client and database. It writes nothing. It returns explicit missing-preparation statuses or SOURCE_DRAIN_POLICY_TOPOLOGY_UNPROVEN; there is deliberately **no READY status or start method**. Source PREPARATION_SCHEMA and point-level READY guard checks do not establish that every existing source/account/session/tenant/workflow writer is coordinated or drained. The inspector cannot establish deployment topology, distributed worker/queue ownership, authorization and retention policies, audited classified OPEN, stable cross-service HMAC identity/backup restore, or unknown effect/delivery reconciliation. These remain production gate requirements.

## Verification

Real Rabbit/Mongo coverage preserves the existing two-method integration gate and additionally checks missing/mismatched HMAC marker denial before writes, substituted same-label admission HMAC denial across admission/outbox/worker, distinct payload materials, source preparation inspection never enabling activation, passive missing topology denial, mandatory unroutable stop, fixed generation-only publish, real serial pull/terminal ACK and stopped unknown delivery/requeue. Unit tests cover actual managed HMAC digest compatibility, identity across restart and substituted material, protected mount rejection, cross-inventory reuse and close; Core tests cover default-off, key separation and still-refused activation; broker boundary tests cover recovery refusal, missing topology, bounded concurrent and recursive pull, unknown ACK, fatal handler failure and extra wire metadata denial.

No live credentials, production marker edits, or key migration are part of this preparation.
