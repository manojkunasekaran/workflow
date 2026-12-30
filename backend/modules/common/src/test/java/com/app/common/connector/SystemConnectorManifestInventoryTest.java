package com.app.common.connector;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.InputStream;
import java.util.Arrays;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Validate the shipped resources rather than letting seed-time skips hide malformed manifests. */
class SystemConnectorManifestInventoryTest {

    // Preserve Boot's compatibility with additive unknown properties, but never coerce
    // numeric enum ordinals or accept a second trailing JSON document.
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    @TestFactory
    Stream<DynamicTest> everySystemManifestAndTriggerBundleDeserializes() throws Exception {
        var resolver = new PathMatchingResourcePatternResolver();
        Resource[] manifests = resolver.getResources("classpath*:connectors/*.json");
        Resource[] bundles = resolver.getResources("classpath*:connectors/triggers/*.json");
        assertTrue(manifests.length > 0, "No system connector manifests discovered");
        assertTrue(bundles.length > 0, "No system trigger bundles discovered");

        return Stream.concat(
                parseResources(manifests, ConnectorManifest.class, "connectors/"),
                parseResources(bundles, ConnectorTriggerBundle.class, "connectors/triggers/"));
    }

    private <T> Stream<DynamicTest> parseResources(Resource[] resources, Class<T> schema, String directory) {
        return Arrays.stream(resources).map(resource -> DynamicTest.dynamicTest(
                directory + resource.getFilename(), () -> {
                    try (InputStream inputStream = resource.getInputStream()) {
                        assertNotNull(mapper.readValue(inputStream, schema), resource.getDescription());
                    }
                }));
    }
}
