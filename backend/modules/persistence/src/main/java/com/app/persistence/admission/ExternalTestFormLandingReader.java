package com.app.persistence.admission;

import com.app.common.model.form.FormFieldType;
import com.app.common.model.form.FormLayoutMode;
import com.mongodb.client.MongoClient;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Narrow server-side adapter to the existing same-transaction external TEST landing
 * operation. Exposes only a closed public DTO; no graph, grant, snapshot or session IDs,
 * bearer, digest, or reusable authorization receipt.
 */
public final class ExternalTestFormLandingReader {
    private final TestFormShareStore store;

    public ExternalTestFormLandingReader(MongoClient client, String verifiedDatabase, byte[] stableAuditKey) {
        this(client, verifiedDatabase, stableAuditKey, Clock.systemUTC());
    }

    ExternalTestFormLandingReader(MongoClient client, String verifiedDatabase, byte[] stableAuditKey, Clock clock) {
        if (verifiedDatabase == null || verifiedDatabase.isBlank() || stableAuditKey == null || stableAuditKey.length != 32)
            throw new IllegalArgumentException("External TEST form landing configuration unavailable");
        store = new TestFormShareStore(Objects.requireNonNull(client), verifiedDatabase, Objects.requireNonNull(clock),
                new AdmissionTransactionRunner.Limits(2, 2, Duration.ofSeconds(15)), stableAuditKey);
    }

    public enum Status { AVAILABLE, DENIED, UNAVAILABLE, RECONCILIATION_REQUIRED }
    public enum Phase { LANDING }

    public record Result(Status status, Landing view) {
        @Override public String toString() { return "ExternalTestFormLandingResult[" + status + "]"; }
    }
    public record Landing(Phase phase, String workflowName, Page page) {
        @Override public String toString() { return "ExternalTestFormLanding[redacted]"; }
    }
    public record Page(String pageId, String title, String descriptionHtml, String submitButtonLabel,
                       FormLayoutMode layoutMode, List<Field> fields) {
        public Page { fields = List.copyOf(fields); }
        @Override public String toString() { return "ExternalTestFormPage[redacted]"; }
    }
    public record Field(String key, FormFieldType type, String label, String description, boolean required,
                        String placeholder, Integer minLength, Integer maxLength, Double min, Double max,
                        List<String> options, boolean pii, Grid layout) {
        public Field { options = List.copyOf(options); }
        @Override public String toString() { return "ExternalTestFormField[redacted]"; }
    }
    public record Grid(int x, int y, int w, int h) {}

    /** Server creates a fresh one-use operation per actual read; caller supplies only URL slug and bearer. */
    public Result read(String slug, String bearer) {
        var result = store.readLanding(slug, bearer, TestFormShareStore.newLandingOperation());
        return switch (result.decision()) {
            case ACCESS_AUTHORIZED -> new Result(Status.AVAILABLE, project(result.landing()));
            case DENIED -> new Result(Status.DENIED, null);
            case RECONCILIATION_REQUIRED -> new Result(Status.RECONCILIATION_REQUIRED, null);
            default -> new Result(Status.UNAVAILABLE, null);
        };
    }

    private static Landing project(TestFormLandingProjection.View source) {
        Objects.requireNonNull(source);
        var page = source.page();
        var fields = page.fields().stream().map(field -> {
            var grid = field.layout();
            return new Field(field.key(), field.type(), field.label(), field.description(), field.required(),
                    field.placeholder(), field.minLength(), field.maxLength(), field.min(), field.max(),
                    field.options(), field.pii(), grid == null ? null : new Grid(grid.x(), grid.y(), grid.w(), grid.h()));
        }).toList();
        return new Landing(Phase.LANDING, source.workflowName(), new Page(page.pageId(), page.title(),
                page.descriptionHtml(), page.submitButtonLabel(), page.layoutMode(), fields));
    }
}
