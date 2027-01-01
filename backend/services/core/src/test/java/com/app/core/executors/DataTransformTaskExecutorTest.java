package com.app.core.executors;

import com.app.common.entity.WorkflowExecution;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.execution.TaskExecutionResult;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import com.app.common.model.task.parameters.TransformOperation;
import com.app.common.model.task.parameters.HttpTaskParameters;
import com.app.core.model.ExecutionContext;
import com.app.core.service.VariableResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DataTransformTaskExecutorTest {

    @Mock
    private VariableResolver variableResolver;

    private DataTransformTaskExecutor executor;
    private WorkflowTask task;
    private ExecutionContext context;

    @BeforeEach
    void setUp() {
        executor = new DataTransformTaskExecutor(variableResolver, new ObjectMapper());

        DataTransformTaskParameters params = new DataTransformTaskParameters();
        params.setOperation(TransformOperation.JSON_EXTRACT);
        params.setInputData("{{$input.body}}");
        params.setExpression("$.name");

        task = new WorkflowTask();
        task.setTaskId("transform_1");
        task.setType(TaskType.DATA_TRANSFORM);
        task.setParameters(params);

        context = ExecutionContext.builder().build();
    }

    @Test
    void execute_jsonExtractReturnsResult() {
        when(variableResolver.resolveValue(eq("{{$input.body}}"), eq(context)))
                .thenReturn(Map.of("name", "Alice"));

        TaskExecutionResult result = executor.execute(task, new WorkflowExecution(), context);

        assertEquals(TaskExecutionResult.Status.COMPLETED, result.getStatus());
        assertEquals("Alice", result.getOutput().get("result"));
    }

    @Test
    void execute_hashRejectsLegacyAndUnknownBeforeAnyInputResolution() {
        var params=(DataTransformTaskParameters)task.getParameters();
        params.setOperation(TransformOperation.CALCULATE_HASH);
        for(String algorithm:java.util.List.of("MD5"," SHA-1 ","secret-untrusted-algorithm")) {
            params.setExpression(algorithm);
            var result=executor.execute(task,new WorkflowExecution(),context);
            assertEquals(TaskExecutionResult.Status.FAILED,result.getStatus());
            assertEquals(com.app.common.util.DataTransformUtils.HASH_ALGORITHM_ERROR,result.getErrorMessage());
            assertFalse(result.getErrorMessage().contains(algorithm));
            assertFalse(result.getExecutionData().toString().contains(algorithm));
        }
        verifyNoInteractions(variableResolver);
    }

    @Test
    void execute_hashNullInputFailsRatherThanSuccessfulSkip() {
        var params=(DataTransformTaskParameters)task.getParameters();
        params.setOperation(TransformOperation.CALCULATE_HASH);
        params.setExpression(null);
        when(variableResolver.resolveValue(eq("{{$input.body}}"),eq(context))).thenReturn(null);
        var result=executor.execute(task,new WorkflowExecution(),context);
        assertEquals(TaskExecutionResult.Status.FAILED,result.getStatus());
        assertEquals("Input data for CALCULATE_HASH must be a String.",result.getErrorMessage());
    }

    @Test
    void execute_hashUsesSha256AndCanonicalAlgorithmMetadata() {
        var params=(DataTransformTaskParameters)task.getParameters();
        params.setOperation(TransformOperation.CALCULATE_HASH);
        params.setExpression(" sha-256 ");
        when(variableResolver.resolveValue(eq("{{$input.body}}"),eq(context))).thenReturn("abc");
        var result=executor.execute(task,new WorkflowExecution(),context);
        assertEquals(TaskExecutionResult.Status.COMPLETED,result.getStatus());
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",result.getOutput().get("result"));
        var metadata=(com.app.common.model.task.execution.DataTransformExecutionData)result.getExecutionData();
        assertEquals("SHA-256",metadata.getExpression());
    }

    @Test
    void execute_hashResolutionFailureDoesNotExposeExceptions() {
        var params=(DataTransformTaskParameters)task.getParameters();
        params.setOperation(TransformOperation.CALCULATE_HASH);
        params.setExpression("SHA-256");
        when(variableResolver.resolveValue(eq("{{$input.body}}"),eq(context)))
                .thenThrow(new IllegalStateException("secret-input"));
        var result=executor.execute(task,new WorkflowExecution(),context);
        assertEquals(TaskExecutionResult.Status.FAILED,result.getStatus());
        assertEquals("CALCULATE_HASH input could not be resolved.",result.getErrorMessage());
        assertFalse(result.getExecutionData().toString().contains("secret-input"));
    }

    @Test
    void execute_invalidParametersReturnsFailed() {
        task.setParameters(new HttpTaskParameters());

        TaskExecutionResult result = executor.execute(task, new WorkflowExecution(), context);

        assertEquals(TaskExecutionResult.Status.FAILED, result.getStatus());
        assertTrue(result.getErrorMessage().contains("Invalid parameters"));
    }
}
