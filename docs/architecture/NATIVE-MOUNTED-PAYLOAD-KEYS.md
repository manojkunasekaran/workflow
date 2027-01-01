# Native deterministic result key provisioning (opt-in, pre-activation)

## Scope

The native worker already uses the versioned `ClassifiedPayloadProtection` envelope for a closed deterministic SHA-256 task-result subset. This preparation adds a real deployment-provisionable `ManagedKeyProvider` using immutable, per-tenant, versioned mounted keys. It does not supply a remote KMS/HSM, audited OPEN policy, request capture, credential encryption migration, admission HMAC rotation, listener, or production payload/dispatch authorization. The default remains metadata-only and no native consumer starts even if the key inventory is valid.

Only the exact typed context TASK_ATTEMPT / CLASSIFIED_WORKFLOW_DATA / WORKFLOW_RECOVERY / native-sha256-result-v1 is supported. The tenant must exist in the operator inventory. This is not proof of an organization membership or policy grant; the caller must independently verify the context and policy. The Core process does not expose a `ClassifiedPayloadProtection` bean or use this provider to admit requests. The existing `workflow.native-dispatch.enabled=true` guard continues to fail startup until full migration, retention, authorization, and recovery prerequisites exist.

## Inventory and mount contract

Use an operator-controlled secret-manager mount or protected volume with private **regular** files, not Kubernetes projected symlink entries, inline environment key values, or files derived from a tenant-supplied path. The adapter deliberately supports POSIX filesystems with stable file identity; a platform that cannot supply these checks must use another approved provider. The process must be able to read the path; use a trusted effective owner or dedicated read group and mount the directory read-only, with no writable ancestors accessible to untrusted principals. Path canonicalization, no-follow open, bounded reads, permissions and pre/post file identity checks are defense-in-depth, not a safe untrusted filesystem sandbox. Operators must enforce the trusted immutable mount boundary.

Each file is exactly 32 raw random bytes (256-bit KEK), not Base64 or text. Generate distinct keys for each tenant and each immutable version through the approved secret manager. Do not reuse the existing credential encryption key, admission HMAC key, source or service credential keys, or any keys outside this inventory. Missing files, absent active versions, duplicate material across inventory entries, invalid IDs, permissions more permissive than 0400/0440/0600/0640, non-regular files, symbolic aliases, wrong sizes and all-zero placeholders fail the explicitly enabled Core startup. The provider never generates an ephemeral key or guesses a version.

Example operator configuration (identifiers and paths are illustrative, no actual keys):

```yaml
workflow:
  native-dispatch:
    enabled: false
    payload-keys:
      enabled: true
      tenants:
        - tenant-id: org-example
          active-version: v2
          versions:
            - version: v1
              file: /run/wap-private-secrets/org-example-v1.bin
            - version: v2
              file: /run/wap-private-secrets/org-example-v2.bin
```

The inventory supports up to 256 tenants per Core process and 8 retained versions per tenant. It loads once at startup, not per request, and is immutable until process restart. The optional provider toggle defaults false (`WORKFLOW_NATIVE_PAYLOAD_KEYS_ENABLED`); setting it true provisions only the key provider and fails on invalid inventory. No mount is created, no key is copied into Git, no live configuration is changed. For many more tenants use a reviewed remote KMS provider with workload identity and independently scoped tenant policy.

## Cryptographic and key lifecycle

Each seal generates a random 256-bit data key (DEK) and independent 96-bit content nonce in the existing envelope. Mounted wrapping derives a separate 256-bit wrapping key using RFC 5869 HKDF-SHA-256: a fixed public provider-domain salt, canonical length-framed provider info containing the independently typed tenant/resource/version/purpose/classification, immutable key version and exact canonical wrapper AAD. This avoids relying on parsing caller AAD and gives each resource context a distinct derived wrapping key. AES-256-GCM uses a fresh random 96-bit wrapping nonce and a 128-bit tag, authenticating the wrapper AAD directly. Provider-specific wrapped bytes are exactly 61 bytes: format byte 1, 12-byte nonce, 32-byte ciphertext, 16-byte tag. Unsupported formats, missing or mismatched exact tenant/version, scope changes, tampering, oversized AAD or malformed bytes fail generically; no fallback attempt. The outer content envelope additionally authenticates exact wrapped bytes. The native claim/effect path must bound repeated seals per immutable resource; the inventory does not itself count fleet-wide operations.

Only the active immutable version may wrap new DEKs; OPEN of old ciphertext resolves the exact retained version in that tenant's inventory. The provider supports that cryptographic operation, but no product OPEN policy has been granted. Do not relabel an existing key version or alter the key file in place. For rotation, provision the new immutable version and retain prior versions; roll out a coordinated, independently verified inventory with consistent current version before any live write. Stop writers during an inconsistent cutover; keep old exact keys through encrypted payload TTL and backup restoration requirements. Verify recovery and audit before retiring a version. Removal denies its historical ciphertext permanently; do not destroy backups or keys without approval and retention review. At shutdown the close hook denies new operations, waits for current operations and clears owned key arrays best-effort. Java provider/internal/JIT copies cannot be reliably erased; mount and process security, heap/core-dump restrictions, least privilege, protected backups and incident response remain mandatory. An external KMS is preferred for strong separation from process compromise.

## Verification and remaining release gates

- Unit tests exercise actual provider rotation/restart/retirement, tenant and context mismatch, tampering, key/version denial, invalid file modes/symlinks/inventory, no key reuse and close lifecycle.
- Core context tests verify absent/disabled provider, opt-in actual inventory, destruction, invalid-inventory startup failure and independent native dispatch refusal.
- Existing real Mongo replica-set + RabbitMQ integration is extended to use this mounted provider with a randomly generated synthetic private file. It verifies actual ciphertext completion/open in the isolated test, durable duplicate evidence and ACK, fresh completion and denial/requeue; synthetic access policies are test-only.
- Before native activation: establish current tenant/payload policy and enforce known key scope before claiming, prove canonical audit and authorization for any OPEN, implement key version inventory/rotation for the separate admission HMAC, coordinated source-writer migration, retention/purge, key inventory across replicas and backup/restore, reconciliation of ambiguous delivery/effects, failure/throughput tests, and operator-controlled activation. No production release readiness is inferred from this slice.
