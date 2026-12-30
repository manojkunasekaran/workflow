// Initialize only the isolated QA instance; never reconfigure an existing set.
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
const expectedName = "wap-qa-rs";
const expectedHost = "qa-mongo-rs:27017";
try {
    requireCommandWorked(db.adminCommand({replSetGetStatus: 1}), "replica status");
} catch (error) {
    if (error.code !== 94) { // NotYetInitialized
        throw error;
    }
    requireCommandWorked(rs.initiate({
        _id: expectedName,
        members: [{_id: 0, host: expectedHost}]
    }), "replica initialization");
}
const deadline = Date.now() + 60000;
while (Date.now() < deadline) {
    const hello = db.hello();
    if (hello.isWritablePrimary && hello.setName === expectedName) {
        const config = rs.conf();
        requireEqual(expectedName, config._id, "replica name");
        requireEqual(1, config.members.length, "replica member count");
        requireEqual(expectedHost, config.members[0].host, "replica member host");
        print("QA replica set initialized and PRIMARY");
        quit(0);
    }
    sleep(1000);
}
throw new Error("Expected QA replica set did not become PRIMARY");
