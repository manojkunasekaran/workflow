package com.app.api.audit;

import com.app.persistence.admission.CanonicalRequestAuditStore.Route;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Canonical metadata-only request handoff before this actual MVC handler. */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface AuditedRequestHandoff {
    Route value();
}
