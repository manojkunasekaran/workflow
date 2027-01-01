package com.app.persistence.repository;

import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.entity.TriggerRegistration;
import com.app.common.model.trigger.TriggerType;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;
import org.springframework.data.mongodb.repository.Update;
import java.time.Instant;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface TriggerRegistrationRepository extends MongoRepository<TriggerRegistration, String> {

    Optional<TriggerRegistration> findByWorkflowDefinitionId(String workflowDefinitionId);

    Optional<TriggerRegistration> findByCallbackTokenHash(String callbackTokenHash);

    List<TriggerRegistration> findByTriggerTypeAndStatus(TriggerType triggerType, TriggerRegistrationStatus status);

    Optional<TriggerRegistration> findByMcpToolNameAndStatus(String mcpToolName, TriggerRegistrationStatus status);
    /** Targeted telemetry only; cannot resurrect a rotated/deactivated registration. */
    @Query("{ '_id': ?0, 'workflowDefinitionId': ?1, 'callbackTokenHash': ?2, 'triggerType': 'WEBHOOK', 'status': 'ACTIVE' }")
    @Update("{ '$set': { 'lastInboundAt': ?3, 'consecutiveFailures': 0 }, '$unset': { 'lastErrorMessage': '', 'lastErrorAt': '' } }")
    long recordActiveWebhookInbound(String registrationId, String workflowDefinitionId,
                                    String callbackTokenHash, Instant receivedAt);
    /**
     * Aggregate only. No event-per-failure collection growth, no secret/body,
     * no lifecycle transition and no overflow after saturation.
     */
    @Query("{ '_id': ?0, 'workflowDefinitionId': ?1, 'callbackTokenHash': ?2, 'triggerType': 'WEBHOOK', 'status': 'ACTIVE', '$or': [ { 'verificationFailureCount': { '$exists': false } }, { 'verificationFailureCount': { '$type': ['int', 'long'], '$gte': 0, '$lt': ?5 } } ] }")
    @Update("{ '$inc': { 'verificationFailureCount': 1 }, '$set': { 'lastVerificationFailureAt': ?3, 'lastVerificationFailureReason': ?4 } }")
    long recordActiveWebhookVerificationFailure(String registrationId, String workflowDefinitionId,
                                                String callbackTokenHash, Instant failedAt,
                                                String closedReason, long saturationLimit);
}
