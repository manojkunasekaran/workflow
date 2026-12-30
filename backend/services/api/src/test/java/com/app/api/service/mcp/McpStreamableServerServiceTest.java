package com.app.api.service.mcp;

import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.app.api.config.McpStreamableHttpConfig;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;

import static org.junit.jupiter.api.Assertions.assertTrue;

class McpStreamableServerServiceTest {

    @Test
    void lifecycleHasNoInboundTransportOrSdkRegistrationDependencies() {
        try (var context = new AnnotationConfigApplicationContext(
                McpStreamableServerService.class, McpStreamableHttpConfig.class)) {
            var service = context.getBean(McpStreamableServerService.class);
            service.onApplicationReady();
            service.refreshTools();
            service.shutdown();

            assertTrue(context.getBeansOfType(ServletRegistrationBean.class).isEmpty());
            assertTrue(context.getBeansOfType(HttpServletStreamableServerTransportProvider.class).isEmpty());
        }
    }
}
