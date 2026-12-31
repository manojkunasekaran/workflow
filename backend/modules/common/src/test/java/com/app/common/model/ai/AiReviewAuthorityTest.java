package com.app.common.model.ai;

import com.app.common.entity.CredentialScope;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static com.app.common.model.ai.AiReviewAuthority.*;

class AiReviewAuthorityTest {
    private static final Actor ACTOR = new Actor("org-A", "user-A");
    private static final Request REQUEST = new Request("workflow-A", 7, 81, "cred-A", Provider.GEMINI);
    private static final byte[] VALID = """
            {"schemaVersion":1,"trigger":"MANUAL","tasks":[
              {"taskId":"step_1","type":"WAIT","nextTaskId":null,"parameters":{"duration":1500}}
            ]}
            """.getBytes(StandardCharsets.UTF_8);

    private static Snapshot snapshot(Actor actor, String workflow, int version, long edit, long authority,
                                     boolean editable, boolean allowed, String cred, Provider provider,
                                     CredentialScope scope, String org, String owner, long key, boolean active) {
        return new Snapshot(actor, workflow, version, edit, authority, editable, allowed,
                cred, provider, scope, org, owner, key, active);
    }
    private static Snapshot current() {
        return snapshot(ACTOR, "workflow-A", 7, 81, 3, true, true, "cred-A", Provider.GEMINI,
                CredentialScope.PERSONAL, "org-A", "user-A", 9, true);
    }
    private static AiReviewAuthority authority(AtomicReference<Snapshot> state) {
        return new AiReviewAuthority((actor, req) -> Optional.ofNullable(state.get()), AiDraftProposalParser.Limits.defaults());
    }

    @Test void exactAuthorizationAndProjectionAreOneShot() {
        var gate = authority(new AtomicReference<>(current()));
        var ticket = gate.begin(ACTOR, REQUEST).orElseThrow();
        var preview = gate.complete(ACTOR, ticket, VALID).orElseThrow();
        assertEquals(1, preview.tasks().size());
        assertEquals("WAIT", preview.tasks().getFirst().type());
        assertTrue(gate.complete(ACTOR, ticket, VALID).isEmpty());
        assertFalse(ticket.toString().contains("cred-A"));
        assertFalse(REQUEST.toString().contains("workflow-A"));
        assertFalse(current().toString().contains("org-A"));
    }

    @Test void wrongContextWorkflowRevisionCredentialOrPermissionNeverStarts() {
        var state = new AtomicReference<>(current()); var gate = authority(state);
        assertTrue(gate.begin(new Actor("org-B", "user-A"), REQUEST).isEmpty());
        assertTrue(gate.begin(ACTOR, new Request("workflow-B",7,81,"cred-A",Provider.GEMINI)).isEmpty());
        assertTrue(gate.begin(ACTOR, new Request("workflow-A",8,81,"cred-A",Provider.GEMINI)).isEmpty());
        assertTrue(gate.begin(ACTOR, new Request("workflow-A",7,82,"cred-A",Provider.GEMINI)).isEmpty());
        assertTrue(gate.begin(ACTOR, new Request("workflow-A",7,81,"cred-B",Provider.GEMINI)).isEmpty());
        assertTrue(gate.begin(ACTOR, new Request("workflow-A",7,81,"cred-A",Provider.OPENAI)).isEmpty());
        state.set(snapshot(ACTOR,"workflow-A",7,81,3,true,false,"cred-A",Provider.GEMINI,
                CredentialScope.PERSONAL,"org-A","user-A",9,true));
        assertTrue(gate.begin(ACTOR,REQUEST).isEmpty());
        state.set(snapshot(ACTOR,"workflow-A",7,81,3,false,true,"cred-A",Provider.GEMINI,
                CredentialScope.PERSONAL,"org-A","user-A",9,true));
        assertTrue(gate.begin(ACTOR,REQUEST).isEmpty());
    }

    @Test void neverUsesForeignSharedPlatformInactiveOrUnversionedCredential() {
        var state = new AtomicReference<>(current()); var gate = authority(state);
        for (var scope : new CredentialScope[]{CredentialScope.ORG_SHARED,CredentialScope.PLATFORM}) {
            state.set(snapshot(ACTOR,"workflow-A",7,81,3,true,true,"cred-A",Provider.GEMINI,
                    scope,"org-A","user-A",9,true));
            assertTrue(gate.begin(ACTOR,REQUEST).isEmpty());
        }
        for (var wrong : new Snapshot[]{
                snapshot(ACTOR,"workflow-A",7,81,3,true,true,"cred-A",Provider.GEMINI,CredentialScope.PERSONAL,"org-B","user-A",9,true),
                snapshot(ACTOR,"workflow-A",7,81,3,true,true,"cred-A",Provider.GEMINI,CredentialScope.PERSONAL,"org-A","user-B",9,true),
                snapshot(ACTOR,"workflow-A",7,81,3,true,true,"cred-A",Provider.GEMINI,CredentialScope.PERSONAL,"org-A","user-A",9,false),
                snapshot(ACTOR,"workflow-A",7,81,0,true,true,"cred-A",Provider.GEMINI,CredentialScope.PERSONAL,"org-A","user-A",9,true),
                snapshot(ACTOR,"workflow-A",7,81,3,true,true,"cred-A",Provider.GEMINI,CredentialScope.PERSONAL,"org-A","user-A",0,true)}) {
            state.set(wrong); assertTrue(gate.begin(ACTOR,REQUEST).isEmpty());
        }
    }

    @Test void editEvenSameDraftVersionAuthorityRotationRevocationAndMissingReadSuppressResponse() {
        var state = new AtomicReference<>(current()); var gate = authority(state);
        for (var changed : new Snapshot[]{
                snapshot(ACTOR,"workflow-A",7,82,3,true,true,"cred-A",Provider.GEMINI,CredentialScope.PERSONAL,"org-A","user-A",9,true),
                snapshot(ACTOR,"workflow-A",7,81,4,true,true,"cred-A",Provider.GEMINI,CredentialScope.PERSONAL,"org-A","user-A",9,true),
                snapshot(ACTOR,"workflow-A",7,81,3,true,true,"cred-A",Provider.GEMINI,CredentialScope.PERSONAL,"org-A","user-A",10,true),
                snapshot(ACTOR,"workflow-A",7,81,3,true,false,"cred-A",Provider.GEMINI,CredentialScope.PERSONAL,"org-A","user-A",9,true),
                null}) {
            state.set(current()); var ticket = gate.begin(ACTOR,REQUEST).orElseThrow();
            state.set(changed); assertTrue(gate.complete(ACTOR,ticket,VALID).isEmpty());
            state.set(current()); assertTrue(gate.complete(ACTOR,ticket,VALID).isEmpty());
        }
    }

    @Test void outputParserFailureDiscardWrongIssuerAndWrongActorDoNotRevealCandidate() {
        var state = new AtomicReference<>(current()); var gate = authority(state);
        var ticket = gate.begin(ACTOR,REQUEST).orElseThrow();
        assertTrue(authority(state).complete(ACTOR,ticket,VALID).isEmpty());
        assertTrue(gate.complete(new Actor("org-A","user-B"),ticket,VALID).isEmpty());
        assertTrue(gate.complete(ACTOR,ticket,"raw-provider-error".getBytes(StandardCharsets.UTF_8)).isEmpty());
        assertTrue(gate.complete(ACTOR,ticket,VALID).isEmpty());
        var abandoned = gate.begin(ACTOR,REQUEST).orElseThrow(); gate.discard(abandoned);
        assertTrue(gate.complete(ACTOR,abandoned,VALID).isEmpty());
        var unavailable = new AiReviewAuthority((a,r) -> {throw new IllegalStateException("private detail");}, AiDraftProposalParser.Limits.defaults());
        assertTrue(unavailable.begin(ACTOR,REQUEST).isEmpty());
    }

    @Test void discardDuringFreshAuthorityReadSuppressesProjection() throws Exception {
        var reads = new AtomicInteger();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var gate = new AiReviewAuthority((actor, request) -> {
            if (reads.incrementAndGet() == 2) {
                entered.countDown();
                try { if (!resume.await(5,TimeUnit.SECONDS)) return Optional.empty(); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); return Optional.empty(); }
            }
            return Optional.of(current());
        }, AiDraftProposalParser.Limits.defaults());
        var ticket = gate.begin(ACTOR,REQUEST).orElseThrow();
        try (var executor = Executors.newSingleThreadExecutor()) {
            var result = executor.submit(() -> gate.complete(ACTOR,ticket,VALID));
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                gate.discard(ticket);
            } finally { resume.countDown(); }
            assertTrue(result.get(5,TimeUnit.SECONDS).isEmpty());
        }
    }

    @Test void concurrentCompletionsConsumeTicketExactlyOnce() throws Exception {
        var gate = authority(new AtomicReference<>(current()));
        var ticket = gate.begin(ACTOR,REQUEST).orElseThrow();
        var wins = new AtomicInteger();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { if(gate.complete(ACTOR,ticket,VALID).isPresent()) wins.incrementAndGet(); });
            var second = executor.submit(() -> { if(gate.complete(ACTOR,ticket,VALID).isPresent()) wins.incrementAndGet(); });
            first.get(5, TimeUnit.SECONDS); second.get(5, TimeUnit.SECONDS);
        }
        assertEquals(1,wins.get());
    }
}
