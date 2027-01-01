package com.app.tests.e2e.support;

import com.app.common.constant.ExecutionProtocol;
import com.app.common.entity.WorkflowAuditLog;
import com.app.common.entity.Organization;
import com.app.common.entity.AuthSession;
import com.app.common.entity.TriggerRegistration;
import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.model.trigger.TriggerType;
import com.app.common.entity.WorkflowExecution;
import com.app.common.model.ExecutionListSummary;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowAuditAction;
import com.app.persistence.repository.WorkflowAuditLogRepositoryCustom;
import org.bson.types.ObjectId;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.annotation.CreatedBy;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedBy;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.objenesis.ObjenesisHelper;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Currency;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * In-memory dynamic JDK proxy factory for Spring Data {@link MongoRepository} interfaces,
 * supporting camelCase-safe derived query methods, {@code Auditable}/{@link AuditorAware} hooks,
 * defensive deep-cloning, monotonic {@link ObjectId} string IDs, insertion-order preservation,
 * unique compound index enforcement on {@link WorkflowVersion}, and
 * {@link WorkflowAuditLogRepositoryCustom}.
 */
public class InMemoryMongoRepositoryFactory {

    private static final Pattern ORDER_TOKEN_PATTERN = Pattern.compile("([A-Z][a-zA-Z0-9]*?)(Asc|Desc)(?=[A-Z]|$)");
    private static final Pattern ORDER_BY_SPLIT_PATTERN = Pattern.compile("(?<=[a-z0-9])OrderBy(?=[A-Z])");
    private static final Pattern OR_SPLIT_PATTERN = Pattern.compile("(?<=[a-z0-9])Or(?=[A-Z])");
    private static final Pattern AND_SPLIT_PATTERN = Pattern.compile("(?<=[a-z0-9])And(?=[A-Z])");

    private final ConcurrentHashMap<Class<?>, Map<Object, Object>> stores = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Class<?>, ConcurrentHashMap<Object, Long>> insertionSequences = new ConcurrentHashMap<>();
    private final AtomicLong sequenceCounter = new AtomicLong(0L);
    private final ObjectProvider<AuditorAware<String>> auditorAwareProvider;

    public InMemoryMongoRepositoryFactory(ObjectProvider<AuditorAware<String>> auditorAwareProvider) {
        this.auditorAwareProvider = auditorAwareProvider;
    }

    public void clearAll() {
        stores.values().forEach(Map::clear);
        insertionSequences.values().forEach(Map::clear);
    }

    public Map<Object, Object> storeFor(Class<?> entityClass) {
        return stores.computeIfAbsent(entityClass, k -> Collections.synchronizedMap(new LinkedHashMap<>()));
    }

    private ConcurrentHashMap<Object, Long> sequenceFor(Class<?> entityClass) {
        return insertionSequences.computeIfAbsent(entityClass, k -> new ConcurrentHashMap<>());
    }

    @SuppressWarnings("unchecked")
    public <T> T createRepository(Class<T> repositoryInterface) {
        Class<?> entityClass = resolveEntityClass(repositoryInterface);
        Map<Object, Object> store = storeFor(entityClass);
        ConcurrentHashMap<Object, Long> seqById = sequenceFor(entityClass);
        RepositoryHandler handler = new RepositoryHandler(repositoryInterface, entityClass, store, seqById);
        return (T) Proxy.newProxyInstance(
                repositoryInterface.getClassLoader(),
                new Class<?>[]{repositoryInterface},
                handler);
    }

    private static Class<?> resolveEntityClass(Class<?> repoInterface) {
        for (Type generic : repoInterface.getGenericInterfaces()) {
            Class<?> found = extractDomainClassFromType(generic);
            if (found != null) {
                return found;
            }
        }
        throw new IllegalArgumentException("Could not resolve entity class for repository: " + repoInterface.getName());
    }

    private static Class<?> extractDomainClassFromType(Type type) {
        if (type instanceof ParameterizedType pt) {
            Type raw = pt.getRawType();
            if (raw instanceof Class<?> rawClass && MongoRepository.class.isAssignableFrom(rawClass)) {
                Type entityArg = pt.getActualTypeArguments()[0];
                if (entityArg instanceof Class<?> cls) {
                    return cls;
                }
            }
            if (raw instanceof Class<?> rawClass) {
                return resolveEntityClass(rawClass);
            }
        } else if (type instanceof Class<?> cls && MongoRepository.class.isAssignableFrom(cls)) {
            return resolveEntityClass(cls);
        }
        return null;
    }

    private final class RepositoryHandler implements InvocationHandler {

        private final Class<?> repositoryInterface;
        private final Class<?> entityClass;
        private final Map<Object, Object> store;
        private final ConcurrentHashMap<Object, Long> seqById;
        private final Field idField;

        RepositoryHandler(
                Class<?> repositoryInterface,
                Class<?> entityClass,
                Map<Object, Object> store,
                ConcurrentHashMap<Object, Long> seqById) {
            this.repositoryInterface = repositoryInterface;
            this.entityClass = entityClass;
            this.store = store;
            this.seqById = seqById;
            this.idField = findIdField(entityClass);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (method.getDeclaringClass() == Object.class) {
                return switch (name) {
                    case "toString" -> "InMemoryProxy[" + repositoryInterface.getSimpleName() + "]";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> method.invoke(this, args);
                };
            }

            // Custom WorkflowAuditLogRepositoryCustom support
            if ("searchByOrganizationId".equals(name) && entityClass == WorkflowAuditLog.class) {
                return searchAuditLogs(
                        (String) args[0],
                        (String) args[1],
                        (WorkflowAuditAction) args[2],
                        (String) args[3],
                        (Instant) args[4],
                        (Instant) args[5],
                        (Pageable) args[6]);
            }

            // Test-only mirror of the explicit repository protocol gate. Real
            // BSON validation (arrays and mixed native keys) is covered by Mongo IT.
            if (entityClass == WorkflowExecution.class
                    && Set.of("findLegacyById", "findLegacyByIdAndOrganizationId",
                            "claimLegacyRunning", "queueLegacyContinuation").contains(name)) {
                synchronized (store) {
                    WorkflowExecution execution = (WorkflowExecution) store.get(args[0]);
                    boolean eligible = execution != null && execution.getOrganizationId() != null
                            && !execution.getOrganizationId().isBlank()
                            && ExecutionProtocol.LEGACY_V1.equals(execution.getExecutionProtocol())
                            && execution.getStatus() != null
                            && (args.length == 1 || Objects.equals(execution.getOrganizationId(), args[1]));
                    if (name.startsWith("findLegacy")) {
                        return eligible ? Optional.of(deepCopy(execution)) : Optional.empty();
                    }
                    if (!eligible) {
                        return 0L;
                    }

                    WorkflowExecutionStatus next;
                    if ("claimLegacyRunning".equals(name)) {
                        if (execution.getStatus() != args[2]
                                || !Set.of(WorkflowExecutionStatus.PENDING, WorkflowExecutionStatus.QUEUED,
                                        WorkflowExecutionStatus.PAUSED).contains(execution.getStatus())) {
                            return 0L;
                        }
                        next = WorkflowExecutionStatus.RUNNING;
                    } else {
                        if (execution.getStatus() != WorkflowExecutionStatus.PAUSED || execution.getCurrentTaskId() == null
                                || !execution.getCurrentTaskId().equals(args[2])) {
                            return 0L;
                        }
                        next = WorkflowExecutionStatus.QUEUED;
                    }
                    WorkflowExecution updated = (WorkflowExecution) deepCopy(execution);
                    updated.setStatus(next);
                    updated.setEndTime(null);
                    updated.setUpdatedAt(Instant.now());
                    store.put(args[0], updated);
                    return 1L;
                }
            }

            // Test-only mirror of the non-upserting session tenant switch.
            if ("switchLiveOrganization".equals(name) && entityClass == AuthSession.class) {
                synchronized (store) {
                    AuthSession session = (AuthSession) store.get(args[0]);
                    if (session == null || !Objects.equals(session.getUserId(), args[1])
                            || !Objects.equals(session.getActiveOrganizationId(), args[2])
                            || session.getExpiresAt() == null
                            || !session.getExpiresAt().isAfter((Instant) args[3])
                            || Objects.equals(session.getActiveOrganizationId(), args[4])
                            || !Objects.equals(session.getAuthenticationProtocol(), args[5])
                            || !Objects.equals(session.getAuthenticationGrantEpoch(), args[6])) return 0L;
                    AuthSession updated = (AuthSession) deepCopy(session);
                    updated.setActiveOrganizationId((String) args[4]);
                    store.put(args[0], updated);
                    return 1L;
                }
            }

            // Test-only history projection.
            if ("findHistorySummaries".equals(name) && entityClass == WorkflowExecution.class) {
                return findHistorySummaries((String) args[0], (Pageable) args[1]);
            }

            // Test-only exact mirror of targeted webhook telemetry @Update methods.
            // Actual mapping, saturation and rotation are verified against MongoDB
            // by WebhookRegistrationTelemetryMongoIT, not by this in-memory fixture.
            if (entityClass == TriggerRegistration.class
                    && ("recordActiveWebhookInbound".equals(name) || "recordActiveWebhookVerificationFailure".equals(name))) {
                synchronized (store) {
                    TriggerRegistration registration = (TriggerRegistration) store.get(args[0]);
                    if (registration == null || registration.getStatus() != TriggerRegistrationStatus.ACTIVE
                            || registration.getTriggerType() != TriggerType.WEBHOOK
                            || !Objects.equals(args[1], registration.getWorkflowDefinitionId())
                            || !Objects.equals(args[2], registration.getCallbackTokenHash())) return 0L;
                    TriggerRegistration updated = (TriggerRegistration) deepCopy(registration);
                    if ("recordActiveWebhookVerificationFailure".equals(name)) {
                        Long count = registration.getVerificationFailureCount();
                        long current = count == null ? 0L : count;
                        long limit = ((Number) args[5]).longValue();
                        if (current < 0 || current >= limit || current == Long.MAX_VALUE) return 0L;
                        updated.setVerificationFailureCount(current + 1L);
                        updated.setLastVerificationFailureAt((Instant) args[3]);
                        updated.setLastVerificationFailureReason((String) args[4]);
                    } else {
                        if (Objects.equals(registration.getLastInboundAt(), args[3])
                                && registration.getConsecutiveFailures() == 0
                                && registration.getLastErrorAt() == null
                                && registration.getLastErrorMessage() == null) return 0L;
                        updated.setLastInboundAt((Instant) args[3]);
                        updated.setConsecutiveFailures(0);
                        updated.setLastErrorAt(null);
                        updated.setLastErrorMessage(null);
                    }
                    // Do not call saveOne: production @Update never overwrites
                    // credentials, lifecycle/config or auditing timestamps.
                    store.put(args[0], updated);
                    return 1L;
                }
            }

            // Typed organization settings changes/rename, same current-revision
            // and null-parent conditions as OrganizationRepository @Update.
            if (entityClass == Organization.class && "updateDisplayName".equals(name)) {
                synchronized (store) {
                    Organization org = (Organization) store.get(args[0]);
                    if (org == null || (Objects.equals(org.getName(), args[1])
                            && Objects.equals(org.getUpdatedAt(), args[2]))) return 0L;
                    Organization updated = (Organization) deepCopy(org);
                    updated.setName((String) args[1]);
                    updated.setUpdatedAt((Instant) args[2]);
                    store.put(args[0], updated);
                    return 1L;
                }
            }
            if (entityClass == Organization.class) {
                String namespace = switch (name) {
                    case "compareAndSetWebhookSettings", "initializeWebhookSettings" -> "webhooks";
                    case "compareAndSetAppearanceSettings", "initializeAppearanceSettings" -> "appearance";
                    case "compareAndSetMcpSettings", "initializeMcpSettings" -> "mcp";
                    default -> null;
                };
                if (namespace != null) {
                    synchronized (store) {
                        Organization org = (Organization) store.get(args[0]);
                        if (org == null || !Objects.equals(org.getSettingsRevision(), args[1])) return 0L;
                        boolean initialize = name.startsWith("initialize");
                        if (initialize && org.getSettings() != null) return 0L;
                        if (!initialize && org.getSettings() == null)
                            throw new IllegalStateException("Cannot update null settings parent");
                        Organization updated = (Organization) deepCopy(org);
                        Map<String, Object> settings = updated.getSettings() == null
                                ? new LinkedHashMap<>() : new LinkedHashMap<>(updated.getSettings());
                        settings.put(namespace, deepCopy(args[2]));
                        updated.setSettings(settings);
                        updated.setSettingsRevision(((Number) args[3]).longValue());
                        updated.setUpdatedAt((Instant) args[4]);
                        store.put(args[0], updated);
                        return 1L;
                    }
                }
            }

            // Standard CrudRepository / ListCrudRepository / PagingAndSortingRepository / MongoRepository methods
            switch (name) {
                case "save":
                    if (args[0] instanceof Iterable<?> iterable) {
                        return saveAll(iterable);
                    }
                    return saveOne(args[0]);
                case "insert":
                    if (args[0] instanceof Iterable<?> iterable) {
                        return insertAll(iterable);
                    }
                    return insertOne(args[0]);
                case "saveAll":
                    return saveAll((Iterable<?>) args[0]);
                case "findById":
                    return Optional.ofNullable(args[0] != null ? deepCopy(store.get(args[0])) : null);
                case "existsById":
                    return args[0] != null && store.containsKey(args[0]);
                case "findAll":
                    return handleFindAll(args);
                case "findAllById":
                    return findAllById((Iterable<?>) args[0]);
                case "count":
                    return (long) store.size();
                case "deleteById":
                    if (args[0] != null) {
                        store.remove(args[0]);
                        seqById.remove(args[0]);
                    }
                    return null;
                case "delete":
                    Object delId = getFieldValue(args[0], idField);
                    if (delId != null) {
                        store.remove(delId);
                        seqById.remove(delId);
                    }
                    return null;
                case "deleteAllById":
                    for (Object id : (Iterable<?>) args[0]) {
                        if (id != null) {
                            store.remove(id);
                            seqById.remove(id);
                        }
                    }
                    return null;
                case "deleteAll":
                    if (args == null || args.length == 0) {
                        synchronized (store) {
                            store.clear();
                            seqById.clear();
                        }
                    } else if (args[0] instanceof Iterable<?> iterable) {
                        for (Object entity : iterable) {
                            Object id = getFieldValue(entity, idField);
                            if (id != null) {
                                store.remove(id);
                                seqById.remove(id);
                            }
                        }
                    }
                    return null;
                default:
                    return executeDerivedQuery(method, args != null ? args : new Object[0]);
            }
        }

        private List<Object> snapshotValues() {
            synchronized (store) {
                return new ArrayList<>(store.values());
            }
        }

        private Object handleFindAll(Object[] args) {
            List<Object> all = snapshotValues();
            if (args == null || args.length == 0) {
                return deepCopyList(all);
            }
            if (args[0] instanceof Sort sort) {
                applySort(all, sort, idField, seqById);
                return deepCopyList(all);
            }
            if (args[0] instanceof Pageable pageable) {
                return toPage(all, pageable, Sort.unsorted());
            }
            return deepCopyList(all);
        }

        private List<Object> findAllById(Iterable<?> ids) {
            List<Object> result = new ArrayList<>();
            for (Object id : ids) {
                if (id != null) {
                    Object found = store.get(id);
                    if (found != null) {
                        result.add(deepCopy(found));
                    }
                }
            }
            return result;
        }

        private List<Object> saveAll(Iterable<?> entities) {
            List<Object> result = new ArrayList<>();
            for (Object entity : entities) {
                result.add(saveOne(entity));
            }
            return result;
        }

        private List<Object> insertAll(Iterable<?> entities) {
            List<Object> result = new ArrayList<>();
            for (Object entity : entities) {
                result.add(insertOne(entity));
            }
            return result;
        }

        private Object insertOne(Object entity) {
            Object existingId = getFieldValue(entity, idField);
            if (existingId != null && !(existingId instanceof String s && s.isBlank()) && store.containsKey(existingId)) {
                throw new DuplicateKeyException(
                        "Duplicate key '" + existingId + "' for " + entityClass.getSimpleName());
            }
            return saveOne(entity);
        }

        private Object saveOne(Object entity) {
            synchronized (store) {
                Object id = getFieldValue(entity, idField);
                boolean isNew = false;
                if (id == null || (id instanceof String s && s.isBlank())) {
                    isNew = true;
                    if (idField.getType() == ObjectId.class) {
                        id = new ObjectId();
                    } else if (idField.getType() == String.class) {
                        id = new ObjectId().toHexString();
                    } else {
                        throw new IllegalStateException("Unsupported @Id type: " + idField.getType());
                    }
                    setFieldValue(entity, idField, id);
                } else if (!store.containsKey(id)) {
                    isNew = true;
                }

                if (entity instanceof WorkflowVersion version) {
                    enforceWorkflowVersionUniqueIndex(version, id);
                }

                applyAuditingHooks(entity, isNew);
                seqById.computeIfAbsent(id, k -> sequenceCounter.incrementAndGet());
                Object storedCopy = deepCopy(entity);
                store.put(id, storedCopy);
                return deepCopy(storedCopy);
            }
        }

        private void enforceWorkflowVersionUniqueIndex(WorkflowVersion candidate, Object id) {
            for (Map.Entry<Object, Object> entry : store.entrySet()) {
                if (Objects.equals(entry.getKey(), id)) {
                    continue;
                }
                if (entry.getValue() instanceof WorkflowVersion existing
                        && Objects.equals(existing.getOrganizationId(), candidate.getOrganizationId())
                        && Objects.equals(existing.getWorkflowDefinitionId(), candidate.getWorkflowDefinitionId())
                        && Objects.equals(existing.getVersion(), candidate.getVersion())) {
                    throw new DuplicateKeyException(
                            "Duplicate WorkflowVersion for organizationId=" + candidate.getOrganizationId()
                                    + ", workflowDefinitionId=" + candidate.getWorkflowDefinitionId()
                                    + ", version=" + candidate.getVersion());
                }
            }
        }

        private void applyAuditingHooks(Object entity, boolean isNew) {
            Instant now = Instant.now();
            AuditorAware<String> auditorAware = auditorAwareProvider != null
                    ? auditorAwareProvider.getIfAvailable()
                    : null;
            String currentAuditor = auditorAware != null
                    ? auditorAware.getCurrentAuditor().orElse(null)
                    : null;

            for (Field field : getAllFields(entity.getClass())) {
                if (field.isAnnotationPresent(CreatedDate.class)) {
                    if (isNew || getFieldValue(entity, field) == null) {
                        setFieldValue(entity, field, now);
                    }
                } else if (field.isAnnotationPresent(LastModifiedDate.class)) {
                    setFieldValue(entity, field, now);
                } else if (field.isAnnotationPresent(CreatedBy.class)) {
                    if ((isNew || getFieldValue(entity, field) == null) && currentAuditor != null) {
                        setFieldValue(entity, field, currentAuditor);
                    }
                } else if (field.isAnnotationPresent(LastModifiedBy.class)) {
                    if (currentAuditor != null) {
                        setFieldValue(entity, field, currentAuditor);
                    }
                }
            }
        }

        private Page<WorkflowAuditLog> searchAuditLogs(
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
            String orgTrimmed = organizationId.trim();
            String wfTrimmed = (workflowDefinitionId != null && !workflowDefinitionId.isBlank())
                    ? workflowDefinitionId.trim()
                    : null;
            String actorLower = (actor != null && !actor.isBlank())
                    ? actor.trim().toLowerCase(Locale.ROOT)
                    : null;

            List<WorkflowAuditLog> filtered = new ArrayList<>();
            for (Object obj : snapshotValues()) {
                WorkflowAuditLog entry = (WorkflowAuditLog) obj;
                if (!orgTrimmed.equals(entry.getOrganizationId())) {
                    continue;
                }
                if (wfTrimmed != null && !wfTrimmed.equals(entry.getWorkflowDefinitionId())) {
                    continue;
                }
                if (action != null && action != entry.getAction()) {
                    continue;
                }
                if (actorLower != null) {
                    String email = entry.getActorEmail() != null
                            ? entry.getActorEmail().toLowerCase(Locale.ROOT)
                            : "";
                    String userId = entry.getActorUserId() != null
                            ? entry.getActorUserId().toLowerCase(Locale.ROOT)
                            : "";
                    if (!email.contains(actorLower) && !userId.contains(actorLower)) {
                        continue;
                    }
                }
                if (from != null && (entry.getTimestamp() == null || entry.getTimestamp().isBefore(from))) {
                    continue;
                }
                if (to != null && (entry.getTimestamp() == null || entry.getTimestamp().isAfter(to))) {
                    continue;
                }
                filtered.add(entry);
            }

            Sort defaultSort = Sort.by(Sort.Direction.DESC, "timestamp");
            Pageable effectivePageable;
            if (pageable == null || pageable.isUnpaged()) {
                effectivePageable = PageRequest.of(0, 20, defaultSort);
            } else {
                Sort sort = pageable.getSort().isSorted() ? pageable.getSort() : defaultSort;
                effectivePageable = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), sort);
            }

            @SuppressWarnings("unchecked")
            List<Object> rawList = (List<Object>) (List<?>) filtered;
            applySort(rawList, effectivePageable.getSort(), idField, seqById);
            int total = filtered.size();
            int start = (int) Math.min(effectivePageable.getOffset(), total);
            int end = Math.min(start + effectivePageable.getPageSize(), total);
            List<WorkflowAuditLog> content = new ArrayList<>(end - start);
            for (int i = start; i < end; i++) {
                content.add(deepCopy(filtered.get(i)));
            }
            return new PageImpl<>(content, effectivePageable, total);
        }

        private Object executeDerivedQuery(Method method, Object[] args) {
            String methodName = method.getName();

            Pageable pageable = null;
            Sort explicitSort = Sort.unsorted();
            List<Object> paramValues = new ArrayList<>();
            for (Object arg : args) {
                if (arg instanceof Pageable p) {
                    pageable = p;
                } else if (arg instanceof Sort s) {
                    explicitSort = s;
                } else {
                    paramValues.add(arg);
                }
            }

            String actionKind;
            int limit = Integer.MAX_VALUE;
            String remainder;

            if (methodName.startsWith("countBy")) {
                actionKind = "COUNT";
                remainder = methodName.substring("countBy".length());
            } else if (methodName.startsWith("existsBy")) {
                actionKind = "EXISTS";
                remainder = methodName.substring("existsBy".length());
            } else if (methodName.startsWith("deleteBy")) {
                actionKind = "DELETE";
                remainder = methodName.substring("deleteBy".length());
            } else if (methodName.startsWith("removeBy")) {
                actionKind = "DELETE";
                remainder = methodName.substring("removeBy".length());
            } else if (methodName.startsWith("findAllByOrderBy")) {
                actionKind = "FIND";
                remainder = methodName.substring("findAllBy".length());
            } else if (methodName.startsWith("findAllBy")) {
                actionKind = "FIND";
                remainder = methodName.substring("findAllBy".length());
            } else if (methodName.startsWith("findFirstBy")) {
                actionKind = "FIND";
                limit = 1;
                remainder = methodName.substring("findFirstBy".length());
            } else if (methodName.startsWith("findTop")) {
                actionKind = "FIND";
                int byIdx = methodName.indexOf("By");
                if (byIdx < 0) {
                    throw new UnsupportedOperationException("Unsupported query method: " + methodName);
                }
                String numStr = methodName.substring("findTop".length(), byIdx);
                limit = numStr.isEmpty() ? 1 : Integer.parseInt(numStr);
                remainder = methodName.substring(byIdx + 2);
            } else if (methodName.startsWith("findBy")) {
                actionKind = "FIND";
                remainder = methodName.substring("findBy".length());
            } else {
                throw new UnsupportedOperationException("Unsupported repository method: " + repositoryInterface.getSimpleName() + "#" + methodName);
            }

            String criteriaPart = remainder;
            Sort methodSort = Sort.unsorted();
            if (remainder.startsWith("OrderBy")) {
                criteriaPart = "";
                methodSort = parseOrderBy(remainder.substring("OrderBy".length()));
            } else {
                Matcher orderMatcher = ORDER_BY_SPLIT_PATTERN.matcher(remainder);
                if (orderMatcher.find()) {
                    criteriaPart = remainder.substring(0, orderMatcher.start());
                    methodSort = parseOrderBy(remainder.substring(orderMatcher.end()));
                }
            }

            List<Object> matches = new ArrayList<>();
            for (Object entity : snapshotValues()) {
                if (matchesCriteria(entity, criteriaPart, paramValues)) {
                    matches.add(entity);
                }
            }

            if ("COUNT".equals(actionKind)) {
                return (long) matches.size();
            }
            if ("EXISTS".equals(actionKind)) {
                return !matches.isEmpty();
            }
            if ("DELETE".equals(actionKind)) {
                long deleted = 0;
                for (Object match : matches) {
                    Object id = getFieldValue(match, idField);
                    if (id != null && store.remove(id) != null) {
                        seqById.remove(id);
                        deleted++;
                    }
                }
                Class<?> ret = method.getReturnType();
                if (ret == void.class || ret == Void.class) {
                    return null;
                }
                if (ret == int.class || ret == Integer.class) {
                    return (int) deleted;
                }
                return deleted;
            }

            Sort effectiveSort = explicitSort.isSorted()
                    ? explicitSort
                    : (pageable != null && pageable.getSort().isSorted() ? pageable.getSort() : methodSort);
            applySort(matches, effectiveSort, idField, seqById);

            Class<?> returnType = method.getReturnType();
            if (Page.class.isAssignableFrom(returnType)) {
                return toPage(matches, pageable, methodSort);
            }
            if (limit < matches.size()) {
                matches = new ArrayList<>(matches.subList(0, limit));
            }
            if (Optional.class.isAssignableFrom(returnType)) {
                return matches.isEmpty() ? Optional.empty() : Optional.of(deepCopy(matches.get(0)));
            }
            if (List.class.isAssignableFrom(returnType) || Collection.class.isAssignableFrom(returnType)) {
                return deepCopyList(matches);
            }
            return matches.isEmpty() ? null : deepCopy(matches.get(0));
        }

        private Page<ExecutionListSummary> findHistorySummaries(String organizationId, Pageable pageable) {
            Objects.requireNonNull(organizationId);
            Objects.requireNonNull(pageable);
            if (pageable.isUnpaged()) throw new IllegalArgumentException("History requires pagination");
            synchronized (store) {
                List<Object> matches = new ArrayList<>();
                for (Object value : store.values()) {
                    WorkflowExecution execution = (WorkflowExecution) value;
                    if (organizationId.equals(execution.getOrganizationId()) && execution.getTargetTaskId() == null) {
                        matches.add(execution);
                    }
                }
                applySort(matches, pageable.getSort(), idField, seqById);
                int total = matches.size();
                int start = (int) Math.min(pageable.getOffset(), total);
                int end = (int) Math.min((long) start + pageable.getPageSize(), total);
                List<ExecutionListSummary> content = matches.subList(start, end).stream()
                        .map(value -> (WorkflowExecution) value)
                        .map(execution -> new ExecutionListSummary(execution.getId(), execution.getWorkflowId(),
                                execution.getWorkflowDefinitionId(), execution.getWorkflowVersion(),
                                execution.getTriggeredBy(), execution.getStatus(), execution.getStartTime(),
                                execution.getEndTime(), execution.getCurrentTaskId(), execution.getNextTaskId(),
                                execution.getTaskExecutionSummaries() == null ? List.of()
                                        : execution.getTaskExecutionSummaries().stream()
                                                .map(task -> new ExecutionListSummary.TaskSummary(
                                                        task.getTaskDefinitionId(), task.getStatus())).toList()))
                        .toList();
                return new PageImpl<>(content, pageable, total);
            }
        }

        private Page<Object> toPage(List<Object> items, Pageable pageable, Sort fallbackSort) {
            if (pageable == null || pageable.isUnpaged()) {
                applySort(items, fallbackSort, idField, seqById);
                return new PageImpl<>(deepCopyList(items));
            }
            Sort effectiveSort = pageable.getSort().isSorted() ? pageable.getSort() : fallbackSort;
            applySort(items, effectiveSort, idField, seqById);
            int total = items.size();
            int start = (int) Math.min(pageable.getOffset(), total);
            int end = Math.min(start + pageable.getPageSize(), total);
            List<Object> pageContent = deepCopyList(items.subList(start, end));
            return new PageImpl<>(pageContent, pageable, total);
        }

        private boolean matchesCriteria(Object entity, String criteriaPart, List<Object> paramValues) {
            if (criteriaPart == null || criteriaPart.isEmpty()) {
                return true;
            }
            // Split top-level OR / AND branches strictly at camelCase operator boundaries
            String[] orBranches = OR_SPLIT_PATTERN.split(criteriaPart, -1);
            int paramOffset = 0;
            for (String orBranch : orBranches) {
                String[] andTerms = AND_SPLIT_PATTERN.split(orBranch, -1);
                boolean branchMatched = true;
                int consumed = 0;
                for (String term : andTerms) {
                    int argIndex = paramOffset + consumed;
                    TermResult result = evaluateTerm(entity, term, paramValues, argIndex);
                    consumed += result.argsConsumed();
                    if (!result.matched()) {
                        branchMatched = false;
                    }
                }
                if (branchMatched) {
                    return true;
                }
                paramOffset += consumed;
            }
            return false;
        }

        private TermResult evaluateTerm(Object entity, String term, List<Object> params, int idx) {
            if (term.endsWith("IsNotNull")) {
                String prop = decapitalize(term.substring(0, term.length() - "IsNotNull".length()));
                Object val = readProperty(entity, prop);
                return new TermResult(val != null, 0);
            }
            if (term.endsWith("IsNull")) {
                String prop = decapitalize(term.substring(0, term.length() - "IsNull".length()));
                Object val = readProperty(entity, prop);
                return new TermResult(val == null, 0);
            }
            if (term.endsWith("True")) {
                String prop = decapitalize(term.substring(0, term.length() - "True".length()));
                Object val = readProperty(entity, prop);
                return new TermResult(Boolean.TRUE.equals(val), 0);
            }
            if (term.endsWith("False")) {
                String prop = decapitalize(term.substring(0, term.length() - "False".length()));
                Object val = readProperty(entity, prop);
                return new TermResult(Boolean.FALSE.equals(val), 0);
            }

            Object expected = idx < params.size() ? params.get(idx) : null;
            if (term.endsWith("NotIn")) {
                String prop = decapitalize(term.substring(0, term.length() - "NotIn".length()));
                Object val = readProperty(entity, prop);
                boolean in = expected instanceof Collection<?> col && col.contains(val);
                return new TermResult(!in, 1);
            }
            if (term.endsWith("In")) {
                String prop = decapitalize(term.substring(0, term.length() - "In".length()));
                Object val = readProperty(entity, prop);
                boolean in = expected instanceof Collection<?> col && col.contains(val);
                return new TermResult(in, 1);
            }
            if (term.endsWith("LessThanEqual")) {
                String prop = decapitalize(term.substring(0, term.length() - "LessThanEqual".length()));
                Object val = readProperty(entity, prop);
                if (val == null || expected == null) {
                    return new TermResult(false, 1);
                }
                return new TermResult(compareValues(val, expected) <= 0, 1);
            }
            if (term.endsWith("Before") || term.endsWith("LessThan")) {
                String suffix = term.endsWith("Before") ? "Before" : "LessThan";
                String prop = decapitalize(term.substring(0, term.length() - suffix.length()));
                Object val = readProperty(entity, prop);
                if (val == null || expected == null) {
                    return new TermResult(false, 1);
                }
                return new TermResult(compareValues(val, expected) < 0, 1);
            }
            if (term.endsWith("GreaterThanEqual")) {
                String prop = decapitalize(term.substring(0, term.length() - "GreaterThanEqual".length()));
                Object val = readProperty(entity, prop);
                if (val == null || expected == null) {
                    return new TermResult(false, 1);
                }
                return new TermResult(compareValues(val, expected) >= 0, 1);
            }
            if (term.endsWith("After") || term.endsWith("GreaterThan")) {
                String suffix = term.endsWith("After") ? "After" : "GreaterThan";
                String prop = decapitalize(term.substring(0, term.length() - suffix.length()));
                Object val = readProperty(entity, prop);
                if (val == null || expected == null) {
                    return new TermResult(false, 1);
                }
                return new TermResult(compareValues(val, expected) > 0, 1);
            }
            if (term.endsWith("ContainingIgnoreCase")) {
                String prop = decapitalize(term.substring(0, term.length() - "ContainingIgnoreCase".length()));
                Object val = readProperty(entity, prop);
                boolean matched = val != null && expected != null
                        && val.toString().toLowerCase(Locale.ROOT)
                                .contains(expected.toString().toLowerCase(Locale.ROOT));
                return new TermResult(matched, 1);
            }
            if (term.endsWith("IgnoreCase")) {
                String prop = decapitalize(term.substring(0, term.length() - "IgnoreCase".length()));
                Object val = readProperty(entity, prop);
                boolean matched = val != null && expected != null
                        && val.toString().equalsIgnoreCase(expected.toString());
                return new TermResult(matched, 1);
            }
            if (term.endsWith("Containing")) {
                String prop = decapitalize(term.substring(0, term.length() - "Containing".length()));
                Object val = readProperty(entity, prop);
                boolean matched = val != null && expected != null
                        && val.toString().contains(expected.toString());
                return new TermResult(matched, 1);
            }

            String prop = decapitalize(term);
            Object val = readProperty(entity, prop);
            return new TermResult(Objects.equals(val, expected), 1);
        }

        private record TermResult(boolean matched, int argsConsumed) {}
    }

    private static Sort parseOrderBy(String orderExpr) {
        List<Sort.Order> orders = new ArrayList<>();
        Matcher matcher = ORDER_TOKEN_PATTERN.matcher(orderExpr);
        while (matcher.find()) {
            String prop = decapitalize(matcher.group(1));
            String dir = matcher.group(2);
            orders.add("Desc".equals(dir) ? Sort.Order.desc(prop) : Sort.Order.asc(prop));
        }
        return orders.isEmpty() ? Sort.unsorted() : Sort.by(orders);
    }

    private static void applySort(
            List<Object> items,
            Sort sort,
            Field idField,
            Map<Object, Long> seqById) {
        if (sort == null || sort.isUnsorted() || items.size() <= 1) {
            return;
        }
        Comparator<Object> comparator = null;
        Sort.Order firstOrder = null;
        for (Sort.Order order : sort) {
            if (firstOrder == null) {
                firstOrder = order;
            }
            String prop = "_id".equals(order.getProperty()) ? "id" : order.getProperty();
            Comparator<Object> orderCmp = (a, b) -> {
                Object va = readProperty(a, prop);
                Object vb = readProperty(b, prop);
                int cmp = compareNullable(va, vb);
                return order.isAscending() ? cmp : -cmp;
            };
            comparator = comparator == null ? orderCmp : comparator.thenComparing(orderCmp);
        }
        if (comparator != null) {
            boolean primaryDesc = firstOrder != null && !firstOrder.isAscending();
            Comparator<Object> tieBreaker = (a, b) -> {
                long seqA = seqById.getOrDefault(getFieldValue(a, idField), 0L);
                long seqB = seqById.getOrDefault(getFieldValue(b, idField), 0L);
                return primaryDesc ? Long.compare(seqB, seqA) : Long.compare(seqA, seqB);
            };
            items.sort(comparator.thenComparing(tieBreaker));
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int compareNullable(Object a, Object b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return -1;
        }
        if (b == null) {
            return 1;
        }
        if ((a instanceof Comparable && b.getClass().isInstance(a)) || (a instanceof Comparable && b instanceof Comparable)) {
            try {
                return ((Comparable) a).compareTo(b);
            } catch (ClassCastException ignored) {
                return a.toString().compareTo(b.toString());
            }
        }
        return a.toString().compareTo(b.toString());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int compareValues(Object actual, Object bound) {
        if (actual == null || bound == null) {
            return actual == null ? -1 : 1;
        }
        return ((Comparable) actual).compareTo(bound);
    }

    private static List<Object> deepCopyList(List<Object> source) {
        List<Object> copied = new ArrayList<>(source.size());
        for (Object item : source) {
            copied.add(deepCopy(item));
        }
        return copied;
    }

    @SuppressWarnings("unchecked")
    public static <T> T deepCopy(T value) {
        if (value == null) {
            return null;
        }
        return (T) deepCopy(value, new IdentityHashMap<>());
    }

    private static Object deepCopy(Object value, IdentityHashMap<Object, Object> visited) {
        if (value == null || isImmutableValue(value)) {
            return value;
        }
        if (visited.containsKey(value)) {
            return visited.get(value);
        }

        Class<?> cls = value.getClass();
        if (cls.isArray()) {
            int len = Array.getLength(value);
            Object arrayCopy = Array.newInstance(cls.getComponentType(), len);
            visited.put(value, arrayCopy);
            if (cls.getComponentType().isPrimitive()) {
                System.arraycopy(value, 0, arrayCopy, 0, len);
            } else {
                for (int i = 0; i < len; i++) {
                    Array.set(arrayCopy, i, deepCopy(Array.get(value, i), visited));
                }
            }
            return arrayCopy;
        }

        if (value instanceof Optional<?> opt) {
            return opt.map(v -> deepCopy(v, visited));
        }

        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> mapCopy;
            if (value instanceof ConcurrentMap<?, ?>) {
                mapCopy = new ConcurrentHashMap<>();
            } else if (value instanceof SortedMap<?, ?>) {
                mapCopy = new TreeMap<>();
            } else {
                mapCopy = new LinkedHashMap<>();
            }
            visited.put(value, mapCopy);
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                mapCopy.put(deepCopy(entry.getKey(), visited), deepCopy(entry.getValue(), visited));
            }
            return mapCopy;
        }

        if (value instanceof Set<?> set) {
            Set<Object> setCopy = (value instanceof SortedSet<?>)
                    ? new TreeSet<>()
                    : new LinkedHashSet<>();
            visited.put(value, setCopy);
            for (Object item : set) {
                setCopy.add(deepCopy(item, visited));
            }
            return setCopy;
        }

        if (value instanceof Collection<?> col) {
            List<Object> listCopy = new ArrayList<>(col.size());
            visited.put(value, listCopy);
            for (Object item : col) {
                listCopy.add(deepCopy(item, visited));
            }
            return listCopy;
        }

        if (cls.isRecord()) {
            return copyRecord(value, cls, visited);
        }

        Object copy = instantiate(cls);
        visited.put(value, copy);
        for (Field field : getAllFields(cls)) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            Object fieldVal = getFieldValue(value, field);
            setFieldValue(copy, field, deepCopy(fieldVal, visited));
        }
        return copy;
    }

    private static boolean isImmutableValue(Object value) {
        return value instanceof String
                || value instanceof Number
                || value instanceof Boolean
                || value instanceof Character
                || value instanceof Enum<?>
                || value instanceof Class<?>
                || value instanceof UUID
                || value instanceof ObjectId
                || value instanceof Instant
                || value instanceof LocalDate
                || value instanceof LocalTime
                || value instanceof LocalDateTime
                || value instanceof ZonedDateTime
                || value instanceof OffsetDateTime
                || value instanceof Duration
                || value instanceof Period
                || value instanceof Pattern
                || value instanceof URI
                || value instanceof URL
                || value instanceof ZoneId
                || value instanceof TimeZone
                || value instanceof Locale
                || value instanceof Currency
                || value instanceof Path;
    }

    private static Object copyRecord(Object value, Class<?> cls, IdentityHashMap<Object, Object> visited) {
        try {
            RecordComponent[] components = cls.getRecordComponents();
            Class<?>[] paramTypes = new Class<?>[components.length];
            Object[] args = new Object[components.length];
            for (int i = 0; i < components.length; i++) {
                paramTypes[i] = components[i].getType();
                Method accessor = components[i].getAccessor();
                accessor.setAccessible(true);
                args[i] = deepCopy(accessor.invoke(value), visited);
            }
            Constructor<?> ctor = cls.getDeclaredConstructor(paramTypes);
            ctor.setAccessible(true);
            Object copy = ctor.newInstance(args);
            visited.put(value, copy);
            return copy;
        } catch (Exception ex) {
            throw new RuntimeException("Failed copying record " + cls.getName(), ex);
        }
    }

    private static Object instantiate(Class<?> cls) {
        try {
            Constructor<?> ctor = cls.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (NoSuchMethodException ignored) {
            return ObjenesisHelper.newInstance(cls);
        } catch (Exception ex) {
            throw new RuntimeException("Failed instantiating " + cls.getName(), ex);
        }
    }

    private static Object readProperty(Object target, String prop) {
        if (target == null || prop == null || prop.isEmpty()) {
            return null;
        }
        Field field = findField(target.getClass(), prop);
        if (field != null) {
            return getFieldValue(target, field);
        }
        // Fallback: getter method
        String getterName = "get" + Character.toUpperCase(prop.charAt(0)) + prop.substring(1);
        try {
            Method getter = target.getClass().getMethod(getterName);
            return getter.invoke(target);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Field findIdField(Class<?> entityClass) {
        for (Field field : getAllFields(entityClass)) {
            if (field.isAnnotationPresent(Id.class)) {
                field.setAccessible(true);
                return field;
            }
        }
        Field namedId = findField(entityClass, "id");
        if (namedId != null) {
            return namedId;
        }
        throw new IllegalStateException("No @Id field found on " + entityClass.getName());
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                // continue up hierarchy
            }
        }
        return null;
    }

    private static List<Field> getAllFields(Class<?> cls) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            Collections.addAll(fields, cur.getDeclaredFields());
        }
        for (Field f : fields) {
            f.setAccessible(true);
        }
        return fields;
    }

    private static Object getFieldValue(Object target, Field field) {
        try {
            return field.get(target);
        } catch (IllegalAccessException ex) {
            throw new RuntimeException("Failed reading field " + field.getName(), ex);
        }
    }

    private static void setFieldValue(Object target, Field field, Object value) {
        try {
            field.set(target, value);
        } catch (IllegalAccessException ex) {
            throw new RuntimeException("Failed writing field " + field.getName(), ex);
        }
    }

    private static String decapitalize(String s) {
        if (s == null || s.isEmpty()) {
            return s;
        }
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }
}

