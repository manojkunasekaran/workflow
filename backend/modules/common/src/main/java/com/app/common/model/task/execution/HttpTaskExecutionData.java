package com.app.common.model.task.execution;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import com.app.common.model.task.TaskType;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * Captures a projection of HTTP execution details for diagnostics.
 * Raw request URLs, bodies and credential headers are not audit metadata; response
 * data remains workflow data subject to execution-data access and retention policy.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class HttpTaskExecutionData implements TaskExecutionData {

    private HttpRequestDetails request;
    private HttpResponseDetails response;

    @Override
    public String getTaskType() {
        return TaskType.HTTP_TASK.name();
    }

    /**
     * Projection from diagnostics only. HTTP executors provide the workflow output
     * separately; persisted WorkflowExecution.taskOutputs is authoritative on resume.
     */
    @Override
    public Map<String, Object> toOutputMap() {
        Map<String, Object> output = new HashMap<>();
        if (response != null) {
            output.put("statusCode", response.getStatusCode());
            output.put("headers", response.getHeaders());
            output.put("body", response.getBody());
        }
        return output;
    }

    /**
     * Safe metadata describing the HTTP request that was sent
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class HttpRequestDetails {
        private String url;
        private String method;
        private Map<String, String> headers;
        private Object body;
        private Instant timestamp;
    }

    /**
     * Response metadata and workflow data
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class HttpResponseDetails {
        private Integer statusCode;
        private String statusText;
        private Map<String, String> headers;
        private Object body;
        private Instant timestamp;
    }
}
