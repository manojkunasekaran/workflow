import type { AuthMeResponse } from '@/api/authApi';
import { isSignedIn } from '@/auth/authStore';

/**
 * Client-side presentation scope only. Server endpoints remain the authority.
 * An organization-scoped panel must reset on account, organization or role change.
 */
export function getOrgSettingsScope(me: AuthMeResponse | null): string | null {
    if (!isSignedIn(me) || !me?.activeOrganizationId) return null;
    const role = me.organizations?.find(org => org.id === me.activeOrganizationId)?.role ?? null;
    if (!me.platformAdmin && role !== 'ORGANIZATION_ADMIN') return null;
    return JSON.stringify([me.userId, me.activeOrganizationId, me.authMode ?? null, role, me.platformAdmin]);
}
