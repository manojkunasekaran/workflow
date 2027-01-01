package com.app.core.config;

import com.app.crypto.payload.ClassifiedPayloadProtection;
import com.app.crypto.payload.MountedPayloadKeyRing;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@EnabledOnOs({OS.LINUX, OS.MAC})
class NativePayloadKeyConfigurationTest {

    private static final String PREFIX = "workflow.native-dispatch.payload-keys.";
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(NativePayloadKeyConfiguration.class, NativeDispatchActivationGuard.class);
    @TempDir Path directory;

    @Test
    void absentOrDisabledInventoryCreatesNoProviderAndDoesNotReuseCredentialKey() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(MountedPayloadKeyRing.class);
        });
        runner.withPropertyValues(PREFIX + "enabled=false", "workflow.crypto.encryption-key=synthetic-unused")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(MountedPayloadKeyRing.class);
                });
    }

    @Test
    void optedInInventoryLoadsActualProviderAndContextCloseDeniesFurtherUse() throws Exception {
        Path key = privateKey();
        var retained = new AtomicReference<MountedPayloadKeyRing>();
        runner.withPropertyValues(properties(key)).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(MountedPayloadKeyRing.class);
            var provider = context.getBean(MountedPayloadKeyRing.class);
            retained.set(provider);
            assertThat(provider.currentKeyVersion(nativeContext())).isEqualTo("v1");
            // Provider configuration alone grants zero payload access.
            assertThat(context).doesNotHaveBean(ClassifiedPayloadProtection.class);
        });
        assertThrows(GeneralSecurityException.class, () -> retained.get().currentKeyVersion(nativeContext()));
    }

    @Test
    void missingInventoryBadFileAndNativeActivationStillFailStartup() throws Exception {
        runner.withPropertyValues(PREFIX + "enabled=true").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseMessage("Managed native payload key inventory unavailable");
        });
        runner.withPropertyValues(properties(directory.resolve("absent-key").toAbsolutePath())).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseMessage("Managed native payload key inventory unavailable");
        });
        runner.withPropertyValues(properties(privateKey()))
                .withPropertyValues("workflow.native-dispatch.enabled=true").run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasRootCauseMessage(
                            "Native dispatch is unavailable until managed payload protection and durable migration are ready");
                });
    }

    private static String[] properties(Path key) {
        return new String[]{
                PREFIX + "enabled=true",
                PREFIX + "tenants[0].tenant-id=org-a",
                PREFIX + "tenants[0].active-version=v1",
                PREFIX + "tenants[0].versions[0].version=v1",
                PREFIX + "tenants[0].versions[0].file=" + key
        };
    }

    private Path privateKey() throws Exception {
        Path key = Files.createTempFile(directory.toRealPath(), "native-kek-", ".key",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        byte[] synthetic = new byte[32];
        try {
            new SecureRandom().nextBytes(synthetic);
            Files.write(key, synthetic);
        } finally {
            Arrays.fill(synthetic, (byte) 0);
        }
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("r--------"));
        return key;
    }

    private static ClassifiedPayloadProtection.Context nativeContext() {
        return new ClassifiedPayloadProtection.Context("org-a", ClassifiedPayloadProtection.ResourceKind.TASK_ATTEMPT,
                "attempt-a", 1, "native-sha256-result-v1",
                ClassifiedPayloadProtection.Classification.CLASSIFIED_WORKFLOW_DATA,
                ClassifiedPayloadProtection.Purpose.WORKFLOW_RECOVERY);
    }
}
