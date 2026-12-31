package com.app.common.model.ai;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class AiProposalPreviewProjectionTest {
    private static final String CANONICAL = """
            {"schemaVersion":1,"trigger":"MANUAL","tasks":[
              {"taskId":"step_1","type":"WAIT","nextTaskId":"step_2","parameters":{"duration":1500}},
              {"taskId":"step_2","type":"DATA_TRANSFORM","nextTaskId":null,"parameters":{"operation":"JSON_STRINGIFY"}}
            ]}
            """;

    @Test
    void producesExactClosedBrowserDtoIncludingExplicitFinalNullEvenWithNonNullMapper() throws Exception {
        var candidate = new AiDraftProposalParser(AiDraftProposalParser.Limits.defaults())
                .parse(CANONICAL.getBytes(StandardCharsets.UTF_8)).orElseThrow();
        var view = AiProposalPreviewProjection.fromCandidate(candidate).orElseThrow();
        var mapper = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);
        assertEquals(mapper.readTree(CANONICAL), mapper.readTree(mapper.writeValueAsBytes(view)));
        assertThrows(UnsupportedOperationException.class, () -> view.tasks().clear());
    }

    @Test
    void rejectsAbsentCandidateAndFuturePolicyWiderThanBrowserWithoutPartialProjection() {
        assertTrue(AiProposalPreviewProjection.fromCandidate(null).isEmpty());
        var broader = new AiDraftProposalParser(new AiDraftProposalParser.Limits(8192, 16, 15, 120_000, 180_000));
        var candidate = broader.parse(CANONICAL.replace("1500", "120000")
                .getBytes(StandardCharsets.UTF_8)).orElseThrow();
        assertTrue(AiProposalPreviewProjection.fromCandidate(candidate).isEmpty());
    }
}
