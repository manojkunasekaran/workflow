// A live server test, not a mock or an application admission correctness test.
const hello = db.hello();
assert.eq("wap-qa-rs", hello.setName);
assert.eq(true, hello.isWritablePrimary);
const name = "wap_qa_transaction_" + new ObjectId().toHexString();
const fixtures = db.getSiblingDB(name);
const session = db.getMongo().startSession({readPreference: {mode: "primary"}});
try {
    for (const collection of ["usage", "executions", "outbox"]) {
        assert.commandWorked(fixtures.createCollection(collection));
    }
    const transactional = session.getDatabase(name);
    const options = {
        readConcern: {level: "snapshot"},
        writeConcern: {w: "majority", j: true}
    };
    session.startTransaction(options);
    transactional.usage.insertOne({_id: "accepted", count: 1});
    transactional.executions.insertOne({_id: "accepted"});
    transactional.outbox.insertOne({_id: "accepted", generation: 0});
    // Another (non-transactional) session cannot see uncommitted writes.
    assert.eq(0, fixtures.usage.countDocuments({_id: "accepted"}));
    session.commitTransaction();
    for (const collection of ["usage", "executions", "outbox"]) {
        assert.eq(1, fixtures[collection].countDocuments({_id: "accepted"}));
    }

    session.startTransaction(options);
    transactional.usage.updateOne({_id: "accepted"}, {$inc: {count: 1}});
    transactional.executions.insertOne({_id: "rejected"});
    transactional.outbox.insertOne({_id: "rejected", generation: 0});
    session.abortTransaction();
    assert.eq(1, fixtures.usage.findOne({_id: "accepted"}).count);
    assert.eq(0, fixtures.executions.countDocuments({_id: "rejected"}));
    assert.eq(0, fixtures.outbox.countDocuments({_id: "rejected"}));
    print("PASS: majority transaction commits all three writes; abort rolls back all three");
} finally {
    session.endSession();
    assert.commandWorked(fixtures.dropDatabase());
}
