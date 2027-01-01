import { StrictMode } from 'react';
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useNavigate } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { fetchPublicForm, submitPublicForm } from '@/api/formPublicApi';
import type { FormPublicView, FormSubmitResponse } from '@/types/form';
import PublicFormPage from '../PublicFormPage';
import { navigateToPublicFormCompletion, resolvePublicFormRedirect } from '../lib/publicFormRedirect';

vi.mock('@/api/formPublicApi', async importOriginal => ({
    ...await importOriginal<typeof import('@/api/formPublicApi')>(),
    fetchPublicForm: vi.fn(),
    submitPublicForm: vi.fn(),
}));
vi.mock('../lib/publicFormRedirect', async importOriginal => ({
    ...await importOriginal<typeof import('../lib/publicFormRedirect')>(),
    navigateToPublicFormCompletion: vi.fn(),
}));

function deferred<T>() {
    let resolve!: (value: T) => void;
    let reject!: (reason: unknown) => void;
    const promise = new Promise<T>((success, failure) => { resolve = success; reject = failure; });
    return { promise, resolve, reject };
}

function landing(title: string, sessionToken: string): FormPublicView {
    return {
        phase: 'LANDING',
        workflowName: title,
        sessionToken,
        page: { title, fields: [], submitButtonLabel: 'Continue' },
    };
}

const complete = (redirectUrl = '/done'): FormPublicView => ({
    phase: 'COMPLETE', completionType: 'REDIRECT', redirectUrl,
});

function Navigation() {
    const navigate = useNavigate();
    return (
        <>
            <button onClick={() => navigate('/form/second')}>Second form</button>
            <button onClick={() => navigate('/form/first?test=1')}>First test mode</button>
        </>
    );
}

function app() {
    return (
        <MemoryRouter initialEntries={['/form/first']}>
            <Navigation />
            <Routes><Route path="/form/:slug" element={<PublicFormPage />} /></Routes>
        </MemoryRouter>
    );
}

describe('Public form identity and completion lifecycle', () => {
    beforeEach(() => { vi.resetAllMocks(); });

    it('discards completion from a superseded slug while the new form loads', async () => {
        const first = deferred<FormPublicView>();
        const second = deferred<FormPublicView>();
        vi.mocked(fetchPublicForm).mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise);
        render(app());
        await waitFor(() => expect(fetchPublicForm).toHaveBeenCalledWith('first', false));
        fireEvent.click(screen.getByText('Second form'));
        await waitFor(() => expect(fetchPublicForm).toHaveBeenCalledWith('second', false));
        await act(async () => first.resolve(complete('/old-done')));
        expect(navigateToPublicFormCompletion).not.toHaveBeenCalled();
        expect(screen.queryByText('Thank you')).not.toBeInTheDocument();
        await act(async () => second.resolve(landing('Second loaded', 'second-token')));
        expect(screen.getByRole('heading', { name: 'Second loaded' })).toBeInTheDocument();
    });

    it('clears displayed form/session immediately when test mode changes and submits only the new token', async () => {
        const testForm = deferred<FormPublicView>();
        vi.mocked(fetchPublicForm)
            .mockResolvedValueOnce(landing('Production form', 'production-token'))
            .mockReturnValueOnce(testForm.promise);
        vi.mocked(submitPublicForm).mockResolvedValue({ next: { phase: 'COMPLETE', completionType: 'MESSAGE' } });
        render(app());
        await screen.findByRole('heading', { name: 'Production form' });
        fireEvent.click(screen.getByText('First test mode'));
        expect(screen.queryByRole('heading', { name: 'Production form' })).not.toBeInTheDocument();
        expect(screen.queryByRole('button', { name: 'Continue' })).not.toBeInTheDocument();
        await act(async () => testForm.resolve(landing('Test form', 'test-token')));
        expect(screen.getByText('Test mode')).toBeInTheDocument();
        fireEvent.click(screen.getByRole('button', { name: 'Continue' }));
        await waitFor(() => expect(submitPublicForm).toHaveBeenCalledWith('first', true, {
            answers: {}, sessionToken: 'test-token',
        }));
        expect(await screen.findByRole('heading', { name: 'Thank you' })).toBeInTheDocument();
    });

    it('does not apply or redirect an in-flight submission after navigation to a different slug', async () => {
        const submit = deferred<FormSubmitResponse>();
        vi.mocked(fetchPublicForm)
            .mockResolvedValueOnce(landing('First ready', 'first-token'))
            .mockResolvedValueOnce(landing('Second ready', 'second-token'));
        vi.mocked(submitPublicForm).mockReturnValueOnce(submit.promise);
        render(app());
        await screen.findByRole('heading', { name: 'First ready' });
        fireEvent.click(screen.getByRole('button', { name: 'Continue' }));
        await waitFor(() => expect(submitPublicForm).toHaveBeenCalledWith('first', false, {
            answers: {}, sessionToken: 'first-token',
        }));
        fireEvent.click(screen.getByText('Second form'));
        await screen.findByRole('heading', { name: 'Second ready' });
        await act(async () => submit.resolve({ next: complete('/old-submit') }));
        expect(navigateToPublicFormCompletion).not.toHaveBeenCalled();
        expect(screen.getByRole('heading', { name: 'Second ready' })).toBeInTheDocument();
    });

    it('ignores a rejected load from a superseded route', async () => {
        const first = deferred<FormPublicView>();
        vi.mocked(fetchPublicForm)
            .mockReturnValueOnce(first.promise)
            .mockResolvedValueOnce(landing('Second ready', 'second-token'));
        render(app());
        await waitFor(() => expect(fetchPublicForm).toHaveBeenCalledWith('first', false));
        fireEvent.click(screen.getByText('Second form'));
        await screen.findByRole('heading', { name: 'Second ready' });
        await act(async () => first.reject(new Error('Old request failed')));
        expect(screen.queryByText('Old request failed')).not.toBeInTheDocument();
        expect(screen.getByRole('heading', { name: 'Second ready' })).toBeInTheDocument();
    });

    it('ignores a rejected submission from a superseded route', async () => {
        const submit = deferred<FormSubmitResponse>();
        vi.mocked(fetchPublicForm)
            .mockResolvedValueOnce(landing('First ready', 'first-token'))
            .mockResolvedValueOnce(landing('Second ready', 'second-token'));
        vi.mocked(submitPublicForm).mockReturnValueOnce(submit.promise);
        render(app());
        await screen.findByRole('heading', { name: 'First ready' });
        fireEvent.click(screen.getByRole('button', { name: 'Continue' }));
        await waitFor(() => expect(submitPublicForm).toHaveBeenCalledTimes(1));
        fireEvent.click(screen.getByText('Second form'));
        await screen.findByRole('heading', { name: 'Second ready' });
        await act(async () => submit.reject(new Error('Old submit failed')));
        expect(screen.queryByText('Old submit failed')).not.toBeInTheDocument();
        expect(navigateToPublicFormCompletion).not.toHaveBeenCalled();
    });

    it('blocks duplicate interaction while submitting and reports current failure for retry', async () => {
        const submit = deferred<FormSubmitResponse>();
        vi.mocked(fetchPublicForm).mockResolvedValue(landing('Current ready', 'current-token'));
        vi.mocked(submitPublicForm).mockReturnValueOnce(submit.promise);
        render(app());
        await screen.findByRole('heading', { name: 'Current ready' });
        fireEvent.click(screen.getByRole('button', { name: 'Continue' }));
        const pending = screen.getByRole('button', { name: 'Submitting…' });
        expect(pending).toBeDisabled();
        fireEvent.click(pending);
        expect(submitPublicForm).toHaveBeenCalledTimes(1);
        await act(async () => submit.reject(new Error('private diagnostic: token=secret')));
        expect(screen.getByRole('alert')).toHaveTextContent('We could not confirm your submission. Check with the form owner before trying again.');
        expect(screen.queryByText(/private diagnostic/)).not.toBeInTheDocument();
        expect(screen.getByRole('button', { name: 'Continue' })).toBeEnabled();
        expect(navigateToPublicFormCompletion).not.toHaveBeenCalled();
    });

    it('announces loading and hides untrusted current load diagnostics', async () => {
        const first = deferred<FormPublicView>();
        vi.mocked(fetchPublicForm).mockReturnValue(first.promise);
        render(app());
        expect(screen.getByRole('status', { name: 'Loading form' })).toBeInTheDocument();
        await act(async () => first.reject(new Error('private diagnostic: secret tenant data')));
        expect(screen.getByRole('alert')).toHaveTextContent('Unable to load this form right now. Please try again later.');
        expect(screen.queryByText(/private diagnostic/)).not.toBeInTheDocument();
    });

    it('navigates once after a current submission commits COMPLETE', async () => {
        vi.mocked(fetchPublicForm).mockResolvedValue(landing('Submit here', 'current-token'));
        vi.mocked(submitPublicForm).mockResolvedValue({ next: complete('/current-done') });
        render(app());
        await screen.findByRole('heading', { name: 'Submit here' });
        fireEvent.click(screen.getByRole('button', { name: 'Continue' }));
        expect(await screen.findByRole('heading', { name: 'Thank you' })).toBeInTheDocument();
        await waitFor(() => expect(navigateToPublicFormCompletion).toHaveBeenCalledTimes(1));
        expect(navigateToPublicFormCompletion).toHaveBeenCalledWith('/current-done');
    });

    it('only navigates once for a completed load under Strict Mode', async () => {
        vi.mocked(fetchPublicForm).mockResolvedValue(complete('/done'));
        render(<StrictMode>{app()}</StrictMode>);
        expect(await screen.findByRole('heading', { name: 'Thank you' })).toBeInTheDocument();
        await waitFor(() => expect(navigateToPublicFormCompletion).toHaveBeenCalledTimes(1));
        expect(navigateToPublicFormCompletion).toHaveBeenCalledWith('/done');
    });
});

describe('Public form completion destination policy', () => {
    const base = 'https://example.invalid/form/first';
    it.each([
        ['/done', 'https://example.invalid/done'],
        ['../done', 'https://example.invalid/done'],
        ['https://configured.invalid/done', 'https://configured.invalid/done'],
        ['http://configured.invalid/done', 'http://configured.invalid/done'],
    ])('preserves permitted destination %s', (input, expected) => {
        expect(resolvePublicFormRedirect(input, base)).toBe(expected);
    });
    it.each([
        'javascript:alert(1)', 'data:text/html,hello', 'file:///tmp/a', 'https://user:pass@configured.invalid/done',
        '//implicit.invalid/done', ' https://configured.invalid/done', 'https:////configured.invalid/done',
        'https:configured.invalid/done', 'https://configured.invalid/a\nb', '\\\\implicit.invalid/done',
    ])('blocks unsafe or ambiguous destination %s', input => {
        expect(resolvePublicFormRedirect(input, base)).toBeNull();
    });
});
