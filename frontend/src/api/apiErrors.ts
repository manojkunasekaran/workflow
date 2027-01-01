import axios from 'axios';

export function getApiErrorMessage(error: unknown, fallback: string): string {
    if (axios.isAxiosError(error)) {
        const data = error.response?.data;
        // A fixed admission denial is not a failed run or an invitation to fall back.
        // Ignore even a malformed diagnostic message attached to this closed code.
        if (error.response?.status === 503 && data && typeof data === 'object'
            && 'errorCode' in data && data.errorCode === 'ROOT_ADMISSION_UNAVAILABLE') {
            return 'New workflow executions are currently unavailable.';
        }
        if (data && typeof data === 'object' && 'message' in data) {
            const message = (data as { message?: unknown }).message;
            if (typeof message === 'string' && message.trim()) {
                return message;
            }
        }
    }
    if (error instanceof Error && error.message.trim()) {
        return error.message;
    }
    return fallback;
}
