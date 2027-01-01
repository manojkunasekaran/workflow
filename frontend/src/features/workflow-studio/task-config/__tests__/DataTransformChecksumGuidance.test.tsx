import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { dataTransformTaskPlugin } from '@/features/workflow-studio/task-type-schema/plugins/dataTransformTaskPlugin';
import { validateTaskParameters } from '@/features/workflow-studio/task-type-schema/utils';
import { CHECKSUM_ALGORITHM_ERROR } from '@/features/workflow-studio/task-type-schema/plugins/shared';
import { TaskFieldRenderer } from '../TaskFieldRenderer';

function expressionField() {
    const field = dataTransformTaskPlugin.fields.find((item) => item.key === 'expression');
    if (!field) throw new Error('Missing expression schema');
    return field;
}

describe('Data transform checksum policy', () => {
    it('does not silently repair an invalid legacy algorithm, but offers explicit SHA-256 remediation', () => {
        const onChange = vi.fn();
        const parameters = { operation: 'CALCULATE_HASH', expression: 'MD5' };
        render(<TaskFieldRenderer field={expressionField()} parameters={parameters} onChange={onChange} />);
        expect(screen.getByRole('combobox', { name: 'Hash algorithm' })).toBeInTheDocument();
        expect(screen.getByRole('alert')).toHaveTextContent(CHECKSUM_ALGORITHM_ERROR);
        expect(onChange).not.toHaveBeenCalled();
        expect(parameters.expression).toBe('MD5');
        fireEvent.click(screen.getByRole('button', { name: 'Use SHA-256' }));
        expect(onChange).toHaveBeenCalledWith({ operation: 'CALCULATE_HASH', expression: 'SHA-256' });
        expect(parameters.expression).toBe('MD5');
    });

    it('accepts blank/default and canonical or case-insensitive SHA-256, rejects other explicit algorithms', () => {
        for (const expression of [undefined, null, '', ' ', 'SHA-256', ' sha-256 ']) {
            expect(validateTaskParameters(dataTransformTaskPlugin, { operation: 'CALCULATE_HASH', expression }).valid).toBe(true);
        }
        for (const expression of ['MD5', 'SHA-1', 'unknown-secret', 42]) {
            const result = validateTaskParameters(dataTransformTaskPlugin, { operation: 'CALCULATE_HASH', expression });
            expect(result).toEqual({ valid: false, errors: { expression: CHECKSUM_ALGORITHM_ERROR } });
        }
    });

    it('displays default SHA-256, does not alter other operation expression fields, and hides unsafe read-only values', () => {
        const onChange = vi.fn();
        const field = expressionField();
        const { rerender } = render(<TaskFieldRenderer field={field} parameters={{ operation: 'CALCULATE_HASH' }} onChange={onChange} />);
        expect(screen.getByRole('combobox', { name: 'Hash algorithm' })).toHaveTextContent('SHA-256');
        expect(screen.queryByRole('alert')).not.toBeInTheDocument();
        rerender(<TaskFieldRenderer field={field} parameters={{ operation: 'JSON_EXTRACT', expression: '$.value' }} onChange={onChange} />);
        expect(screen.queryByRole('combobox', { name: 'Hash algorithm' })).not.toBeInTheDocument();
        expect(screen.getByDisplayValue('$.value')).toBeInTheDocument();
        rerender(<TaskFieldRenderer field={field} parameters={{ operation: 'CALCULATE_HASH', expression: 'untrusted-secret' }} onChange={onChange} readOnly />);
        expect(screen.getByText('Unsupported algorithm')).toBeInTheDocument();
        expect(screen.queryByText('untrusted-secret')).not.toBeInTheDocument();
        expect(screen.queryByRole('button', { name: 'Use SHA-256' })).not.toBeInTheDocument();
        expect(onChange).not.toHaveBeenCalled();
    });
});
