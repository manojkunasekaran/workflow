export const HTTP_METHODS = ['GET', 'POST', 'PUT', 'DELETE'].map((method) => ({
    label: method,
    value: method,
}));

export const TRANSFORM_OPERATIONS = [
    'JSON_EXTRACT',
    'ARRAY_MAP',
    'OBJECT_MERGE',
    'JSON_PARSE',
    'JSON_STRINGIFY',
    'ARRAY_FILTER',
    'ARRAY_FLATTEN',
    'DATE_FORMAT',
    'XML_TO_JSON',
    'STRING_REPLACE',
    'CALCULATE_HASH',
].map((op) => ({
    label: op.replace(/_/g, ' '),
    value: op,
    ...(op === 'CALCULATE_HASH' ? {
        description: 'Only SHA-256 is supported. This checksum is not a password hashing or signature API.',
    } : {}),
}));

export const JOIN_FAILURE_STRATEGIES = [
    {
        label: 'Fail fast',
        value: 'FAIL_FAST',
        description: 'Fail the workflow as soon as any branch fails (default).',
    },
    {
        label: 'Wait for all',
        value: 'WAIT_FOR_ALL',
        description: 'Wait for every branch to finish; succeed if at least one branch succeeded.',
    },
    {
        label: 'Require all',
        value: 'REQUIRE_ALL',
        description: 'All branches must succeed for the workflow to continue.',
    },
] as const;

export const CHECKSUM_ALGORITHM_ERROR = 'CALCULATE_HASH supports only SHA-256. Select SHA-256 in the task configuration.';

/** Mirror the Java trim/case-insensitive SHA-256 contract without silently changing saved values. */
export function isSupportedChecksumAlgorithm(value: unknown): boolean {
    if (value == null) return true;
    if (typeof value !== 'string') return false;
    let start = 0;
    let end = value.length;
    while (start < end && value.charCodeAt(start) <= 32) start += 1;
    while (end > start && value.charCodeAt(end - 1) <= 32) end -= 1;
    const normalized = value.slice(start, end).toUpperCase();
    return normalized === '' || normalized === 'SHA-256';
}
