package com.app.api.service.mcp;

import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.app.api.config.McpStreamableHttpConfig;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;

class McpStreamableServerServiceTest {

    @Test
    void lifecycleHasNoInboundTransportOrSdkRegistrationDependencies() {
        try (var context = new AnnotationConfigApplicationContext(
                McpStreamableServerService.class, McpStreamableHttpConfig.class)) {
            var service = context.getBean(McpStreamableServerService.class);
            service.onApplicationReady();
            service.refreshTools();
            service.shutdown();

            assertEquals(Set.of("mcpMaintenanceServlet"),
                    context.getBeansOfType(ServletRegistrationBean.class).keySet());
            var maintenance = context.getBean("mcpMaintenanceServlet", ServletRegistrationBean.class);
            assertEquals(Set.of("/mcp", "/mcp/*"), Set.copyOf(maintenance.getUrlMappings()));
            assertTrue(context.getBeansOfType(HttpServletStreamableServerTransportProvider.class).isEmpty());
        }
    }
}
