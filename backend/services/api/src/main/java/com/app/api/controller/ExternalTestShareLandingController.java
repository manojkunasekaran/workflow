package com.app.api.controller;

import com.app.api.config.ExternalTestShareTransportFilter;
import com.app.persistence.admission.ExternalTestFormLandingReader;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** External TEST landing only. No shared submit/step or internal signed-in authority. */
@RestController
@RequestMapping(ExternalTestShareTransportFilter.PREFIX)
@ConditionalOnProperty(prefix = "workflow.test-share.external-landing", name = "enabled", havingValue = "true")
public class ExternalTestShareLandingController {
    private final ExternalTestFormLandingReader reader;

    public ExternalTestShareLandingController(ExternalTestFormLandingReader reader) {
        this.reader = reader;
    }

    @GetMapping(value = "/{slug}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> landing(@PathVariable String slug, HttpServletRequest request, HttpServletResponse response) {
        ExternalTestShareTransportFilter.headers(response);
        String bearer = ExternalTestShareTransportFilter.acceptedBearer(request, slug);
        if (bearer == null) return unavailable(400);
        try {
            var result = reader.read(slug, bearer);
            if (result.status() == ExternalTestFormLandingReader.Status.AVAILABLE && result.view() != null)
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(result.view());
            return unavailable(result.status() == ExternalTestFormLandingReader.Status.DENIED ? 404 : 503);
        } catch (RuntimeException failed) {
            // No raw exception, bearer, path, input, grant or snapshot details.
            return unavailable(503);
        }
    }

    private record ErrorBody(String message) {}

    private static ResponseEntity<ErrorBody> unavailable(int status) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(new ErrorBody("External TEST form unavailable."));
    }
}
