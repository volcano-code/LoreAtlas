package com.loreatlas.catalog;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@ContextConfiguration(initializers=CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
class HealthIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired BuildProperties build;
    @Autowired DataSource dataSource;

    @Test void realMigratedDatabaseReadyUsesGeneratedBuildVersionAndExplicitWorkerState() throws Exception {
        assertThat(build.getVersion()).isNotBlank().isNotEqualTo("unknown");
        mvc.perform(get("/api/v1/health/ready")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.status").value("ok"))
                .andExpect(jsonPath("$.service").value("catalogue"))
                .andExpect(jsonPath("$.version").value(build.getVersion()))
                .andExpect(jsonPath("$.checks.startup").value("ready"))
                .andExpect(jsonPath("$.checks.database").value("up"))
                .andExpect(jsonPath("$.checks.schema").value("ready"))
                .andExpect(jsonPath("$.checks.backgroundWorker").value("disabled"))
                .andExpect(jsonPath("$.checks.agentStartup").value("disabled"));
        mvc.perform(get("/api/v1/health/live")).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(build.getVersion()))
                .andExpect(jsonPath("$.checks.process").value("up"));
    }

    @Test void oldHealthRemainsAvailableAndDefaultPoolHasBoundedAcquisition() throws Exception {
        mvc.perform(get("/api/v1/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ok"));
        HikariDataSource pool=dataSource.unwrap(HikariDataSource.class);
        assertThat(pool.getConnectionTimeout()).isEqualTo(2000);
        assertThat(pool.getValidationTimeout()).isEqualTo(1000);
    }
}
