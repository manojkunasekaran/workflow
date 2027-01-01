import axios from 'axios';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { API_BASE_URL } from '@/api/config';
import { executionApi } from '@/api/executionApi';
import { workflowApi } from '@/api/workflowApi';

vi.mock('axios', () => ({ default: { get: vi.fn() } }));

describe('Execution history read options', () => {
    beforeEach(() => {
        vi.clearAllMocks();
        vi.mocked(axios.get).mockResolvedValue({ data: {
            content: [], totalElements: 0, totalPages: 0, number: 0, size: 30,
        } });
    });

    it('forwards the cancellation signal and bounded client deadline with the actual page/sort parameters', async () => {
        const signal = new AbortController().signal;
        const params = { page: 0, size: 30, sort: 'startTime,desc' };
        await executionApi.getPage(params, { signal, timeout: 15_000 });
        expect(axios.get).toHaveBeenCalledExactlyOnceWith(`${API_BASE_URL}/executions`, {
            params, signal, timeout: 15_000,
        });
    });

    it('forwards the same scoped read options to draft and exact published version endpoints without changing other callers', async () => {
        const options = { signal: new AbortController().signal, timeout: 15_000 };
        await workflowApi.getById('wf-1', options);
        await workflowApi.getVersion('wf-1', 7, options);
        await workflowApi.getById('wf-1');
        await workflowApi.getVersion('wf-1', 7);
        expect(axios.get).toHaveBeenNthCalledWith(1, `${API_BASE_URL}/workflows/wf-1`, options);
        expect(axios.get).toHaveBeenNthCalledWith(2, `${API_BASE_URL}/workflows/wf-1/versions/7`, options);
        expect(axios.get).toHaveBeenNthCalledWith(3, `${API_BASE_URL}/workflows/wf-1`);
        expect(axios.get).toHaveBeenNthCalledWith(4, `${API_BASE_URL}/workflows/wf-1/versions/7`);
    });
});
