package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.model.form.FormSlugUtils;
import com.app.common.model.trigger.FormEnvironment;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Sorts.ascending;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.set;

/**
 * Staged Mongo-backed TEST share administration. No bean, route, DDL, source pin
 * writer, READY provisioning or execution permission. All production source writers
 * must coordinate before any deployment can enable this store.
 */
final class TestFormShareStore {
    static final String GRANTS = "test_form_share_grants";
    static final String PINS = "test_form_share_source_pins";
    static final String SNAPSHOTS = TestFormDraftSnapshotWriter.COLLECTION;
    static final String MARKER = "test-form-share-schema-v1";
    static final String SOURCE_CUTOVER = "test-form-share-source-cutover-v1";
    static final String TOKEN_INDEX = "test_share_token_digest_unique";
    static final String LIST_INDEX = "test_share_org_workflow_id";
    static final String OWNER_LIST_INDEX = "test_share_org_workflow_owner_id";
    static final String FORM_WORKFLOW_ENV_INDEX = "workflow_env";
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private static final int MAX_PAGE = 100;
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final SourceAuthorityPreparation authority;
    private final ScopedSourceWriteFence fence;
    private final AdmissionHmac hmac;
    private final TestFormDraftSnapshotWriter snapshots;

    TestFormShareStore(MongoClient client, String database, Clock clock,
                       AdmissionTransactionRunner.Limits limits, byte[] stableKey) {
        db = Objects.requireNonNull(client).getDatabase(database)
                .withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY)
                .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        runner = new AdmissionTransactionRunner(client, clock, limits);
        authority = new SourceAuthorityPreparation(client, database);
        fence = new ScopedSourceWriteFence(client, database);
        hmac = new AdmissionHmac(stableKey);
        snapshots = new TestFormDraftSnapshotWriter(client, database);
    }

    enum Decision {
        ISSUED, REVOKED, ALREADY_REVOKED, LISTED, ACCESS_AUTHORIZED,
        POLICY_READ, POLICY_UPDATED, POLICY_UNCHANGED, CONFLICT,
        DENIED, UNAVAILABLE, RECONCILIATION_REQUIRED
    }

    /** Only the closed typed namespace; not the organization's settings map. Revision zero is absent/disabled. */
    record PolicyMetadata(boolean enabled, Long maximumLifetimeSeconds, long revision) {}
    record PolicyOutcome(Decision decision, PolicyMetadata policy) {}

    record ShareMetadata(String shareId, String registrationId, String revisionId, String issuedBy,
                         Instant issuedAt, Instant expiresAt, Instant revokedAt, String revokedBy) {}
    record IssueOutcome(Decision decision, ShareMetadata metadata, String bearer) {
        @Override public String toString() { return "TestShareIssueOutcome[" + decision + "]"; }
    }
    record ListOutcome(Decision decision, List<ShareMetadata> rows, String nextCursor) {}
    record LandingOutcome(Decision decision, TestFormLandingProjection.View landing) {
        @Override public String toString() { return "TestShareLandingOutcome[" + decision + "]"; }
    }

    static final class LandingOperation {
        private final String id = UUID.randomUUID().toString();
        private final AtomicBoolean used = new AtomicBoolean();
        private LandingOperation() {}
        String id() { return id; }
        boolean consume() { return used.compareAndSet(false, true); }
        @Override public String toString() { return "TestShareLandingOperation[redacted]"; }
    }

    static LandingOperation newLandingOperation() { return new LandingOperation(); }

    /**
     * Server-created, in-process one-use identity. Never accept an ID from an HTTP
     * parameter or reuse an operation after denial, commit uncertainty or failure.
     * Mongo also enforces the unique canonical event key against durable duplicates.
     */
    static final class ListOperation {
        private final String id = UUID.randomUUID().toString();
        private final AtomicBoolean used = new AtomicBoolean();

        private ListOperation() {}
        String id() { return id; }
        boolean consume() { return used.compareAndSet(false, true); }
        @Override public String toString() { return "TestShareListOperation[redacted]"; }
    }

    static ListOperation newListOperation() { return new ListOperation(); }

    /**
     * Explicit link creation against the current saved TEST source. The caller never selects
     * an old snapshot. The generated opaque ID is stable across internal transaction retries.
     * No live route; the dedicated cutover marker must be externally reviewed and provisioned.
     */
    IssueOutcome issueCurrentDraft(SourceAuthorityPreparation.BoundContext context, String workflowId,
                                   TestFormSharePolicy.Expiry requested) {
        return issueCurrentDraftInternal(context, workflowId, null, requested);
    }

    /** Internal compatibility assertion, never authority to choose a particular registration. */
    IssueOutcome issueCurrentDraft(SourceAuthorityPreparation.BoundContext context, String workflowId,
                                   String assertedRegistrationId, TestFormSharePolicy.Expiry requested) {
        if (!uuid(assertedRegistrationId)) return noIssue(Decision.DENIED);
        return issueCurrentDraftInternal(context, workflowId, assertedRegistrationId, requested);
    }

    private IssueOutcome issueCurrentDraftInternal(SourceAuthorityPreparation.BoundContext context, String workflowId,
                                   String assertedRegistrationId, TestFormSharePolicy.Expiry requested) {
        if (context == null || !canonical(workflowId) || requested == null)
            return noIssue(Decision.DENIED);
        if (!schemaIndexes()) return noIssue(Decision.UNAVAILABLE);
        try {
            requireIndex(CollectionNames.FORM_REGISTRATIONS, FORM_WORKFLOW_ENV_INDEX,
                    new Document("workflowDefinitionId", 1).append("environment", 1), true);
        } catch (RuntimeException unavailable) {
            return noIssue(Decision.UNAVAILABLE);
        }
        String candidateId = UUID.randomUUID().toString();
        var result = runner.run((session, now) -> {
            requireMarker(session);
            requireSourceCutover(session);
            if (!authority.hasCurrentOrganizationAdmin(session, context, now)) return noIssue(Decision.DENIED);
            String org = context.organization();
            // Authoritative registration discovery is part of this transaction.
            // Never accept a caller-selected registration or separately read mutable row.
            String registrationId = resolveCurrentTestRegistration(session, org, workflowId);
            if (registrationId == null || (assertedRegistrationId != null
                    && !assertedRegistrationId.equals(registrationId))) return noIssue(Decision.DENIED);
            var policy = policy(session, org);
            var source = currentSource(session, org, workflowId, registrationId, now);
            if (policy == null || source == null || !policy.rules().externalEnabled()) return noIssue(Decision.DENIED);
            // Do not issue a link that the bounded external presentation cannot
            // serve. This is a same-session preflight, never a mutable graph response.
            TestFormLandingProjection.View expectedLanding;
            try {
                expectedLanding = TestFormLandingProjection.project(landingSource(session,
                        CollectionNames.WORKFLOW_DEFINITIONS, workflowId));
            } catch (TestFormLandingProjection.UnsupportedForm unsupported) {
                return noIssue(Decision.DENIED);
            }

            Document row = pointerRow(session, registrationId);
            Pin prior = row == null ? null : parsePin(row, org, workflowId, registrationId);
            if (prior != null) {
                // A missing/malformed/mismatched old snapshot is an operator-reconciliation
                // problem, not permission to destroy or overwrite the current pointer.
                require(snapshotMatches(session, prior));
            }
            boolean capture = prior == null || !prior.source().equals(source);
            if (capture && prior != null) require(advances(prior.source(), source));
            Pin pin = capture ? new Pin(org, workflowId, registrationId, candidateId, source) : prior;
            var scope = pin.scope();
            TestFormSharePolicy.Issued issued;
            try {
                // Reject invalid expiry before any snapshot, pointer or grant write.
                issued = TestFormSharePolicy.issue(scope, policy.rules(), requested, context.actor().toHexString(), now);
            } catch (IllegalArgumentException invalid) {
                return noIssue(Decision.DENIED);
            }

            if (capture) {
                // capture uses the SAME client/session, rechecks current OAuth admin and
                // source, acquires actor/org guards, and INSERTS an immutable graph only.
                var captured = snapshots.capture(session, context, workflowId, registrationId, candidateId, now);
                require(pin.snapshotId().equals(captured.snapshotId()) && org.equals(captured.organizationId())
                        && workflowId.equals(captured.workflowDefinitionId()) && registrationId.equals(captured.registrationId())
                        && source.draftVersion() == captured.sourceDraftVersion()
                        && source.registrationUpdatedAt().toInstant().equals(captured.registrationUpdatedAt())
                        && snapshotMatches(session, pin));
                require(expectedLanding.equals(TestFormLandingProjection.project(
                        landingSource(session, SNAPSHOTS, pin.snapshotId()))));
                publishPin(session, row, pin);
                String captureKey = hmac.digest("test-form-share-capture-audit-v1", org,
                        workflowId, registrationId, pin.snapshotId());
                canonicalEvent(session, org, workflowId, "TEST_DRAFT_SNAPSHOT", pin.snapshotId(),
                        "TEST_DRAFT_SNAPSHOT_CAPTURED", "USER", context.actor().toHexString(), captureKey,
                        pin.snapshotId(), policy.revision(), now);
            } else {
                require(expectedLanding.equals(TestFormLandingProjection.project(
                        landingSource(session, SNAPSHOTS, pin.snapshotId()))));
                fence.fenceAdmission(session, context.actor(), org);
            }

            var grant = issued.grant();
            db.getCollection(GRANTS).insertOne(session, grantDocument(grant));
            journal(session, "TEST_FORM_SHARE_ISSUED", grant, "USER", context.actor().toHexString(),
                    policy.revision(), now, grant.shareId());
            return new IssueOutcome(Decision.ISSUED, metadata(grant), issued.bearer());
        });
        if (result instanceof AdmissionTransactionRunner.Committed<IssueOutcome> committed) return committed.value();
        // Uncertain commit may leave an orphan grant/pin, never return or regenerate
        // its bearer; reconcile via the authorized list/revocation path.
        return noIssue(failed(result));
    }

    /**
     * Current organization's administrator policy read. Missing namespace means
     * disabled/revision zero; malformed data requires reconciliation, not silent defaults.
     */
    PolicyOutcome readPolicy(SourceAuthorityPreparation.BoundContext context) {
        if (context == null) return noPolicy(Decision.DENIED);
        if (!schemaIndexes()) return noPolicy(Decision.UNAVAILABLE);
        String operation = UUID.randomUUID().toString();
        var result = runner.run((session, now) -> {
            requireMarker(session);
            requireSourceCutover(session);
            if (!authority.hasCurrentOrganizationAdmin(session, context, now)) return noPolicy(Decision.DENIED);
            PolicySource source = policySource(session, context.organization());
            require(source != null);
            fence.fenceAdmission(session, context.actor(), context.organization());
            String org = context.organization(), actor = context.actor().toHexString();
            String key = hmac.digest("test-form-share-policy-read-v1", org, actor, operation);
            canonicalEvent(session, org, null, "ORGANIZATION_TEST_FORM_SHARE_POLICY", org,
                    "TEST_FORM_SHARE_POLICY_ACCESS_AUTHORIZED", "USER", actor, key, operation,
                    source.metadata().revision() == 0 ? null : source.metadata().revision(), now);
            return new PolicyOutcome(Decision.POLICY_READ, source.metadata());
        });
        return committedPolicy(result);
    }

    /**
     * Compare-and-set the same policy consumed by issue/readLanding; no whole
     * settings replacement, including when initializing an absent namespace.
     * The canonical change event and delivery commit with the typed update.
     * No API activation, DDL or READY creation is implied.
     */
    PolicyOutcome updatePolicy(SourceAuthorityPreparation.BoundContext context, long expectedRevision,
                               boolean enabled, Long maximumLifetimeSeconds) {
        if (context == null || expectedRevision < 0 || expectedRevision >= Long.MAX_VALUE
                || (maximumLifetimeSeconds != null && maximumLifetimeSeconds <= 0))
            return noPolicy(Decision.DENIED);
        if (!schemaIndexes()) return noPolicy(Decision.UNAVAILABLE);
        String operation = UUID.randomUUID().toString();
        var result = runner.run((session, now) -> {
            requireMarker(session);
            requireSourceCutover(session);
            if (!authority.hasCurrentOrganizationAdmin(session, context, now)) return noPolicy(Decision.DENIED);
            // A positive finite cap must be representable as a persisted BSON date.
            if (maximumLifetimeSeconds != null) {
                try {
                    now.plusSeconds(maximumLifetimeSeconds).toEpochMilli();
                } catch (java.time.DateTimeException | ArithmeticException invalid) {
                    return noPolicy(Decision.DENIED);
                }
            }
            String org = context.organization(), actor = context.actor().toHexString();
            PolicySource current = policySource(session, org);
            require(current != null);
            PolicyMetadata before = current.metadata();
            if (before.revision() != expectedRevision) return noPolicy(Decision.CONFLICT);
            if (before.revision() > 0 && before.enabled() == enabled
                    && Objects.equals(before.maximumLifetimeSeconds(), maximumLifetimeSeconds))
                return noPolicy(Decision.POLICY_UNCHANGED);
            require(current.globalRevision() == null || current.globalRevision() < Long.MAX_VALUE);
            long nextGlobal = current.globalRevision() == null ? 1L : Math.addExact(current.globalRevision(), 1L);
            var after = new PolicyMetadata(enabled, maximumLifetimeSeconds, Math.addExact(expectedRevision, 1L));
            Document namespace = policyDocument(after);
            // Policy changes are source mutations, not merely admission reads.
            // Include the authenticated actor and org guard so concurrent account,
            // membership and external landing authority serialize with this update.
            fence.fenceMutation(session, List.of(ScopedSourceWriteFence.Scope.actor(context.actor()),
                    ScopedSourceWriteFence.Scope.organization(org)));
            Bson exact = and(eq("_id", current.id()), bsonType("settings", current.settingsType()),
                    bsonType("settingsRevision", current.globalRevisionType()),
                    eq("settingsRevision", current.globalRevision()),
                    bsonType("settings.testFormExternalShare", current.namespaceType()));
            if (current.namespace() != null)
                exact = and(exact, eq("settings.testFormExternalShare", current.namespace()));
            Bson mutation = "object".equals(current.settingsType())
                    ? combine(set("settings.testFormExternalShare", namespace), set("settingsRevision", nextGlobal),
                        set("updatedAt", date(now)))
                    : combine(set("settings", new Document("testFormExternalShare", namespace)),
                        set("settingsRevision", nextGlobal), set("updatedAt", date(now)));
            require(db.getCollection(CollectionNames.ORGANIZATIONS)
                    .updateOne(session, exact, mutation).getModifiedCount() == 1L);
            // Revision-bound identity makes duplicate policy revision journals a
            // reconciliation failure rather than a second grant of authority.
            String eventKey = hmac.digest("test-form-share-policy-change-v1", org, Long.toString(after.revision()));
            canonicalEvent(session, org, null, "ORGANIZATION_TEST_FORM_SHARE_POLICY", org,
                    "TEST_FORM_SHARE_POLICY_CHANGED", "USER", actor, eventKey, operation,
                    after.revision(), now, new Document("before", policyDocument(before))
                            .append("after", policyDocument(after)));
            return new PolicyOutcome(Decision.POLICY_UPDATED, after);
        });
        return committedPolicy(result);
    }

    static PolicyOutcome committedPolicy(AdmissionTransactionRunner.Result<PolicyOutcome> result) {
        if (result instanceof AdmissionTransactionRunner.Committed<PolicyOutcome> committed) return committed.value();
        return noPolicy(failed(result));
    }

    private static PolicyOutcome noPolicy(Decision decision) {
        return new PolicyOutcome(decision, null);
    }

    Decision revoke(SourceAuthorityPreparation.BoundContext context, String workflowId, String shareId) {
        if (context == null || !canonical(workflowId) || !uuid(shareId)) return Decision.DENIED;
        if (!schemaIndexes()) return Decision.UNAVAILABLE;
        var result = runner.run((session, now) -> {
            requireMarker(session);
            if (!authority.hasCurrentOrganizationMember(session, context, now)) return Decision.DENIED;
            Document row = db.getCollection(GRANTS).find(session, and(eq("_id", shareId),
                            eq("organizationId", context.organization()), eq("workflowId", workflowId)))
                    .collation(BINARY).hintString("_id_").maxTime(5, TimeUnit.SECONDS).first();
            if (row == null) return Decision.DENIED;
            var grant = parseGrant(row);
            String actor = context.actor().toHexString();
            if (!actor.equals(grant.issuedBy())
                    && !authority.hasCurrentOrganizationAdmin(session, context, now)) return Decision.DENIED;
            fence.fenceAdmission(session, context.actor(), context.organization());
            if (grant.revokedAt() != null) return Decision.ALREADY_REVOKED;
            var revoked = TestFormSharePolicy.revoke(grant, context.organization(), actor, now);
            require(db.getCollection(GRANTS).updateOne(session, and(eq("_id", shareId),
                            eq("organizationId", context.organization()), eq("workflowId", workflowId),
                            exists("revokedAt", true), eq("revokedAt", null), eq("revokedBy", null)),
                    combine(set("revokedAt", Date.from(revoked.revokedAt())), set("revokedBy", actor)))
                    .getModifiedCount() == 1);
            // Revocation must remain possible after disabling or removing the form
            // and even if current org policy is invalid. A revoke never reauthorizes.
            journal(session, "TEST_FORM_SHARE_REVOKED", revoked, "USER", actor,
                    null, now, shareId);
            return Decision.REVOKED;
        });
        if (result instanceof AdmissionTransactionRunner.Committed<Decision> committed) return committed.value();
        return failed(result);
    }

    ListOutcome list(SourceAuthorityPreparation.BoundContext context, String workflowId, String after,
                     int limit, ListOperation operation) {
        if (operation == null || !operation.consume()) return noList(Decision.DENIED);
        if (context == null || !canonical(workflowId) || (after != null && !uuid(after))
                || limit < 1 || limit > MAX_PAGE) return noList(Decision.DENIED);
        if (!schemaIndexes()) return noList(Decision.UNAVAILABLE);
        var result = runner.run((session, now) -> {
            requireMarker(session);
            if (!authority.hasCurrentOrganizationMember(session, context, now)) return noList(Decision.DENIED);
            boolean admin = authority.hasCurrentOrganizationAdmin(session, context, now);
            Bson scoped = and(eq("organizationId", context.organization()), eq("workflowId", workflowId));
            if (!admin) scoped = and(scoped, eq("issuedBy", context.actor().toHexString()));
            String index = admin ? LIST_INDEX : OWNER_LIST_INDEX;
            // A deleted workflow may still have revocable shares. Otherwise require a
            // current tenant-owned workflow; do not audit attacker-supplied foreign IDs
            // as if they were authorized resources, even when the page is empty.
            var definition = exactId(session, CollectionNames.WORKFLOW_DEFINITIONS, workflowId,
                    include("_id", "organizationId"));
            if (definition == null || !context.organization().equals(definition.get("organizationId"))) {
                var historical = db.getCollection(GRANTS).find(session, scoped)
                        .projection(include("_id")).collation(BINARY).hintString(index)
                        .limit(1).maxTime(5, TimeUnit.SECONDS).first();
                if (historical == null) return noList(Decision.DENIED);
            }
            if (after != null) scoped = and(scoped, gt("_id", after));
            var rows = db.getCollection(GRANTS).find(session, scoped)
                    .projection(include("_id", "registrationId", "revisionId", "issuedBy",
                            "issuedAt", "expiresAt", "revokedAt", "revokedBy"))
                    .collation(BINARY).hintString(index)
                    .sort(ascending("_id")).limit(limit + 1).maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
            fence.fenceAdmission(session, context.actor(), context.organization());
            List<ShareMetadata> safe = rows.stream().limit(limit).map(TestFormShareStore::metadata).toList();
            journalList(session, context, workflowId, operation, now);
            return new ListOutcome(Decision.LISTED, safe, rows.size() > limit ? safe.getLast().shareId() : null);
        });
        return committedList(result);
    }

    // No metadata from failed/uncertain transactions; do not replay the operation.
    static ListOutcome committedList(AdmissionTransactionRunner.Result<ListOutcome> result) {
        if (result instanceof AdmissionTransactionRunner.Committed<ListOutcome> committed) return committed.value();
        return noList(failed(result));
    }

    /**
     * External TEST landing: derive trusted resource scope from the unique stored
     * bearer digest, match the canonical public path slug, validate current policy
     * and exact pin, and project ONLY the immutable landing page in the same
     * transaction as the organization fence and canonical access record.
     * This is not a transferable execution authorization or a network-view receipt.
     */
    LandingOutcome readLanding(String publicSlug, String bearer, LandingOperation operation) {
        if (operation == null || !operation.consume() || !canonicalPublicSlug(publicSlug))
            return noLanding(Decision.DENIED);
        String hash = TestFormSharePolicy.lookupHash(bearer);
        if (hash == null) return noLanding(Decision.DENIED);
        if (!schemaIndexes()) return noLanding(Decision.UNAVAILABLE);
        var result = runner.run((session, now) -> {
            requireMarker(session);
            requireSourceCutover(session);
            var row = db.getCollection(GRANTS).find(session, eq("tokenHash", hash))
                    .collation(BINARY).hintString(TOKEN_INDEX).maxTime(5, TimeUnit.SECONDS).first();
            if (row == null) return noLanding(Decision.DENIED);
            var grant = parseGrant(row);
            var scope = grant.scope();
            var policy = policy(session, scope.organizationId());
            if (policy == null || !TestFormSharePolicy.matches(grant, bearer, scope, policy.rules(), now))
                return noLanding(Decision.DENIED);
            var pin = pin(session, scope, now);
            if (pin == null || !pin.source().slug().equals(FormSlugUtils.registrationSlug(publicSlug, FormEnvironment.TEST)))
                return noLanding(Decision.DENIED);
            TestFormLandingProjection.View view;
            try {
                view = TestFormLandingProjection.project(landingSource(session, SNAPSHOTS, pin.snapshotId()));
            } catch (TestFormLandingProjection.UnsupportedForm unsupported) {
                return noLanding(Decision.DENIED);
            }
            fence.fenceOrganizationAdmission(session, scope.organizationId());
            // Actor is the specific external capability, never the issuing user.
            journal(session, "TEST_FORM_SHARE_ACCESS_AUTHORIZED", grant, "EXTERNAL_SHARE", grant.shareId(),
                    policy.revision(), now, operation.id());
            return new LandingOutcome(Decision.ACCESS_AUTHORIZED, view);
        });
        return committedLanding(result);
    }

    static LandingOutcome committedLanding(AdmissionTransactionRunner.Result<LandingOutcome> result) {
        if (result instanceof AdmissionTransactionRunner.Committed<LandingOutcome> committed) return committed.value();
        return noLanding(failed(result));
    }

    private static boolean canonicalPublicSlug(String slug) {
        return slug != null && slug.matches("[a-z0-9-]{1,128}");
    }

    /** Project only the landing source, never load tasks, variables, or integration data here. */
    private Document landingSource(ClientSession session, String collection, String id) {
        return exactId(session, collection, id, include("_id", "name", "trigger.type", "trigger.form.active",
                "trigger.form.authMode", "trigger.form.captchaEnabled", "trigger.form.landingPage"));
    }

    private record PolicyRead(TestFormSharePolicy.Policy rules, long revision) {}
    private record PolicySource(Object id, String settingsType, String namespaceType,
                                String globalRevisionType, Long globalRevision,
                                Document namespace, PolicyMetadata metadata) {}
    private record CurrentSource(int draftVersion, Date registrationUpdatedAt, String slug) {}
    private record Pin(String organizationId, String workflowId, String registrationId,
                       String snapshotId, CurrentSource source) {
        TestFormSharePolicy.Scope scope() {
            return new TestFormSharePolicy.Scope(organizationId, workflowId, FormEnvironment.TEST,
                    registrationId, snapshotId);
        }
    }

    private PolicyRead policy(ClientSession session, String org) {
        Document source = exactId(session, CollectionNames.ORGANIZATIONS, org,
                include("_id", "settings.testFormExternalShare"));
        if (source == null || !(source.get("settings") instanceof Document settings)
                || !(settings.get("testFormExternalShare") instanceof Document namespace)) return null;
        return parsePolicy(namespace);
    }

    private static PolicyRead parsePolicy(Document policy) {
        if (!policy.keySet().equals(Set.of("enabled", "revision", "maximumLifetimeSeconds"))
                || !(policy.get("enabled") instanceof Boolean enabled)
                || !(policy.get("revision") instanceof Long revision) || revision < 1) return null;
        Object max = policy.get("maximumLifetimeSeconds");
        if (max != null && (!(max instanceof Long seconds) || seconds <= 0)) return null;
        try {
            return new PolicyRead(new TestFormSharePolicy.Policy(enabled,
                    max == null ? null : Duration.ofSeconds((Long) max)), revision);
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    private PolicySource policySource(ClientSession session, String org) {
        // Computed metadata-only projection: never fetch appearance, integrations,
        // encrypted credentials or any other organization settings namespace.
        Document projection = new Document("_id", 1).append("settingsRevision", 1)
                .append("settingsType", new Document("$type", "$settings"))
                .append("namespaceType", new Document("$type", "$settings.testFormExternalShare"))
                .append("globalRevisionType", new Document("$type", "$settingsRevision"))
                .append("namespace", "$settings.testFormExternalShare");
        Document source = exactId(session, CollectionNames.ORGANIZATIONS, org, projection);
        if (source == null) return null;
        String parentType = source.getString("settingsType"), childType = source.getString("namespaceType"),
                revisionType = source.getString("globalRevisionType");
        if (!Set.of("missing", "null", "object").contains(parentType)
                || !Set.of("missing", "object").contains(childType)
                || !Set.of("missing", "null", "long").contains(revisionType)) return null;
        Long globalRevision = source.getLong("settingsRevision");
        if (globalRevision != null && globalRevision < 0) return null;
        if ("missing".equals(childType)) {
            return new PolicySource(source.get("_id"), parentType, childType, revisionType, globalRevision,
                    null, new PolicyMetadata(false, null, 0L));
        }
        if (!"object".equals(parentType) || !(source.get("namespace") instanceof Document namespace)) return null;
        PolicyRead policy = parsePolicy(namespace);
        if (policy == null) return null;
        Duration max = policy.rules().maximumLifetime();
        return new PolicySource(source.get("_id"), parentType, childType, revisionType, globalRevision, namespace,
                new PolicyMetadata(policy.rules().externalEnabled(), max == null ? null : max.getSeconds(), policy.revision()));
    }

    private static Document policyDocument(PolicyMetadata metadata) {
        return new Document("enabled", metadata.enabled()).append("revision", metadata.revision())
                .append("maximumLifetimeSeconds", metadata.maximumLifetimeSeconds());
    }

    private static Bson bsonType(String name, String expected) {
        // Query $type may match an array element; expression $type tests the
        // BSON field itself, never treating a malformed array as a settings object.
        return expr(new Document("$eq", List.of(new Document("$type", "$" + name), expected)));
    }

    private String resolveCurrentTestRegistration(ClientSession session, String org, String workflowId) {
        var rows = db.getCollection(CollectionNames.FORM_REGISTRATIONS)
                .find(session, and(eq("workflowDefinitionId", workflowId), eq("environment", "TEST")))
                .projection(include("_id", "workflowDefinitionId", "organizationId", "environment", "active"))
                .collation(BINARY).hintString(FORM_WORKFLOW_ENV_INDEX).limit(2)
                .maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
        if (rows.size() != 1) return null;
        var row = rows.getFirst();
        if (!(row.get("_id") instanceof String id) || !uuid(id) || !org.equals(row.get("organizationId"))
                || !workflowId.equals(row.get("workflowDefinitionId")) || !"TEST".equals(row.get("environment"))
                || !Boolean.TRUE.equals(row.get("active"))) return null;
        return id;
    }

    private Document pointerRow(ClientSession session, String registrationId) {
        return db.getCollection(PINS).find(session, eq("_id", registrationId))
                .collation(BINARY).hintString("_id_").maxTime(5, TimeUnit.SECONDS).first();
    }

    private Pin parsePin(Document pointer, String org, String workflowId, String registrationId) {
        require(pointer.keySet().equals(Set.of("_id", "state", "protocol", "organizationId", "workflowId",
                        "snapshotId", "draftVersion", "registrationUpdatedAt", "slug"))
                && registrationId.equals(pointer.get("_id")) && "READY".equals(pointer.get("state"))
                && Integer.valueOf(1).equals(pointer.get("protocol"))
                && org.equals(pointer.get("organizationId")) && workflowId.equals(pointer.get("workflowId"))
                && uuid(pointer.getString("snapshotId")) && pointer.get("draftVersion") instanceof Integer
                && pointer.getInteger("draftVersion") > 0 && pointer.get("registrationUpdatedAt") instanceof Date
                && pointer.get("slug") instanceof String && !pointer.getString("slug").isBlank());
        return new Pin(org, workflowId, registrationId, pointer.getString("snapshotId"),
                new CurrentSource(pointer.getInteger("draftVersion"), pointer.getDate("registrationUpdatedAt"),
                        pointer.getString("slug")));
    }

    private static boolean advances(CurrentSource prior, CurrentSource current) {
        if (current.draftVersion() < prior.draftVersion()
                || current.registrationUpdatedAt().before(prior.registrationUpdatedAt())) return false;
        return current.draftVersion() > prior.draftVersion()
                || current.registrationUpdatedAt().after(prior.registrationUpdatedAt());
    }

    private CurrentSource currentSource(ClientSession session, String org, String workflowId,
                                       String registrationId, Instant now) {
        var registration = exactId(session, CollectionNames.FORM_REGISTRATIONS, registrationId,
                include("_id", "organizationId", "workflowDefinitionId", "environment", "active",
                        "updatedAt", "slug", "sourceDraftVersion"));
        if (registration == null || !org.equals(registration.get("organizationId"))
                || !workflowId.equals(registration.get("workflowDefinitionId"))
                || !"TEST".equals(registration.get("environment")) || !Boolean.TRUE.equals(registration.get("active"))
                || !(registration.get("sourceDraftVersion") instanceof Integer draft) || draft < 1
                || !(registration.get("updatedAt") instanceof Date updatedAt) || updatedAt.toInstant().isAfter(now)
                || !(registration.get("slug") instanceof String slug) || slug.isBlank()) return null;
        var definition = exactId(session, CollectionNames.WORKFLOW_DEFINITIONS, workflowId,
                include("_id", "organizationId", "status", "draftVersion", "trigger.type", "trigger.form.active",
                        "trigger.form.slug", "trigger.form.authMode", "trigger.form.captchaEnabled"));
        if (definition == null || !org.equals(definition.get("organizationId"))
                || !Integer.valueOf(draft).equals(definition.get("draftVersion"))
                || !("DRAFT".equals(definition.get("status")) || "PUBLISHED".equals(definition.get("status")))
                || !activeForm(definition)
                || !(definition.get("trigger") instanceof Document trigger)
                || !(trigger.get("form") instanceof Document form)
                || !(form.get("slug") instanceof String formSlug) || formSlug.isBlank()
                || (form.get("authMode") != null && !"PUBLIC".equals(form.get("authMode")))
                || (form.get("captchaEnabled") != null && !Boolean.FALSE.equals(form.get("captchaEnabled")))
                || !slug.equals(FormSlugUtils.registrationSlug(formSlug, FormEnvironment.TEST))) return null;
        return new CurrentSource(draft, updatedAt, slug);
    }

    private boolean snapshotMatches(ClientSession session, Pin pin) {
        // Separate immutable TEST collection: never read Antigravity's published versions.
        var snapshot = exactId(session, SNAPSHOTS, pin.snapshotId(),
                include("_id", "organizationId", "workflowDefinitionId", "registrationId", "snapshotType",
                        "protocol", "sourceDraftVersion", "registrationUpdatedAt", "slug",
                        "trigger.type", "trigger.form.active", "trigger.form.slug"));
        if (snapshot == null || !pin.organizationId().equals(snapshot.get("organizationId"))
                || !pin.workflowId().equals(snapshot.get("workflowDefinitionId"))
                || !pin.registrationId().equals(snapshot.get("registrationId"))
                || !"TEST_DRAFT".equals(snapshot.get("snapshotType"))
                || !Integer.valueOf(1).equals(snapshot.get("protocol"))
                || !Integer.valueOf(pin.source().draftVersion()).equals(snapshot.get("sourceDraftVersion"))
                || !pin.source().registrationUpdatedAt().equals(snapshot.get("registrationUpdatedAt"))
                || !pin.source().slug().equals(snapshot.get("slug")) || !activeForm(snapshot)
                || !(snapshot.get("trigger") instanceof Document trigger)
                || !(trigger.get("form") instanceof Document form)
                || !(form.get("slug") instanceof String formSlug) || formSlug.isBlank()) return false;
        return pin.source().slug().equals(FormSlugUtils.registrationSlug(formSlug, FormEnvironment.TEST));
    }

    private Pin pin(ClientSession session, TestFormSharePolicy.Scope scope, Instant now) {
        Document pointer = pointerRow(session, scope.registrationId());
        if (pointer == null || !scope.revisionId().equals(pointer.get("snapshotId"))
                || !scope.organizationId().equals(pointer.get("organizationId"))
                || !scope.workflowId().equals(pointer.get("workflowId"))) return null;
        Pin pin = parsePin(pointer, scope.organizationId(), scope.workflowId(), scope.registrationId());
        var source = currentSource(session, scope.organizationId(), scope.workflowId(), scope.registrationId(), now);
        return pin.source().equals(source) && snapshotMatches(session, pin) ? pin : null;
    }

    private void publishPin(ClientSession session, Document prior, Pin pin) {
        // Only after the verified writer has fenced the current sources and inserted
        // the exact snapshot. No updater may revive or overwrite a prior snapshot ID.
        Document replacement = new Document("_id", pin.registrationId()).append("state", "READY")
                .append("protocol", 1).append("organizationId", pin.organizationId())
                .append("workflowId", pin.workflowId()).append("snapshotId", pin.snapshotId())
                .append("draftVersion", pin.source().draftVersion())
                .append("registrationUpdatedAt", pin.source().registrationUpdatedAt())
                .append("slug", pin.source().slug());
        if (prior == null) {
            db.getCollection(PINS).insertOne(session, replacement);
        } else {
            require(db.getCollection(PINS).replaceOne(session, and(eq("_id", prior.get("_id")),
                            eq("state", prior.get("state")), eq("protocol", prior.get("protocol")),
                            eq("organizationId", prior.get("organizationId")), eq("workflowId", prior.get("workflowId")),
                            eq("snapshotId", prior.get("snapshotId")), eq("draftVersion", prior.get("draftVersion")),
                            eq("registrationUpdatedAt", prior.get("registrationUpdatedAt")), eq("slug", prior.get("slug"))),
                    replacement).getModifiedCount() == 1);
        }
    }

    private static boolean activeForm(Document source) {
        return source.get("trigger") instanceof Document trigger && "FORM".equals(trigger.get("type"))
                && trigger.get("form") instanceof Document form && Boolean.TRUE.equals(form.get("active"));
    }

    private Document exactId(ClientSession session, String collection, String id, Bson projection) {
        Object expected = ObjectId.isValid(id) ? new ObjectId(id) : id;
        var rows = db.getCollection(collection).find(session, or(eq("_id", expected), eq("_id", id)))
                .projection(projection).collation(BINARY).hintString("_id_").limit(2)
                .maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
        return rows.size() == 1 && expected.equals(rows.getFirst().get("_id")) ? rows.getFirst() : null;
    }

    private void journal(ClientSession session, String action, TestFormSharePolicy.Grant grant,
                         String kind, String actor, Long policyRevision,
                         Instant now, String operation) {
        var scope = grant.scope();
        String key = hmac.digest("test-form-share-audit-v1", scope.organizationId(), action, operation);
        canonicalEvent(session, scope.organizationId(), scope.workflowId(), "TEST_FORM_SHARE",
                grant.shareId(), action, kind, actor, key, operation, policyRevision, now);
    }

    private void journalList(ClientSession session, SourceAuthorityPreparation.BoundContext context,
                             String workflowId, ListOperation operation, Instant now) {
        String actor = context.actor().toHexString();
        // Bind a unique operation to the verified tenant, actor, workflow and fixed action.
        // The cursor, requested page size, result rows and digests are not audit inputs.
        String key = hmac.digest("test-form-share-list-audit-v1", context.organization(), actor,
                workflowId, "TEST_FORM_SHARE_LIST_AUTHORIZED", operation.id());
        canonicalEvent(session, context.organization(), workflowId, "WORKFLOW", workflowId,
                "TEST_FORM_SHARE_LIST_AUTHORIZED", "USER", actor, key, operation.id(), null, now);
    }

    private void canonicalEvent(ClientSession session, String org, String workflowId, String resourceType,
                                String resourceId, String action, String kind, String actor, String key,
                                String operation, Long policyRevision, Instant now) {
        canonicalEvent(session, org, workflowId, resourceType, resourceId, action, kind, actor,
                key, operation, policyRevision, now, null);
    }

    private void canonicalEvent(ClientSession session, String org, String workflowId, String resourceType,
                                String resourceId, String action, String kind, String actor, String key,
                                String operation, Long policyRevision, Instant now, Document policyChange) {
        String event = UUID.randomUUID().toString();
        Date time = Date.from(now);
        Document journal = new Document("_id", event).append("eventId", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", key)
                .append("operationId", operation).append("correlationId", operation)
                .append("domain", "ORGANIZATION_TEST_FORM_SHARE_POLICY".equals(resourceType) ? "POLICY" : "SECURITY")
                .append("action", action).append("source", "FORM_TEST_SHARE").append("producer", "test-form-share")
                .append("actorKind", kind).append("actorRef", actor).append("resourceType", resourceType)
                .append("resourceId", resourceId)
                .append("outcome", "ACCEPTED").append("occurredAt", time).append("recordedAt", time);
        if (workflowId != null) journal.append("workflowId", workflowId);
        if (policyRevision != null) journal.append("policyVersion", policyRevision);
        if (policyChange != null) journal.append("policyChange", policyChange);
        db.getCollection(AcceptedRootPublication.JOURNAL).insertOne(session, journal);
        db.getCollection(AcceptedRootPublication.DELIVERY).insertOne(session,
                new Document("_id", event).append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG")
                        .append("partitionScopeId", org).append("eventId", event)
                        .append("sinkId", "CANONICAL_PROJECTION").append("status", "PENDING")
                        .append("dueAt", time).append("attempts", 0L).append("publisherFence", 0L));
    }

    static Document preparationMarker() {
        return new Document("_id", MARKER).append("state", "PREPARATION_SCHEMA").append("schemaVersion", 1)
                .append("grants", GRANTS).append("pins", PINS).append("snapshots", SNAPSHOTS).append("tokenIndex", TOKEN_INDEX)
                .append("listIndex", LIST_INDEX).append("ownerListIndex", OWNER_LIST_INDEX)
                .append("journal", AcceptedRootPublication.JOURNAL).append("delivery", AcceptedRootPublication.DELIVERY);
    }

    private void requireMarker(ClientSession session) {
        require(preparationMarker().equals(db.getCollection(AcceptedRootPublication.SCHEMA)
                .find(session, eq("_id", MARKER)).hintString("_id_").maxTime(5, TimeUnit.SECONDS).first()));
    }

    /**
     * Explicit deployment certification for TEST source writers, not created by
     * this store, the snapshot writer or the generic admission preparation path.
     * It must be withdrawn before any writer bypass or incompatible deployment.
     */
    static Document sourceCutoverContract() {
        return new Document("_id", SOURCE_CUTOVER).append("state", "READY").append("protocol", 1)
                .append("sourceGuardProtocol", 1).append("snapshotSchema", TestFormDraftSnapshotWriter.SCHEMA_ID);
    }

    private void requireSourceCutover(ClientSession session) {
        require(sourceCutoverContract().equals(db.getCollection(AcceptedRootPublication.SCHEMA)
                .find(session, eq("_id", SOURCE_CUTOVER)).hintString("_id_").maxTime(5, TimeUnit.SECONDS).first()));
        require(new Document("_id", TestFormDraftSnapshotWriter.SCHEMA_ID).append("protocol", 1).append("state", "SNAPSHOT_SCHEMA")
                .equals(db.getCollection(SNAPSHOTS).find(session, eq("_id", TestFormDraftSnapshotWriter.SCHEMA_ID))
                        .collation(BINARY).hintString("_id_").maxTime(5, TimeUnit.SECONDS).first()));
    }

    private boolean schemaIndexes() {
        try {
            requireIndex(CollectionNames.ORGANIZATION_MEMBERSHIPS, SourceAuthorityPreparation.MEMBER_INDEX,
                    new Document("userId", 1).append("organizationId", 1), true);
            requireIndex(GRANTS, TOKEN_INDEX, new Document("tokenHash", 1), true);
            requireIndex(GRANTS, LIST_INDEX, new Document("organizationId", 1).append("workflowId", 1).append("_id", 1), false);
            requireIndex(GRANTS, OWNER_LIST_INDEX, new Document("organizationId", 1).append("workflowId", 1)
                    .append("issuedBy", 1).append("_id", 1), false);
            requireIndex(AcceptedRootPublication.JOURNAL, AcceptedRootPublication.EVENT_INDEX,
                    new Document("partitionType", 1).append("partitionScopeId", 1).append("operationEventKey", 1), true);
            requireIndex(AcceptedRootPublication.JOURNAL, "eventId_1", new Document("eventId", 1), true);
            requireIndex(AcceptedRootPublication.DELIVERY, AcceptedRootPublication.DELIVERY_INDEX,
                    new Document("partitionType", 1).append("partitionScopeId", 1).append("eventId", 1).append("sinkId", 1), true);
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private void requireIndex(String collection, String name, Document keys, boolean unique) {
        int seen = 0;
        int matching = 0;
        try (var cursor = db.getCollection(collection).listIndexes().maxTime(5, TimeUnit.SECONDS).iterator()) {
            while (cursor.hasNext()) {
                var index = cursor.next();
                require(++seen <= 64);
                if (!name.equals(index.get("name"))) continue;
                require(index.get("key") instanceof Document actual
                        && new ArrayList<>(keys.entrySet()).equals(new ArrayList<>(actual.entrySet()))
                        && (unique == Boolean.TRUE.equals(index.get("unique")))
                        && !Boolean.TRUE.equals(index.get("sparse")) && !Boolean.TRUE.equals(index.get("hidden"))
                        && !index.containsKey("partialFilterExpression") && !index.containsKey("expireAfterSeconds")
                        && (!index.containsKey("collation") || (index.get("collation") instanceof Document collation
                                && "simple".equals(collation.get("locale")))));
                matching++;
            }
        }
        require(matching == 1);
    }

    private static TestFormSharePolicy.Grant parseGrant(Document row) {
        var scope = new TestFormSharePolicy.Scope(row.getString("organizationId"), row.getString("workflowId"),
                FormEnvironment.valueOf(row.getString("environment")), row.getString("registrationId"), row.getString("revisionId"));
        require(valid(scope) && uuid(row.getString("_id")) && row.containsKey("expiresAt")
                && row.containsKey("revokedAt") && row.containsKey("revokedBy"));
        return new TestFormSharePolicy.Grant(row.getString("_id"), scope, row.getString("tokenHash"),
                row.getString("issuedBy"), instant(row.getDate("issuedAt")), instant(row.getDate("expiresAt")),
                instant(row.getDate("revokedAt")), row.getString("revokedBy"));
    }

    private static Document grantDocument(TestFormSharePolicy.Grant grant) {
        var scope = grant.scope();
        return new Document("_id", grant.shareId()).append("organizationId", scope.organizationId())
                .append("workflowId", scope.workflowId()).append("environment", "TEST")
                .append("registrationId", scope.registrationId()).append("revisionId", scope.revisionId())
                .append("tokenHash", grant.tokenHash()).append("issuedBy", grant.issuedBy())
                .append("issuedAt", date(grant.issuedAt())).append("expiresAt", date(grant.expiresAt()))
                .append("revokedAt", date(grant.revokedAt())).append("revokedBy", grant.revokedBy());
    }

    private static ShareMetadata metadata(TestFormSharePolicy.Grant grant) {
        return metadata(grantDocument(grant));
    }

    private static ShareMetadata metadata(Document row) {
        require(uuid(row.getString("_id")) && canonical(row.getString("registrationId"))
                && canonical(row.getString("revisionId")) && canonical(row.getString("issuedBy"))
                && row.getDate("issuedAt") != null && row.containsKey("expiresAt") && row.containsKey("revokedAt")
                && row.containsKey("revokedBy"));
        return new ShareMetadata(row.getString("_id"), row.getString("registrationId"), row.getString("revisionId"),
                row.getString("issuedBy"), instant(row.getDate("issuedAt")), instant(row.getDate("expiresAt")),
                instant(row.getDate("revokedAt")), row.getString("revokedBy"));
    }

    private static boolean valid(TestFormSharePolicy.Scope scope) {
        return scope != null && scope.environment() == FormEnvironment.TEST && canonical(scope.organizationId())
                && canonical(scope.workflowId()) && canonical(scope.registrationId()) && uuid(scope.revisionId());
    }
    private static boolean canonical(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,128}")
                && (!ObjectId.isValid(id) || id.equals(new ObjectId(id).toHexString()));
    }
    private static boolean uuid(String id) {
        return id != null && id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }
    private static Instant instant(Date value) { return value == null ? null : value.toInstant(); }
    private static Date date(Instant value) { return value == null ? null : Date.from(value); }
    private static Decision failed(AdmissionTransactionRunner.Result<?> result) {
        return result instanceof AdmissionTransactionRunner.Uncertain<?> ? Decision.RECONCILIATION_REQUIRED : Decision.UNAVAILABLE;
    }
    private static IssueOutcome noIssue(Decision decision) { return new IssueOutcome(decision, null, null); }
    private static LandingOutcome noLanding(Decision decision) { return new LandingOutcome(decision, null); }
    private static ListOutcome noList(Decision decision) { return new ListOutcome(decision, List.of(), null); }
    private static void require(boolean value) {
        if (!value) throw new IllegalStateException("TEST form share storage unavailable");
    }
}
