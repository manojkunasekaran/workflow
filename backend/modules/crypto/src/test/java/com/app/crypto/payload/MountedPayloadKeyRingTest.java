package com.app.crypto.payload;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static com.app.crypto.payload.ClassifiedPayloadProtection.*;
import static com.app.crypto.payload.MountedPayloadKeyRing.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledOnOs({OS.LINUX, OS.MAC})
class MountedPayloadKeyRingTest {
    @TempDir Path directory;
    private static final byte[] DATA = "synthetic-native-sha256-result".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] AAD = "synthetic-wrapping-context".getBytes(StandardCharsets.US_ASCII);
    private static final Context A = context("org-a", "attempt-a", 1);

    @Test
    void actualProtectionRoundTripWithRestartRotationAndRemovedVersionDeny() throws Exception {
        Path first = privateFile("v1", bytes(1, 32));
        Path second = privateFile("v2", bytes(2, 32));

        Envelope old;
        try (var before = MountedPayloadKeyRing.load(List.of(tenant("org-a", "v1", version("v1", first))))) {
            old = enabled(before).seal(A, DATA);
            assertEquals("v1", old.keyVersion());
            assertArrayEquals(DATA, enabled(before).open(A, old));
            // AccessPolicy remains an independent boundary.
            assertThrows(ProtectionException.class, () -> new ClassifiedPayloadProtection(before).seal(A, DATA));
            assertThrows(ProtectionException.class, () -> new ClassifiedPayloadProtection(before).open(A, old));
        }

        Envelope fresh;
        try (var rotated = MountedPayloadKeyRing.load(List.of(tenant("org-a", "v2",
                version("v1", first), version("v2", second))))) {
            assertEquals("v2", rotated.currentKeyVersion(A));
            assertArrayEquals(DATA, enabled(rotated).open(A, old));
            fresh = enabled(rotated).seal(A, DATA);
            assertEquals("v2", fresh.keyVersion());
            assertArrayEquals(DATA, enabled(rotated).open(A, fresh));
            denied(() -> rotated.wrapDataKey(A, "v1", bytes(3, 32), AAD));
        }

        try (var removed = MountedPayloadKeyRing.load(List.of(tenant("org-a", "v2", version("v2", second))))) {
            assertThrows(ProtectionException.class, () -> enabled(removed).open(A, old));
            assertArrayEquals(DATA, enabled(removed).open(A, fresh));
            denied(() -> removed.unwrapDataKey(A, "v1", old.wrappedDataKey(), AAD));
        }
    }

    @Test
    void providerEnforcesTenantTypedScopeVersionAndAuthenticatedWrappingIndependently() throws Exception {
        Path first = privateFile("a", bytes(1, 32));
        Path second = privateFile("b", bytes(2, 32));
        try (var ring = MountedPayloadKeyRing.load(List.of(
                tenant("org-a", "v1", version("v1", first)),
                tenant("org-b", "v1", version("v1", second))))) {
            byte[] dek = bytes(3, 32);
            byte[] wrapped = ring.wrapDataKey(A, "v1", dek, AAD);
            assertArrayEquals(dek, ring.unwrapDataKey(A, "v1", wrapped, AAD));
            assertFalse(Arrays.equals(wrapped, ring.wrapDataKey(A, "v1", dek, AAD)));
            denied(() -> ring.unwrapDataKey(context("org-b", "attempt-a", 1), "v1", wrapped, AAD));
            denied(() -> ring.unwrapDataKey(context("org-a", "attempt-b", 1), "v1", wrapped, AAD));
            denied(() -> ring.unwrapDataKey(context("org-a", "attempt-a", 2), "v1", wrapped, AAD));
            denied(() -> ring.currentKeyVersion(context("unknown", "attempt-a", 1)));
            denied(() -> ring.currentKeyVersion(new Context("org-a", ResourceKind.ROOT_EXECUTION, "attempt-a", 1,
                    "native-sha256-result-v1", Classification.CLASSIFIED_WORKFLOW_DATA, Purpose.WORKFLOW_RECOVERY)));
            denied(() -> ring.currentKeyVersion(new Context("org-a", ResourceKind.TASK_ATTEMPT, "attempt-a", 1,
                    "other-payload", Classification.CLASSIFIED_WORKFLOW_DATA, Purpose.WORKFLOW_RECOVERY)));
            denied(() -> ring.currentKeyVersion(new Context("org-a", ResourceKind.TASK_ATTEMPT, "attempt-a", 1,
                    "native-sha256-result-v1", Classification.AUTHENTICATION_SECRET, Purpose.WORKFLOW_RECOVERY)));
            denied(() -> ring.currentKeyVersion(new Context("org-a", ResourceKind.TASK_ATTEMPT, "attempt-a", 1,
                    "native-sha256-result-v1", Classification.SANITIZED_DIAGNOSTIC, Purpose.SHORT_LIVED_DIAGNOSTIC)));
            denied(() -> ring.unwrapDataKey(A, "unknown-version", wrapped, AAD));
            denied(() -> ring.unwrapDataKey(A, "v1", wrapped, bytes(4, AAD.length)));
            denied(() -> ring.wrapDataKey(A, "v1", new byte[31], AAD));
            denied(() -> ring.wrapDataKey(A, "v1", dek, new byte[4097]));
            for (int offset : new int[] {0, 1, wrapped.length - 1}) {
                byte[] changed = wrapped.clone();
                changed[offset] ^= 1;
                denied(() -> ring.unwrapDataKey(A, "v1", changed, AAD));
            }
            denied(() -> ring.unwrapDataKey(A, "v1", Arrays.copyOf(wrapped, wrapped.length - 1), AAD));
            assertArrayEquals(dek, ring.unwrapDataKey(A, "v1", wrapped, AAD));
        }
    }

    @Test
    void noMisconfiguredInventoryMissingKeyOrInsecureFileCanLoad() throws Exception {
        Path valid = privateFile("valid", bytes(1, 32));
        Path sameMaterial = privateFile("duplicate", bytes(1, 32));
        Path shortFile = privateFile("short", bytes(1, 31));
        Path longFile = privateFile("long", bytes(1, 33));
        Path zeroFile = privateFile("zero", new byte[32]);
        Path readable = privateFile("readable", bytes(2, 32));
        Files.setPosixFilePermissions(readable, PosixFilePermissions.fromString("rw-r--r--"));
        Path symlink = valid.resolveSibling("linked-key");
        Files.createSymbolicLink(symlink, valid);
        for (Path invalid : List.of(shortFile, longFile, zeroFile, readable, symlink, valid.resolveSibling("absent"),
                directory.toRealPath(), Path.of("relative-key"))) {
            denied(() -> MountedPayloadKeyRing.load(List.of(tenant("org-a", "v1", version("v1", invalid)))));
        }
        denied(() -> MountedPayloadKeyRing.load(List.of()));
        denied(() -> MountedPayloadKeyRing.load(List.of(tenant("org-a", "missing", version("v1", valid)))));
        denied(() -> MountedPayloadKeyRing.load(List.of(tenant("org-a", "v1",
                version("v1", valid), version("v1", sameMaterial)))));
        denied(() -> MountedPayloadKeyRing.load(List.of(tenant("org-a", "v2",
                version("v1", valid), version("v2", sameMaterial)))));
        denied(() -> MountedPayloadKeyRing.load(List.of(
                tenant("org-a", "v1", version("v1", valid)),
                tenant("org-b", "v1", version("v1", sameMaterial)))));
        denied(() -> MountedPayloadKeyRing.load(List.of(
                tenant("org-a", "v1", version("v1", valid)),
                tenant("org-a", "v1", version("v1", sameMaterial)))));
    }

    @Test
    void closeDeniesAllFurtherOperationsWithoutReturningKeyMaterial() throws Exception {
        Path file = privateFile("lifecycle", bytes(1, 32));
        var ring = MountedPayloadKeyRing.load(List.of(tenant("org-a", "v1", version("v1", file))));
        byte[] dek = bytes(3, 32);
        byte[] wrapped = ring.wrapDataKey(A, "v1", dek, AAD);
        ring.close();
        ring.close();
        denied(() -> ring.currentKeyVersion(A));
        denied(() -> ring.wrapDataKey(A, "v1", dek, AAD));
        denied(() -> ring.unwrapDataKey(A, "v1", wrapped, AAD));
        assertEquals("MountedPayloadKeyRing[redacted]", ring.toString());
    }

    private Path privateFile(String prefix, byte[] bytes) throws Exception {
        Path path = Files.createTempFile(directory.toRealPath(), "key-" + prefix, ".key",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.write(path, bytes);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("r--------"));
        return path;
    }

    private static TenantFiles tenant(String tenant, String active, VersionFile... versions) {
        return new TenantFiles(tenant, active, List.of(versions));
    }

    private static VersionFile version(String version, Path file) { return new VersionFile(version, file); }

    private static byte[] bytes(int value, int length) {
        byte[] result = new byte[length];
        Arrays.fill(result, (byte) value);
        return result;
    }

    private static Context context(String tenant, String resource, long version) {
        return new Context(tenant, ResourceKind.TASK_ATTEMPT, resource, version, "native-sha256-result-v1",
                Classification.CLASSIFIED_WORKFLOW_DATA, Purpose.WORKFLOW_RECOVERY);
    }

    private static ClassifiedPayloadProtection enabled(MountedPayloadKeyRing ring) {
        // Isolated synthetic test; no permissive product access bean is provisioned.
        return new ClassifiedPayloadProtection(ring, (action, context) -> true, 128);
    }

    private static void denied(org.junit.jupiter.api.function.Executable operation) {
        GeneralSecurityException failure = assertThrows(GeneralSecurityException.class, operation);
        assertEquals("Managed native payload key unavailable", failure.getMessage());
        assertNull(failure.getCause());
    }
}
