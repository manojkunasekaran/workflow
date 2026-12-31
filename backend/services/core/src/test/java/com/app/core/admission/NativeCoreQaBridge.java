package com.app.core.admission;

import com.app.common.entity.WorkflowVersion;
import com.app.common.graph.DurableLinearGraphValidator.Pin;
import com.app.crypto.payload.ClassifiedPayloadProtection;
import com.app.crypto.payload.NativeHashResult;

/** Test-scope bridge ONLY, no production bean, raw parameters, or arbitrary digest argument. */
public final class NativeCoreQaBridge {
    private NativeCoreQaBridge() {}

    public static NativeHashResult sealActualMappedTask(ClassifiedPayloadProtection protection,
                                                       NativeHashResult.Identity identity,
                                                       WorkflowVersion snapshot) {
        var occurrence = new NativeClassifiedHashAdapter.PreparedOccurrence(
                new Pin(identity.organizationId(), identity.definitionId(), identity.version()),
                identity.snapshotId(), identity.rootExecutionId(), identity.taskRef(), identity.ordinal(),
                identity.wakeGeneration(), identity.fence());
        return new NativeClassifiedHashAdapter(protection).sealResult(occurrence, snapshot);
    }
}
