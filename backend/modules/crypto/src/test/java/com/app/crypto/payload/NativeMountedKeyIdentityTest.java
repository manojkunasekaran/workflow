package com.app.crypto.payload;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.app.crypto.payload.ClassifiedPayloadProtection.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledOnOs({OS.LINUX, OS.MAC})
class NativeMountedKeyIdentityTest {
    @TempDir Path directory;
    private static final Context CONTEXT = context("org-a", "result-a");
    private static final byte[] DATA = {1, 2, 3};

    @Test
    void proofBindsExactContextAndMaterialEvenUnderSameVersionAndSurvivesRestart() throws Exception {
        Path original = privateKey(1);
        Path replacement = privateKey(2);
        MountedPayloadKeyRing.NativeKeyIdentity first;
        try (var before = ring(original, "v1")) {
            var protection = allowed(before);
            first = protection.currentMountedNativeSealIdentity(CONTEXT);
            assertEquals("v1", first.version());
            assertTrue(first.contextProof().matches("[0-9a-f]{64}"));
            assertEquals(first, protection.currentMountedNativeSealIdentity(CONTEXT));
            assertNotEquals(first.contextProof(), protection.currentMountedNativeSealIdentity(context("org-a", "result-b")).contextProof());
            assertThrows(ProtectionException.class, () -> protection.currentMountedNativeSealIdentity(context("other-org", "result-a")));
            assertEquals("NativeKeyIdentity[redacted]", first.toString());
        }
        try (var restarted = ring(original, "v1")) {
            assertEquals(first, allowed(restarted).currentMountedNativeSealIdentity(CONTEXT));
        }
        try (var substituted = ring(replacement, "v1")) {
            var sameLabel = allowed(substituted).currentMountedNativeSealIdentity(CONTEXT);
            assertEquals(first.version(), sameLabel.version());
            assertNotEquals(first.contextProof(), sameLabel.contextProof());
        }
        try (var rotated = ring(replacement, "v2")) {
            assertNotEquals(first, allowed(rotated).currentMountedNativeSealIdentity(CONTEXT));
        }
    }

    @Test
    void inventoryPreflightNeverCallsPolicyAndPinnedSealStillRequiresPolicyAndExactCurrentVersion() throws Exception {
        Path file = privateKey(1);
        AtomicInteger policyCalls = new AtomicInteger();
        try (var ring = ring(file, "v1")) {
            var protection = new ClassifiedPayloadProtection(ring, (action, context) -> {
                policyCalls.incrementAndGet();
                return action == Action.SEAL && CONTEXT.equals(context);
            }, 128);
            assertTrue(protection.hasOpenMountedNativeProvider());
            assertEquals("v1", protection.currentMountedNativeSealIdentity(CONTEXT).version());
            assertEquals(0, policyCalls.get());
            assertThrows(ProtectionException.class, () -> protection.sealMountedNative(CONTEXT, DATA, "v2"));
            assertEquals(1, policyCalls.get());
            assertEquals("v1", protection.sealMountedNative(CONTEXT, DATA, "v1").keyVersion());
            assertEquals(2, policyCalls.get());
            var denied = new ClassifiedPayloadProtection(ring);
            assertEquals("v1", denied.currentMountedNativeSealIdentity(CONTEXT).version());
            assertThrows(ProtectionException.class, () -> denied.sealMountedNative(CONTEXT, DATA, "v1"));
            ring.close();
            assertFalse(protection.hasOpenMountedNativeProvider());
            assertThrows(ProtectionException.class, () -> protection.currentMountedNativeSealIdentity(CONTEXT));
        }
    }

    @Test
    void nativePreflightAndPinnedSealNeverInvokeAnArbitraryManagedProvider() {
        AtomicInteger calls = new AtomicInteger();
        var generic = new ManagedKeyProvider() {
            @Override public String currentKeyVersion(Context context) {
                calls.incrementAndGet();
                return "v1";
            }
            @Override public byte[] wrapDataKey(Context context, String version, byte[] dek, byte[] aad) {
                calls.incrementAndGet();
                throw new AssertionError("Must not call provider");
            }
            @Override public byte[] unwrapDataKey(Context context, String version, byte[] wrapped, byte[] aad) {
                calls.incrementAndGet();
                throw new AssertionError("Must not call provider");
            }
        };
        var protection = new ClassifiedPayloadProtection(generic, (action, context) -> true, 128);
        assertFalse(protection.hasOpenMountedNativeProvider());
        assertThrows(ProtectionException.class, () -> protection.currentMountedNativeSealIdentity(CONTEXT));
        assertThrows(ProtectionException.class, () -> protection.sealMountedNative(CONTEXT, DATA, "v1"));
        assertEquals(0, calls.get());
    }

    private MountedPayloadKeyRing ring(Path file, String version) throws Exception {
        return MountedPayloadKeyRing.load(List.of(new MountedPayloadKeyRing.TenantFiles("org-a", version,
                List.of(new MountedPayloadKeyRing.VersionFile(version, file)))));
    }

    private Path privateKey(int synthetic) throws Exception {
        Path file = Files.createTempFile(directory.toRealPath(), "key-", ".bin",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) synthetic);
        try { Files.write(file, bytes); }
        finally { Arrays.fill(bytes, (byte) 0); }
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--------"));
        return file;
    }

    private static Context context(String tenant, String resource) {
        return new Context(tenant, ResourceKind.TASK_ATTEMPT, resource, 1, "native-sha256-result-v1",
                Classification.CLASSIFIED_WORKFLOW_DATA, Purpose.WORKFLOW_RECOVERY);
    }

    private static ClassifiedPayloadProtection allowed(MountedPayloadKeyRing ring) {
        return new ClassifiedPayloadProtection(ring, (action, context) -> true, 128);
    }
}
