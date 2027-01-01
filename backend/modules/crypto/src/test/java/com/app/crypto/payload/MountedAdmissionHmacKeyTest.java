package com.app.crypto.payload;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@EnabledOnOs({OS.LINUX, OS.MAC})
class MountedAdmissionHmacKeyTest {
    @TempDir Path directory;

    @Test
    void exactAdmissionEncodingStableRestartAndSameVersionMaterialReplacementDetected() throws Exception {
        byte[] raw=bytes(1,32);
        Path first=privateFile(raw),second=privateFile(bytes(2,32));
        String[] parts={"acceptance-v1","org-a","Unicode-\u03bb",":separate",""};
        var independent=Mac.getInstance("HmacSHA256");
        independent.init(new SecretKeySpec(raw,"HmacSHA256"));
        for(String part:parts) {
            byte[] encoded=part.getBytes(StandardCharsets.UTF_8);
            independent.update(ByteBuffer.allocate(4).putInt(encoded.length).array());
            independent.update(encoded);
        }
        String expected=HexFormat.of().formatHex(independent.doFinal());
        MountedAdmissionHmacKey.Identity firstIdentity;
        try(var key=MountedAdmissionHmacKey.load("stable-v1",first)) {
            assertEquals(expected,key.digest(parts));
            firstIdentity=key.identity();
            assertEquals("stable-v1",firstIdentity.version());
            assertTrue(firstIdentity.binding().matches("[0-9a-f]{64}"));
            assertEquals("MountedAdmissionHmacIdentity[redacted]",firstIdentity.toString());
        }
        try(var restarted=MountedAdmissionHmacKey.load("stable-v1",first);
            var replaced=MountedAdmissionHmacKey.load("stable-v1",second);
            var relabelled=MountedAdmissionHmacKey.load("stable-v2",first)) {
            assertEquals(expected,restarted.digest(parts));
            assertEquals(firstIdentity,restarted.identity());
            assertNotEquals(firstIdentity,replaced.identity());
            assertNotEquals(expected,replaced.digest(parts));
            assertNotEquals(firstIdentity,relabelled.identity());
            // Version binding detects relabeling; existing historical digest encoding is unchanged.
            assertEquals(expected,relabelled.digest(parts));
        }
    }

    @Test
    void payloadInventoryReuseIncludingRetiredVersionDeniedWithoutKeyExport() throws Exception {
        Path admission=privateFile(bytes(1,32)),payload=privateFile(bytes(2,32)),duplicate=privateFile(bytes(1,32));
        try(var key=MountedAdmissionHmacKey.load("stable-v1",admission);
            var distinct=MountedPayloadKeyRing.load(List.of(new MountedPayloadKeyRing.TenantFiles("org-a","v2",
                    List.of(new MountedPayloadKeyRing.VersionFile("v2",payload)))));
            var reused=MountedPayloadKeyRing.load(List.of(new MountedPayloadKeyRing.TenantFiles("org-a","v2",
                    List.of(new MountedPayloadKeyRing.VersionFile("v1",duplicate),new MountedPayloadKeyRing.VersionFile("v2",payload)))))) {
            assertFalse(distinct.sharesMaterialWith(key));
            assertTrue(reused.sharesMaterialWith(key));
            key.close();
            assertFalse(key.isOpen());
            assertThrows(IllegalStateException.class,()->key.digest("domain","part"));
            assertThrows(IllegalStateException.class,key::identity);
            assertThrows(IllegalStateException.class,()->distinct.sharesMaterialWith(key));
        }
    }

    @Test
    void invalidMountAndMalformedDigestAreDeniedWithoutDetails() throws Exception {
        Path valid=privateFile(bytes(1,32));
        Path open=privateFile(bytes(2,32));
        Files.setPosixFilePermissions(open,PosixFilePermissions.fromString("rw-r--r--"));
        Path linked=valid.resolveSibling("linked-admission-key");
        Files.createSymbolicLink(linked,valid);
        for(Path path:List.of(open,linked,privateFile(new byte[32]),privateFile(bytes(1,31)),valid.resolveSibling("absent"))) {
            var failure=assertThrows(GeneralSecurityException.class,()->MountedAdmissionHmacKey.load("v1",path));
            assertEquals("Managed admission HMAC unavailable",failure.getMessage());
            assertNull(failure.getCause());
        }
        assertThrows(GeneralSecurityException.class,()->MountedAdmissionHmacKey.load("invalid/version",valid));
        try(var key=MountedAdmissionHmacKey.load("v1",valid)) {
            for(String[] malformed:new String[][]{new String[]{null},new String[2049],new String[]{"x".repeat(65_537)},new String[0]}) {
                var failure=assertThrows(IllegalStateException.class,()->key.digest(malformed));
                assertEquals("Managed admission HMAC unavailable",failure.getMessage());
                assertNull(failure.getCause());
            }
        }
    }

    private Path privateFile(byte[] raw) throws Exception {
        Path file=Files.createTempFile(directory.toRealPath(),"admission-key-",".bin",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.write(file,raw);
        Files.setPosixFilePermissions(file,PosixFilePermissions.fromString("r--------"));
        return file;
    }

    private static byte[] bytes(int value,int length) {
        byte[] bytes=new byte[length];
        Arrays.fill(bytes,(byte)value);
        return bytes;
    }
}
