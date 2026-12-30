// Initialize only the isolated QA instance; never reconfigure an existing set.
const expectedName = "wap-qa-rs";
const expectedHost = "qa-mongo-rs:27017";
try {
    assert.commandWorked(db.adminCommand({replSetGetStatus: 1}));
} catch (error) {
    if (error.code !== 94) { // NotYetInitialized
        throw error;
    }
    assert.commandWorked(rs.initiate({
        _id: expectedName,
        members: [{_id: 0, host: expectedHost}]
    }));
}
const deadline = Date.now() + 60000;
while (Date.now() < deadline) {
    const hello = db.hello();
    if (hello.isWritablePrimary && hello.setName === expectedName) {
        const config = rs.conf();
        assert.eq(expectedName, config._id);
        assert.eq(1, config.members.length);
        assert.eq(expectedHost, config.members[0].host);
        print("QA replica set initialized and PRIMARY");
        quit(0);
    }
    sleep(1000);
}
throw new Error("Expected QA replica set did not become PRIMARY");
