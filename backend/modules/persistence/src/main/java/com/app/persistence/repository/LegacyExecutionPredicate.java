package com.app.persistence.repository;

import com.app.common.constant.ExecutionProtocol;

/** Shared by legacy read, claim and continuation writes; keep native-only names reserved. */
final class LegacyExecutionPredicate {
    // The positive protocol value is exact and scalar (aggregation equality).
    // Prefixes reserve current and future native worker/graph/slot metadata.
    static final String FILTER = "'$expr': { '$and': ["
            + "{ '$eq': [ '$" + ExecutionProtocol.FIELD + "', '" + ExecutionProtocol.LEGACY_V1 + "' ] }, "
            + """
            { '$eq': [ { '$type': '$organizationId' }, 'string' ] },
            { '$ne': [ '$organizationId', '' ] },
            { '$in': [ '$status', ['PENDING', 'QUEUED', 'RUNNING', 'PAUSED', 'COMPLETED', 'FAILED'] ] },
            { '$not': [{ '$anyElementTrue': [{ '$map': {
              'input': { '$objectToArray': '$$ROOT' }, 'as': 'entry',
              'in': { '$regexMatch': { 'input': '$$entry.k',
                  'regex': '^(native|admitted|worker|concurrencySlot)|^(admissionId|wakeGeneration|pool)$' } }
            } }] }] }
            ] }
            """;
    static final String BINARY = "{ 'locale': 'simple' }";

    private LegacyExecutionPredicate() {
    }
}
