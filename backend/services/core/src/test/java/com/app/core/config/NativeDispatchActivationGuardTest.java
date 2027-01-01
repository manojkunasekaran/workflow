package com.app.core.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class NativeDispatchActivationGuardTest {
    @Test
    void defaultDisabledAndExplicitEnableFailsClosed() {
        var runner=new ApplicationContextRunner().withUserConfiguration(NativeDispatchActivationGuard.class);
        runner.run(context->assertThat(context).hasNotFailed());
        runner.withPropertyValues("workflow.native-dispatch.enabled=true").run(context->{
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseMessage(
                    "Native dispatch is unavailable until managed payload protection and durable migration are ready");
        });
    }
}
