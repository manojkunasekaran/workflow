package com.app.persistence.repository;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;
import org.springframework.data.mongodb.repository.Update;
import org.springframework.stereotype.Repository;

import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowExecution;
import com.app.common.model.ExecutionListSummary;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface WorkflowExecutionRepository extends MongoRepository<WorkflowExecution, String> {

    @Query(value = "{ '_id': ?0, " + LegacyExecutionPredicate.FILTER + " }",
            collation = LegacyExecutionPredicate.BINARY)
    Optional<WorkflowExecution> findLegacyById(String executionId);

    @Query(value = "{ '_id': ?0, 'organizationId': ?1, " + LegacyExecutionPredicate.FILTER + " }",
            collation = LegacyExecutionPredicate.BINARY)
    Optional<WorkflowExecution> findLegacyByIdAndOrganizationId(String executionId, String organizationId);

    /** Atomically claim an observed pre-running state, only on a strictly legacy root. */
    @Query(value = "{ '_id': ?0, 'organizationId': ?1,"
            + " 'status': { '$eq': ?2, '$in': ['PENDING', 'QUEUED', 'PAUSED'] }, "
            + LegacyExecutionPredicate.FILTER + " }", collation = LegacyExecutionPredicate.BINARY)
    @Update("{ '$set': { 'status': 'RUNNING', 'endTime': null }, '$currentDate': { 'updatedAt': true } }")
    long claimLegacyRunning(String executionId, String organizationId, WorkflowExecutionStatus expectedStatus);

    /** Atomically requeue only the observed legacy pause, without replacing the root. */
    @Query(value = "{ '_id': ?0, 'organizationId': ?1, 'status': 'PAUSED', 'currentTaskId': ?2,"
            + " '$and': [{ '$expr': { '$eq': [ { '$type': '$currentTaskId' }, 'string' ] } }], "
            + LegacyExecutionPredicate.FILTER + " }", collation = LegacyExecutionPredicate.BINARY)
    @Update("{ '$set': { 'status': 'QUEUED', 'endTime': null }, '$currentDate': { 'updatedAt': true } }")
    long queueLegacyContinuation(String executionId, String organizationId, String currentTaskId);

    Optional<WorkflowExecution> findByIdAndOrganizationId(String id, String organizationId);

    long countByWorkflowDefinitionIdInAndTargetTaskIdIsNull(Collection<String> workflowDefinitionIds);

    long countByWorkflowDefinitionIdInAndTargetTaskIdIsNullAndStatus(
            Collection<String> workflowDefinitionIds,
            WorkflowExecutionStatus status);

    long countByWorkflowDefinitionIdAndTargetTaskIdIsNull(String workflowDefinitionId);

    long countByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
            String workflowDefinitionId,
            WorkflowExecutionStatus status);

    Optional<WorkflowExecution> findFirstByWorkflowDefinitionIdInAndTargetTaskIdIsNullOrderByStartTimeDesc(
            Collection<String> workflowDefinitionIds);

    Optional<WorkflowExecution> findFirstByWorkflowDefinitionIdAndTargetTaskIdIsNullOrderByStartTimeDesc(
            String workflowDefinitionId);

    List<WorkflowExecution> findTop10ByWorkflowDefinitionIdAndTargetTaskIdIsNullOrderByStartTimeDesc(
            String workflowDefinitionId);

    Page<WorkflowExecution> findByWorkflowDefinitionIdInAndTargetTaskIdIsNullAndStatus(
            Collection<String> workflowDefinitionIds,
            WorkflowExecutionStatus status,
            Pageable pageable);

    Page<WorkflowExecution> findByWorkflowDefinitionIdAndTargetTaskIdIsNullAndStatus(
            String workflowDefinitionId,
            WorkflowExecutionStatus status,
            Pageable pageable);

    /** Only the history row metadata may cross the Mongo-to-service boundary. */
    @Query(value = """
            { 'organizationId': ?0, 'targetTaskId': null,
              '$expr': { '$and': [
                { '$eq': [ { '$type': '$organizationId' }, 'string' ] },
                { '$in': [ { '$type': '$targetTaskId' }, ['null', 'missing'] ] }
              ] } }
            """,
            fields = """
            { '_id': 1, 'workflowId': 1, 'workflowDefinitionId': 1, 'workflowVersion': 1,
              'triggeredBy': 1, 'status': 1, 'startTime': 1, 'endTime': 1,
              'currentTaskId': 1, 'nextTaskId': 1,
              'taskExecutionSummaries.taskDefinitionId': 1, 'taskExecutionSummaries.status': 1 }
            """, collation = "{ 'locale': 'simple' }", hint = "execution_history_org_root_start_id")
    Page<ExecutionListSummary> findHistorySummaries(String organizationId, Pageable pageable);
}

