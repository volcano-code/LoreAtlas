package com.loreatlas.catalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class SeedLoader implements ApplicationRunner {
    private static final Logger LOG=LoggerFactory.getLogger(SeedLoader.class);
    private final CatalogueService service; private final ObjectMapper mapper;
    private final boolean enabled; private final String path;
    public SeedLoader(CatalogueService service,ObjectMapper mapper,@Value("${catalogue.seed-enabled:true}") boolean enabled,
                      @Value("${catalogue.seed-path}") String path) { this.service=service; this.mapper=mapper; this.enabled=enabled; this.path=path; }
    @Override public void run(ApplicationArguments args) {
        if (!enabled) return;
        var initialized=service.initializeIfEmpty(this::readSeed);
        if (initialized.isEmpty()) {
            LOG.info("Catalogue already contains data; bootstrap seed skipped without changing administrator revisions");
        } else {
            var result=initialized.get();
            LOG.info("Empty catalogue initialized: version={}, importJob={}",result.datasetVersion(),result.jobId());
        }
    }
    private Models.Dataset readSeed() {
        Path seed=Path.of(path);
        if (!Files.isRegularFile(seed)) throw new IllegalStateException("Configured seed file is missing; set LOREATLAS_SEED_PATH or disable seeding explicitly");
        try {
            if (Files.size(seed)>2*1024*1024) throw new IllegalStateException("Seed exceeds 2 MiB");
            return mapper.readValue(seed.toFile(),Models.Dataset.class);
        } catch (IOException e) { throw new IllegalStateException("Cannot read or parse the configured bootstrap seed",e); }
    }
}
