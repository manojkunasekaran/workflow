package com.app.api.util;

import com.app.common.exception.ValidationException;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PaginationUtilsTest {

    private static final Sort DEFAULT_SORT = Sort.by(Sort.Direction.DESC, "timestamp");
    private static final Set<String> ALLOWED_FIELDS = Set.of("timestamp", "action", "_id");

    @Test
    void clamp_boundsPageAndSizeAndUsesDefaultSortWhenUnsorted() {
        Pageable clamped = PaginationUtils.clamp(PageRequest.of(0, 500), ALLOWED_FIELDS, DEFAULT_SORT);
        assertThat(clamped.getPageNumber()).isEqualTo(0);
        assertThat(clamped.getPageSize()).isEqualTo(100);
        assertThat(clamped.getSort()).isEqualTo(DEFAULT_SORT);

        Pageable unpaged = PaginationUtils.clamp(Pageable.unpaged(), ALLOWED_FIELDS, DEFAULT_SORT);
        assertThat(unpaged.getPageNumber()).isEqualTo(0);
        assertThat(unpaged.getPageSize()).isEqualTo(20);
        assertThat(unpaged.getSort()).isEqualTo(DEFAULT_SORT);
    }

    @Test
    void clamp_acceptsAllowlistedSortAndRejectsArbitraryOrDollarPrefixedProperties() {
        Pageable allowed = PaginationUtils.clamp(
                PageRequest.of(1, 25, Sort.by(Sort.Direction.ASC, "action")),
                ALLOWED_FIELDS,
                DEFAULT_SORT);
        assertThat(allowed.getSort()).isEqualTo(Sort.by(Sort.Direction.ASC, "action"));

        assertThrows(ValidationException.class, () -> PaginationUtils.clamp(
                PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "nonExistentSecretField")),
                ALLOWED_FIELDS,
                DEFAULT_SORT));

        assertThrows(ValidationException.class, () -> PaginationUtils.clamp(
                PageRequest.of(0, 20, Sort.by(Sort.Direction.ASC, "$where")),
                ALLOWED_FIELDS,
                DEFAULT_SORT));

        assertThrows(ValidationException.class, () -> PaginationUtils.clamp(
                PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "a.b.c")),
                ALLOWED_FIELDS,
                DEFAULT_SORT));

        assertThrows(ValidationException.class, () -> PaginationUtils.clamp(
                PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "otherField")),
                DEFAULT_SORT));
    }
}
