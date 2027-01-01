package com.app.persistence.admission;

import com.app.common.graph.DurableLinearGraphValidator.Pin;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NativeGraphBindingTest {
    @Test
    void actualCompatibleGraphIdentityBindsLiteralAndSnapshotWithoutPersistingEitherPayload() {
        var hmac = new AdmissionHmac(new byte[32]);
        var pin = new Pin("org", "workflow", 1);
        var snapshot = NativeGraphAdmissionFixture.compatible("org", "workflow", 1);
        var first = NativeGraphBinding.fromSnapshot(hmac, pin, snapshot).orElseThrow();
        assertEquals(first, NativeGraphBinding.fromSnapshot(hmac, pin, snapshot).orElseThrow());
        var root = first.stamp(new Document("_id", "root"));
        var ledger = first.stamp(new Document("_id", "ledger"));
        var event = first.stamp(new Document("_id", "event"));
        assertEquals(first, NativeGraphBinding.readPair(root, ledger).orElseThrow());
        assertTrue(first.matches(event));
        assertFalse(root.toJson().contains("synthetic-literal"));
        assertFalse(ledger.toJson().contains("synthetic-literal"));
        assertFalse(event.toJson().contains("synthetic-literal"));
        assertThrows(IllegalStateException.class, () -> first.stamp(root));
        ((DataTransformTaskParameters) snapshot.getTasks().getFirst().getParameters()).setInputData("new-valid-literal");
        var changed = NativeGraphBinding.fromSnapshot(hmac, pin, snapshot).orElseThrow();
        assertEquals(first.snapshotId(), changed.snapshotId());
        assertNotEquals(first.digest(), changed.digest());
        assertFalse(changed.matches(root));
        snapshot.setId(java.util.UUID.randomUUID().toString());
        var substituted = NativeGraphBinding.fromSnapshot(hmac, pin, snapshot).orElseThrow();
        assertNotEquals(changed.snapshotId(), substituted.snapshotId());
        assertNotEquals(changed.digest(), substituted.digest());
        ledger.put("admittedSourceDigest", changed.digest());
        assertTrue(NativeGraphBinding.readPair(root, ledger).isEmpty());
    }

    @Test
    void unsupportedWrongTenantWrongPinAndMalformedBindingAreDenied() {
        var hmac = new AdmissionHmac(new byte[32]);
        var pin = new Pin("org", "workflow", 1);
        assertTrue(NativeGraphBinding.fromSnapshot(hmac, pin, NativeGraphAdmissionFixture.unsupportedWait("org", "workflow", 1)).isEmpty());
        assertTrue(NativeGraphBinding.fromSnapshot(hmac, pin, NativeGraphAdmissionFixture.compatible("foreign", "workflow", 1)).isEmpty());
        assertTrue(NativeGraphBinding.fromSnapshot(hmac, pin, NativeGraphAdmissionFixture.compatible("org", "workflow", 2)).isEmpty());
        var binding = NativeGraphBinding.fromSnapshot(hmac, pin, NativeGraphAdmissionFixture.compatible("org", "workflow", 1)).orElseThrow();
        var a = binding.stamp(new Document());
        var b = binding.stamp(new Document());
        a.put("admittedGraphProtocol", 1L);
        assertTrue(NativeGraphBinding.readPair(a, b).isEmpty());
        a.put("admittedGraphProtocol", 1);
        a.put("admittedSnapshotId", "other");
        assertTrue(NativeGraphBinding.readPair(a, b).isEmpty());
        assertTrue(NativeGraphBinding.readPair(new Document(), b).isEmpty());
    }
}
