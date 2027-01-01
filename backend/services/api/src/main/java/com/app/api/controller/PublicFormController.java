package com.app.api.controller;

import com.app.api.dto.form.FormPublicViewDto;
import com.app.api.dto.form.FormSubmitRequest;
import com.app.api.dto.form.FormSubmitResponse;
import com.app.api.service.form.FormPublicOrchestrationService;
import com.app.common.model.trigger.FormEnvironment;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/forms/public")
@RequiredArgsConstructor
public class PublicFormController {

    private final FormPublicOrchestrationService orchestrationService;

    @GetMapping("/{slug}")
    public FormPublicViewDto getProductionForm(@PathVariable String slug) {
        return orchestrationService.getPublicForm(slug, FormEnvironment.PROD);
    }

    @PostMapping("/{slug}/submit")
    public FormSubmitResponse submitProductionLanding(@PathVariable String slug, @RequestBody FormSubmitRequest request) {
        if (request.getSessionToken() != null && !request.getSessionToken().isBlank()) {
            return orchestrationService.submitStep(slug, FormEnvironment.PROD, request);
        }
        return orchestrationService.submitLanding(slug, FormEnvironment.PROD, request);
    }

    @GetMapping("/test/{slug}")
    public FormPublicViewDto getTestForm(@PathVariable String slug, HttpServletRequest servletRequest,
                                         HttpServletResponse servletResponse) {
        servletResponse.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return orchestrationService.getPublicForm(slug, FormEnvironment.TEST, servletRequest);
    }

    @PostMapping(value = "/test/{slug}/submit", consumes = MediaType.APPLICATION_JSON_VALUE)
    public FormSubmitResponse submitTest(@PathVariable String slug, @RequestBody FormSubmitRequest request,
                                         HttpServletRequest servletRequest, HttpServletResponse servletResponse) {
        servletResponse.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (request.getSessionToken() != null && !request.getSessionToken().isBlank()) {
            return orchestrationService.submitStep(slug, FormEnvironment.TEST, request, servletRequest);
        }
        return orchestrationService.submitLanding(slug, FormEnvironment.TEST, request, servletRequest);
    }
}
