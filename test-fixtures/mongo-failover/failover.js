// Synthetic fixture only. No application or production configuration.
const hosts = ["qa-mongo-a:27017", "qa-mongo-b:27017", "qa-mongo-c:27017"];
const set = "wap-qa-failover";
const options = "serverSelectionTimeoutMS=2000&connectTimeoutMS=2000&socketTimeoutMS=20000";
const replicaUri = "mongodb://" + hosts.join(",") + "/admin?replicaSet=" + set + "&w=majority&journal=true&readConcernLevel=majority&" + options;
const directUri = h => "mongodb://" + h + "/admin?directConnection=true&" + options;
function check(condition, message) { if (!condition) throw new Error(message); }
function worked(result, message) {
    check(result && result.ok === 1 && !result.writeConcernError && !(result.writeErrors || []).length, message);
}
function eventually(label, milliseconds, operation) {
    const deadline = Date.now() + milliseconds;
    while (Date.now() < deadline) {
        try {
            const result = operation();
            if (result) return result;
        } catch (error) {
            // Bounded readiness/election polling, never pretend the operation succeeded.
        }
        sleep(500);
    }
    throw new Error(label + " timed out");
}
for (const host of hosts) {
    eventually("readiness " + host, 35000, () => {
        const admin = new Mongo(directUri(host)).getDB("admin");
        return admin.runCommand({ping: 1}).ok === 1;
    });
}
const first = new Mongo(directUri(hosts[0])).getDB("admin");
try {
    const existing = first.runCommand({replSetGetConfig: 1});
    if (existing.ok === 1) throw new Error("Expected fresh isolated fixture, refusing existing replica set");
    check(existing.code === 94, "Expected uninitialized fixture");
} catch (error) {
    if (error.code !== 94) throw error;
}
worked(first.runCommand({replSetInitiate: {_id:set, members: hosts.map((host, index) => ({_id:index,host}))}}), "initialize 3-node set");
const initial = eventually("initial primary and 2 secondaries", 60000, () => {
    const admin = new Mongo(replicaUri).getDB("admin");
    const status = admin.runCommand({replSetGetStatus:1});
    if (status.ok !== 1 || status.set !== set || status.members.length !== 3) return null;
    const actual = status.members.map(m => m.name).sort();
    check(actual.join(",") === [...hosts].sort().join(","), "unexpected membership");
    if (status.members.filter(m => m.health === 1 && m.stateStr === "SECONDARY").length !== 2) return null;
    return status.members.find(m => m.health === 1 && m.stateStr === "PRIMARY")?.name;
});
check(hosts.includes(initial), "initial primary must be synthetic host");
print("PASS: initialized real three-member replica set, initial primary " + initial);
const dbName = "wap_qa_failover_" + new ObjectId().toHexString();
const connection = new Mongo(replicaUri);
const fixture = connection.getDB(dbName);
const collections = ["usage", "executions", "outbox"];
for (const coll of collections) worked(fixture.runCommand({create:coll,writeConcern:{w:"majority",j:true,wtimeout:10000}}), "create " + coll);
function transaction(mongo, key) {
    const session = mongo.startSession({causalConsistency:false});
    let active = false;
    try {
        session.startTransaction({readConcern:{level:"snapshot"},writeConcern:{w:"majority",j:true,wtimeout:10000}});
        active = true;
        const data = session.getDatabase(dbName);
        for (const coll of collections) {
            const result = data[coll].insertOne({_id:key, synthetic:true, collection:coll});
            check(result.acknowledged, "insert acknowledged " + coll);
        }
        session.commitTransaction();
        active = false;
    } finally {
        if (active) { try { session.abortTransaction(); } catch (error) {} }
        session.endSession();
    }
}
function verify(mongo, key) {
    for (const coll of collections) {
        const read = mongo.getDB(dbName).runCommand({find:coll,filter:{_id:key},readConcern:{level:"majority"}});
        worked(read, "read " + coll);
        check(read.cursor.firstBatch.length === 1 && read.cursor.firstBatch[0].synthetic === true && read.cursor.firstBatch[0].collection === coll, "incorrect committed state " + coll);
    }
}
transaction(connection, "before-election");
verify(connection, "before-election");
print("PASS: majority transaction before election committed all three documents");
const old = new Mongo(directUri(initial)).getDB("admin");
check(old.hello().isWritablePrimary === true, "old leader changed before deliberate stepdown");
try {
    worked(old.runCommand({replSetStepDown:60,secondaryCatchUpPeriodSecs:10}), "stepdown");
} catch (error) {
    // Servers can close the connection on stepdown; permit only transport errors.
    if (!["MongoNetworkError","MongoNetworkTimeoutError"].includes(error.name)) throw error;
    print("Stepdown disconnected old primary transport; checking election independently");
}
const elected = eventually("different writable primary after stepdown", 45000, () => {
    const current = new Mongo(replicaUri);
    const hello = current.getDB("admin").hello();
    if (hello.setName !== set || !hello.isWritablePrimary || hello.me === initial || !hosts.includes(hello.me)) return null;
    const previous = new Mongo(directUri(initial)).getDB("admin").hello();
    if (previous.isWritablePrimary || !previous.secondary) return null;
    return {mongo:current, host:hello.me};
});
print("PASS: deliberate stepdown elected different primary " + elected.host + "; prior primary now secondary");
verify(elected.mongo, "before-election");
print("PASS: all three majority committed documents survived election");
transaction(elected.mongo, "after-election");
verify(elected.mongo, "before-election");
verify(elected.mongo, "after-election");
for (const coll of collections) {
    const count = elected.mongo.getDB(dbName).runCommand({find:coll,filter:{},readConcern:{level:"majority"}});
    worked(count, "post-election count " + coll);
    check(count.cursor.firstBatch.length === 2, "unexpected duplicate or missing records " + coll);
}
print("PASS: new primary accepted second majority transaction; exact two documents in each collection");
worked(elected.mongo.getDB(dbName).runCommand({dropDatabase:1,writeConcern:{w:"majority",j:true,wtimeout:10000}}), "cleanup synthetic database");
quit(0);
