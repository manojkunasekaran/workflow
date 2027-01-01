package com.app.common.model.ai;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Outbound review DTO, constructed from a parser-owned Candidate, never raw model JSON.
 * This is not an inbound deserializer, permission or workflow. A caller must independently
 * verify the context and current revision; supplied-proposal validation does not grant AI use.
 */
public final class AiProposalPreviewProjection {
    private AiProposalPreviewProjection() {}

    public record Preview(int schemaVersion, String trigger, List<Task> tasks) {
        public Preview { tasks = List.copyOf(tasks); }
    }
    public record Task(String taskId, String type,
                       @JsonInclude(JsonInclude.Include.ALWAYS) String nextTaskId,
                       Parameters parameters) {}
    public sealed interface Parameters permits WaitParameters, TransformParameters {}
    public record WaitParameters(long duration) implements Parameters {}
    public record TransformParameters(String operation) implements Parameters {}

    /**
     * The current browser contract supports the default v1 count and duration
     * limits. If a wider future parser policy is selected, decline incompatible
     * previews entirely rather than truncating or silently changing a proposal.
     */
    public static Optional<Preview> fromCandidate(AiDraftProposalParser.Candidate candidate) {
        if (candidate == null) return Optional.empty();
        var limits = AiDraftProposalParser.Limits.defaults();
        if (candidate.steps().isEmpty() || candidate.steps().size() > limits.maxTasks()
                || candidate.steps().size() - 1 > limits.maxEdges()) return Optional.empty();

        List<Task> tasks = new ArrayList<>(candidate.steps().size());
        long totalWait = 0;
        for (var step : candidate.steps()) {
            Parameters parameters;
            if (step instanceof AiDraftProposalParser.WaitStep wait) {
                if (wait.durationMs() > limits.maxWaitMs()
                        || wait.durationMs() > limits.maxTotalWaitMs() - totalWait) return Optional.empty();
                totalWait += wait.durationMs();
                parameters = new WaitParameters(wait.durationMs());
            } else if (step instanceof AiDraftProposalParser.TransformStep transform) {
                parameters = new TransformParameters(transform.operation().name());
            } else return Optional.empty();
            tasks.add(new Task(step.localId(), step.type().name(), step.nextLocalId(), parameters));
        }
        return Optional.of(new Preview(candidate.schemaVersion(), candidate.trigger().name(), tasks));
    }
}
