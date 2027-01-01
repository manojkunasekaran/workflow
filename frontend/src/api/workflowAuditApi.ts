import axios from 'axios';
import type { PageResponse, WorkflowAuditAction, WorkflowAuditLog } from '@/types/api';
import { API_BASE_URL } from '@/api/config';

export interface WorkflowAuditQueryParams {
    page?: number;
    size?: number;
    workflowDefinitionId?: string;
    action?: WorkflowAuditAction;
    actor?: string;
    from?: string;
    to?: string;
}

export interface WorkflowScopedAuditQueryParams {
    page?: number;
    size?: number;
    action?: WorkflowAuditAction;
}

function sanitizeQueryParams(
    params?: WorkflowAuditQueryParams | WorkflowScopedAuditQueryParams,
): Record<string, unknown> {
    if (!params) return {};
    const cleaned: Record<string, unknown> = {};
    for (const [key, value] of Object.entries(params)) {
        if (value === undefined || value === null) continue;
        if (typeof value === 'string') {
            const trimmed = value.trim();
            if (!trimmed) continue;
            cleaned[key] = trimmed;
            continue;
        }
        cleaned[key] = value;
    }
    return cleaned;
}

function normalizeAuditPage(
    data: Partial<PageResponse<WorkflowAuditLog>> | undefined,
    params?: { page?: number; size?: number },
): PageResponse<WorkflowAuditLog> {
    return {
        content: data?.content ?? [],
        totalElements: data?.totalElements ?? 0,
        totalPages: data?.totalPages ?? 0,
        number: data?.number ?? params?.page ?? 0,
        size: data?.size ?? params?.size ?? 20,
    };
}

export const workflowAuditApi = {
    getWorkflowAudits: async (
        id: string,
        params?: WorkflowScopedAuditQueryParams,
    ): Promise<PageResponse<WorkflowAuditLog>> => {
        const cleanedParams = sanitizeQueryParams(params);
        const response = await axios.get<PageResponse<WorkflowAuditLog>>(
            `${API_BASE_URL}/workflows/${id}/audits`,
            { params: cleanedParams },
        );
        return normalizeAuditPage(response.data, params);
    },

    getOrgAudits: async (
        params?: WorkflowAuditQueryParams,
    ): Promise<PageResponse<WorkflowAuditLog>> => {
        const cleanedParams = sanitizeQueryParams(params);
        const response = await axios.get<PageResponse<WorkflowAuditLog>>(
            `${API_BASE_URL}/audits`,
            { params: cleanedParams },
        );
        return normalizeAuditPage(response.data, params);
    },
};
