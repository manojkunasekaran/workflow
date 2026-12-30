package com.app.core.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.AuditorAware;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class CoreAuditorConfigTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CoreAuditorConfig.class));

    @Test
    void coreAuditorAware_registersFallbackReturningEmpty() {
        contextRunner.run(context -> {
            assertThat(context).hasSingleBean(AuditorAware.class);
            @SuppressWarnings("unchecked")
            AuditorAware<String> auditorAware = context.getBean(AuditorAware.class);
            assertThat(auditorAware.getCurrentAuditor()).isEmpty();
        });
    }

    @Test
    void coreAuditorAware_backsOffWhenCustomAuditorAwareExists() {
        contextRunner
                .withUserConfiguration(CustomAuditorConfiguration.class)
                .run(context -> {
                    assertThat(context).hasSingleBean(AuditorAware.class);
                    @SuppressWarnings("unchecked")
                    AuditorAware<String> auditorAware = context.getBean(AuditorAware.class);
                    assertThat(auditorAware.getCurrentAuditor()).contains("custom-user");
                });
    }

    @Test
    void coreAuditorConfig_isRegisteredInAutoConfigurationImports() {
        ImportCandidates candidates = ImportCandidates.load(
                AutoConfiguration.class,
                CoreAuditorConfig.class.getClassLoader());
        assertThat(candidates).contains(CoreAuditorConfig.class.getName());
    }

    @Configuration
    static class CustomAuditorConfiguration {
        @Bean
        AuditorAware<String> customAuditorAware() {
            return () -> Optional.of("custom-user");
        }
    }
}
