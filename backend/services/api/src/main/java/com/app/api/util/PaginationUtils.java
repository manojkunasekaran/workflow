package com.app.api.util;

import com.app.common.exception.ValidationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Shared pagination normalization helpers enforcing bounded page sizes and allowlisted sort properties.
 */
public final class PaginationUtils {

    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 100;

    private PaginationUtils() {
    }

    public static Pageable clamp(Pageable pageable, Sort defaultSort) {
        return clamp(pageable, DEFAULT_PAGE_SIZE, MAX_PAGE_SIZE, extractProperties(defaultSort), defaultSort);
    }

    public static Pageable clamp(Pageable pageable, Set<String> allowedSortFields, Sort defaultSort) {
        return clamp(pageable, DEFAULT_PAGE_SIZE, MAX_PAGE_SIZE, allowedSortFields, defaultSort);
    }

    public static Pageable clamp(Pageable pageable, int defaultSize, int maxSize, Sort defaultSort) {
        return clamp(pageable, defaultSize, maxSize, extractProperties(defaultSort), defaultSort);
    }

    public static Pageable clamp(
            Pageable pageable,
            int defaultSize,
            int maxSize,
            Set<String> allowedSortFields,
            Sort defaultSort) {
        if (pageable == null || pageable.isUnpaged()) {
            return PageRequest.of(0, defaultSize, defaultSort);
        }
        int page = Math.max(0, pageable.getPageNumber());
        int size = pageable.getPageSize();
        if (size < 1) {
            size = 1;
        } else if (size > maxSize) {
            size = maxSize;
        }
        Sort sort = validateSort(pageable.getSort(), allowedSortFields, defaultSort);
        return PageRequest.of(page, size, sort);
    }

    private static Sort validateSort(Sort requested, Set<String> allowedSortFields, Sort defaultSort) {
        if (requested == null || requested.isUnsorted()) {
            return defaultSort;
        }
        Set<String> effectiveAllowlist = allowedSortFields != null ? allowedSortFields : Set.of();
        for (Sort.Order order : requested) {
            String prop = order.getProperty();
            if (prop == null || prop.isBlank() || prop.startsWith("$") || !effectiveAllowlist.contains(prop)) {
                throw new ValidationException("Unsupported sort property");
            }
        }
        return requested;
    }

    private static Set<String> extractProperties(Sort sort) {
        if (sort == null || sort.isUnsorted()) {
            return Set.of();
        }
        Set<String> props = new LinkedHashSet<>();
        for (Sort.Order order : sort) {
            if (order.getProperty() != null && !order.getProperty().isBlank()) {
                props.add(order.getProperty());
            }
        }
        return props;
    }
}
