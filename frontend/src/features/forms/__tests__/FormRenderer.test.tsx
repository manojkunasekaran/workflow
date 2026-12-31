import { describe, expect, it, vi } from 'vitest';
import { render, screen, fireEvent, act } from '@testing-library/react';
import { FormRenderer } from '@/features/forms/FormRenderer';
import type { FormPageDefinition } from '@/types/form';

describe('FormRenderer Component', () => {
    const mockPage: FormPageDefinition = {
        title: 'Customer Survey',
        submitButtonLabel: 'Complete Survey',
        fields: [
            {
                key: 'username',
                type: 'TEXT',
                label: 'Username',
                required: true,
                placeholder: 'Enter your username',
            },
            {
                key: 'comments',
                type: 'TEXTAREA',
                label: 'Comments',
                placeholder: 'Write feedback...',
            },
            {
                key: 'newsletter',
                type: 'CHECKBOX',
                label: 'Subscribe to newsletter',
            },
        ],
    };

    it('renders page title and fields correctly', () => {
        const onSubmit = vi.fn();
        render(<FormRenderer page={mockPage} onSubmit={onSubmit} />);

        expect(screen.getByText('Customer Survey')).toBeDefined();
        expect(screen.getByText('Username')).toBeDefined();
        expect(screen.getByPlaceholderText('Enter your username')).toBeDefined();
        expect(screen.getByPlaceholderText('Write feedback...')).toBeDefined();
        expect(screen.getByLabelText('Subscribe to newsletter')).toBeDefined();
        expect(screen.getByRole('button', { name: 'Complete Survey' })).toBeDefined();
    }, 10000);

    it('validates required fields before submitting', async () => {
        const onSubmit = vi.fn();
        render(<FormRenderer page={mockPage} onSubmit={onSubmit} />);

        const submitBtn = screen.getByRole('button', { name: 'Complete Survey' });
        await act(async () => {
            fireEvent.click(submitBtn);
        });

        expect(onSubmit).not.toHaveBeenCalled();
        expect(screen.getByText(/Username is required/i)).toBeDefined();
    }, 10000);

    it('calls onSubmit with answers when valid', async () => {
        const onSubmit = vi.fn();
        render(<FormRenderer page={mockPage} onSubmit={onSubmit} />);

        const usernameInput = screen.getByPlaceholderText('Enter your username');
        await act(async () => {
            fireEvent.change(usernameInput, { target: { value: 'alice_smith' } });
        });

        const submitBtn = screen.getByRole('button', { name: 'Complete Survey' });
        await act(async () => {
            fireEvent.click(submitBtn);
        });

        expect(onSubmit).toHaveBeenCalledWith(
            expect.objectContaining({ username: 'alice_smith' }),
        );
    }, 10000);

    it('renders in GRID layout mode without errors', () => {
        const onSubmit = vi.fn();
        const gridPage: FormPageDefinition = {
            ...mockPage,
            layoutMode: 'GRID',
        };
        const { container } = render(<FormRenderer page={gridPage} onSubmit={onSubmit} />);

        expect(container.querySelector('.react-grid-layout')).toBeDefined();
    }, 10000);
    it('renders approved rich description formatting and safe links', () => {
        const descriptionHtml = `<h2>Details</h2><p><strong>Important</strong> and <em>optional</em></p>
            <ul><li>First item</li></ul><blockquote>Example quote</blockquote><code>ABC</code>
            <a href="https://configured.invalid/privacy" title="Policy">Policy</a>
            <a href="/help">Local help</a><a href="mailto:team@example.invalid">Contact</a>
            <a href="tel:+123456789">Call</a>`;
        render(<FormRenderer page={{ ...mockPage, descriptionHtml }} onSubmit={vi.fn()} />);
        expect(screen.getByRole('heading', { name: 'Details' })).toBeInTheDocument();
        expect(screen.getByText('Important').tagName).toBe('STRONG');
        expect(screen.getByText('optional').tagName).toBe('EM');
        expect(screen.getByText('First item').tagName).toBe('LI');
        expect(screen.getByText('Example quote').tagName).toBe('BLOCKQUOTE');
        expect(screen.getByRole('link', { name: 'Policy' })).toHaveAttribute('href', 'https://configured.invalid/privacy');
        expect(screen.getByRole('link', { name: 'Local help' })).toHaveAttribute('href', '/help');
        expect(screen.getByRole('link', { name: 'Contact' })).toHaveAttribute('href', 'mailto:team@example.invalid');
        expect(screen.getByRole('link', { name: 'Call' })).toHaveAttribute('href', 'tel:+123456789');
    });

    it('strips active description markup, executable URLs, and attributes in the actual rendered DOM', () => {
        const descriptionHtml = `<p onclick="window.bad=1" style="position:fixed" id="clobber">Readable text<script>window.bad=1</script></p>
            <img src="https://fixture.invalid/pixel" onerror="window.bad=1">
            <svg onload="window.bad=1"><a xlink:href="javascript:alert(1)">SVG link</a></svg>
            <iframe src="https://fixture.invalid/frame"></iframe><form action="https://fixture.invalid"><input name="secret"></form>
            <a href="javascript:alert(1)" onmouseover="window.bad=1">bad script link</a>
            <a href="java&#x09;script:alert(1)">obfuscated link</a><a href="data:text/html,abc">bad data link</a>
            <a href="//fixture.invalid/path">implicit link</a><a href="https://user:pass@fixture.invalid">credential link</a>
            <a href="https://configured.invalid/help" target="_blank" onclick="window.bad=1">Safe help</a>`;
        const { container } = render(<FormRenderer page={{ ...mockPage, descriptionHtml }} onSubmit={vi.fn()} />);
        const description = container.querySelector('.prose');
        expect(description).not.toBeNull();
        expect(description?.querySelector('script, img, svg, iframe, form, input, [onclick], [onerror], [onmouseover], [onload], [style], [id], [target]')).toBeNull();
        expect(screen.getByText('Readable text')).toBeInTheDocument();
        for (const title of ['bad script link', 'obfuscated link', 'bad data link', 'implicit link', 'credential link']) {
            expect(screen.getByText(title, { selector: 'a' })).not.toHaveAttribute('href');
        }
        expect(screen.getByRole('link', { name: 'Safe help' })).toHaveAttribute('href', 'https://configured.invalid/help');
    });

    it('resanitizes changed page descriptions rather than retaining prior HTML', () => {
        const onSubmit = vi.fn();
        const { rerender } = render(<FormRenderer page={{ ...mockPage, descriptionHtml: '<p>First description</p>' }} onSubmit={onSubmit} />);
        expect(screen.getByText('First description')).toBeInTheDocument();
        rerender(<FormRenderer page={{ ...mockPage, descriptionHtml: '<p onload="window.bad=1">Second description</p>' }} onSubmit={onSubmit} />);
        expect(screen.queryByText('First description')).not.toBeInTheDocument();
        expect(screen.getByText('Second description')).not.toHaveAttribute('onload');
    });

});

