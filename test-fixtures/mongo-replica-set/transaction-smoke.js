// A live server test, not a mock or an application admission correctness test.
// Use standard JavaScript checks, not helpers from the legacy mongo shell.
function requireEqual(expected, actual, label) {
    if (actual !== expected) {
        throw new Error(label + ": expected " + String(expected) + ", got " + String(actual));
    }
}
function requireCommandWorked(result, label) {
    requireEqual(1, result && result.ok, label);
    if (result.writeConcernError || (result.writeErrors && result.writeErrors.length > 0)) {
        throw new Error(label + ": write concern or write error");
    }
}
const hello = db.hello();
requireEqual("wap-qa-rs", hello.setName, "replica name");
requireEqual(true, hello.isWritablePrimary, "writable primary");

const name = "wap_qa_transaction_" + new ObjectId().toHexString();
const fixtures = db.getSiblingDB(name);
const session = db.getMongo().startSession({readPreference: {mode: "primary"}});
const observer = db.getMongo().startSession({
    readPreference: {mode: "primary"},
    causalConsistency: false
});
let transactionActive = false;
try {
    const collections = ["usage", "executions", "outbox"];
    for (const collection of collections) {
        requireCommandWorked(fixtures.createCollection(collection), "create " + collection);
    }
    const transactional = session.getDatabase(name);
    const observed = observer.getDatabase(name);
    const options = {
        readConcern: {level: "snapshot"},
        writeConcern: {w: "majority", j: true, wtimeout: 10000}
    };

    session.startTransaction(options);
    transactionActive = true;
    transactional.usage.insertOne({_id: "accepted", count: 1});
    transactional.executions.insertOne({_id: "accepted", status: "QUEUED"});
    transactional.outbox.insertOne({_id: "accepted", generation: 0});
    // An independent session cannot see any of the three uncommitted writes.
    for (const collection of collections) {
        requireEqual(0, observed[collection].countDocuments({_id: "accepted"}), collection + " precommit");
    }
    session.commitTransaction();
    transactionActive = false;
    for (const collection of collections) {
        requireEqual(1, observed[collection].countDocuments({_id: "accepted"}), collection + " postcommit");
    }

    session.startTransaction(options);
    transactionActive = true;
    transactional.usage.updateOne({_id: "accepted"}, {$inc: {count: 1}});
    transactional.executions.insertOne({_id: "rejected", status: "QUEUED"});
    transactional.outbox.insertOne({_id: "rejected", generation: 0});
    requireEqual(1, observed.usage.findOne({_id: "accepted"}).count, "accepted usage count");
    requireEqual(0, observed.executions.countDocuments({_id: "rejected"}), "uncommitted rejected execution");
    requireEqual(0, observed.outbox.countDocuments({_id: "rejected"}), "uncommitted rejected outbox");
    session.abortTransaction();
    transactionActive = false;
    requireEqual(1, observed.usage.findOne({_id: "accepted"}).count, "accepted usage count");
    requireEqual("QUEUED", observed.executions.findOne({_id: "accepted"}).status, "accepted execution status");
    requireEqual(0, observed.outbox.findOne({_id: "accepted"}).generation, "accepted outbox generation");
    for (const collection of collections) {
        requireEqual(1, observed[collection].countDocuments({}), collection + " postabort total");
        requireEqual(0, observed[collection].countDocuments({_id: "rejected"}), collection + " postabort rejected");
    }
    print("PASS: majority transaction commits all three writes; abort rolls back all three");
} finally {
    // Best-effort cleanup even when an assertion or an operation failed.
    try {
        if (transactionActive) {
            session.abortTransaction();
        }
    } finally {
        try {
            session.endSession();
        } finally {
            try {
                observer.endSession();
            } finally {
                requireCommandWorked(fixtures.dropDatabase(), "drop synthetic database");
            }
        }
    }
}
