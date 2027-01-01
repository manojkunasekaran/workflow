package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.config.PublicFormBodyLimitAdvice;
import com.app.api.config.PublicFormExceptionHandler;
import com.app.api.dto.form.FormPublicViewDto;
import com.app.api.dto.form.FormSubmitRequest;
import com.app.api.dto.form.FormSubmitResponse;
import com.app.api.exception.PublicFormPayloadTooLargeException;
import com.app.api.service.form.FormPublicOrchestrationService;
import com.app.common.model.trigger.FormEnvironment;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class PublicFormBodyLimitTest {

    private static final int LIMIT = 64;
    private static final String PRIVATE = "synthetic-form-private-31";
    private final FormPublicOrchestrationService forms = mock(FormPublicOrchestrationService.class);
    private final PublicFormBodyLimitAdvice advice = new PublicFormBodyLimitAdvice(LIMIT);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new PublicFormController(forms), new OtherController())
                .setControllerAdvice(new GlobalExceptionHandler(), new PublicFormExceptionHandler(), advice)
                .build();
    }

    @Test
    void oversizeLandingAndStepRequestsAreRejectedBeforeControllerWork() throws Exception {
        for (String path : new String[]{"/forms/public/sample/submit", "/forms/public/test/sample/submit"}) {
            for (String body : new String[]{"{\"answers\":{\"field\":\"" + PRIVATE.repeat(5) + "\"}}",
                    "{\"sessionToken\":\"" + PRIVATE.repeat(5) + "\",\"answers\":{}}"}) {
                mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))
                        .andExpect(status().isPayloadTooLarge())
                        .andExpect(header().string("Cache-Control", "no-store"))
                        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                        .andExpect(jsonPath("$.errorCode").value("PAYLOAD_TOO_LARGE"))
                        .andExpect(content().string(not(containsString(PRIVATE))));
            }
        }
        verifyNoInteractions(forms);
    }

    @Test
    void exactByteBoundaryAndSmallStepStillReachExistingContract() throws Exception {
        FormSubmitResponse response = FormSubmitResponse.builder()
                .next(FormPublicViewDto.builder().phase(FormPublicViewDto.Phase.COMPLETE).build()).build();
        when(forms.submitLanding(eq("sample"), any(FormEnvironment.class), any(FormSubmitRequest.class)))
                .thenReturn(response);
        when(forms.submitLanding(eq("sample"), eq(FormEnvironment.TEST), any(FormSubmitRequest.class),
                any(HttpServletRequest.class))).thenReturn(response);
        when(forms.submitStep(eq("sample"), eq(FormEnvironment.PROD), any(FormSubmitRequest.class)))
                .thenReturn(response);
        String minimal = "{\"answers\":{\"field\":\"é\"}}";
        int pad = LIMIT - minimal.getBytes(StandardCharsets.UTF_8).length;
        String boundary = " ".repeat(pad) + minimal;
        assertEquals(LIMIT, boundary.getBytes(StandardCharsets.UTF_8).length);
        for (String path : new String[]{"/forms/public/sample/submit", "/forms/public/test/sample/submit"}) {
            mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                            .content(boundary.getBytes(StandardCharsets.UTF_8)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.next.phase").value("COMPLETE"));
            mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                            .content((" " + boundary).getBytes(StandardCharsets.UTF_8)))
                    .andExpect(status().isPayloadTooLarge());
        }
        mvc.perform(post("/forms/public/sample/submit").contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON).content("{\"sessionToken\":\"token\",\"answers\":{}}"))
                .andExpect(status().isOk());
        verify(forms).submitLanding(eq("sample"), eq(FormEnvironment.PROD), any(FormSubmitRequest.class));
        verify(forms).submitLanding(eq("sample"), eq(FormEnvironment.TEST), any(FormSubmitRequest.class),
                any(HttpServletRequest.class));
        verify(forms).submitStep(eq("sample"), eq(FormEnvironment.PROD), any(FormSubmitRequest.class));
        verifyNoMoreInteractions(forms);
    }

    @Test
    void unknownAndUnderreportedLengthCannotBypassReadBound() throws Exception {
        MethodParameter parameter = new MethodParameter(PublicFormController.class.getMethod(
                "submitProductionLanding", String.class, FormSubmitRequest.class), 1);
        for (long reported : new long[]{-1, 1, LIMIT + 1L}) {
            ByteArrayInputStream source = new ByteArrayInputStream(new byte[512]);
            HttpHeaders headers = new HttpHeaders();
            if (reported >= 0) {
                headers.setContentLength(reported);
            }
            HttpInputMessage input = new HttpInputMessage() {
                @Override public InputStream getBody() { return source; }
                @Override public HttpHeaders getHeaders() { return headers; }
            };
            assertThrows(PublicFormPayloadTooLargeException.class, () -> advice.beforeBodyRead(input, parameter,
                    FormSubmitRequest.class, MappingJackson2HttpMessageConverter.class));
            // Known oversized rejected without reading; others consume at most one extra byte.
            assertEquals(reported > LIMIT ? 512 : 512 - LIMIT - 1, source.available());
        }
    }

    @Test
    void invalidConfigurationRejectedAndOtherControllerUnaffected() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new PublicFormBodyLimitAdvice(0));
        assertThrows(IllegalArgumentException.class, () -> new PublicFormBodyLimitAdvice(4 * 1024 * 1024 + 1));
        mvc.perform(post("/other-form").contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                        .content("{\"answers\":{\"field\":\"" + PRIVATE.repeat(5) + "\"}}"))
                .andExpect(status().isOk());
        verifyNoInteractions(forms);
    }

    @RestController
    static class OtherController {
        @PostMapping("/other-form")
        public FormSubmitRequest other(@RequestBody FormSubmitRequest request) {
            return request;
        }
    }
}
