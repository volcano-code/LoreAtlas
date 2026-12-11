package com.loreatlas.catalog;

import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class JsonConfiguration {
    @Bean Jackson2ObjectMapperBuilderCustomizer strictTextualValues() {
        // ALLOW_COERCION_OF_SCALARS alone does not reject number/boolean -> String.
        // Account credentials, review notes and catalogue fields require actual JSON strings.
        return builder -> builder.postConfigurer(mapper -> {
            var textual = mapper.coercionConfigFor(LogicalType.Textual);
            for (var shape : new CoercionInputShape[] { CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean })
                textual.setCoercion(shape, CoercionAction.Fail);
        });
    }
}
