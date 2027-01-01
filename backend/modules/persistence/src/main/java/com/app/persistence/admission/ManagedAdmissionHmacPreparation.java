package com.app.persistence.admission;

import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;

import static com.mongodb.client.model.Filters.eq;

/**
 * Compare the operator-prepared stable HMAC identity to the locally mounted
 * material. This is not READY, migration authority, or a rotation mechanism.
 * No method in this class writes or provisions the marker.
 */
final class ManagedAdmissionHmacPreparation {
    static final String MARKER="managed-native-admission-hmac-preparation-v1";
    private ManagedAdmissionHmacPreparation() {}

    static Document expected(AdmissionHmac hmac) {
        var identity=hmac.managedIdentity().orElseThrow(()->new IllegalStateException("Managed admission HMAC unavailable"));
        return new Document("_id",MARKER).append("state","PREPARATION_SCHEMA")
                .append("schemaVersion",1).append("keyVersion",identity.version()).append("keyBinding",identity.binding());
    }

    static boolean matchesRequired(ClientSession session,MongoDatabase db,AdmissionHmac hmac) {
        // Raw-key constructors remain isolated legacy tests; they cannot pass the runtime preflight.
        if(!hmac.usesManagedProvider())return true;
        try {
            return expected(hmac).equals(db.getCollection(AcceptedRootPublication.SCHEMA)
                    .find(session,eq("_id",MARKER)).first());
        } catch(RuntimeException unavailable) {
            return false;
        }
    }

    static boolean matchesRequired(MongoCollection<Document> rows,AdmissionHmac hmac) {
        if(hmac==null || !hmac.usesManagedProvider())return true;
        try { return expected(hmac).equals(rows.find(eq("_id",MARKER)).first()); }
        catch(RuntimeException unavailable){return false;}
    }
}
