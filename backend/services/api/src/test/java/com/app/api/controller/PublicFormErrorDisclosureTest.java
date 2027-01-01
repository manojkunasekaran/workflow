package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.config.PublicFormExceptionHandler;
import com.app.api.dto.form.FormPublicViewDto;
import com.app.api.dto.form.FormSubmitRequest;
import com.app.api.exception.RootAdmissionUnavailableException;
import com.app.api.service.form.FormPublicOrchestrationService;
import com.app.common.exception.AccessDeniedException;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.UnauthorizedException;
import com.app.common.exception.ValidationException;
import com.app.common.model.trigger.FormEnvironment;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(OutputCaptureExtension.class)
class PublicFormErrorDisclosureTest {
    private static final String PRIVATE = "synthetic-private-form-token-19";
    private final FormPublicOrchestrationService forms = mock(FormPublicOrchestrationService.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.standaloneSetup(new PublicFormController(forms), new OtherController())
                .setControllerAdvice(new GlobalExceptionHandler(), new PublicFormExceptionHandler())
                .build();
    }

    @Test
    void missingProductionAndTestFormNeverDiscloseIdentifiers(CapturedOutput output) throws Exception {
        when(forms.getPublicForm(eq(PRIVATE), any(FormEnvironment.class)))
                .thenThrow(new ResourceNotFoundException("WorkflowVersion", PRIVATE));
        when(forms.getPublicForm(eq(PRIVATE), eq(FormEnvironment.TEST), any(HttpServletRequest.class)))
                .thenThrow(new ResourceNotFoundException("WorkflowVersion", PRIVATE));
        for (String path : new String[]{"/forms/public/", "/forms/public/test/"}) {
            mvc.perform(get(path + PRIVATE))
                    .andExpect(status().isNotFound())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.errorCode").value("RESOURCE_NOT_FOUND"))
                    .andExpect(content().string(not(containsString(PRIVATE))));
        }
        verify(forms).getPublicForm(PRIVATE, FormEnvironment.PROD);
        verify(forms).getPublicForm(eq(PRIVATE), eq(FormEnvironment.TEST), any(HttpServletRequest.class));
        assertFalse(output.getAll().contains(PRIVATE));
    }

    @Test
    void validationFromLandingAndStepMayBeAfterEffectsAndDoesNotInviteRetry(CapturedOutput output) throws Exception {
        when(forms.submitLanding(eq("sample"), any(FormEnvironment.class), any(FormSubmitRequest.class)))
                .thenThrow(new ValidationException("Form is processing, retry shortly " + PRIVATE, Map.of("answer", PRIVATE)));
        when(forms.submitStep(eq("sample"), any(FormEnvironment.class), any(FormSubmitRequest.class)))
                .thenThrow(new ValidationException("Invalid session " + PRIVATE));
        when(forms.submitLanding(eq("sample"), eq(FormEnvironment.TEST), any(FormSubmitRequest.class),
                any(HttpServletRequest.class)))
                .thenThrow(new ValidationException("Form is processing, retry shortly " + PRIVATE, Map.of("answer", PRIVATE)));
        when(forms.submitStep(eq("sample"), eq(FormEnvironment.TEST), any(FormSubmitRequest.class),
                any(HttpServletRequest.class))).thenThrow(new ValidationException("Invalid session " + PRIVATE));
        for (String path : new String[]{"/forms/public/sample/submit", "/forms/public/test/sample/submit"}) {
            for (String body : new String[]{"{\"answers\":{\"field\":\"" + PRIVATE + "\"}}",
                    "{\"sessionToken\":\"" + PRIVATE + "\",\"answers\":{}}"}) {
                mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))
                        .andExpect(status().isBadRequest())
                        .andExpect(header().string("Cache-Control", "no-store"))
                        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                        .andExpect(jsonPath("$.errorCode").value("VALIDATION_ERROR"))
                        .andExpect(jsonPath("$.message").value("Unable to confirm the form request."))
                        .andExpect(content().string(not(containsString(PRIVATE))));
            }
        }
        verify(forms).submitLanding(eq("sample"), eq(FormEnvironment.PROD), any(FormSubmitRequest.class));
        verify(forms).submitLanding(eq("sample"), eq(FormEnvironment.TEST), any(FormSubmitRequest.class),
                any(HttpServletRequest.class));
        verify(forms).submitStep(eq("sample"), eq(FormEnvironment.PROD), any(FormSubmitRequest.class));
        verify(forms).submitStep(eq("sample"), eq(FormEnvironment.TEST), any(FormSubmitRequest.class),
                any(HttpServletRequest.class));
        assertFalse(output.getAll().contains(PRIVATE));
    }

    @Test
    void malformedJsonAndIllegalTokenAreFixedButPreserveStatus(CapturedOutput output) throws Exception {
        mvc.perform(post("/forms/public/sample/submit").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"answers\":" + PRIVATE))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.errorCode").value("BAD_REQUEST"))
                .andExpect(content().string(not(containsString(PRIVATE))));
        verifyNoInteractions(forms);
        when(forms.submitStep(eq("sample"), eq(FormEnvironment.PROD), any(FormSubmitRequest.class)))
                .thenThrow(new IllegalArgumentException(PRIVATE));
        mvc.perform(post("/forms/public/sample/submit").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionToken\":\"" + PRIVATE + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("BAD_REQUEST"))
                .andExpect(content().string(not(containsString(PRIVATE))));
        assertFalse(output.getAll().contains(PRIVATE));
    }

    @Test
    void authorizationAndUnexpectedErrorsAreFixedAnd503GatePreservesCode(CapturedOutput output) throws Exception {
        when(forms.getPublicForm(eq("sample"), eq(FormEnvironment.PROD)))
                .thenThrow(new UnauthorizedException(PRIVATE))
                .thenThrow(new AccessDeniedException(PRIVATE))
                .thenThrow(new IllegalStateException(PRIVATE));
        for (int responseStatus : new int[]{401, 403, 500}) {
            mvc.perform(get("/forms/public/sample"))
                    .andExpect(status().is(responseStatus))
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(content().string(not(containsString(PRIVATE))));
        }
        when(forms.submitLanding(eq("sample"), eq(FormEnvironment.PROD), any(FormSubmitRequest.class)))
                .thenThrow(new RootAdmissionUnavailableException());
        mvc.perform(post("/forms/public/sample/submit").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"answers\":{}}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.errorCode").value("ROOT_ADMISSION_UNAVAILABLE"));
        assertFalse(output.getAll().contains(PRIVATE));
    }

    @Test
    void successfulFormsAndOtherControllersPreserveExistingContract() throws Exception {
        when(forms.getPublicForm("sample", FormEnvironment.PROD))
                .thenReturn(FormPublicViewDto.builder().phase(FormPublicViewDto.Phase.LANDING).workflowName("Sample").build());
        mvc.perform(get("/forms/public/sample").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk()).andExpect(jsonPath("$.workflowName").value("Sample"));
        mvc.perform(get("/other").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Other validation"));
    }

    @RestController
    static class OtherController {
        @GetMapping("/other")
        public void other() {
            throw new ValidationException("Other validation");
        }
    }
}
