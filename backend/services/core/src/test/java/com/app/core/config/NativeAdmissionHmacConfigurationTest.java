package com.app.core.config;

import com.app.crypto.payload.ClassifiedPayloadProtection;
import com.app.crypto.payload.MountedAdmissionHmacKey;
import com.app.crypto.payload.MountedPayloadKeyRing;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@EnabledOnOs({OS.LINUX, OS.MAC})
class NativeAdmissionHmacConfigurationTest {
    private static final String HMAC="workflow.native-dispatch.admission-hmac.";
    private static final String PAYLOAD="workflow.native-dispatch.payload-keys.";
    private final ApplicationContextRunner runner=new ApplicationContextRunner()
            .withUserConfiguration(NativeAdmissionHmacConfiguration.class,NativePayloadKeyConfiguration.class,
                    NativeDispatchActivationGuard.class);
    @TempDir Path directory;

    @Test
    void defaultOffExplicitMountLifecycleAndNoAccessBean() throws Exception {
        runner.run(context->{
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(MountedAdmissionHmacKey.class);
        });
        var retained=new AtomicReference<MountedAdmissionHmacKey>();
        runner.withPropertyValues(hmac(privateKey(1))).run(context->{
            assertThat(context).hasNotFailed().hasSingleBean(MountedAdmissionHmacKey.class);
            var key=context.getBean(MountedAdmissionHmacKey.class);
            retained.set(key);
            assertThat(key.identity().version()).isEqualTo("stable-v1");
            assertThat(context).doesNotHaveBean(ClassifiedPayloadProtection.class);
        });
        assertThrows(IllegalStateException.class,()->retained.get().digest("domain","identifier"));
    }

    @Test
    void duplicateAdmissionAndPayloadMaterialsFailStartupEvenWithDifferentLabels() throws Exception {
        Path same=privateKey(1);
        runner.withPropertyValues(hmac(same)).withPropertyValues(payload(same)).run(context->{
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseMessage("Managed native admission HMAC inventory unavailable");
        });
        runner.withPropertyValues(hmac(privateKey(2))).withPropertyValues(payload(privateKey(3))).run(context->{
            assertThat(context).hasNotFailed().hasSingleBean(MountedAdmissionHmacKey.class)
                    .hasSingleBean(MountedPayloadKeyRing.class);
            assertThat(context).doesNotHaveBean(ClassifiedPayloadProtection.class);
        });
    }

    @Test
    void incompleteInventoryFailsAndBothValidKeysStillCannotActivateNativeDispatch() throws Exception {
        runner.withPropertyValues(HMAC+"enabled=true").run(context->{
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseMessage("Managed native admission HMAC inventory unavailable");
        });
        runner.withPropertyValues(hmac(privateKey(1))).withPropertyValues(payload(privateKey(2)))
                .withPropertyValues("workflow.native-dispatch.enabled=true").run(context->{
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasRootCauseMessage(
                            "Native dispatch is unavailable until managed payload protection and durable migration are ready");
                });
    }

    private static String[] hmac(Path file) {
        return new String[]{HMAC+"enabled=true",HMAC+"version=stable-v1",HMAC+"file="+file};
    }

    private static String[] payload(Path file) {
        return new String[]{PAYLOAD+"enabled=true",PAYLOAD+"tenants[0].tenant-id=org-a",
                PAYLOAD+"tenants[0].active-version=v2",PAYLOAD+"tenants[0].versions[0].version=v2",
                PAYLOAD+"tenants[0].versions[0].file="+file};
    }

    private Path privateKey(int value) throws Exception {
        Path file=Files.createTempFile(directory.toRealPath(),"managed-key-",".key",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        byte[] bytes=new byte[32];
        Arrays.fill(bytes,(byte)value);
        Files.write(file,bytes);
        Files.setPosixFilePermissions(file,PosixFilePermissions.fromString("r--------"));
        return file;
    }
}
