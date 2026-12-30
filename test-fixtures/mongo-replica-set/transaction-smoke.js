// A live server test, not a mock or an application admission correctness test.
const hello = db.hello();
assert.eq("wap-qa-rs", hello.setName);
assert.eq(true, hello.isWritablePrimary);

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
        assert.commandWorked(fixtures.createCollection(collection));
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
        assert.eq(0, observed[collection].countDocuments({_id: "accepted"}));
    }
    session.commitTransaction();
    transactionActive = false;
    for (const collection of collections) {
        assert.eq(1, observed[collection].countDocuments({_id: "accepted"}));
    }

    session.startTransaction(options);
    transactionActive = true;
    transactional.usage.updateOne({_id: "accepted"}, {$inc: {count: 1}});
    transactional.executions.insertOne({_id: "rejected", status: "QUEUED"});
    transactional.outbox.insertOne({_id: "rejected", generation: 0});
    assert.eq(1, observed.usage.findOne({_id: "accepted"}).count);
    assert.eq(0, observed.executions.countDocuments({_id: "rejected"}));
    assert.eq(0, observed.outbox.countDocuments({_id: "rejected"}));
    session.abortTransaction();
    transactionActive = false;
    assert.eq(1, observed.usage.findOne({_id: "accepted"}).count);
    assert.eq("QUEUED", observed.executions.findOne({_id: "accepted"}).status);
    assert.eq(0, observed.outbox.findOne({_id: "accepted"}).generation);
    for (const collection of collections) {
        assert.eq(1, observed[collection].countDocuments({}));
        assert.eq(0, observed[collection].countDocuments({_id: "rejected"}));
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
                assert.commandWorked(fixtures.dropDatabase());
            }
        }
    }
}
