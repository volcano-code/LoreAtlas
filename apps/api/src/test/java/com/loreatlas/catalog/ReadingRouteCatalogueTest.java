package com.loreatlas.catalog;

import static com.loreatlas.catalog.ReadingModels.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;

class ReadingRouteCatalogueTest {
    @Test void rejectsMissingUnsupportedAndOversizedRouteStructures() {
        assertThatThrownBy(() -> new ReadingRouteCatalogue(new RouteFile(2, "synthetic", List.of(route())))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReadingRouteCatalogue(new RouteFile(1, "synthetic", List.of()))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReadingRouteCatalogue(new RouteFile(1, "synthetic", Collections.nCopies(21, route())))).isInstanceOf(IllegalArgumentException.class);
        var same = route();
        assertThatThrownBy(() -> new ReadingRouteCatalogue(new RouteFile(1, "synthetic", List.of(same, same)))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rejectsDuplicateStepsUnknownBasisAndInvalidReferences() {
        var valid = route();
        var repeated = new RouteDefinition(valid.id(), valid.title(), valid.category(), valid.entityIds(), valid.summary(), valid.orderBasis(), valid.orderExplanation(),
                valid.sourceIds(), List.of(valid.steps().getFirst(), valid.steps().getFirst()));
        assertInvalid(repeated);
        assertInvalid(new RouteDefinition(valid.id(), valid.title(), valid.category(), valid.entityIds(), valid.summary(), "official_timeline", valid.orderExplanation(), valid.sourceIds(), valid.steps()));
        assertInvalid(new RouteDefinition(valid.id(), valid.title(), "invalid", valid.entityIds(), valid.summary(), valid.orderBasis(), valid.orderExplanation(), valid.sourceIds(), valid.steps()));
        assertInvalid(new RouteDefinition(valid.id(), valid.title(), valid.category(), valid.entityIds(), valid.summary(), valid.orderBasis(), valid.orderExplanation(), List.of(), valid.steps()));
        assertInvalid(new RouteDefinition("../file", valid.title(), valid.category(), valid.entityIds(), valid.summary(), valid.orderBasis(), valid.orderExplanation(), valid.sourceIds(), valid.steps()));
    }

    @Test void freezesListsAndKeepsStableRouteOrder() {
        var entityIds = new ArrayList<>(List.of("test-entity"));
        var valid = route();
        var mutable = new RouteDefinition(valid.id(), valid.title(), valid.category(), entityIds, valid.summary(), valid.orderBasis(), valid.orderExplanation(), valid.sourceIds(), valid.steps());
        var registry = new ReadingRouteCatalogue(new RouteFile(1, "synthetic", List.of(mutable)));
        entityIds.clear();
        assertThat(registry.find("test-route").entityIds()).containsExactly("test-entity");
        assertThatThrownBy(() -> registry.find("test-route").steps().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void rejectsDuplicateJsonKeysTrailingDocumentsAndActualByteOverflow() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        byte[] valid = mapper.writeValueAsBytes(new RouteFile(1, "synthetic", List.of(route())));
        String repeated = new String(valid, StandardCharsets.UTF_8).replace("\"schemaVersion\":1", "\"schemaVersion\":1,\"schemaVersion\":1");
        assertThatThrownBy(() -> new ReadingRouteCatalogue(mapper, new ByteArrayResource(repeated.getBytes(StandardCharsets.UTF_8)))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ReadingRouteCatalogue(mapper, new ByteArrayResource((new String(valid, StandardCharsets.UTF_8) + " {}").getBytes(StandardCharsets.UTF_8)))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ReadingRouteCatalogue(mapper, new ByteArrayResource("测".repeat(90_000).getBytes(StandardCharsets.UTF_8)))).isInstanceOf(IllegalArgumentException.class);
    }

    private void assertInvalid(RouteDefinition route) {
        assertThatThrownBy(() -> new ReadingRouteCatalogue(new RouteFile(1, "synthetic", List.of(route)))).isInstanceOf(IllegalArgumentException.class);
    }
    private RouteDefinition route() {
        return new RouteDefinition("test-route", "Synthetic route", "40k", List.of("test-entity"), "Synthetic scope", "editorial", "Synthetic explicit order", List.of("test-source"),
                List.of(new RouteStepDefinition("test-one", "First test step", List.of("test-source")), new RouteStepDefinition("test-two", "Second test step", List.of("test-source"))));
    }
}
