package com.app.common.model.ai;

import com.app.common.model.task.TaskType;
import com.app.common.model.task.parameters.TransformOperation;
import com.app.common.model.task.parameters.WaitTaskParameters;
import com.app.common.model.trigger.TriggerType;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Dormant provider-neutral untrusted model output boundary. Only a very small sequential
 * native-task skeleton is accepted. This is not a WorkflowDefinition, persisted draft,
 * execution/publish permission, provider integration, credential or tool interface.
 */
public final class AiDraftProposalParser {
    // Hard maxima protect the parser even if a future platform configuration is incorrect.
    private static final int HARD_BYTES = 16_384;
    private static final int HARD_TASKS = 32;
    private static final int HARD_EDGES = HARD_TASKS - 1;
    private static final int HARD_DEPTH = 6;
    private static final int HARD_STRING = 64;
    private static final long HARD_SINGLE_WAIT_MS = 300_000;
    private static final long HARD_TOTAL_WAIT_MS = 900_000;

    /** Future typed platform policy can tighten, never exceed hard parser maxima. */
    public record Limits(int maxBytes, int maxTasks, int maxEdges, long maxWaitMs, long maxTotalWaitMs) {
        public Limits {
            if (maxBytes < 1 || maxBytes > HARD_BYTES || maxTasks < 1 || maxTasks > HARD_TASKS
                    || maxEdges < 0 || maxEdges > HARD_EDGES
                    || maxWaitMs < WaitTaskParameters.MIN_DURATION_MS || maxWaitMs > HARD_SINGLE_WAIT_MS
                    || maxTotalWaitMs < WaitTaskParameters.MIN_DURATION_MS || maxTotalWaitMs > HARD_TOTAL_WAIT_MS)
                throw new IllegalArgumentException("Invalid AI proposal limits");
        }
        public static Limits defaults() { return new Limits(8192,16,15,60_000,180_000); }
    }

    public sealed interface Step permits WaitStep, TransformStep {
        String localId();
        // Null only for the final step. The ordered IDs are local placeholders, never database IDs.
        String nextLocalId();
        TaskType type();
        boolean requiresHumanReview();
    }

    public record WaitStep(String localId, String nextLocalId, long durationMs) implements Step {
        @Override public TaskType type() { return TaskType.WAIT; }
        @Override public boolean requiresHumanReview() { return true; }
        @Override public String toString() { return "WaitProposalStep[redacted]"; }
    }

    public record TransformStep(String localId, String nextLocalId, TransformOperation operation) implements Step {
        @Override public TaskType type() { return TaskType.DATA_TRANSFORM; }
        @Override public boolean requiresHumanReview() { return true; }
        // A human must configure a safe input binding after authorization and application validation.
        public boolean inputConfigurationRequired() { return true; }
        @Override public String toString() { return "TransformProposalStep[redacted]"; }
    }

    /**
     * Immutable review-only candidate. No public constructor or conversion to a mutable
     * WorkflowDefinition. A later explicit apply action must construct a fresh authorized
     * draft after review, fill required fields and run the real workflow validation.
     */
    public static final class Candidate {
        private final List<Step> steps;
        private Candidate(List<Step> steps) { this.steps = List.copyOf(steps); }
        public int schemaVersion() { return 1; }
        public TriggerType trigger() { return TriggerType.MANUAL; }
        public List<Step> steps() { return steps; }
        public boolean requiresHumanReview() { return true; }
        @Override public String toString() { return "AiDraftProposalCandidate[redacted]"; }
    }

    private static final Set<String> ENVELOPE_FIELDS = Set.of("schemaVersion","trigger","tasks");
    private static final Set<String> STEP_FIELDS = Set.of("taskId","type","nextTaskId","parameters");
    private static final Set<String> WAIT_FIELDS = Set.of("duration");
    private static final Set<String> TRANSFORM_FIELDS = Set.of("operation");
    private static final Set<TransformOperation> SAFE_TRANSFORMS =
            Set.of(TransformOperation.JSON_STRINGIFY,TransformOperation.ARRAY_FLATTEN);

    // No polymorphic deserialization, default typing, arbitrary task parameter DTO,
    // expression evaluation, unknown property coercion or external resolver.
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(HARD_DEPTH).maxStringLength(HARD_STRING)
                    .maxNumberLength(12).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final Limits limits;

    public AiDraftProposalParser(Limits limits) { this.limits = Objects.requireNonNull(limits); }

    /**
     * Accept one strict UTF-8 JSON object, nothing else. Reject every invalid output
     * generically; never expose Jackson messages, raw provider output, prompts or input.
     * No logging, database, transport or side effects.
     */
    public Optional<Candidate> parse(byte[] modelOutput) {
        if (modelOutput == null || modelOutput.length == 0 || modelOutput.length > limits.maxBytes())
            return Optional.empty();
        try {
            // Decoder rejects malformed UTF-8 rather than substituting characters or recognizing
            // alternative JSON encodings. A bounded copy prevents concurrent mutation by caller.
            String json = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(modelOutput.clone())).toString();
            JsonNode root = JSON.readTree(json);
            if (!exactFields(root,ENVELOPE_FIELDS) || !integer(root.get("schemaVersion"),1)
                    || !text(root.get("trigger"),TriggerType.MANUAL.name())) return Optional.empty();
            JsonNode tasks = root.get("tasks");
            if (!tasks.isArray() || tasks.isEmpty() || tasks.size() > limits.maxTasks()
                    || tasks.size()-1 > limits.maxEdges()) return Optional.empty();

            List<Step> steps = new ArrayList<>(tasks.size());
            long totalWait = 0;
            for (int i=0; i<tasks.size(); i++) {
                JsonNode task = tasks.get(i);
                if (!exactFields(task,STEP_FIELDS)) return Optional.empty();
                String id = "step_" + (i+1);
                String next = i+1 == tasks.size() ? null : "step_" + (i+2);
                // Exact canonical ordered spine, no duplicate/local aliases, dangling,
                // disconnected, branch/loop or unexpected terminal edge.
                if (!text(task.get("taskId"),id) || (next == null ? !task.get("nextTaskId").isNull()
                        : !text(task.get("nextTaskId"),next))) return Optional.empty();
                JsonNode params = task.get("parameters");
                JsonNode type = task.get("type");
                if (text(type,TaskType.WAIT.name())) {
                    if (!exactFields(params,WAIT_FIELDS)) return Optional.empty();
                    JsonNode duration = params.get("duration");
                    if (!duration.isIntegralNumber() || !duration.canConvertToLong()) return Optional.empty();
                    long ms = duration.longValue();
                    if (ms < WaitTaskParameters.MIN_DURATION_MS || ms > limits.maxWaitMs()
                            || ms > limits.maxTotalWaitMs()-totalWait) return Optional.empty();
                    totalWait += ms;
                    steps.add(new WaitStep(id,next,ms));
                } else if (text(type,TaskType.DATA_TRANSFORM.name())) {
                    if (!exactFields(params,TRANSFORM_FIELDS)) return Optional.empty();
                    TransformOperation operation = null;
                    for (TransformOperation allowed : SAFE_TRANSFORMS)
                        if (text(params.get("operation"),allowed.name())) operation = allowed;
                    if (operation == null) return Optional.empty();
                    // Input intentionally absent. No literals, custom expressions, variable
                    // references or credentials from the model. It is not ready to execute.
                    steps.add(new TransformStep(id,next,operation));
                } else return Optional.empty();
            }
            return Optional.of(new Candidate(steps));
        } catch (Exception invalidModelOutput) {
            // Restricted to the bounded local parser and validation path. No raw diagnostic.
            return Optional.empty();
        }
    }

    private static boolean exactFields(JsonNode node, Set<String> names) {
        if (node == null || !node.isObject() || node.size() != names.size()) return false;
        var fields = node.fieldNames();
        while (fields.hasNext()) if (!names.contains(fields.next())) return false;
        return true;
    }
    private static boolean text(JsonNode node,String expected) {
        return node != null && node.isTextual() && expected.equals(node.textValue());
    }
    private static boolean integer(JsonNode node,int expected) {
        return node != null && node.isIntegralNumber() && node.canConvertToInt() && expected == node.intValue();
    }
}
