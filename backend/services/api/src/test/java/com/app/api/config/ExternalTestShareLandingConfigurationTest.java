package com.app.api.config;

import com.mongodb.ClientSessionOptions;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.mongodb.MongoDatabaseFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ExternalTestShareLandingConfigurationTest {
    @TempDir Path directory;

    @Test
    void defaultOffDoesNotProvisionReaderOrRouteFilter() {
        new ApplicationContextRunner().withUserConfiguration(ExternalTestShareLandingConfiguration.class)
                .run(context -> {
                    assertFalse(context.containsBean("externalTestFormLandingReader"));
                    assertFalse(context.containsBean("externalTestShareTransportFilter"));
                });
    }

    @Test
    void explicitEnableWithoutRealDependenciesFailsClosed() {
        new ApplicationContextRunner().withUserConfiguration(ExternalTestShareLandingConfiguration.class)
                .withPropertyValues("workflow.test-share.external-landing.enabled=true")
                .run(context -> assertNotNull(context.getStartupFailure()));
    }

    @Test
    void loadsOnlyStableCanonical32ByteSecretFileAndRejectsMalformedOrWeakValues() throws Exception {
        Assumptions.assumeTrue(Files.getFileStore(directory).supportsFileAttributeView("posix"));
        Path file = directory.resolve("audit-key");
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) key[i] = (byte) (i + 1);
        String encoded = Base64.getEncoder().encodeToString(key);
        Files.writeString(file, encoded);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        assertArrayEquals(key, ExternalTestShareLandingConfiguration.readStableAuditKey(file.toString()));
        Files.writeString(file, encoded + "\n");
        assertArrayEquals(key, ExternalTestShareLandingConfiguration.readStableAuditKey(file.toString()));
        for (String invalid : new String[]{encoded + "\r\n", encoded + "\n\n", encoded.substring(0, 43),
                "x".repeat(1000), Base64.getEncoder().encodeToString(new byte[32]), "not-a-key"}) {
            Files.writeString(file, invalid);
            var error = assertThrows(IllegalStateException.class,
                    () -> ExternalTestShareLandingConfiguration.readStableAuditKey(file.toString()));
            assertEquals("External TEST form landing configuration unavailable", error.getMessage());
            assertNull(error.getCause());
        }
        for (String invalidPath : new String[]{null, "", "relative-key", directory.toString(), directory.resolve("missing").toString()}) {
            assertThrows(IllegalStateException.class, () -> ExternalTestShareLandingConfiguration.readStableAuditKey(invalidPath));
        }
    }

    @Test
    void acceptsProtectedProjectedSecretSymlinkButRejectsInsecureTargetModes() throws Exception {
        Assumptions.assumeTrue(Files.getFileStore(directory).supportsFileAttributeView("posix"));
        Path target = directory.resolve("projected-key");
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) key[i] = (byte) (i + 1);
        Files.writeString(target, Base64.getEncoder().encodeToString(key));
        Path link = directory.resolve("mounted-key");
        Files.createSymbolicLink(link, target.getFileName());
        for (String allowed : new String[]{"r--------", "r--r-----", "rw-------", "rw-r-----"}) {
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString(allowed));
            assertArrayEquals(key, ExternalTestShareLandingConfiguration.readStableAuditKey(link.toString()));
        }
        for (String denied : new String[]{"rw-r--r--", "rw-rw----", "rwx------", "r--r-x---", "r-----r--"}) {
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString(denied));
            var failure = assertThrows(IllegalStateException.class,
                    () -> ExternalTestShareLandingConfiguration.readStableAuditKey(link.toString()));
            assertEquals("External TEST form landing configuration unavailable", failure.getMessage());
            assertNull(failure.getCause());
        }
    }

    @Test
    void verifiesActualFactoryDatabaseAndSameClientSessionOrFailsClosed() {
        var client = mock(MongoClient.class);
        var factory = mock(MongoDatabaseFactory.class);
        var actualDb = mock(MongoDatabase.class);
        var clientDb = mock(MongoDatabase.class);
        var session = mock(ClientSession.class);
        when(factory.getMongoDatabase()).thenReturn(actualDb);
        when(actualDb.getName()).thenReturn("workflow");
        when(factory.getSession(any(ClientSessionOptions.class))).thenReturn(session);
        when(client.getDatabase("workflow")).thenReturn(clientDb);
        when(clientDb.runCommand(eq(session), any(Document.class))).thenReturn(new Document("ok", 1.0));
        assertEquals("workflow", ExternalTestShareLandingConfiguration.verifySameMongo(client, factory));
        verify(clientDb).runCommand(session, new Document("ping", 1));
        verify(session).close();
        when(clientDb.runCommand(eq(session), any(Document.class))).thenThrow(new IllegalStateException("private-database-error"));
        var failed = assertThrows(IllegalStateException.class, () -> ExternalTestShareLandingConfiguration.verifySameMongo(client, factory));
        assertEquals("External TEST form landing configuration unavailable", failed.getMessage());
        assertNull(failed.getCause());
    }

    @Test
    void requiresExactCanonicalHttpsOrigin() {
        assertDoesNotThrow(() -> new ExternalTestShareTransportFilter("https://app.example:8443"));
        for (String invalid : new String[]{null, "http://app.example", "https://app.example/", "https://app.example:443",
                "https://user@app.example", "https://app.example?token=x", "https://app.example:", "https://APP.example"}) {
            assertThrows(IllegalStateException.class, () -> new ExternalTestShareTransportFilter(invalid));
        }
    }
}
