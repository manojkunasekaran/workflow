import { render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { dataTransformTaskPlugin } from '@/features/workflow-studio/task-type-schema/plugins/dataTransformTaskPlugin';
import { TaskFieldRenderer } from '../TaskFieldRenderer';

describe('Data transform checksum guidance', () => {
    it('warns on selected calculate hash for legacy MD5 without changing saved configuration', () => {
        const field = dataTransformTaskPlugin.fields.find((item) => item.key === 'operation');
        if (!field) throw new Error('Missing operation schema');
        const onChange = vi.fn();
        const parameters = { operation: 'CALCULATE_HASH', expression: 'MD5' };
        const { rerender } = render(<TaskFieldRenderer field={field} parameters={parameters} onChange={onChange} />);
        expect(screen.getByText(/SHA-256 is the default.*MD5 is a legacy checksum only/)).toBeInTheDocument();
        expect(screen.getByText(/do not use it for passwords, signatures, authentication, or security-sensitive integrity checks/)).toBeInTheDocument();
        expect(onChange).not.toHaveBeenCalled();
        expect(parameters.expression).toBe('MD5');
        rerender(<TaskFieldRenderer field={field} parameters={{ operation: 'JSON_EXTRACT' }} onChange={onChange} />);
        expect(screen.queryByText(/MD5 is a legacy checksum only/)).not.toBeInTheDocument();
        expect(onChange).not.toHaveBeenCalled();
    });
});
