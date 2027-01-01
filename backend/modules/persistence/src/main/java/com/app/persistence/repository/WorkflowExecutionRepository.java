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

    /**
     * Claim a single observed execution state without replacing the document.
     * The caller supplies only an eligible pre-running state; MongoDB checks the
     * predicate and updates the document in one operation.
     */
    @Query("{ '_id': ?0, 'status': { '$eq': ?1, '$in': ['PENDING', 'QUEUED', 'PAUSED'] } }")
    @Update("{ '$set': { 'status': 'RUNNING', 'endTime': null }, '$currentDate': { 'updatedAt': true } }")
    long claimRunning(String executionId, WorkflowExecutionStatus expectedStatus);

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

