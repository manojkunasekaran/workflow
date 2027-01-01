import { beforeEach, describe, expect, it, vi } from 'vitest';
import axios from 'axios';
import { orgMembersApi } from '../orgMembersApi';

vi.mock('axios', () => ({ default: { put: vi.fn(), delete: vi.fn() } }));

describe('guarded organization membership transport', () => {
    beforeEach(() => vi.clearAllMocks());

    it('sends observed role for CAS and retains immutable receipt rather than constructing a member row', async () => {
        const receipt = { operation: 'ROLE_CHANGE', acknowledgement: 'ACCEPTED', eventId: 'event-1' };
        vi.mocked(axios.put).mockResolvedValue({ data: receipt });
        const result = await orgMembersApi.updateMemberRole('member-1', {
            expectedRole: 'MEMBER', role: 'ORGANIZATION_ADMIN',
        });
        expect(axios.put).toHaveBeenCalledWith(expect.stringMatching(/\/organizations\/members\/member-1\/role$/),
            { expectedRole: 'MEMBER', role: 'ORGANIZATION_ADMIN' });
        expect(result).toEqual(receipt);
    });

    it('sends the observed role for removal and does not invent a current membership', async () => {
        vi.mocked(axios.delete).mockResolvedValue({ data: { operation: 'REVOKE', eventId: 'event-2' } });
        await expect(orgMembersApi.removeMember('member-2', 'ORGANIZATION_ADMIN')).resolves.toBeUndefined();
        expect(axios.delete).toHaveBeenCalledWith(expect.stringMatching(/\/organizations\/members\/member-2$/),
            { params: { expectedRole: 'ORGANIZATION_ADMIN' } });
    });
});
