package com.app.common.model.ai;

import com.app.common.model.task.TaskType;
import com.app.common.model.task.parameters.TransformOperation;
import com.app.common.model.task.parameters.WaitTaskParameters;
import com.app.common.model.trigger.TriggerType;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AiDraftProposalParserTest {
    private static final String SAFE = """
            {"schemaVersion":1,"trigger":"MANUAL","tasks":[
              {"taskId":"step_1","type":"WAIT","nextTaskId":"step_2","parameters":{"duration":1000}},
              {"taskId":"step_2","type":"DATA_TRANSFORM","nextTaskId":null,"parameters":{"operation":"JSON_STRINGIFY"}}
            ]}
            """;
    private final AiDraftProposalParser parser = new AiDraftProposalParser(AiDraftProposalParser.Limits.defaults());
    private static byte[] utf8(String json) { return json.getBytes(StandardCharsets.UTF_8); }

    @Test void exactNativeSkeletonIsReviewOnlyAndImmutable() {
        var candidate = parser.parse(utf8(SAFE)).orElseThrow();
        assertEquals(1,candidate.schemaVersion());
        assertEquals(TriggerType.MANUAL,candidate.trigger());
        assertTrue(candidate.requiresHumanReview());
        assertEquals(2,candidate.steps().size());
        var wait = assertInstanceOf(AiDraftProposalParser.WaitStep.class,candidate.steps().getFirst());
        assertEquals(TaskType.WAIT,wait.type());
        assertEquals("step_1",wait.localId());
        assertEquals("step_2",wait.nextLocalId());
        assertEquals(WaitTaskParameters.MIN_DURATION_MS,wait.durationMs());
        assertTrue(wait.requiresHumanReview());
        var transform = assertInstanceOf(AiDraftProposalParser.TransformStep.class,candidate.steps().getLast());
        assertEquals(TaskType.DATA_TRANSFORM,transform.type());
        assertEquals(TransformOperation.JSON_STRINGIFY,transform.operation());
        assertTrue(transform.inputConfigurationRequired());
        assertTrue(transform.requiresHumanReview());
        assertNull(transform.nextLocalId());
        assertThrows(UnsupportedOperationException.class,() -> candidate.steps().clear());
        assertEquals(0,AiDraftProposalParser.Candidate.class.getConstructors().length);
        assertFalse(candidate.toString().contains("step"));
        assertFalse(wait.toString().contains("1000"));
        assertFalse(transform.toString().contains("JSON_STRINGIFY"));
        assertEquals(TransformOperation.ARRAY_FLATTEN,
                ((AiDraftProposalParser.TransformStep)parser.parse(utf8(SAFE.replace("JSON_STRINGIFY","ARRAY_FLATTEN")))
                        .orElseThrow().steps().getLast()).operation());
    }

    @Test void strictEnvelopeRejectsMalformedDuplicatesTrailingAndCoercions() {
        assertTrue(parser.parse(null).isEmpty());
        assertTrue(parser.parse(new byte[0]).isEmpty());
        assertTrue(parser.parse(new byte[]{(byte)0xC3,(byte)0x28}).isEmpty()); // malformed UTF-8
        assertTrue(parser.parse(SAFE.getBytes(StandardCharsets.UTF_16LE)).isEmpty()); // alternate encoding
        for (String invalid : List.of("", "null", "[]", "{}", SAFE+"{}", SAFE+" garbage",
                SAFE.replace("\"schemaVersion\":1","\"schemaVersion\":1,\"schemaVersion\":1"),
                SAFE.replace("\"schemaVersion\":1","\"schemaVersion\":\"1\""),
                SAFE.replace("\"schemaVersion\":1","\"schemaVersion\":1.0"),
                SAFE.replace("\"schemaVersion\":1","\"schemaVersion\":2"),
                SAFE.replace("\"type\":\"WAIT\"","\"type\":\"WAIT\",\"type\":\"SCRIPT_TASK\""),
                SAFE.replace("\"duration\":1000","\"duration\":1000,\"duration\":1000"),
                SAFE.replace("\"duration\":1000","\"duration\":\"1000\""),
                SAFE.replace("\"duration\":1000","\"duration\":1000.0"),
                SAFE.replace("\"duration\":1000","\"duration\":true"),
                SAFE.replace("\"duration\":1000","\"duration\":null"),
                SAFE.replace("\"duration\":1000","\"duration\":1e3"),
                SAFE.replace("\"duration\":1000","\"duration\":999999999999999999999999999"),
                SAFE.replace("\"nextTaskId\":null","\"nextTaskId\":false"),
                SAFE.replace("\"nextTaskId\":null,",""),
                SAFE.replace("\"schemaVersion\":1","/* comment */\"schemaVersion\":1"),
                SAFE.replace("\"schemaVersion\"","schemaVersion")))
            deny(invalid);
    }

    @Test void unknownFieldsAndSecretsAreDeniedAtEveryLevel() {
        // The submitted secret is synthetic, never emitted by the parser. A value may be
        // sensitive regardless of its format; free-form strings simply aren't in v1.
        String synthetic = "synthetic-secret-value";
        for (String field : List.of("organizationId","workflowId","actorId","credentialId","apiKey","provider",
                "prompt","description","name","layout","status","publishedVersion","isTool","inputs","variables",
                "headers","url","endpoint","password","authorization","secret","tools","@type")) {
            deny(SAFE.replace("\"schemaVersion\":1","\"schemaVersion\":1,\""+field+"\":\""+synthetic+"\""));
            deny(SAFE.replace("\"taskId\":\"step_1\"","\"taskId\":\"step_1\",\""+field+"\":\""+synthetic+"\""));
            deny(SAFE.replace("\"duration\":1000","\"duration\":1000,\""+field+"\":\""+synthetic+"\""));
            deny(SAFE.replace("\"operation\":\"JSON_STRINGIFY\"","\"operation\":\"JSON_STRINGIFY\",\""+field+"\":null"));
        }
        deny(SAFE.replace("step_1",synthetic));
        deny(SAFE.replace("JSON_STRINGIFY",synthetic));
        deny(SAFE.replace("\"duration\":1000","\"duration\":\""+synthetic+"\""));
        deny(SAFE.replace("\"operation\":\"JSON_STRINGIFY\"","\"operation\":\"ARRAY_FLATTEN\",\"inputData\":[true]"));
        deny(SAFE.replace("\"operation\":\"JSON_STRINGIFY\"","\"operation\":\"JSON_STRINGIFY\",\"expression\":\"$tasks.step_1.output\""));
    }

    @Test void unsupportedTriggerTaskTypesAndOperationsCannotEnterCandidate() {
        for (TriggerType trigger : TriggerType.values())
            if (trigger != TriggerType.MANUAL) deny(SAFE.replace("MANUAL",trigger.name()));
        for (TaskType type : TaskType.values())
            if (type != TaskType.WAIT && type != TaskType.DATA_TRANSFORM) deny(SAFE.replace("\"WAIT\"","\""+type+"\""));
        for (TransformOperation operation : TransformOperation.values())
            if (operation != TransformOperation.JSON_STRINGIFY && operation != TransformOperation.ARRAY_FLATTEN)
                deny(SAFE.replace("JSON_STRINGIFY",operation.name()));
        deny(SAFE.replace("\"WAIT\"","\"wait\""));
        deny(SAFE.replace("MANUAL","manual"));
        deny(SAFE.replace("JSON_STRINGIFY","json_stringify"));
    }

    @Test void exactSpineRejectsCyclesDanglingDisconnectedAndForeignIdentifiers() {
        for (String invalid : List.of(
                SAFE.replace("\"nextTaskId\":\"step_2\"","\"nextTaskId\":\"step_1\""),
                SAFE.replace("\"nextTaskId\":\"step_2\"","\"nextTaskId\":\"step_999\""),
                SAFE.replace("\"nextTaskId\":\"step_2\"","\"nextTaskId\":null"),
                SAFE.replace("\"nextTaskId\":null","\"nextTaskId\":\"step_1\""),
                SAFE.replace("\"nextTaskId\":null","\"nextTaskId\":\"step_2\""),
                SAFE.replace("\"taskId\":\"step_2\"","\"taskId\":\"step_1\""),
                SAFE.replace("\"taskId\":\"step_1\"","\"taskId\":\"01-step_1\""),
                SAFE.replace("\"taskId\":\"step_1\"","\"taskId\":\"org-foreign\""),
                SAFE.replace("\"taskId\":\"step_2\"","\"taskId\":\"step_3\""),
                "{\"schemaVersion\":1,\"trigger\":\"MANUAL\",\"tasks\":[]}",
                "{\"schemaVersion\":1,\"trigger\":\"MANUAL\",\"tasks\":[null]}"))
            deny(invalid);
    }

    @Test void boundedPolicyRejectsOversizedBytesDepthStringsTaskEdgesAndWaitBudgets() {
        deny(SAFE+" ".repeat(8192));
        deny(SAFE.replace("\"duration\":1000","\"duration\":"+"[".repeat(10)+"1"+"]".repeat(10)));
        deny(SAFE.replace("step_1","x".repeat(65)));
        deny(SAFE.replace("\"duration\":1000","\"duration\":999"));
        deny(SAFE.replace("\"duration\":1000","\"duration\":60001"));
        deny(SAFE.replace("\"duration\":1000","\"duration\":-1"));
        assertTrue(parser.parse(utf8(chain(16,1000))).isPresent());
        deny(chain(17,1000));
        assertTrue(parser.parse(utf8(chain(3,60_000))).isPresent());
        deny(chain(4,60_000));
        var one = new AiDraftProposalParser(new AiDraftProposalParser.Limits(8192,2,0,1000,1000));
        assertTrue(one.parse(utf8(chain(1,1000))).isPresent());
        assertTrue(one.parse(utf8(chain(2,1000))).isEmpty());
        var small = new AiDraftProposalParser(new AiDraftProposalParser.Limits(128,2,1,1000,1000));
        assertTrue(small.parse(utf8(SAFE)).isEmpty());
        assertThrows(IllegalArgumentException.class,() -> new AiDraftProposalParser.Limits(16385,10,9,1000,1000));
        assertThrows(IllegalArgumentException.class,() -> new AiDraftProposalParser.Limits(8192,33,9,1000,1000));
        assertThrows(IllegalArgumentException.class,() -> new AiDraftProposalParser.Limits(8192,10,32,1000,1000));
        assertThrows(IllegalArgumentException.class,() -> new AiDraftProposalParser.Limits(8192,10,9,999,1000));
        assertThrows(IllegalArgumentException.class,() -> new AiDraftProposalParser.Limits(8192,10,9,300001,1000));
        assertThrows(IllegalArgumentException.class,() -> new AiDraftProposalParser.Limits(8192,10,9,1000,900001));
    }

    private void deny(String invalid) {
        assertTrue(parser.parse(utf8(invalid)).isEmpty(),"Invalid proposal accepted");
    }

    private static String chain(int n,long duration) {
        List<String> tasks=new ArrayList<>();
        for (int i=1;i<=n;i++) {
            String next=i==n?"null":"\"step_"+(i+1)+"\"";
            tasks.add("{\"taskId\":\"step_"+i+"\",\"type\":\"WAIT\",\"nextTaskId\":"+next
                    +",\"parameters\":{\"duration\":"+duration+"}}");
        }
        return "{\"schemaVersion\":1,\"trigger\":\"MANUAL\",\"tasks\":["+String.join(",",tasks)+"]}";
    }
}
