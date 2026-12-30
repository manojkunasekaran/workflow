import axios from 'axios';
import type {
    PageResponse,
    PublishWorkflowRequest,
    PublishWorkflowResponse,
    RestoreWorkflowVersionRequest,
    RestoreWorkflowVersionResponse,
    UnpublishWorkflowRequest,
    WorkflowDefinition,
    WorkflowVersionDetail,
    WorkflowVersionSummary,
} from '@/types/api';
import { API_BASE_URL } from '@/api/config';

export interface ListWorkflowVersionsParams {
    page?: number;
    size?: number;
    includeBackups?: boolean;
}

function cleanVersionParams(params?: ListWorkflowVersionsParams): Record<string, unknown> {
    if (!params) return {};
    const cleaned: Record<string, unknown> = {};
    if (params.page !== undefined) cleaned.page = params.page;
    if (params.size !== undefined) cleaned.size = params.size;
    if (params.includeBackups !== undefined) cleaned.includeBackups = params.includeBackups;
    return cleaned;
}

export const workflowApi = {
    getAll: async (): Promise<WorkflowDefinition[]> => {
        const response = await axios.get<WorkflowDefinition[]>(`${API_BASE_URL}/workflows`);
        return response.data ?? [];
    },

    getById: async (id: string): Promise<WorkflowDefinition> => {
        const response = await axios.get<WorkflowDefinition>(`${API_BASE_URL}/workflows/${id}`);
        return response.data;
    },

    create: async (definition: WorkflowDefinition): Promise<WorkflowDefinition> => {
        const response = await axios.post<WorkflowDefinition>(`${API_BASE_URL}/workflows`, definition);
        return response.data;
    },

    update: async (id: string, definition: WorkflowDefinition): Promise<WorkflowDefinition> => {
        const response = await axios.put<WorkflowDefinition>(`${API_BASE_URL}/workflows/${id}`, definition);
        return response.data;
    },

    delete: async (id: string): Promise<void> => {
        await axios.delete(`${API_BASE_URL}/workflows/${id}`);
    },

    publish: async (id: string, changeNote?: string): Promise<PublishWorkflowResponse> => {
        const trimmed = changeNote?.trim();
        const body: PublishWorkflowRequest = trimmed ? { changeNote: trimmed } : {};
        const response = await axios.post<PublishWorkflowResponse>(
            `${API_BASE_URL}/workflows/${id}/publish`,
            body,
        );
        return response.data;
    },

    unpublish: async (id: string, note?: string): Promise<WorkflowDefinition> => {
        const trimmed = note?.trim();
        const body: UnpublishWorkflowRequest = trimmed ? { note: trimmed } : {};
        const response = await axios.post<WorkflowDefinition>(
            `${API_BASE_URL}/workflows/${id}/unpublish`,
            body,
        );
        return response.data;
    },

    listVersions: async (
        id: string,
        params?: ListWorkflowVersionsParams,
    ): Promise<PageResponse<WorkflowVersionSummary>> => {
        const cleanedParams = cleanVersionParams(params);
        const response = await axios.get<PageResponse<WorkflowVersionSummary>>(
            `${API_BASE_URL}/workflows/${id}/versions`,
            { params: cleanedParams },
        );
        return {
            content: response.data?.content ?? [],
            totalElements: response.data?.totalElements ?? 0,
            totalPages: response.data?.totalPages ?? 0,
            number: response.data?.number ?? params?.page ?? 0,
            size: response.data?.size ?? params?.size ?? 20,
        };
    },

    getVersion: async (id: string, version: number): Promise<WorkflowVersionDetail> => {
        const response = await axios.get<WorkflowVersionDetail>(
            `${API_BASE_URL}/workflows/${id}/versions/${version}`,
        );
        return response.data;
    },

    restoreVersion: async (
        id: string,
        version: number,
        payload: RestoreWorkflowVersionRequest,
    ): Promise<RestoreWorkflowVersionResponse> => {
        const trimmed = payload.changeNote?.trim();
        const body: RestoreWorkflowVersionRequest = {
            publish: Boolean(payload.publish),
            ...(trimmed ? { changeNote: trimmed } : {}),
        };
        const response = await axios.post<RestoreWorkflowVersionResponse>(
            `${API_BASE_URL}/workflows/${id}/versions/${version}/restore`,
            body,
        );
        return response.data;
    },

    testNode: async (targetTaskId: string, draftDefinition: WorkflowDefinition, cachedSampleData?: Record<string, unknown>): Promise<{ success: boolean; error?: string; failedTaskId?: string; targetResult: unknown; newSampleData: Record<string, unknown> }> => {
        const response = await axios.post(`${API_BASE_URL}/workflows/test-node`, {
            targetTaskId,
            draftDefinition,
            cachedSampleData
        });
        return response.data;
    }
};
