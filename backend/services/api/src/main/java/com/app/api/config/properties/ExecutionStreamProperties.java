package com.app.api.config.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/** Per-API-process limits for authorized browser execution streams. */
@Data
@Configuration
@ConfigurationProperties(prefix = "workflow.api.execution-stream")
public class ExecutionStreamProperties {
    private int maxOpen = 512;
    private int maxPerExecution = 16;
    /** Limit after the internal subscriber's existing String decode; not a Redis bytes limit. */
    private int maxEventChars = 8192;
    /** Includes the initial snapshot. Bounds MVC early-send buffering as well. */
    private int maxEventsPerSubscription = 512;
    private Duration lifetime = Duration.ofMinutes(5);
    private int deliveryWorkers = 8;
    private int deliveryQueueCapacity = 256;
}
