import { fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { FormTriggerTab } from '../FormTriggerTab';
import { createDefaultFormTriggerConfig } from '../formTriggerDefaults';

vi.mock('@/features/forms/builder/FormSchemaBuilder', () => ({
    FormSchemaBuilder: () => null,
}));

const clipboard = (writeText: ReturnType<typeof vi.fn>) => {
    Object.defineProperty(navigator, 'clipboard', {
        configurable: true, value: { writeText },
    });
};

const originalClipboard = Object.getOwnPropertyDescriptor(navigator, 'clipboard');
afterEach(() => {
    if (originalClipboard) Object.defineProperty(navigator, 'clipboard', originalClipboard);
    else Reflect.deleteProperty(navigator, 'clipboard');
});

function setup() {
    render(<FormTriggerTab config={{ ...createDefaultFormTriggerConfig(), slug: 'contact' }} onChange={vi.fn()} />);
}

describe('Form link audiences', () => {
    it('distinguishes the public production link from the organization test link and copies only on request', async () => {
        const writeText = vi.fn().mockResolvedValue(undefined);
        clipboard(writeText);
        setup();
        expect(screen.getByRole('heading', { name: 'Production form · Public' })).toBeInTheDocument();
        expect(screen.getByRole('heading', { name: 'Test form · Organization only' })).toBeInTheDocument();
        expect(writeText).not.toHaveBeenCalled();
        fireEvent.click(screen.getByRole('button', { name: 'Copy organization test URL' }));
        expect(writeText).toHaveBeenCalledWith(`${window.location.origin}/f/contact?test=1`);
        expect(await screen.findByText('Organization test URL copied.')).toBeInTheDocument();
        fireEvent.click(screen.getByRole('button', { name: 'Copy public URL' }));
        expect(writeText).toHaveBeenCalledWith(`${window.location.origin}/f/contact`);
        expect(await screen.findByText('Public URL copied.')).toBeInTheDocument();
    });

    it('does not surface clipboard exceptions', async () => {
        clipboard(vi.fn().mockRejectedValue(new Error('private diagnostic')));
        setup();
        fireEvent.click(screen.getByRole('button', { name: 'Copy public URL' }));
        expect(await screen.findByText('Could not copy. Try again in a secure browser context.')).toBeInTheDocument();
        expect(screen.queryByText(/private diagnostic/)).not.toBeInTheDocument();
    });
});
