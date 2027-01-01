package com.app.api.config.properties;

import com.app.api.config.AuthProperties;
import lombok.AccessLevel;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Objects;
import java.util.function.BooleanSupplier;

@Data
@Configuration
@ConfigurationProperties(prefix = "workflow.api")
public class WorkflowApiProperties {

    /** Independent source-writer cutover interlock; no value enables guarded writes. */
    public enum SourceWriterMode { LEGACY, DURABLE_REQUIRED }

    private SourceWriterMode sourceWriterMode = SourceWriterMode.LEGACY;

    public boolean legacySourceWritesAvailable() {
        return sourceWriterMode == SourceWriterMode.LEGACY;
    }

    /**
     * Configuration for the distributed cron scheduler.
     */
    private final Scheduler scheduler = new Scheduler();

    @Data
    public static class Scheduler {
        /**
         * How long the distributed lock should be kept in case the executing node dies.
         * Default is 30 seconds.
         */
        private Duration lockAtMostFor = Duration.ofSeconds(30);
        
        /**
         * The distributed lock will be held at least for this duration.
         * Default is 5 seconds.
         */
        private Duration lockAtLeastFor = Duration.ofSeconds(5);
    }


    /**
     * Configuration for workflow executions.
     */
    private final Execution execution = new Execution();

    /** Required runtime wiring. A standalone or unbound property object must deny roots too. */
    @Autowired
    void bindRootAdmissionAuthentication(AuthProperties authProperties) {
        execution.explicitDemo = Objects.requireNonNull(authProperties)::isDemoSignInAvailable;
    }

    /**
     * Cutover interlock for caller-initiated legacy execution ingress.
     * No value enables durable admission in this version.
     */
    public enum ManualAdmissionMode {
        LEGACY,
        DURABLE_REQUIRED
    }

    /** Global API root-ingress cutover interlock; no value enables durable admission. */
    public enum RootAdmissionMode {
        LEGACY,
        DURABLE_REQUIRED
    }

    @Data
    public static class Execution {
        /** LEGACY is a development-only selection; OAuth never admits unmetered roots. */
        private RootAdmissionMode rootAdmissionMode = RootAdmissionMode.LEGACY;

        // Server-injected mode authority, not a bindable or request-controlled setting.
        // Fail closed before injection; re-evaluate the actual authentication configuration.
        @Getter(AccessLevel.NONE)
        @Setter(AccessLevel.NONE)
        @ToString.Exclude
        @EqualsAndHashCode.Exclude
        private BooleanSupplier explicitDemo = () -> false;

        public boolean legacyRootIngressAvailable() {
            return rootAdmissionMode == RootAdmissionMode.LEGACY && explicitDemo.getAsBoolean();
        }

        /**
         * LEGACY preserves the current manual path only in explicit DEMO (not durable quota admission).
         * DURABLE_REQUIRED refuses legacy manual creation until a complete,
         * independently verified durable ingress is installed.
         */
        private ManualAdmissionMode manualAdmissionMode = ManualAdmissionMode.LEGACY;

        /**
         * Timeout in seconds for synchronous workflow executions.
         * Default is 300 seconds (5 minutes).
         */
        private long syncTimeoutSeconds = 300;
    }

    /**
     * Configuration for poll triggers.
     */
    private final Poll poll = new Poll();

    /**
     * Configuration for webhook triggers (passive receive and managed subscribe).
     */
    private final Webhook webhook = new Webhook();

    /**
     * Integration insights operations (export, retry failed runs).
     */
    private final Insights insights = new Insights();

    @Data
    public static class Insights {
        /**
         * Maximum failed executions to re-queue in a single retry request (most recent first).
         */
        private int maxRetryBatchSize = 50;
    }

    @Data
    public static class Poll {
        /** Minimum allowed poll interval in seconds. */
        private long minIntervalSeconds = 30;

        /** Maximum allowed poll interval in seconds (24 hours). */
        private long maxIntervalSeconds = 86400;

        /** Platform cap on items processed per poll cycle. */
        private int maxItemsPerPoll = 1000;

        /** Maximum number of seen item keys retained in poll state. */
        private int maxTrackedKeys = 10000;

        /** Consecutive poll failures before registration moves to ERROR status. */
        private int maxConsecutiveFailures = 5;
    }

    @Data
    public static class Webhook {
        /** Public API base URL used to build callback URLs (e.g. https://api.example.com/rest). */
        private String publicBaseUrl = "http://localhost:8080/rest";

        /** Number of random bytes encoded into each callback token (base64url, no padding). */
        private int tokenLength = 32;

        /**
         * Accept {@code /webhook-events/{workflowId}} for registrations that were created before
         * tokenized URLs and have not been re-synced yet. Never applies to open (NONE) or challenge-only webhooks.
         * Keep false once every workflow has been re-saved.
         */
        private boolean allowLegacyWorkflowIdUrls = false;

        /** Maximum inbound request body size in bytes. Larger bodies are rejected with 413. */
        private long maxBodyBytes = 1_048_576L;

        /** Allowed clock skew in seconds between the signed timestamp and the server clock. */
        private long replayToleranceSeconds = 300L;

        /** Retention window for inbound event deduplication records. */
        private int dedupTtlDays = 7;

        /** Consecutive inbound failures before registration moves to ERROR status. */
        private int maxConsecutiveFailures = 5;
    }
}
