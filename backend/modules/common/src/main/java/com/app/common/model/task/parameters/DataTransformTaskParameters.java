package com.app.common.model.task.parameters;

import lombok.Data;

/**
 * Parameters for the native DATA_TRANSFORM utility task execution.
 */
@Data
public class DataTransformTaskParameters implements TaskParameters {

    /**
     * The utility operation to perform.
     * Default: JSON_EXTRACT (Extract data via JSONPath)
     */
    private TransformOperation operation = TransformOperation.JSON_EXTRACT;

    /**
     * The source data payload to perform the transformation on.
     * Often an expression like {{$tasks.fetch_users.body}}
     */
    private Object inputData;

    /**
     * Operation-specific expression, such as a JSONPath extraction query.
     * CALCULATE_HASH permits only SHA-256 (missing/blank uses SHA-256).
     */
    private String expression;
}
