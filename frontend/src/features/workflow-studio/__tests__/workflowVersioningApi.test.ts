// Should read the rules before creating/updating the test files
import { describe, it, expect, vi, beforeEach } from 'vitest';
import axios from 'axios';
import { workflowApi } from '@/api/workflowApi';
import { workflowAuditApi } from '@/api/workflowAuditApi';
import { API_BASE_URL } from '@/api/config';

vi.mock('axios');
const mockedAxios = vi.mocked(axios, true);

describe('workflowApi versioning & workflowAuditApi', () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    describe('workflowApi lifecycle & version methods', () => {
        it('[Happy] publish trims changeNote and posts to /workflows/:id/publish', async () => {
            const payload = {
                workflow: { id: 'wf-1', name: 'Flow', tasks: [], status: 'PUBLISHED', publishedVersion: 1 },
                version: { id: 'v1', workflowDefinitionId: 'wf-1', version: 1, snapshotType: 'PUBLISHED', name: 'Flow', taskCount: 0, publishedAt: '2026-12-24T00:00:00Z', tasks: [] },
            };
            mockedAxios.post.mockResolvedValueOnce({ data: payload });

            const result = await workflowApi.publish('wf-1', '  Initial release  ');

            expect(mockedAxios.post).toHaveBeenCalledWith(
                `${API_BASE_URL}/workflows/wf-1/publish`,
                { changeNote: 'Initial release' },
            );
            expect(result.version.version).toBe(1);
        });

        it('[Happy] publish sends empty object when changeNote is whitespace or omitted', async () => {
            mockedAxios.post.mockResolvedValueOnce({ data: { workflow: { id: 'wf-1', name: 'F', tasks: [] }, version: {} } });

            await workflowApi.publish('wf-1', '   ');

            expect(mockedAxios.post).toHaveBeenCalledWith(
                `${API_BASE_URL}/workflows/wf-1/publish`,
                {},
            );
        });

        it('[Happy] unpublish posts optional trimmed note to /workflows/:id/unpublish', async () => {
            const workflow = { id: 'wf-1', name: 'Flow', tasks: [], status: 'DRAFT', publishedVersion: null };
            mockedAxios.post.mockResolvedValueOnce({ data: workflow });

            const result = await workflowApi.unpublish('wf-1', '  Maintenance  ');

            expect(mockedAxios.post).toHaveBeenCalledWith(
                `${API_BASE_URL}/workflows/wf-1/unpublish`,
                { note: 'Maintenance' },
            );
            expect(result.status).toBe('DRAFT');
        });

        it('[Happy] guarded unpublish sends exact observed revision and refreshes the current workflow', async () => {
            const updatedAt = '2027-01-01T00:00:00.123456789Z';
            const refreshed = { id: 'wf-1', name: 'Flow', tasks: [], status: 'DRAFT', publishedVersion: null };
            mockedAxios.post.mockResolvedValueOnce({ data: {
                status: 'ACCEPTED', eventId: '12345678-1234-1234-1234-123456789abc',
                draftVersion: 7, previousPublishedVersion: 3, committedUpdatedAt: '2027-01-01T00:00:01.000Z',
            } });
            mockedAxios.get.mockResolvedValueOnce({ data: refreshed });
            expect(await workflowApi.unpublish('wf-1', undefined, { draftVersion: 7, publishedVersion: 3, updatedAt }))
                .toEqual(refreshed);
            expect(mockedAxios.post).toHaveBeenCalledWith(`${API_BASE_URL}/workflows/wf-1/unpublish`, {
                expectedDraftVersion: 7, expectedPublishedVersion: 3, expectedUpdatedAt: '2027-01-01T00:00:00.123Z',
            });
            expect(mockedAxios.get).toHaveBeenCalledWith(`${API_BASE_URL}/workflows/wf-1`);
        });

        it('[Security] invalid observed revision is rejected before sending unpublish', async () => {
            await expect(workflowApi.unpublish('wf-1', undefined, {
                draftVersion: 7, publishedVersion: 3, updatedAt: 'invalid-date',
            })).rejects.toThrow('Current workflow revision is unavailable');
            expect(mockedAxios.post).not.toHaveBeenCalled();
        });

        it('[Happy] listVersions cleans undefined params and normalizes PageResponse', async () => {
            mockedAxios.get.mockResolvedValueOnce({
                data: {
                    content: [{ id: 'ver-1', version: 2 }],
                    totalElements: 1,
                    totalPages: 1,
                    number: 0,
                    size: 10,
                },
            });

            const res = await workflowApi.listVersions('wf-1', {
                page: 0,
                size: 10,
                includeBackups: false,
            });

            expect(mockedAxios.get).toHaveBeenCalledWith(
                `${API_BASE_URL}/workflows/wf-1/versions`,
                { params: { page: 0, size: 10, includeBackups: false } },
            );
            expect(res.content).toHaveLength(1);
            expect(res.totalElements).toBe(1);
        });

        it('[Edge] listVersions handles empty/partial page payload gracefully', async () => {
            mockedAxios.get.mockResolvedValueOnce({ data: {} });

            const res = await workflowApi.listVersions('wf-1');

            expect(res).toEqual({
                content: [],
                totalElements: 0,
                totalPages: 0,
                number: 0,
                size: 20,
            });
        });

        it('[Happy] getVersion fetches specific snapshot detail', async () => {
            const detail = { id: 'ver-2', workflowDefinitionId: 'wf-1', version: 2, tasks: [] };
            mockedAxios.get.mockResolvedValueOnce({ data: detail });

            const res = await workflowApi.getVersion('wf-1', 2);

            expect(mockedAxios.get).toHaveBeenCalledWith(`${API_BASE_URL}/workflows/wf-1/versions/2`);
            expect(res.version).toBe(2);
        });

        it('[Happy] restoreVersion coerces publish flag and trims changeNote', async () => {
            const response = {
                workflow: { id: 'wf-1', name: 'Flow', tasks: [] },
                restoredFromVersion: 2,
                published: true,
            };
            mockedAxios.post.mockResolvedValueOnce({ data: response });

            const res = await workflowApi.restoreVersion('wf-1', 2, {
                publish: true,
                changeNote: '  Rollback to stable  ',
            });

            expect(mockedAxios.post).toHaveBeenCalledWith(
                `${API_BASE_URL}/workflows/wf-1/versions/2/restore`,
                { publish: true, changeNote: 'Rollback to stable' },
            );
            expect(res.restoredFromVersion).toBe(2);
        });

        it('[Negative] publish propagates server errors', async () => {
            mockedAxios.post.mockRejectedValueOnce(new Error('Validation failed'));

            await expect(workflowApi.publish('wf-1')).rejects.toThrow('Validation failed');
        });
    });

    describe('workflowAuditApi', () => {
        it('[Happy] getWorkflowAudits strips undefined and empty string params', async () => {
            mockedAxios.get.mockResolvedValueOnce({
                data: { content: [], totalElements: 0, totalPages: 0, number: 0, size: 10 },
            });

            await workflowAuditApi.getWorkflowAudits('wf-1', {
                page: 0,
                size: 10,
                action: undefined,
            });

            expect(mockedAxios.get).toHaveBeenCalledWith(
                `${API_BASE_URL}/workflows/wf-1/audits`,
                { params: { page: 0, size: 10 } },
            );
        });

        it('[Happy] getOrgAudits strips blank strings and passes valid filters', async () => {
            mockedAxios.get.mockResolvedValueOnce({
                data: {
                    content: [{ id: 'a-1', action: 'PUBLISHED', summary: 'Published v1' }],
                    totalElements: 1,
                    totalPages: 1,
                    number: 0,
                    size: 20,
                },
            });

            const res = await workflowAuditApi.getOrgAudits({
                page: 0,
                size: 20,
                workflowDefinitionId: '  ',
                action: 'PUBLISHED',
                actor: ' admin@example.com ',
                from: '',
                to: undefined,
            });

            expect(mockedAxios.get).toHaveBeenCalledWith(
                `${API_BASE_URL}/audits`,
                {
                    params: {
                        page: 0,
                        size: 20,
                        action: 'PUBLISHED',
                        actor: 'admin@example.com',
                    },
                },
            );
            expect(res.content).toHaveLength(1);
        });

        it('[Negative] getWorkflowAudits rejects on network/404 failure', async () => {
            mockedAxios.get.mockRejectedValueOnce(new Error('Not found'));

            await expect(workflowAuditApi.getWorkflowAudits('wf-missing')).rejects.toThrow('Not found');
        });
    });
});
