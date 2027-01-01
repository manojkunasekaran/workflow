package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.constant.ExecutionProtocol;
import com.app.crypto.payload.ClassifiedPayloadProtection;
import com.app.crypto.payload.MountedPayloadKeyRing;
import com.app.crypto.payload.MountedAdmissionHmacKey;
import org.bson.types.Binary;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import com.app.common.model.task.parameters.TransformOperation;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import org.springframework.data.mongodb.core.MongoTemplate;
import java.util.Date;
import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.app.common.model.quota.ExecutionQuotaPolicy.Pool;
import com.mongodb.ConnectionString;
import com.app.common.model.dispatch.DispatchPublishPort;
import com.app.messaging.dispatch.RabbitDispatchPublishPort;
import com.app.messaging.dispatch.RabbitNativeDispatchDelivery;
import com.app.messaging.dispatch.RabbitNativeDispatchPublisher;
import com.app.messaging.dispatch.RabbitNativeDispatchPullWorker;
import com.app.common.model.dispatch.NativeDispatchDeliveryPort;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicLong;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static com.app.persistence.admission.AcceptedRootQuotaAccounting.*;
import static com.app.persistence.admission.AcceptedRootPublication.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static com.mongodb.client.model.Updates.unset;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

class DispatchPublisherMongoRabbitIT {
    @TempDir Path keyDirectory;

    @Test
    void actualPublishedRootsUseRealConfirmOrFreezeWithoutResend() throws Exception {
        assertEquals("true",System.getProperty("wap.qa.mongodb.required"));
        String port=System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port)>0 && Integer.parseInt(port)<=65535);
        var uri=new ConnectionString("mongodb://127.0.0.1:"+port
                +"/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                +"&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                +"&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try(var client=MongoClients.create(uri)) {
            var hello=client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            String name="wap_qa_root_publication_"+UUID.randomUUID().toString().replace("-","");
            var db=client.getDatabase(name);
            String org="tenant-a";
            ObjectId actor=new ObjectId();
            Instant now=Instant.parse("2026-12-31T12:00:00Z");
            String rootA=UUID.randomUUID().toString(),rootB=UUID.randomUUID().toString(),rootC=UUID.randomUUID().toString(),rootD=UUID.randomUUID().toString();
            String idA="a".repeat(64),idB="b".repeat(64),idC="c".repeat(64),idD="d".repeat(64);
            byte[] key=new byte[32];
            var hmac=new AdmissionHmac(key);
            var publication=new AcceptedRootPublication(client,name,key);
            var runner=new AdmissionTransactionRunner(client,Clock.fixed(now,ZoneOffset.UTC),
                    new AdmissionTransactionRunner.Limits(2,2,Duration.ofSeconds(20)));
            var policy=new ExecutionQuotaPolicy(1,ZoneId.of("UTC"),new ExecutionQuotaPolicy.Limits(4,4),
                    new ExecutionQuotaPolicy.Limits(0,0));
            var windows=CalendarQuotaWindows.at(policy,now);
            var daily=UsageBucketIdentity.document(hmac,org,Pool.PRODUCTION,"UTC",UsageBucketIdentity.Metric.DAILY,windows.daily());
            var monthly=UsageBucketIdentity.document(hmac,org,Pool.PRODUCTION,"UTC",UsageBucketIdentity.Metric.MONTHLY,windows.monthly());
            try {
                for(String collection:List.of(GUARDS,USAGE,ADMISSIONS,ROOTS,ScopedSourceWriteFence.COLLECTION,JOURNAL,DELIVERY,SCHEMA))
                    db.createCollection(collection);
                db.createCollection(DISPATCH);
                db.getCollection(USAGE).createIndex(UsageBucketIdentity.indexKeys(),new IndexOptions().unique(true));
                db.getCollection(JOURNAL).createIndex(new Document("partitionType",1).append("partitionScopeId",1).append("operationEventKey",1),
                        new IndexOptions().name(EVENT_INDEX).unique(true));
                db.getCollection(JOURNAL).createIndex(new Document("eventId",1),new IndexOptions().unique(true));
                db.getCollection(DELIVERY).createIndex(new Document("partitionType",1).append("partitionScopeId",1)
                        .append("eventId",1).append("sinkId",1),new IndexOptions().name(DELIVERY_INDEX).unique(true));
                db.getCollection(DISPATCH).createIndex(new Document("executionId",1).append("wakeGeneration",1),
                        new IndexOptions().name(DISPATCH_INDEX).unique(true));
                db.getCollection(GUARDS).insertOne(new Document("_id",org).append("organizationId",org)
                        .append("state","ACTIVE").append("quotaAccountingProtocol",1).append("continuityReady",true)
                        .append("revision",1L).append("admissionSequence",0L).append("quotaReadSequence",0L).append("zone","UTC")
                        .append("entitlementRevision",1L).append("entitlementDaily",4L).append("entitlementMonthly",4L)
                        .append("entitlementTestDaily",0L).append("entitlementTestMonthly",0L)
                        .append("daily",4L).append("monthly",4L).append("testDaily",0L).append("testMonthly",0L));
                db.getCollection(ScopedSourceWriteFence.COLLECTION).insertMany(List.of(
                        guard("actor:"+actor.toHexString()),guard("org:"+org)));
                for(var bucket:List.of(daily,monthly))
                    db.getCollection(USAGE).insertOne(new Document(bucket).append("count",0L));

                db.getCollection(SCHEMA).insertOne(preparationMarker());
                for(var ids: List.of(List.of(idA,rootA),List.of(idB,rootB),List.of(idC,rootC),List.of(idD,rootD))) {
                    var result=runner.run((session,time)->{
                        prepare(db,session,actor,org,ids.get(0),ids.get(1));
                        return publication.chargeAndRecord(session,actor,org,ids.get(0),ids.get(1),Pool.PRODUCTION,time);
                    });
                    assertInstanceOf(AdmissionTransactionRunner.Committed.class,result);
                }
                // Snapshot actual product-published records: publisher must not mutate them.
                var beforeRoots=db.getCollection(ROOTS).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>());
                var beforeLedger=db.getCollection(ADMISSIONS).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>());
                var beforeJournal=db.getCollection(JOURNAL).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>());
                var beforeDelivery=db.getCollection(DELIVERY).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>());
                var clock=new MutableClock(now);
                var store=new DispatchOutboxStore(db,clock,Duration.ofSeconds(30),3);
                var intentA=new DispatchOutboxStore.Intent(org,rootA,0);
                var intentB=new DispatchOutboxStore.Intent(org,rootB,0);
                var intentC=new DispatchOutboxStore.Intent(org,rootC,0);
                var intentD=new DispatchOutboxStore.Intent(org,rootD,0);
                assertThrows(DispatchOutboxStore.Unavailable.class,()->store.claim(intentA,"owner"));
                db.getCollection(SCHEMA).insertOne(DispatchOutboxStore.preparationMarker());
                assertTrue(store.claim(new DispatchOutboxStore.Intent("foreign",rootA,0),"owner").isEmpty());

                String rabbitPort=System.getenv("WAP_QA_RABBIT_PORT");
                assertNotNull(rabbitPort);
                assertTrue(rabbitPort.matches("[0-9]{1,5}"));
                assertTrue(Integer.parseInt(rabbitPort)>0 && Integer.parseInt(rabbitPort)<=65535);
                ConnectionFactory factory=new ConnectionFactory();
                factory.setHost("127.0.0.1"); factory.setPort(Integer.parseInt(rabbitPort));
                factory.setUsername("wap_qa"); factory.setPassword("synthetic_fixture_only");
                factory.setVirtualHost("wap_qa"); factory.setAutomaticRecoveryEnabled(false);
                factory.setTopologyRecoveryEnabled(false); factory.setConnectionTimeout(5000);
                factory.setHandshakeTimeout(5000); factory.setChannelRpcTimeout(5000);
                try(var connection=factory.newConnection("wap-product-dispatch");var channel=connection.createChannel()) {
                    channel.exchangeDeclare("qa.product.dispatch","direct",true);
                    channel.queueDeclare("qa.product.dispatch.queue",true,false,false,null);
                    channel.queueBind("qa.product.dispatch.queue","qa.product.dispatch","routed");
                    var rabbit=new RabbitDispatchPublishPort(connection,"qa.product.dispatch","routed");
                    var publisher=new DispatchLeasePublisher(store,rabbit,clock);
                    var stale=store.claim(intentA,"first").orElseThrow();
                    clock.advance(Duration.ofSeconds(30));
                    var fresh=store.claim(intentA,"second").orElseThrow();
                    assertTrue(fresh.fence()>stale.fence());
                    assertEquals(DispatchLeasePublisher.Outcome.STALE_OR_UNCERTAIN,publisher.publish(stale,Duration.ofSeconds(10)));
                    assertNull(channel.basicGet("qa.product.dispatch.queue",true));
                    assertEquals(DispatchLeasePublisher.Outcome.SENT,publisher.publish(fresh,Duration.ofSeconds(10)));
                    assertEquals("SENT",state(db,rootA));
                    assertMessage(channel.basicGet("qa.product.dispatch.queue",true),rootA);
                    assertTrue(store.claim(intentA,"third").isEmpty());

                    var returned=new DispatchLeasePublisher(store,
                            new RabbitDispatchPublishPort(connection,"qa.product.dispatch","unrouted"),clock);
                    assertEquals(DispatchLeasePublisher.Outcome.BLOCKED,returned.publish(store.claim(intentB,"owner").orElseThrow(),Duration.ofSeconds(10)));
                    assertEquals("BLOCKED",state(db,rootB));
                    assertEquals("UNROUTABLE",db.getCollection(DISPATCH).find(eq("_id",rootB+":0")).first().getString("lastReason"));
                    assertTrue(store.claim(intentB,"owner").isEmpty());
                    assertNull(channel.basicGet("qa.product.dispatch.queue",true));

                    // Simulate lost application evidence AFTER a genuine broker-confirmed route.
                    // This is not a network-lost-confirm test, nor a business execution.
                    DispatchPublishPort lostEvidence=(envelope,timeout)->{
                        assertEquals(DispatchPublishPort.Result.ROUTED,rabbit.publish(envelope,timeout));
                        return DispatchPublishPort.Result.AMBIGUOUS;
                    };
                    var ambiguous=new DispatchLeasePublisher(store,lostEvidence,clock);
                    assertEquals(DispatchLeasePublisher.Outcome.BLOCKED,ambiguous.publish(store.claim(intentC,"owner").orElseThrow(),Duration.ofSeconds(10)));
                    assertMessage(channel.basicGet("qa.product.dispatch.queue",true),rootC);
                    assertEquals("RECONCILIATION_REQUIRED",state(db,rootC));
                    assertTrue(store.claim(intentC,"owner").isEmpty());

                    // Crash after confirmed beginPublish, before database settlement. Even
                    // though this fixture sends nothing here, the durable state is uncertain.
                    var expired=store.claim(intentD,"owner").orElseThrow();
                    assertTrue(store.beginPublish(expired));
                    clock.advance(Duration.ofSeconds(30));
                    assertTrue(store.claim(intentD,"replacement").isEmpty());
                    assertFalse(store.markRouted(expired));
                    assertTrue(store.freezeExpiredPublishing(intentD));
                    assertEquals("RECONCILIATION_REQUIRED",state(db,rootD));
                    assertTrue(store.claim(intentD,"replacement").isEmpty());
                    assertNull(channel.basicGet("qa.product.dispatch.queue",true));
                }
                assertEquals(beforeRoots,db.getCollection(ROOTS).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>()));
                assertEquals(beforeLedger,db.getCollection(ADMISSIONS).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>()));
                assertEquals(beforeJournal,db.getCollection(JOURNAL).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>()));
                assertEquals(beforeDelivery,db.getCollection(DELIVERY).find().sort(new Document("_id",1)).into(new java.util.ArrayList<>()));
                assertEquals(4L,UsageBucketIdentity.verifiedCount(daily,db.getCollection(USAGE).find(eq("_id",daily.get("_id"))).first()));
                assertEquals(4L,UsageBucketIdentity.verifiedCount(monthly,db.getCollection(USAGE).find(eq("_id",monthly.get("_id"))).first()));
                System.out.println("PASS: actual product accepted roots, real Rabbit mandatory confirm/return and conservative fenced unknown dispatch");
            } finally { db.drop(); }
        }
    }
    @ParameterizedTest(name="publisher handoff scenario: {0}")
    @ValueSource(booleans={false,true})
    void actualManualMappedRootAndBrokerDeliveryClaimOnlyExactImmutablePlan(boolean publisherHandoff) throws Exception {
        assertEquals("true",System.getProperty("wap.qa.mongodb.required"));
        String port=System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port)>0 && Integer.parseInt(port)<=65535);
        var uri=new ConnectionString("mongodb://127.0.0.1:"+port
                +"/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                +"&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                +"&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try(var client=MongoClients.create(uri); var managedAdmission=mountedAdmissionHmac("admission-key-v1")) {
            var hello=client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            String name="wap_qa_manual_root_"+UUID.randomUUID().toString().replace("-","");
            var db=client.getDatabase(name);
            Instant now=Instant.parse("2026-12-31T12:00:00Z");
            ObjectId actor=new ObjectId(),memberId=new ObjectId(),orgId=new ObjectId(),workflow=new ObjectId();
            String org=orgId.toHexString(),wf=workflow.toHexString(),hash="a".repeat(64);
            var hmac=AdmissionHmac.managed(managedAdmission);
            var policy=new ExecutionQuotaPolicy(1,ZoneId.of("UTC"),new ExecutionQuotaPolicy.Limits(3,3),
                    new ExecutionQuotaPolicy.Limits(0,0));
            var windows=CalendarQuotaWindows.at(policy,now);
            var daily=UsageBucketIdentity.document(hmac,org,Pool.PRODUCTION,"UTC",UsageBucketIdentity.Metric.DAILY,windows.daily());
            var monthly=UsageBucketIdentity.document(hmac,org,Pool.PRODUCTION,"UTC",UsageBucketIdentity.Metric.MONTHLY,windows.monthly());
            var store=new ManualRootAdmission(hmac,client,name,Clock.fixed(now,ZoneOffset.UTC),
                    new AdmissionTransactionRunner.Limits(2,2,Duration.ofSeconds(20)));
            var context=new SourceAuthorityPreparation.BoundContext(actor,org,hash);
            try {
                for(String collection:List.of(CollectionNames.AUTH_SESSIONS,CollectionNames.USER_ACCOUNTS,
                        CollectionNames.ORGANIZATIONS,CollectionNames.ORGANIZATION_MEMBERSHIPS,
                        CollectionNames.WORKFLOW_DEFINITIONS,CollectionNames.WORKFLOW_VERSIONS,
                        GUARDS,USAGE,ADMISSIONS,ROOTS,ScopedSourceWriteFence.COLLECTION,JOURNAL,DELIVERY,DISPATCH,SCHEMA,NativeExecutionClaimStore.SLOTS,NativeExecutionClaimStore.RESULTS))
                    db.createCollection(collection);
                var memberships=db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                memberships.createIndex(new Document("userId",1).append("organizationId",1),
                        new IndexOptions().name(SourceAuthorityPreparation.MEMBER_INDEX).unique(true));
                var versions=db.getCollection(CollectionNames.WORKFLOW_VERSIONS);
                versions.createIndex(new Document("organizationId",1).append("workflowDefinitionId",1).append("version",1),
                        new IndexOptions().name(ManualRootAdmission.VERSION_INDEX).unique(true));
                db.getCollection(USAGE).createIndex(UsageBucketIdentity.indexKeys(),new IndexOptions().unique(true));
                db.getCollection(JOURNAL).createIndex(new Document("partitionType",1).append("partitionScopeId",1).append("operationEventKey",1),
                        new IndexOptions().name(EVENT_INDEX).unique(true));
                db.getCollection(JOURNAL).createIndex(new Document("eventId",1),new IndexOptions().unique(true));
                db.getCollection(DELIVERY).createIndex(new Document("partitionType",1).append("partitionScopeId",1)
                        .append("eventId",1).append("sinkId",1),new IndexOptions().name(DELIVERY_INDEX).unique(true));
                db.getCollection(DISPATCH).createIndex(new Document("executionId",1).append("wakeGeneration",1),
                        new IndexOptions().name(DISPATCH_INDEX).unique(true));
                db.getCollection(SCHEMA).insertOne(preparationMarker());
                var sessions=db.getCollection(CollectionNames.AUTH_SESSIONS);
                sessions.insertOne(new Document("_id",hash).append("userId",actor).append("activeOrganizationId",org).append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001")
                        .append("expiresAt",Date.from(now.plusSeconds(3600))));
                db.getCollection(CollectionNames.USER_ACCOUNTS).insertOne(new Document("_id",actor)
                        .append("signInMethod","OAUTH").append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001").append("platformAdmin",false));
                db.getCollection(CollectionNames.ORGANIZATIONS).insertOne(new Document("_id",orgId));
                memberships.insertOne(new Document("_id",memberId).append("userId",actor)
                        .append("organizationId",org).append("role","MEMBER"));
                var definitions=db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                definitions.insertOne(new Document("_id",workflow).append("organizationId",org)
                        .append("status","PUBLISHED").append("publishedVersion",1));
                var template=new MongoTemplate(client,name);
                template.insert(nativeSnapshot(org,wf,1));
                db.getCollection(GUARDS).insertOne(new Document("_id",org).append("organizationId",org)
                        .append("state","ACTIVE").append("quotaAccountingProtocol",1).append("continuityReady",true)
                        .append("revision",1L).append("admissionSequence",0L).append("quotaReadSequence",0L).append("zone","UTC")
                        .append("entitlementRevision",1L).append("entitlementDaily",3L).append("entitlementMonthly",3L)
                        .append("entitlementTestDaily",0L).append("entitlementTestMonthly",0L)
                        .append("concurrencyState","READY").append("concurrencyEpoch",1L).append("concurrencyCap",1L)
                        .append("concurrencyInUse",0L).append("daily",3L).append("monthly",3L).append("testDaily",0L).append("testMonthly",0L));
                var guards=db.getCollection(ScopedSourceWriteFence.COLLECTION);
                guards.insertMany(List.of(guard("actor:"+actor.toHexString()).append("state","PREPARED"),guard("org:"+org).append("state","PREPARED")));
                for(var bucket:List.of(daily,monthly))
                    db.getCollection(USAGE).insertOne(new Document(bucket).append("count",0L));

                var command=new ManualRootAdmission.Command(context,wf,null,"opaque-request-key");
                // Managed identity must be operator-prepared, never silently initialized by admission.
                assertEquals(ManualRootAdmission.Decision.UNAVAILABLE,store.admit(command).decision());
                var hmacMarker=ManagedAdmissionHmacPreparation.expected(hmac);
                db.getCollection(SCHEMA).insertOne(new Document(hmacMarker).append("keyBinding","0".repeat(64)));
                assertEquals(ManualRootAdmission.Decision.UNAVAILABLE,store.admit(command).decision());
                db.getCollection(SCHEMA).replaceOne(eq("_id",ManagedAdmissionHmacPreparation.MARKER),hmacMarker);
                assertEquals(ManualRootAdmission.Decision.UNAVAILABLE,store.admit(command).decision()); // PREPARED is not READY
                assertEquals(0L,db.getCollection(ROOTS).countDocuments());
                assertEquals(0L,db.getCollection(ADMISSIONS).countDocuments());
                assertEquals(0L,db.getCollection(JOURNAL).countDocuments());
                // Isolated positive fixture only: no production API can create READY.
                guards.updateMany(new Document(),set("state","READY"));
                var accepted=store.admit(command);
                assertEquals(ManualRootAdmission.Decision.ACCEPTED,accepted.decision());
                assertEquals(1,accepted.version());
                var root=db.getCollection(ROOTS).find(eq("_id",accepted.executionId())).first();
                assertEquals(org,root.getString("organizationId"));
                assertEquals(ExecutionProtocol.NATIVE_DURABLE_V1,root.get(ExecutionProtocol.FIELD));
                assertEquals(1,root.getInteger("workflowVersion"));
                assertEquals(actor.toHexString(),root.getString("createdBy"));
                String admission=root.getString("admissionId");
                var stored=db.getCollection(ADMISSIONS).find(eq("_id",admission)).first();
                assertEquals("CHARGED",stored.getString("quotaState"));
                assertFalse(stored.containsValue("opaque-request-key"));
                assertFalse(stored.containsValue(hash));
                assertEquals(accepted.executionId(),db.getCollection(JOURNAL).find(eq("_id",stored.getString("eventId"))).first().getString("rootRunId"));
                assertEquals(ManualRootAdmission.Decision.REPLAYED,store.admit(command).decision());
                assertEquals(ManualRootAdmission.Decision.CONFLICT,store.admit(new ManualRootAdmission.Command(context,wf,1,"opaque-request-key")).decision());
                assertEquals(1L,db.getCollection(ROOTS).countDocuments());

                // Historical admitted pin must not follow a later publication.
                template.insert(nativeSnapshot(org,wf,2));
                definitions.updateOne(eq("_id",workflow),set("publishedVersion",2));
                var fresh=store.admit(new ManualRootAdmission.Command(context,wf,null,"second-request"));
                assertEquals(ManualRootAdmission.Decision.ACCEPTED,fresh.decision());
                var unknown=store.admit(new ManualRootAdmission.Command(context,wf,null,"third-request"));
                assertEquals(ManualRootAdmission.Decision.ACCEPTED,unknown.decision());
                db.getCollection(SCHEMA).insertOne(DispatchOutboxStore.preparationMarker());
                db.getCollection(SCHEMA).insertOne(NativeExecutionClaimStore.preparationMarker());
                db.getCollection(SCHEMA).insertOne(NativeExecutionClaimStore.terminalPreparationMarker());
                db.getCollection(NativeExecutionClaimStore.RESULTS).createIndex(new Document("rootExecutionId",1).append("wakeGeneration",1)
                        .append("workerFence",1).append("workerAttempt",1).append("ordinal",1),
                        new IndexOptions().name(NativeExecutionClaimStore.RESULT_INDEX).unique(true));
                var clock=new MutableClock(now);
                var dispatchStore=new DispatchOutboxStore(hmac,db,clock,Duration.ofSeconds(30),3);
                var limits=new AdmissionTransactionRunner.Limits(2,2,Duration.ofSeconds(20));
                var claims=new NativeExecutionClaimStore(hmac,client,name,clock,limits,Duration.ofMinutes(1));
                try (var keys=mountedFixtureKeys(org,"fixture-key-v1");
                     var foreignKeys=mountedFixtureKeys("foreign-tenant","fixture-key-v1");
                     var rotatedKeys=mountedFixtureKeys(org,"fixture-key-v2");
                     var substitutedKeys=mountedFixtureKeys(org,"fixture-key-v1");
                     var substitutedAdmission=mountedAdmissionHmac("admission-key-v1")) {
                var protection=new ClassifiedPayloadProtection(keys,(action,payloadContext)->org.equals(payloadContext.tenantId()),128);
                var foreignProtection=new ClassifiedPayloadProtection(foreignKeys,(action,payloadContext)->org.equals(payloadContext.tenantId()),128);
                var rotatedProtection=new ClassifiedPayloadProtection(rotatedKeys,(action,payloadContext)->org.equals(payloadContext.tenantId()),128);
                var substitutedProtection=new ClassifiedPayloadProtection(substitutedKeys,(action,payloadContext)->org.equals(payloadContext.tenantId()),128);
                assertFalse(keys.sharesMaterialWith(managedAdmission));
                assertEquals(NativeDispatchRuntimePreparation.Status.SOURCE_PREPARATION_UNAVAILABLE,
                        NativeDispatchRuntimePreparation.inspect(client,name,clock,limits,hmac,keys));
                // Synthetic schema only; does not prove drain, payload policy, or broker topology.
                guards.insertOne(new Document("_id",SourceAuthorityPreparation.PREPARATION_MARKER)
                        .append("state","PREPARATION_SCHEMA").append("protocol",1));
                assertEquals(NativeDispatchRuntimePreparation.Status.SOURCE_DRAIN_POLICY_TOPOLOGY_UNPROVEN,
                        NativeDispatchRuntimePreparation.inspect(client,name,clock,limits,hmac,keys));
                var substitutedHmac=AdmissionHmac.managed(substitutedAdmission);
                assertEquals(NativeDispatchRuntimePreparation.Status.ADMISSION_HMAC_BINDING_UNAVAILABLE,
                        NativeDispatchRuntimePreparation.inspect(client,name,clock,limits,substitutedHmac,keys));
                var substitutedStore=new ManualRootAdmission(substitutedHmac,client,name,clock,limits);
                assertEquals(ManualRootAdmission.Decision.UNAVAILABLE,substitutedStore.admit(command).decision());
                assertThrows(DispatchOutboxStore.Unavailable.class,()->new DispatchOutboxStore(substitutedHmac,db,clock,Duration.ofSeconds(30),3)
                        .claim(new DispatchOutboxStore.Intent(org,accepted.executionId(),0),"substitute"));
                var substitutedClaims=new NativeExecutionClaimStore(substitutedHmac,client,name,clock,limits,Duration.ofMinutes(1));
                assertFalse(substitutedClaims.deliveryPrepared());
                var early=new DispatchPublishPort.Envelope(1,accepted.executionId(),0,accepted.executionId()+":0");
                assertThrows(NativeExecutionClaimStore.Unavailable.class,()->substitutedClaims.claim(early,"substitute",protection));
                assertTrue(claims.claim(early,"not-delivered",protection).isEmpty());
                String rabbitPort=System.getenv("WAP_QA_RABBIT_PORT");
                assertNotNull(rabbitPort);
                assertTrue(rabbitPort.matches("[0-9]{1,5}"));
                assertTrue(Integer.parseInt(rabbitPort)>0 && Integer.parseInt(rabbitPort)<=65535);
                ConnectionFactory factory=new ConnectionFactory();
                factory.setHost("127.0.0.1"); factory.setPort(Integer.parseInt(rabbitPort));
                factory.setUsername("wap_qa"); factory.setPassword("synthetic_fixture_only"); factory.setVirtualHost("wap_qa");
                factory.setAutomaticRecoveryEnabled(false); factory.setTopologyRecoveryEnabled(false);
                factory.setConnectionTimeout(5000); factory.setHandshakeTimeout(5000); factory.setChannelRpcTimeout(5000);
                try(var connection=factory.newConnection("wap-native-claim")) {
                    String exchange=RabbitNativeDispatchDelivery.EXCHANGE,queue=RabbitNativeDispatchDelivery.QUEUE;
                    try(var channel=connection.createChannel()) {
                    // Passive readiness must never create missing broker topology.
                    assertThrows(IllegalStateException.class,()->new RabbitNativeDispatchPublisher(connection));
                    channel.exchangeDeclare(exchange,"direct",true);
                    channel.queueDeclare(queue,true,false,false,null);
                    // Both names exist, but passive presence does not prove this binding.
                    String synthetic=UUID.randomUUID().toString();
                    var syntheticEnvelope=new DispatchPublishPort.Envelope(1,synthetic,0,synthetic+":0");
                    try(var unbound=new RabbitNativeDispatchPublisher(connection)) {
                        assertEquals(DispatchPublishPort.Result.UNROUTABLE,unbound.publish(syntheticEnvelope,Duration.ofSeconds(10)));
                        assertTrue(unbound.stopped());
                        assertEquals(DispatchPublishPort.Result.UNAVAILABLE,unbound.publish(syntheticEnvelope,Duration.ofSeconds(10)));
                    }
                    assertNull(channel.basicGet(queue,true));
                    channel.queueBind(queue,exchange,RabbitNativeDispatchDelivery.ROUTING_KEY);
                    try(var idle=new RabbitNativeDispatchPullWorker(connection,envelope->{
                        fail("An empty native queue must not invoke the handler");
                        return NativeDispatchDeliveryPort.Disposition.STOP_UNACKNOWLEDGED;
                    })) {
                        assertEquals(RabbitNativeDispatchPullWorker.Outcome.IDLE,idle.pollOne());
                    }
                    try(var badEnvelope=new RabbitNativeDispatchPublisher(connection)) {
                        assertEquals(DispatchPublishPort.Result.UNAVAILABLE,badEnvelope.publish(
                                new DispatchPublishPort.Envelope(1,synthetic,1,synthetic+":1"),Duration.ofSeconds(10)));
                        assertTrue(badEnvelope.stopped());
                    }
                    assertNull(channel.basicGet(queue,true));
                    if(publisherHandoff) {
                        verifyEarlyDelivery(db,connection,dispatchStore,claims,protection,clock,org,accepted.executionId(),EarlyPublish.ROUTED);
                        verifyEarlyDelivery(db,connection,dispatchStore,claims,protection,clock,org,fresh.executionId(),EarlyPublish.AMBIGUOUS);
                        verifyEarlyDelivery(db,connection,dispatchStore,claims,protection,clock,org,unknown.executionId(),EarlyPublish.EXPIRED);
                        channel.queueDelete(queue);
                        channel.exchangeDelete(exchange);
                        return;
                    }
                    try(var nativePublisher=new RabbitNativeDispatchPublisher(connection)) {
                        var publisher=new DispatchLeasePublisher(dispatchStore,nativePublisher,clock);
                        for(var acceptedRoot:List.of(accepted,fresh,unknown)) {
                            var intent=new DispatchOutboxStore.Intent(org,acceptedRoot.executionId(),0);
                            assertEquals(DispatchLeasePublisher.Outcome.SENT,publisher.publish(
                                    dispatchStore.claim(intent,"publish").orElseThrow(),Duration.ofSeconds(10)));
                        }
                    }
                    var first=channel.basicGet(queue,false);
                    assertMessage(first,accepted.executionId());
                    var actual=new com.fasterxml.jackson.databind.ObjectMapper().readValue(first.getBody(),DispatchPublishPort.Envelope.class);
                    // A changed exact immutable snapshot is not a valid executable graph.
                    var v1=versions.find(eq("version",1)).first();
                    versions.updateOne(eq("_id",v1.get("_id")),set("tasks.0.parameters.expression","MD5"));
                    assertTrue(claims.claim(actual,"worker",protection).isEmpty());
                    versions.replaceOne(eq("_id",v1.get("_id")),v1);
                    // Compatibility alone no longer allows a changed but still valid
                    // same-version literal or a modified admission binding.
                    versions.updateOne(eq("_id",v1.get("_id")),set("tasks.0.parameters.inputData","changed-valid-before-claim"));
                    assertTrue(claims.claim(actual,"worker",protection).isEmpty());
                    versions.replaceOne(eq("_id",v1.get("_id")),v1);
                    var originalLedger=db.getCollection(ADMISSIONS).find(eq("rootExecutionId",accepted.executionId())).first();
                    var originalRoot=db.getCollection(ROOTS).find(eq("_id",accepted.executionId())).first();
                    var admittedGraph=NativeGraphBinding.readPair(originalRoot,originalLedger).orElseThrow();
                    var acceptedAudit=db.getCollection(JOURNAL).find(eq("_id",originalLedger.getString("eventId"))).first();
                    assertTrue(admittedGraph.matches(acceptedAudit));
                    db.getCollection(ADMISSIONS).updateOne(eq("_id",originalLedger.get("_id")),set("admittedSourceDigest","0".repeat(64)));
                    assertTrue(claims.claim(actual,"worker",protection).isEmpty());
                    db.getCollection(ADMISSIONS).replaceOne(eq("_id",originalLedger.get("_id")),originalLedger);
                    db.getCollection(JOURNAL).updateOne(eq("_id",acceptedAudit.get("_id")),set("admittedSnapshotId","substituted"));
                    assertTrue(claims.claim(actual,"worker",protection).isEmpty());
                    db.getCollection(JOURNAL).replaceOne(eq("_id",acceptedAudit.get("_id")),acceptedAudit);
                    assertEquals(0L,db.getCollection(NativeExecutionClaimStore.SLOTS).countDocuments());
                    assertEquals(0L,db.getCollection(JOURNAL).countDocuments(eq("action","WORKER_CLAIM")));
                    // Missing canonical audit uniqueness must fail before any write.
                    db.getCollection(JOURNAL).dropIndex(EVENT_INDEX);
                    assertThrows(NativeExecutionClaimStore.Unavailable.class,()->claims.claim(actual,"worker",protection));
                    assertEquals("QUEUED",db.getCollection(ROOTS).find(eq("_id",accepted.executionId())).first().getString("status"));
                    assertEquals(0L,db.getCollection(NativeExecutionClaimStore.SLOTS).countDocuments());
                    db.getCollection(JOURNAL).createIndex(new Document("partitionType",1).append("partitionScopeId",1).append("operationEventKey",1),
                            new IndexOptions().name(EVENT_INDEX).unique(true));
                    guards.updateOne(eq("_id","org:"+org),set("state","PREPARED"));
                    assertThrows(NativeExecutionClaimStore.Unavailable.class,()->claims.claim(actual,"worker",protection));
                    assertEquals(0L,db.getCollection(NativeExecutionClaimStore.SLOTS).countDocuments());
                    guards.updateOne(eq("_id","org:"+org),set("state","READY"));
                    // A prior dormant schema must not be mistaken for the key-pinned protocol.
                    db.getCollection(SCHEMA).deleteOne(eq("_id",NativeExecutionClaimStore.MARKER));
                    db.getCollection(SCHEMA).insertOne(new Document("_id","native-execution-claim-preparation-v1")
                            .append("state","PREPARATION_SCHEMA").append("schemaVersion",1).append("slots",NativeExecutionClaimStore.SLOTS));
                    assertFalse(claims.deliveryPrepared());
                    assertThrows(NativeExecutionClaimStore.Unavailable.class,()->claims.claim(actual,"worker",protection));
                    db.getCollection(SCHEMA).insertOne(NativeExecutionClaimStore.preparationMarker());
                    // A mixed old/new marker set must also deny instead of allowing old workers to race.
                    assertFalse(claims.deliveryPrepared());
                    assertThrows(NativeExecutionClaimStore.Unavailable.class,()->claims.claim(actual,"worker",protection));
                    db.getCollection(SCHEMA).deleteOne(eq("_id","native-execution-claim-preparation-v1"));
                    assertTrue(claims.deliveryPrepared());
                    // A permissive payload policy cannot substitute another tenant's mounted key inventory.
                    var foreignHandler=new NativeExecutionDeliveryHandler(claims,java.util.Optional.of(foreignProtection),Duration.ofHours(1),"foreign");
                    assertEquals(NativeDispatchDeliveryPort.Disposition.STOP_UNACKNOWLEDGED,foreignHandler.onDelivery(actual));
                    assertTrue(claims.claim(actual,"foreign",foreignProtection).isEmpty());
                    var notClaimed=db.getCollection(ROOTS).find(eq("_id",accepted.executionId())).first();
                    assertEquals("QUEUED",notClaimed.getString("status"));
                    assertFalse(notClaimed.containsKey("nativePayloadKeyVersion"));
                    assertEquals(0L,db.getCollection(NativeExecutionClaimStore.SLOTS).countDocuments());
                    assertEquals(0L,db.getCollection(JOURNAL).countDocuments(eq("action","WORKER_CLAIM")));
                    assertEquals(0L,db.getCollection(GUARDS).find(eq("_id",org)).first().getLong("concurrencyInUse"));
                    var admittedLedger=db.getCollection(ADMISSIONS).find(eq("rootExecutionId",accepted.executionId())).first();
                    assertNotNull(admittedLedger);
                    assertEquals(1L,admittedLedger.getLong("entitlementRevision"));
                    db.getCollection(ADMISSIONS).updateOne(eq("_id",admittedLedger.get("_id")),set("entitlementRevision",2L));
                    assertTrue(claims.claim(actual,"entitlement-mismatch",protection).isEmpty());
                    db.getCollection(ADMISSIONS).updateOne(eq("_id",admittedLedger.get("_id")),set("entitlementRevision",1L));
                    assertEquals(0L,db.getCollection(NativeExecutionClaimStore.SLOTS).countDocuments());
                    var protocolRoot=db.getCollection(ROOTS);
                    var protocolTarget=eq("_id",accepted.executionId());
                    // No missing, legacy or malformed array marker grants native claim.
                    protocolRoot.updateOne(protocolTarget,unset(ExecutionProtocol.FIELD));
                    assertTrue(claims.claim(actual,"untagged",protection).isEmpty());
                    protocolRoot.updateOne(protocolTarget,set(ExecutionProtocol.FIELD,ExecutionProtocol.LEGACY_V1));
                    assertTrue(claims.claim(actual,"legacy-ingress",protection).isEmpty());
                    protocolRoot.updateOne(protocolTarget,set(ExecutionProtocol.FIELD,List.of(ExecutionProtocol.NATIVE_DURABLE_V1)));
                    assertTrue(claims.claim(actual,"array-protocol",protection).isEmpty());
                    assertUnclaimed(db,org,accepted.executionId());
                    protocolRoot.updateOne(protocolTarget,set(ExecutionProtocol.FIELD,ExecutionProtocol.NATIVE_DURABLE_V1));
                    var lease=claims.claim(actual,"worker",protection).orElseThrow();
                    var claimEvent=db.getCollection(JOURNAL).find(eq("action","WORKER_CLAIM")).first();
                    assertNotNull(claimEvent);
                    assertEquals(hmac.digest("native-worker-claim-event-v2",org,accepted.executionId(),"0","1","1",
                                    lease.payloadKeyVersion(),lease.payloadKeyBinding()),claimEvent.getString("operationEventKey"));
                    assertEquals("fixture-key-v1",lease.payloadKeyVersion());
                    assertTrue(lease.payloadKeyBinding().matches("[0-9a-f]{64}"));
                    var pinnedRoot=db.getCollection(ROOTS).find(eq("_id",lease.executionId())).first();
                    var pinnedSlot=db.getCollection(NativeExecutionClaimStore.SLOTS).find(eq("_id",lease.executionId())).first();
                    for(var row:List.of(pinnedRoot,pinnedSlot)) {
                        assertEquals(lease.payloadKeyVersion(),row.getString("nativePayloadKeyVersion"));
                        assertEquals(lease.payloadKeyBinding(),row.getString("nativePayloadKeyBinding"));
                    }
                    assertEquals(1,lease.pin().version());
                    assertEquals(List.of("hash-one","hash-two"),lease.taskIds());
                    assertEquals(1L,lease.fence());
                    assertEquals(1L,lease.attempt());
                    assertTrue(claims.claim(actual,"duplicate",protection).isEmpty());
                    var second=new DispatchPublishPort.Envelope(1,fresh.executionId(),0,fresh.executionId()+":0");
                    assertTrue(claims.claim(second,"capacity-denied",protection).isEmpty());
                    protocolRoot.updateOne(protocolTarget,set(ExecutionProtocol.FIELD,List.of(ExecutionProtocol.NATIVE_DURABLE_V1)));
                    assertEquals(NativeExecutionClaimStore.CompletionOutcome.NOT_ELIGIBLE,
                            claims.complete(lease,protection,Duration.ofHours(1)));
                    protocolRoot.updateOne(protocolTarget,set(ExecutionProtocol.FIELD,ExecutionProtocol.NATIVE_DURABLE_V1));
                        var wrongLease=new NativeExecutionClaimStore.Lease(lease.organizationId(),lease.executionId(),lease.pin(),
                                lease.taskIds(),lease.owner(),lease.fence(),lease.attempt(),lease.expiresAt().minusSeconds(1),
                                lease.payloadKeyVersion(),lease.payloadKeyBinding());
                        assertEquals(NativeExecutionClaimStore.CompletionOutcome.NOT_ELIGIBLE,
                                claims.complete(wrongLease,protection,Duration.ofHours(1)));
                        var wrongKeyLease=new NativeExecutionClaimStore.Lease(lease.organizationId(),lease.executionId(),lease.pin(),
                                lease.taskIds(),lease.owner(),lease.fence(),lease.attempt(),lease.expiresAt(),
                                "fixture-key-v2",lease.payloadKeyBinding());
                        assertEquals(NativeExecutionClaimStore.CompletionOutcome.NOT_ELIGIBLE,
                                claims.complete(wrongKeyLease,rotatedProtection,Duration.ofHours(1)));
                        assertEquals(NativeExecutionClaimStore.CompletionOutcome.NOT_ELIGIBLE,
                                claims.complete(lease,rotatedProtection,Duration.ofHours(1)));
                        // The unchanged label cannot authorize a replacement KEK in another process.
                        assertEquals(NativeExecutionClaimStore.CompletionOutcome.NOT_ELIGIBLE,
                                claims.complete(lease,substitutedProtection,Duration.ofHours(1)));
                        assertEquals("CLAIMED",db.getCollection(ROOTS).find(eq("_id",lease.executionId())).first().getString("nativeAttemptState"));
                        assertEquals(0L,db.getCollection(JOURNAL).countDocuments(eq("action","NATIVE_EFFECT_PREPARED")));
                        assertEquals(0L,db.getCollection(NativeExecutionClaimStore.RESULTS).countDocuments());
                        db.getCollection(GUARDS).updateOne(eq("_id",org),set("entitlementRevision",0L));
                        assertEquals(NativeExecutionClaimStore.CompletionOutcome.NOT_ELIGIBLE,
                                claims.complete(lease,protection,Duration.ofHours(1)));
                        db.getCollection(GUARDS).updateOne(eq("_id",org),set("entitlementRevision",1L));
                        db.getCollection(JOURNAL).updateOne(eq("_id",acceptedAudit.get("_id")),set("admittedSourceDigest","0".repeat(64)));
                        assertEquals(NativeExecutionClaimStore.CompletionOutcome.NOT_ELIGIBLE,
                                claims.complete(lease,protection,Duration.ofHours(1)));
                        db.getCollection(JOURNAL).replaceOne(eq("_id",acceptedAudit.get("_id")),acceptedAudit);
                        assertEquals(0L,db.getCollection(JOURNAL).countDocuments(eq("action","NATIVE_EFFECT_PREPARED")));
                        // Same-version mutation that still passes graph validation must not change the claimed source.
                        versions.updateOne(eq("_id",v1.get("_id")),set("tasks.0.parameters.inputData","different-valid-literal"));
                        assertEquals(NativeExecutionClaimStore.CompletionOutcome.NOT_ELIGIBLE,
                                claims.complete(lease,protection,Duration.ofHours(1)));
                        versions.replaceOne(eq("_id",v1.get("_id")),v1);
                        assertEquals(0L,db.getCollection(NativeExecutionClaimStore.RESULTS).countDocuments());
                        assertEquals(NativeExecutionClaimStore.CompletionOutcome.COMPLETED,
                                claims.complete(lease,protection,Duration.ofHours(1)));
                        assertEquals(NativeExecutionClaimStore.CompletionOutcome.NOT_ELIGIBLE,
                                claims.complete(lease,protection,Duration.ofHours(1)));
                        assertEquals(0L,db.getCollection(GUARDS).find(eq("_id",org)).first().getLong("concurrencyInUse"));
                        var results=db.getCollection(NativeExecutionClaimStore.RESULTS).find().sort(new Document("ordinal",1))
                                .into(new java.util.ArrayList<>());
                        assertEquals(2,results.size());
                        String expected=(String)com.app.common.util.DataTransformUtils.calculateStringHash("synthetic-literal","SHA-256");
                        for(int ordinal=0;ordinal<results.size();ordinal++) {
                            var row=results.get(ordinal);
                            assertEquals((long)ordinal,row.getLong("ordinal"));
                            assertEquals(lease.taskIds().get(ordinal),row.getString("taskRef"));
                            assertEquals("DETERMINISTIC_LOCAL_SHA256",row.getString("effectClassification"));
                            assertEquals(lease.payloadKeyVersion(),row.getString("keyVersion"));
                            assertFalse(row.toJson().contains(expected));
                            var encrypted=new ClassifiedPayloadProtection.Envelope(row.getInteger("formatVersion"),row.getString("keyVersion"),
                                    row.get("wrappedDataKey",Binary.class).getData(),row.get("nonce",Binary.class).getData(),
                                    row.get("ciphertext",Binary.class).getData());
                            byte[] opened=protection.open(NativeExecutionClaimStore.resultContext(lease,row.getString("_id")),encrypted);
                            try {assertEquals(expected,new String(opened,java.nio.charset.StandardCharsets.US_ASCII));}
                            finally {java.util.Arrays.fill(opened,(byte)0);}
                        }
                        var handler=new NativeExecutionDeliveryHandler(claims,java.util.Optional.of(protection),Duration.ofHours(1),"real-handler");
                        var rotatedHandler=new NativeExecutionDeliveryHandler(claims,java.util.Optional.of(rotatedProtection),Duration.ofHours(1),"rotated-handler");
                        var adapter=new RabbitNativeDispatchDelivery(rotatedHandler);
                        // Root/slot key pin and exact row key label cannot be silently substituted.
                        var terminalRoot=db.getCollection(ROOTS).find(eq("_id",lease.executionId())).first();
                        protocolRoot.updateOne(protocolTarget,set(ExecutionProtocol.FIELD,ExecutionProtocol.LEGACY_V1));
                        assertEquals(NativeDispatchDeliveryPort.Disposition.STOP_UNACKNOWLEDGED,handler.onDelivery(actual));
                        protocolRoot.replaceOne(protocolTarget,terminalRoot);
                        db.getCollection(ROOTS).updateOne(eq("_id",lease.executionId()),set("admittedSourceDigest","0".repeat(64)));
                        assertEquals(NativeDispatchDeliveryPort.Disposition.STOP_UNACKNOWLEDGED,handler.onDelivery(actual));
                        db.getCollection(ROOTS).replaceOne(eq("_id",lease.executionId()),terminalRoot);
                        db.getCollection(ROOTS).updateOne(eq("_id",lease.executionId()),set("nativePayloadKeyBinding","0".repeat(64)));
                        assertEquals(NativeDispatchDeliveryPort.Disposition.STOP_UNACKNOWLEDGED,handler.onDelivery(actual));
                        db.getCollection(ROOTS).replaceOne(eq("_id",lease.executionId()),terminalRoot);
                        var resultRow=results.getFirst();
                        db.getCollection(NativeExecutionClaimStore.RESULTS).updateOne(eq("_id",resultRow.get("_id")),set("keyVersion","fixture-key-v2"));
                        assertEquals(NativeDispatchDeliveryPort.Disposition.STOP_UNACKNOWLEDGED,handler.onDelivery(actual));
                        db.getCollection(NativeExecutionClaimStore.RESULTS).replaceOne(eq("_id",resultRow.get("_id")),resultRow);
                        // Same-length ciphertext modification must deny duplicate terminal ACK evidence, without opening secrets.
                        byte[] flipped=resultRow.get("ciphertext",Binary.class).getData().clone();
                        flipped[0]^=1;
                        db.getCollection(NativeExecutionClaimStore.RESULTS).updateOne(eq("_id",resultRow.get("_id")),set("ciphertext",new Binary(flipped)));
                        assertEquals(NativeDispatchDeliveryPort.Disposition.STOP_UNACKNOWLEDGED,handler.onDelivery(actual));
                        db.getCollection(NativeExecutionClaimStore.RESULTS).replaceOne(eq("_id",resultRow.get("_id")),resultRow);
                        // A verified completed duplicate needs no old-version OPEN or rewrap after rotation.
                        assertEquals(RabbitNativeDispatchDelivery.Outcome.ACK_SENT,adapter.handle(channel,first));
                        // No managed protection configured: stop before claim, with no slot or effect.
                        var disabled=new NativeExecutionDeliveryHandler(claims,java.util.Optional.empty(),Duration.ofHours(1),"disabled-handler");
                        assertEquals(NativeDispatchDeliveryPort.Disposition.STOP_UNACKNOWLEDGED,disabled.onDelivery(second));
                        assertEquals("QUEUED",db.getCollection(ROOTS).find(eq("_id",fresh.executionId())).first().getString("status"));
                        // Actual fixed-queue pull lifecycle owns its dedicated channel, fetches one delivery and ACKs only terminal evidence.
                        try(var pull=new RabbitNativeDispatchPullWorker(connection,rotatedHandler)) {
                            assertEquals(RabbitNativeDispatchPullWorker.Outcome.ACK_SENT,pull.pollOne());
                            assertFalse(pull.stopped());
                        }
                        var rotatedRoot=db.getCollection(ROOTS).find(eq("_id",fresh.executionId())).first();
                        assertEquals("COMPLETED",rotatedRoot.getString("status"));
                        assertEquals("fixture-key-v2",rotatedRoot.getString("nativePayloadKeyVersion"));
                        assertEquals(2L,db.getCollection(NativeExecutionClaimStore.RESULTS).countDocuments(new Document("rootExecutionId",fresh.executionId())
                                .append("keyVersion","fixture-key-v2")));
                        assertEquals(0L,db.getCollection(GUARDS).find(eq("_id",org)).first().getLong("concurrencyInUse"));
                        // Actual policy-denied seal after durable prepare: no result, no release, no ACK.
                        var thirdEnvelope=new DispatchPublishPort.Envelope(1,unknown.executionId(),0,unknown.executionId()+":0");
                        var denied=new ClassifiedPayloadProtection(rotatedKeys);
                        var deniedHandler=new NativeExecutionDeliveryHandler(claims,java.util.Optional.of(denied),Duration.ofHours(1),"denied");
                        try(var stopped=new RabbitNativeDispatchPullWorker(connection,deniedHandler)) {
                            assertEquals(RabbitNativeDispatchPullWorker.Outcome.STOPPED,stopped.pollOne());
                            assertTrue(stopped.stopped());
                            // No second get, ACK, NACK, retry or channel reopen after unknown.
                            assertEquals(RabbitNativeDispatchPullWorker.Outcome.STOPPED,stopped.pollOne());
                        }
                        // Handler does not republish; explicit read-only duplicate classification remains denied after expiry.
                        assertFalse(claims.verifiesCompletedDuplicate(thirdEnvelope));
                        clock.advance(Duration.ofMinutes(2));
                        assertFalse(claims.verifiesCompletedDuplicate(thirdEnvelope));
                        // Stop channel after the unconfirmed delivery. It requeues under Rabbit semantics;
                        // this fixture does not run an automatic resubscribe or retry loop.
                    }
                    try(var inspect=connection.createChannel()) {
                        var requeued=inspect.basicGet(queue,false);
                        assertMessage(requeued,unknown.executionId());
                        assertTrue(requeued.getEnvelope().isRedeliver());
                        assertNull(inspect.basicGet(queue,false));
                        inspect.basicAck(requeued.getEnvelope().getDeliveryTag(),false);
                        // This native topology is exclusive to the isolated vhost fixture.
                        inspect.queueDelete(queue);
                        inspect.exchangeDelete(exchange);
                    }
                }
                }
                assertEquals("COMPLETED",db.getCollection(ROOTS).find(eq("_id",accepted.executionId())).first().getString("status"));
                assertEquals("COMPLETED",db.getCollection(ROOTS).find(eq("_id",fresh.executionId())).first().getString("status"));
                assertEquals("RUNNING",db.getCollection(ROOTS).find(eq("_id",unknown.executionId())).first().getString("status"));
                assertEquals("EFFECT_PREPARED",db.getCollection(ROOTS).find(eq("_id",unknown.executionId())).first().getString("nativeAttemptState"));
                assertEquals(3L,db.getCollection(NativeExecutionClaimStore.SLOTS).countDocuments());
                assertEquals("RELEASED",db.getCollection(NativeExecutionClaimStore.SLOTS).find(eq("_id",accepted.executionId())).first().getString("status"));
                assertEquals("HELD",db.getCollection(NativeExecutionClaimStore.SLOTS).find(eq("_id",unknown.executionId())).first().getString("status"));
                assertEquals(1L,db.getCollection(GUARDS).find(eq("_id",org)).first().getLong("concurrencyInUse"));
                assertEquals(11L,db.getCollection(JOURNAL).countDocuments());
                assertEquals(11L,db.getCollection(DELIVERY).countDocuments());
                assertEquals(4L,db.getCollection(NativeExecutionClaimStore.RESULTS).countDocuments());
                assertEquals(3L,UsageBucketIdentity.verifiedCount(daily,db.getCollection(USAGE).find(eq("_id",daily.get("_id"))).first()));
                System.out.println("PASS: actual manual roots, pre-claim tenant key scope and exact key pin, rotation/relabel denial, ciphertext-authenticated native Rabbit ACK, denied seal requeues unacknowledged; no production consumer");
            } finally { db.drop(); }
        }
    }

    private enum EarlyPublish { ROUTED, AMBIGUOUS, EXPIRED }

    private static void verifyEarlyDelivery(MongoDatabase db,Connection connection,DispatchOutboxStore dispatchStore,
                                            NativeExecutionClaimStore claims,ClassifiedPayloadProtection protection,
                                            MutableClock clock,String org,String executionId,EarlyPublish scenario) throws Exception {
        var intent=new DispatchOutboxStore.Intent(org,executionId,0);
        var envelope=new DispatchPublishPort.Envelope(1,executionId,0,executionId+":0");
        var dispatch=db.getCollection(DISPATCH);
        var roots=db.getCollection(ROOTS);
        var gate=new CountDownLatch(1);
        var deliveryRef=new AtomicReference<Future<RabbitNativeDispatchPullWorker.Outcome>>();
        // The spy only signals an observed real majority read; it never supplies a decision,
        // fabricates a broker response or skips any production authorization/claim logic.
        var observedClaims=spy(claims);
        doAnswer(invocation->{
            var state=(NativeExecutionClaimStore.HandoffState)invocation.callRealMethod();
            if(state==NativeExecutionClaimStore.HandoffState.PUBLISHING)gate.countDown();
            return state;
        }).when(observedClaims).checkPublisherHandoff(
                ArgumentMatchers.eq(envelope),any(NativeExecutionClaimStore.AwaitingPublisher.class),anyLong());
        var handler=new NativeExecutionDeliveryHandler(observedClaims,java.util.Optional.of(protection),Duration.ofHours(1),"early-worker");
        try(var nativeSender=new RabbitNativeDispatchPublisher(connection);
            var worker=new RabbitNativeDispatchPullWorker(connection,handler);
            var executor=Executors.newSingleThreadExecutor()) {
            var publisher=new DispatchLeasePublisher(dispatchStore,(offered,wait)->{
                assertEquals(envelope,offered);
                assertEquals(DispatchPublishPort.Result.ROUTED,nativeSender.publish(offered,wait));
                // Withhold the result from the actual coordinator: the message is in Rabbit,
                // but the publisher has not yet been permitted to write SENT.
                deliveryRef.set(executor.submit(worker::pollOne));
                try { assertTrue(gate.await(5,TimeUnit.SECONDS),"worker must observe real pre-confirm PUBLISHING"); }
                catch(InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return fail("Publisher choreography interrupted");
                }
                assertFalse(deliveryRef.get().isDone());
                assertEquals("PUBLISHING",dispatch.find(eq("_id",envelope.intentId())).first().getString("status"));
                assertUnclaimed(db,org,executionId);
                if(scenario==EarlyPublish.EXPIRED)clock.advance(Duration.ofSeconds(31));
                // Lost handoff evidence after actual broker delivery is deliberately ambiguous.
                return scenario==EarlyPublish.AMBIGUOUS ? DispatchPublishPort.Result.AMBIGUOUS : DispatchPublishPort.Result.ROUTED;
            },clock);
            var expectedPublish=switch(scenario) {
                case ROUTED -> DispatchLeasePublisher.Outcome.SENT;
                case AMBIGUOUS -> DispatchLeasePublisher.Outcome.BLOCKED;
                case EXPIRED -> DispatchLeasePublisher.Outcome.STALE_OR_UNCERTAIN;
            };
            assertEquals(expectedPublish,publisher.publish(dispatchStore.claim(intent,"early-publisher").orElseThrow(),Duration.ofSeconds(10)));
            var result=deliveryRef.get().get(5,TimeUnit.SECONDS);
            try(var inspect=connection.createChannel()) {
                String queue=RabbitNativeDispatchDelivery.QUEUE;
                if(scenario==EarlyPublish.ROUTED) {
                    assertEquals(RabbitNativeDispatchPullWorker.Outcome.ACK_SENT,result);
                    assertFalse(worker.stopped());
                    assertEquals("SENT",dispatch.find(eq("_id",envelope.intentId())).first().getString("status"));
                    assertEquals("COMPLETED",roots.find(eq("_id",executionId)).first().getString("status"));
                    assertEquals(1L,db.getCollection(JOURNAL).countDocuments(new Document("rootRunId",executionId).append("action","WORKER_CLAIM")));
                    assertEquals(2L,db.getCollection(NativeExecutionClaimStore.RESULTS).countDocuments(eq("rootExecutionId",executionId)));
                } else {
                    assertEquals(RabbitNativeDispatchPullWorker.Outcome.STOPPED,result);
                    assertTrue(worker.stopped());
                    assertEquals(RabbitNativeDispatchPullWorker.Outcome.STOPPED,worker.pollOne());
                    if(scenario==EarlyPublish.EXPIRED)assertTrue(dispatchStore.freezeExpiredPublishing(intent));
                    assertEquals("RECONCILIATION_REQUIRED",dispatch.find(eq("_id",envelope.intentId())).first().getString("status"));
                    assertUnclaimed(db,org,executionId);
                    var returned=inspect.basicGet(queue,false);
                    assertMessage(returned,executionId);
                    assertTrue(returned.getEnvelope().isRedeliver());
                    // Fixture cleanup only. The product worker did not ACK, NACK or repull.
                    inspect.basicAck(returned.getEnvelope().getDeliveryTag(),false);
                }
                assertNull(inspect.basicGet(queue,false));
            }
        }
    }

    private static void assertUnclaimed(MongoDatabase db,String org,String executionId) {
        assertEquals("QUEUED",db.getCollection(ROOTS).find(eq("_id",executionId)).first().getString("status"));
        assertEquals(0L,db.getCollection(NativeExecutionClaimStore.SLOTS).countDocuments(eq("_id",executionId)));
        assertEquals(0L,db.getCollection(NativeExecutionClaimStore.RESULTS).countDocuments(eq("rootExecutionId",executionId)));
        assertEquals(0L,db.getCollection(JOURNAL).countDocuments(new Document("rootRunId",executionId).append("action","WORKER_CLAIM")));
        assertEquals(0L,db.getCollection(GUARDS).find(eq("_id",org)).first().getLong("concurrencyInUse"));
    }

    private MountedAdmissionHmacKey mountedAdmissionHmac(String version) throws Exception {
        Path key=privateSyntheticKey("admission-hmac-");
        return MountedAdmissionHmacKey.load(version,key);
    }

    /** Generate synthetic KEK once in a private POSIX file; exercise the actual mounted provider. */
    private MountedPayloadKeyRing mountedFixtureKeys(String org,String version) throws Exception {
        Path key=privateSyntheticKey("native-kek-");
        return MountedPayloadKeyRing.load(List.of(new MountedPayloadKeyRing.TenantFiles(org,version,
                List.of(new MountedPayloadKeyRing.VersionFile(version,key)))));
    }

    private Path privateSyntheticKey(String prefix) throws Exception {
        Path key=Files.createTempFile(keyDirectory.toRealPath(),prefix,".key",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        byte[] generated=new byte[32];
        try {
            new java.security.SecureRandom().nextBytes(generated);
            Files.write(key,generated);
        } finally {
            java.util.Arrays.fill(generated,(byte)0);
        }
        Files.setPosixFilePermissions(key,PosixFilePermissions.fromString("r--------"));
        return key;
    }
    private static WorkflowVersion nativeSnapshot(String org,String id,int version) {
        var draft=new WorkflowDefinition();
        draft.setId(id); draft.setOrganizationId(org); draft.setName("Synthetic");
        draft.setStatus(WorkflowStatus.PUBLISHED); draft.setPublishedVersion(version);
        var first=nativeTask("hash-one","hash-two"); var last=nativeTask("hash-two",null);
        draft.setTasks(List.of(first,last));
        draft.setTrigger(TriggerConfig.builder().type(TriggerType.MANUAL).build());
        draft.setInputs(List.of()); draft.setVariables(java.util.Map.of());
        var snapshot=new WorkflowVersionSnapshotMapper().toSnapshot(draft,version,WorkflowVersionSnapshotType.PUBLISHED,
                "synthetic-actor",null,null,null);
        snapshot.setId(UUID.randomUUID().toString());
        return snapshot;
    }
    private static WorkflowTask nativeTask(String id,String next) {
        var task=new WorkflowTask(); task.setTaskId(id); task.setType(TaskType.DATA_TRANSFORM); task.setNextTaskId(next);
        var params=new DataTransformTaskParameters(); params.setOperation(TransformOperation.CALCULATE_HASH);
        params.setExpression("SHA-256"); params.setInputData("synthetic-literal"); task.setParameters(params);
        return task;
    }

    private static String state(MongoDatabase db,String root) {
        return db.getCollection(DISPATCH).find(eq("_id",root+":0")).first().getString("status");
    }
    private static void assertMessage(com.rabbitmq.client.GetResponse message,String root) throws Exception {
        assertNotNull(message);
        assertEquals(root+":0",message.getProps().getMessageId());
        assertEquals(2,message.getProps().getDeliveryMode());
        var tree=new com.fasterxml.jackson.databind.ObjectMapper().readTree(message.getBody());
        assertEquals(4,tree.size());
        assertEquals(1,tree.get("schemaVersion").intValue());
        assertEquals(root,tree.get("executionId").textValue());
        assertEquals(0L,tree.get("wakeGeneration").longValue());
        assertEquals(root+":0",tree.get("intentId").textValue());
    }
    private static final class MutableClock extends Clock {
        private final AtomicLong millis;
        MutableClock(Instant initial) { millis=new AtomicLong(initial.toEpochMilli()); }
        void advance(Duration duration) { millis.addAndGet(duration.toMillis()); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) {
            if(!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException();
            return this;
        }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis.get()); }
    }

    private static Document guard(String id) {
        return new Document("_id",id).append("state","READY").append("protocol",1)
                .append("authorityRevision",1L).append("serialization",0L);
    }
    private static void prepare(MongoDatabase db,ClientSession session,ObjectId actor,String org,String id,String root) {
        // Non-worker synthetic publication fixture; never an actual source authorization.
        var graph=NativeGraphAdmissionFixture.syntheticBinding(org);
        db.getCollection(ADMISSIONS).insertOne(session,graph.stamp(new Document("_id",id)
                .append("organizationId",org).append("actorRef",actor.toHexString()).append("originNamespace","MANUAL_V1")
                .append("rootExecutionId",root).append("workflowId","wf").append("workflowDefinitionId","wf")
                .append("workflowVersion",1).append("pool","PRODUCTION").append("quotaAccountingProtocol",1).append("quotaState","PREPARED")));
        db.getCollection(ROOTS).insertOne(session,graph.stamp(new Document("_id",root).append("organizationId",org)
                .append("createdBy",actor.toHexString()).append("admissionId",id).append("workflowId","wf")
                .append("workflowDefinitionId","wf").append("workflowVersion",1).append("pool","PRODUCTION")
                .append("status","QUEUED").append("executionType","ASYNC").append("triggeredBy","MANUAL")
                .append("wakeGeneration",0L).append("workerFence",0L)));
    }
}
