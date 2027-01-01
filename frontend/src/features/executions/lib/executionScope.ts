import type { AuthMeResponse } from '@/api/authApi';

/** Presentation scope only. All reads still require server authorization. */
export function getExecutionScope(me: AuthMeResponse | null): string | null {
    if (!me?.userId || !me.activeOrganizationId) return null;
    const role = me.organizations?.find(org => org.id === me.activeOrganizationId)?.role ?? null;
    return JSON.stringify([me.userId, me.activeOrganizationId, me.authMode ?? null, role, me.platformAdmin]);
}
