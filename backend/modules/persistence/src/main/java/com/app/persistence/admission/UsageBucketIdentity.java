package com.app.persistence.admission;

import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy.Pool;
import org.bson.Document;

import java.util.Date;
import java.util.Objects;

/** Exact original usage-v1 HMAC and natural compound identity; revision/cap not included. */
final class UsageBucketIdentity {
    private UsageBucketIdentity() {}
    enum Metric { DAILY, MONTHLY }

    static Document document(AdmissionHmac hmac, String org, Pool pool, String zone,
                             Metric metric, CalendarQuotaWindows.Window window) {
        return new Document("_id", hmac.digest("usage-v1", org, pool.name(), zone,
                metric.name(), window.startInclusive().toString(), window.endExclusive().toString()))
                .append("scopeType", "ORGANIZATION").append("scopeId", org)
                .append("pool", pool.name()).append("metric", metric.name()).append("zone", zone)
                .append("windowStartUtc", Date.from(window.startInclusive()))
                .append("windowEndUtc", Date.from(window.endExclusive()));
    }

    static Document naturalKey(Document identity) {
        var key = new Document(identity);
        key.remove("_id");
        return key;
    }

    static Document indexKeys() {
        return new Document("scopeType",1).append("scopeId",1).append("pool",1).append("metric",1)
                .append("zone",1).append("windowStartUtc",1).append("windowEndUtc",1);
    }

    /** Strict field identity including expected digest and exact BSON type; Int64 nonnegative count. */
    static long verifiedCount(Document identity, Document row) {
        for (var field : identity.entrySet())
            if (!Objects.equals(field.getValue(), row.get(field.getKey())))
                throw new IllegalStateException("Bucket identity mismatch");
        if (!(row.get("count") instanceof Long count) || count < 0)
            throw new IllegalStateException("Invalid count");
        return count;
    }
}
