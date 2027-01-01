package com.app.core.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.app.common.model.variable.VariableValue;
import com.app.core.model.ExecutionContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VariableResolverTest {

    @Test
    void diagnosticsContainOnlyFixedMetadataEvenAtDebugLevel() throws Exception {
        String expressionSecret = "synthetic-secret-expression";
        String sourceSecret = "synthetic-secret-source";
        String keySecret = "synthetic-secret-key";
        String valueSecret = "synthetic-secret-value";
        String serializerSecret = "synthetic-secret-serializer";
        ObjectMapper mapper = mock(ObjectMapper.class);
        Map<String, Object> complex = Map.of(keySecret, valueSecret);
        when(mapper.writeValueAsString(complex))
                .thenThrow(new JsonProcessingException(serializerSecret) {});
        VariableResolver resolver = new VariableResolver(mapper);
        ExecutionContext context = ExecutionContext.builder()
                .environmentVariables(Map.of(expressionSecret, valueSecret, "complex", complex))
                .build();

        Logger logger = (Logger) LoggerFactory.getLogger(VariableResolver.class);
        Level originalLevel = logger.getLevel();
        boolean originalAdditive = logger.isAdditive();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        logger.setAdditive(false);
        try {
            // Resolution semantics, including the existing serialization fallback, remain unchanged.
            assertThat(resolver.resolveExpression("$env." + expressionSecret, context)).isEqualTo(valueSecret);
            assertThat(resolver.resolveExpression("$" + sourceSecret + "." + expressionSecret, context)).isNull();
            assertThat(resolver.resolveExpression("$env." + expressionSecret + "." + keySecret, context)).isNull();
            assertThat(resolver.resolveString("{{$env.complex}}", context)).isEqualTo(complex.toString());
            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                    "Variable expression resolution started",
                    "Variable expression resolution started",
                    "Unsupported variable source",
                    "Variable source unavailable",
                    "Variable expression resolution started",
                    "Variable path cannot traverse a non-map value",
                    "Variable expression resolution started",
                    "Variable JSON serialization failed; using existing string fallback");
            assertThat(appender.list).allSatisfy(event -> {
                assertThat(event.getArgumentArray()).isNull();
                assertThat(event.getThrowableProxy()).isNull();
                assertThat(event.getFormattedMessage()).doesNotContain(expressionSecret, sourceSecret,
                        keySecret, valueSecret, serializerSecret);
            });
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(originalLevel);
            logger.setAdditive(originalAdditive);
            appender.stop();
        }
    }

    @Test
    void actualEvaluationKeepsTypedNestedTaskAndTriggerValues() {
        VariableResolver resolver = new VariableResolver(new ObjectMapper());
        ExecutionContext context = ExecutionContext.builder()
                .triggerInputs(Map.of("count", VariableValue.ofNumber("count", 7)))
                .workflowVariables(Map.of("enabled", VariableValue.ofBoolean("enabled", true)))
                .taskOutputs(Map.of("pick", Map.of("data", List.of(1, 2))))
                .environmentVariables(Map.of("word", "a$b\\c"))
                .loopVariables(Map.of("index", 2))
                .build();
        assertThat(resolver.resolveValue("{{$input.count}}", context)).isEqualTo(7);
        assertThat(resolver.resolveValue("{{$variables.enabled}}", context)).isEqualTo(true);
        assertThat(resolver.resolveValue("{{$tasks.pick.data}}", context)).isEqualTo(List.of(1, 2));
        assertThat(resolver.resolveValue("{{$loop.index}}", context)).isEqualTo(2);
        assertThat(resolver.resolveString("word={{$env.word}}, count={{$input.count}}", context))
                .isEqualTo("word=a$b\\c, count=7");
        assertThat(resolver.resolveString("{{$tasks.pick.data}}", context)).isEqualTo("[1,2]");
        assertThat(resolver.resolveMap(Map.of("{{$env.word}}", Map.of("key", "{{$input.count}}")), context))
                .containsExactlyEntriesOf(Map.of("a$b\\c", Map.of("key", "7")));
    }
}
