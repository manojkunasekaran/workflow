package com.app.api.service.settings;

import com.app.api.exception.WorkflowSourceWriterUnavailableException;
import com.app.common.exception.ValidationException;

/** Typed settings CAS helpers. Never trust a client-supplied revision or wrap an exhausted revision. */
public final class OrganizationSettingsRevision {
    private OrganizationSettingsRevision() {}

    public static long next(Long revision) {
        if (revision == null) return 1L;
        if (revision < 0 || revision == Long.MAX_VALUE) throw new WorkflowSourceWriterUnavailableException();
        return revision + 1L;
    }

    public static void requireUpdated(long modified) {
        if (modified != 1L) {
            // No stale settings or partially saved token may be returned.
            throw new ValidationException("Organization settings changed. Reload and try again.");
        }
    }
}
