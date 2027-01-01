import { Shuffle } from 'lucide-react';
import { defineTaskPlugin } from '../pluginTypes';
import { CHECKSUM_ALGORITHM_ERROR, isSupportedChecksumAlgorithm, TRANSFORM_OPERATIONS } from './shared';
import { formatPrimitive, recordFromUnknown } from '@/features/executions/lib/executionSummaryUtils';

export const dataTransformTaskPlugin = defineTaskPlugin({
    type: 'DATA_TRANSFORM',
    label: 'Data Transform',
    icon: Shuffle,
    accentColor: '#7c3aed',
    defaultTaskId: 'transform_task',
    fields: [
        {
            key: 'operation',
            label: 'Operation',
            type: 'select',
            defaultValue: 'JSON_EXTRACT',
            options: TRANSFORM_OPERATIONS,
        },
        {
            key: 'inputData',
            label: 'Input data',
            type: 'text',
            mono: true,
            placeholder: '{{$tasks.previous_task.body}}',
        },
        {
            key: 'expression',
            label: 'Expression',
            type: 'textarea',
            mono: true,
            rows: 4,
            placeholder: '$.users[?(@.active==true)].email',
        },
    ],
    validate(params, _context, errors) {
        if (params.operation === 'CALCULATE_HASH' && !isSupportedChecksumAlgorithm(params.expression)) {
            errors.expression = CHECKSUM_ALGORITHM_ERROR;
        }
    },
    preview(params) {
        return { primary: String(params.operation ?? 'JSON_EXTRACT').replace(/_/g, ' ') };
    },
    executionSummary({ parameters, executionData, errorMessage }) {
        const data = recordFromUnknown(executionData);
        const operation = formatPrimitive(data?.operation ?? parameters.operation);
        const result = formatPrimitive(data?.result);
        const error = formatPrimitive(data?.error ?? errorMessage);
        const hasError = Boolean(data?.error ?? errorMessage);
        return {
            lines: [
                { label: 'Operation', value: operation },
                { label: 'Expression', value: formatPrimitive(data?.expression ?? parameters.expression) },
                {
                    label: 'Result',
                    value: result,
                    tone: hasError ? 'default' : result !== '—' ? 'success' : 'default',
                },
                {
                    label: 'Error',
                    value: error,
                    tone: hasError ? 'danger' : 'default',
                },
            ],
        };
    },
});

