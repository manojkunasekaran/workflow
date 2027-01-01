package com.app.common.graph;

import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import com.app.common.model.task.parameters.TransformOperation;
import com.app.common.model.trigger.TriggerType;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

/**
 * Dormant compatibility-only subset of the actual native engine model.
 * No execution, parameter interpretation, payload return, or business completion authority.
 */
public final class DurableLinearGraphValidator {
    // Technical bounds for this small proof subset, not configurable business execution quotas.
    public static final int MAX_STEPS = 64;
    public static final int MAX_LITERAL_BYTES = 1024;

    public record Pin(String organizationId, String definitionId, int version) {
        public Pin {
            if (!opaqueId(organizationId) || !opaqueId(definitionId) || version < 1)
                throw new IllegalArgumentException("Invalid graph pin");
        }
        @Override public String toString() { return "GraphPin[redacted]"; }
    }

    /** Immutable metadata only; no raw literal/input, name, layout or result. Not an execution permit. */
    public static final class CompatiblePlan {
        private final Pin pin;
        private final List<String> orderedTaskIds;
        private CompatiblePlan(Pin pin, List<String> orderedTaskIds) {
            this.pin = pin;
            this.orderedTaskIds = List.copyOf(orderedTaskIds);
        }
        public Pin pin() { return pin; }
        public List<String> orderedTaskIds() { return orderedTaskIds; }
        @Override public String toString() { return "CompatiblePlan[redacted]"; }
    }

    private DurableLinearGraphValidator() {}

    /**
     * Require an exact immutable PUBLISHED snapshot, a nonempty explicitly ordered linear chain,
     * and one closed native deterministic operation: DATA_TRANSFORM/CALCULATE_HASH, explicit
     * SHA-256 of a bounded literal String. No expressions, workflow inputs/variables, tools,
     * branch/layout routing, or alternate trigger family. Never resolve from today's draft.
     */
    public static Optional<CompatiblePlan> validate(Pin pin, WorkflowVersion snapshot) {
        if (pin == null || snapshot == null || !opaqueId(snapshot.getId())
                || !pin.organizationId().equals(snapshot.getOrganizationId())
                || !pin.definitionId().equals(snapshot.getWorkflowDefinitionId())
                || !Integer.valueOf(pin.version()).equals(snapshot.getVersion())
                || snapshot.getSnapshotType() != WorkflowVersionSnapshotType.PUBLISHED) return Optional.empty();
        if ((snapshot.getVariables() != null && !snapshot.getVariables().isEmpty())
                || (snapshot.getInputs() != null && !snapshot.getInputs().isEmpty())) return Optional.empty();
        if (!manualOnly(snapshot)) return Optional.empty();
        List<WorkflowTask> tasks = snapshot.getTasks();
        if (tasks == null || tasks.isEmpty() || tasks.size() > MAX_STEPS) return Optional.empty();
        var ids = new ArrayList<String>(tasks.size());
        var seen = new HashSet<String>();
        for (WorkflowTask task : tasks) {
            if (task == null || !validTaskId(task.getTaskId()) || !seen.add(task.getTaskId())
                    || Boolean.TRUE.equals(task.getIsTool()) || task.getType() != TaskType.DATA_TRANSFORM
                    || task.getParameters() == null || task.getParameters().getClass() != DataTransformTaskParameters.class)
                return Optional.empty();
            var params = (DataTransformTaskParameters) task.getParameters();
            if (params.getOperation() != TransformOperation.CALCULATE_HASH
                    || !"SHA-256".equals(params.getExpression()) || !validLiteral(params.getInputData()))
                return Optional.empty();
            ids.add(task.getTaskId());
        }
        // Existing main spine takes the explicit nextTaskId before its list-order fallback.
        // Require explicit agreement for all nonfinal tasks; deny alternate/ambiguous topology.
        for (int i = 0; i < tasks.size(); i++) {
            String next = tasks.get(i).getNextTaskId();
            if (i + 1 < tasks.size() ? !ids.get(i + 1).equals(next) : !inert(next)) return Optional.empty();
        }
        if (snapshot.getLayout() != null) {
            if (snapshot.getLayout().size() > ids.size()) return Optional.empty();
            for (var entry : snapshot.getLayout().entrySet()) {
                WorkflowDefinition.NodePosition node = entry.getValue();
                if (!seen.contains(entry.getKey()) || node == null || !Double.isFinite(node.getX())
                        || !Double.isFinite(node.getY()) || !inert(node.getStudioChainOut())
                        || !inert(node.getStudioDoneWire()) || (node.getDisplayName() != null
                        && node.getDisplayName().length() > 128)) return Optional.empty();
            }
        }
        return Optional.of(new CompatiblePlan(pin, ids));
    }

    private static boolean manualOnly(WorkflowVersion snapshot) {
        var trigger = snapshot.getTrigger();
        return trigger == null || (trigger.getType() == TriggerType.MANUAL
                && trigger.getWebhook() == null && trigger.getSchedule() == null
                && trigger.getPoll() == null && trigger.getMcp() == null && trigger.getForm() == null);
    }

    /** VariableResolver returns literal Strings unchanged only when no template marker is present. */
    private static boolean validLiteral(Object value) {
        if (!(value instanceof String literal) || literal.isEmpty() || literal.length() > MAX_LITERAL_BYTES
                || literal.contains("{{") || !StandardCharsets.UTF_8.newEncoder().canEncode(literal)) return false;
        return literal.getBytes(StandardCharsets.UTF_8).length <= MAX_LITERAL_BYTES;
    }

    private static boolean inert(String value) { return value == null || value.isEmpty(); }
    private static boolean validTaskId(String value) { return opaqueId(value) && !value.startsWith("__"); }
    private static boolean opaqueId(String value) { return value != null && value.matches("[A-Za-z0-9_-]{1,128}"); }
}
