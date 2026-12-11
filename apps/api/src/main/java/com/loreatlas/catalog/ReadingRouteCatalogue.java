package com.loreatlas.catalog;

import static com.loreatlas.catalog.ReadingModels.*;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

/** Immutable, deployment-owned route definitions; catalogue bindings are checked at each read. */
@Component
public class ReadingRouteCatalogue {
    static final int MAX_BYTES = 256 * 1024;
    private final Map<String,RouteDefinition> routes;

    @Autowired public ReadingRouteCatalogue(ObjectMapper mapper,
            @Value("${catalogue.reading-routes-resource:classpath:catalogue/reading-routes.v1.json}") Resource resource) {
        this(read(mapper, resource));
    }

    ReadingRouteCatalogue(RouteFile file) {
        require(file != null && file.schemaVersion() == 1, "Invalid reading route schema");
        text(file.datasetVersion(), 100);
        require(file.routes() != null && !file.routes().isEmpty() && file.routes().size() <= 20, "Invalid reading route count");
        var checked = new TreeMap<String,RouteDefinition>();
        for (RouteDefinition route : file.routes()) {
            require(route != null, "Null reading route"); id(route.id()); text(route.title(), 200);
            require(DatasetValidator.CATEGORIES.contains(Objects.toString(route.category(), "")), "Invalid route category");
            text(route.summary(), 1200); text(route.orderExplanation(), 1200);
            require(Set.of("publisher_series", "publisher_collection", "editorial").contains(Objects.toString(route.orderBasis(), "")), "Invalid order basis");
            ids(route.entityIds(), 50, false); ids(route.sourceIds(), 100, true);
            require(route.steps() != null && route.steps().size() >= 2 && route.steps().size() <= 12, "A route needs two to twelve steps");
            var workIds = new HashSet<String>();
            var steps = new ArrayList<RouteStepDefinition>();
            for (RouteStepDefinition step : route.steps()) {
                require(step != null, "Null route step"); id(step.workId()); text(step.reason(), 1200); ids(step.evidenceIds(), 100, true);
                require(workIds.add(step.workId()), "Duplicate route work");
                steps.add(new RouteStepDefinition(step.workId(), step.reason(), List.copyOf(step.evidenceIds())));
            }
            RouteDefinition frozen = new RouteDefinition(route.id(), route.title(), route.category(), List.copyOf(route.entityIds()),
                    route.summary(), route.orderBasis(), route.orderExplanation(), List.copyOf(route.sourceIds()), List.copyOf(steps));
            require(checked.putIfAbsent(route.id(), frozen) == null, "Duplicate route ID");
        }
        routes = Collections.unmodifiableMap(checked);
    }

    Collection<RouteDefinition> all() { return routes.values(); }
    RouteDefinition find(String id) { return routes.get(id); }
    RouteDefinition requireRoute(String id) {
        BookshelfService.workId(id);
        RouteDefinition route = find(id);
        if (route == null) throw new ApiException(404, "ROUTE_NOT_FOUND", "Reading route not found");
        return route;
    }

    private static RouteFile read(ObjectMapper mapper, Resource resource) {
        try (var input = resource.getInputStream()) {
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            require(bytes.length <= MAX_BYTES, "Reading route resource exceeds 256 KiB");
            try (JsonParser parser = mapper.createParser(bytes)) {
                parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
                return mapper.readerFor(RouteFile.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(parser);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot load the packaged reading route definitions", e);
        }
    }

    private static void ids(List<String> values, int maximum, boolean nonempty) {
        require(values != null && values.size() <= maximum && (!nonempty || !values.isEmpty()), "Invalid route references");
        var seen = new HashSet<String>();
        for (String value : values) { id(value); require(seen.add(value), "Duplicate route reference"); }
    }
    private static void id(String value) { require(value != null && value.matches("[a-z0-9][a-z0-9-]{0,119}"), "Invalid route identifier"); }
    private static void text(String value, int maximum) {
        require(value != null && !value.isBlank() && value.length() <= maximum && value.chars().noneMatch(Character::isISOControl), "Invalid route text");
    }
    private static void require(boolean condition, String message) { if (!condition) throw new IllegalArgumentException(message); }
}
