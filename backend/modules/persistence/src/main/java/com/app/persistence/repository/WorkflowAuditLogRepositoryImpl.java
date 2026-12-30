package com.app.persistence.repository;

import com.app.common.entity.WorkflowAuditLog;
import com.app.common.enums.WorkflowAuditAction;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.support.PageableExecutionUtils;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Repository
@RequiredArgsConstructor
public class WorkflowAuditLogRepositoryImpl implements WorkflowAuditLogRepositoryCustom {

    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;
    private static final Sort DEFAULT_SORT = Sort.by(Sort.Direction.DESC, "timestamp");

    private final MongoTemplate mongoTemplate;

    @Override
    public Page<WorkflowAuditLog> searchByOrganizationId(
            String organizationId,
            String workflowDefinitionId,
            WorkflowAuditAction action,
            String actor,
            Instant from,
            Instant to,
            Pageable pageable) {
        if (organizationId == null || organizationId.isBlank()) {
            throw new IllegalArgumentException("organizationId is required");
        }

        List<Criteria> criteriaList = new ArrayList<>();
        criteriaList.add(Criteria.where("organizationId").is(organizationId.trim()));

        if (workflowDefinitionId != null && !workflowDefinitionId.isBlank()) {
            criteriaList.add(Criteria.where("workflowDefinitionId").is(workflowDefinitionId.trim()));
        }

        if (action != null) {
            criteriaList.add(Criteria.where("action").is(action.name()));
        }

        if (actor != null && !actor.isBlank()) {
            String escapedActor = Pattern.quote(actor.trim());
            criteriaList.add(new Criteria().orOperator(
                    Criteria.where("actorEmail").regex(escapedActor, "i"),
                    Criteria.where("actorUserId").regex(escapedActor, "i")
            ));
        }

        if (from != null || to != null) {
            Criteria timestampCriteria = Criteria.where("timestamp");
            if (from != null) {
                timestampCriteria.gte(from);
            }
            if (to != null) {
                timestampCriteria.lte(to);
            }
            criteriaList.add(timestampCriteria);
        }

        Criteria combined = new Criteria().andOperator(criteriaList.toArray(new Criteria[0]));
        Pageable effectivePageable = resolvePageable(pageable);

        Query findQuery = new Query(combined).with(effectivePageable);
        Query countQuery = new Query(combined);

        List<WorkflowAuditLog> content = mongoTemplate.find(findQuery, WorkflowAuditLog.class);
        return PageableExecutionUtils.getPage(
                content,
                effectivePageable,
                () -> mongoTemplate.count(countQuery, WorkflowAuditLog.class));
    }

    private Pageable resolvePageable(Pageable pageable) {
        if (pageable == null || pageable.isUnpaged()) {
            return PageRequest.of(0, DEFAULT_PAGE_SIZE, DEFAULT_SORT);
        }
        int pageNumber = Math.max(pageable.getPageNumber(), 0);
        int pageSize = Math.min(Math.max(pageable.getPageSize(), 1), MAX_PAGE_SIZE);
        Sort sort = pageable.getSort().isSorted() ? pageable.getSort() : DEFAULT_SORT;
        return PageRequest.of(pageNumber, pageSize, sort);
    }
}
