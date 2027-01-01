package com.app.persistence.admission;

import com.app.crypto.payload.MountedPayloadKeyRing;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoClient;
import org.bson.Document;

import java.time.Clock;
import java.time.Duration;

import static com.mongodb.client.model.Filters.eq;

/**
 * Actual bounded, read-only preparation inspection on the same Mongo client/db
 * as native admission/worker. There is deliberately no READY result or
 * activation method. Existing preparation rows cannot prove old source writers
 * are drained, a deployment topology is exact, or payload access is authorized.
 */
final class NativeDispatchRuntimePreparation {
    enum Status {
        MANAGED_KEYS_UNAVAILABLE,
        ADMISSION_HMAC_BINDING_UNAVAILABLE,
        SOURCE_PREPARATION_UNAVAILABLE,
        NATIVE_PREPARATION_UNAVAILABLE,
        SOURCE_DRAIN_POLICY_TOPOLOGY_UNPROVEN
    }

    private NativeDispatchRuntimePreparation() {}

    static Status inspect(MongoClient client,String database,Clock clock,AdmissionTransactionRunner.Limits limits,
                          AdmissionHmac hmac,MountedPayloadKeyRing payloadKeys) {
        try {
            if(hmac==null || !hmac.usesManagedProvider() || hmac.managedIdentity().isEmpty()
                    || !hmac.distinctFromPayloadKeys(payloadKeys))return Status.MANAGED_KEYS_UNAVAILABLE;
            var db=client.getDatabase(database).withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY);
            var runner=new AdmissionTransactionRunner(client,clock,limits);
            var result=runner.run((session,now)->{
                if(!ManagedAdmissionHmacPreparation.matchesRequired(session,db,hmac))
                    return Status.ADMISSION_HMAC_BINDING_UNAVAILABLE;
                var expected=new Document("_id",SourceAuthorityPreparation.PREPARATION_MARKER)
                        .append("state","PREPARATION_SCHEMA").append("protocol",1);
                if(!expected.equals(db.getCollection(ScopedSourceWriteFence.COLLECTION)
                        .find(session,eq("_id",SourceAuthorityPreparation.PREPARATION_MARKER)).first()))
                    return Status.SOURCE_PREPARATION_UNAVAILABLE;
                // This only proves the explicitly prepared source schema, not all writer coordination.
                return Status.SOURCE_DRAIN_POLICY_TOPOLOGY_UNPROVEN;
            });
            if(!(result instanceof AdmissionTransactionRunner.Committed<Status> committed))
                return Status.NATIVE_PREPARATION_UNAVAILABLE;
            if(committed.value()!=Status.SOURCE_DRAIN_POLICY_TOPOLOGY_UNPROVEN)return committed.value();
            var actualClaims=new NativeExecutionClaimStore(hmac,client,database,clock,limits,Duration.ofMinutes(1));
            if(!actualClaims.deliveryPrepared())return Status.NATIVE_PREPARATION_UNAVAILABLE;
            // No automated source drain, no audited OPEN/retention authority, no exact
            // binding/durability/ACL verification, no stable HMAC migration/backup proof.
            return Status.SOURCE_DRAIN_POLICY_TOPOLOGY_UNPROVEN;
        } catch(RuntimeException unavailable) {
            return Status.NATIVE_PREPARATION_UNAVAILABLE;
        }
    }
}
