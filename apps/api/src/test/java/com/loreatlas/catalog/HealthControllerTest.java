package com.loreatlas.catalog;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.Map;
import java.util.Properties;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.info.BuildProperties;

class HealthControllerTest {
    private final ApplicationAvailability availability=mock(ApplicationAvailability.class);
    private final DataSource dataSource=mock(DataSource.class);
    private final AgentStartupGate gate=mock(AgentStartupGate.class);
    private final Connection connection=mock(Connection.class);
    private final Statement statement=mock(Statement.class);
    private final ResultSet ping=mock(ResultSet.class), schema=mock(ResultSet.class);
    private HealthController health;

    @BeforeEach void setup() throws Exception {
        when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
        when(gate.status()).thenReturn("waiting");
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getNetworkTimeout()).thenReturn(9000);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT 1")).thenReturn(ping);
        when(statement.executeQuery(HealthController.CORE_SCHEMA)).thenReturn(schema);
        when(ping.next()).thenReturn(true); when(ping.getInt(1)).thenReturn(1);
        when(schema.next()).thenReturn(true);
        health=new HealthController(availability,dataSource,version("synthetic-build-42"),gate,true);
    }

    @Test void liveDoesNotConsultStartupDatabaseOrAgent() {
        var response=health.live();
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).isEqualTo(new HealthController.Status("ok","catalogue","synthetic-build-42",Map.of("process","up")));
        verifyNoInteractions(dataSource,availability,gate);
    }

    @Test void startupMustFinishBeforeAnyDatabaseProbe() {
        when(availability.getReadinessState()).thenReturn(ReadinessState.REFUSING_TRAFFIC);
        var response=health.ready();
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody().checks()).containsEntry("startup","starting")
                .containsEntry("database","not_checked").containsEntry("schema","not_checked");
        verifyNoInteractions(dataSource);
    }

    @Test void readyReportsAgentBarrierWithoutWaitingForItAndRestoresConnectionTimeout() throws Exception {
        var response=health.ready();
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().checks()).isEqualTo(Map.of("startup","ready","database","up","schema","ready",
                "backgroundWorker","enabled","agentStartup","waiting"));
        var ordered=inOrder(connection,statement);
        ordered.verify(connection).setNetworkTimeout(any(),eq(1500));
        ordered.verify(statement).setQueryTimeout(1);
        ordered.verify(statement).executeQuery("SELECT 1");
        ordered.verify(statement).executeQuery(HealthController.CORE_SCHEMA);
        ordered.verify(connection).setNetworkTimeout(any(),eq(9000));
        ordered.verify(connection).close();
        verify(gate,never()).readyToClaim();
    }

    @Test void disabledWorkerIsVisibleAndDoesNotMakeApiUnready() {
        when(gate.status()).thenReturn("disabled");
        health=new HealthController(availability,dataSource,version("synthetic-build-42"),gate,false);
        assertThat(health.ready().getBody().checks()).containsEntry("backgroundWorker","disabled").containsEntry("agentStartup","disabled");
        assertThat(health.ready().getStatusCode().value()).isEqualTo(200);
    }

    @Test void acquisitionFailureIsSanitizedAndLiveStillWorks() throws Exception {
        when(dataSource.getConnection()).thenThrow(new SQLException("jdbc:postgresql://secret-host/private?password=secret-diagnostic"));
        var response=health.ready();
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody().checks()).containsEntry("database","down").containsEntry("schema","not_checked");
        assertThat(new ObjectMapper().writeValueAsString(response.getBody())).doesNotContain("secret","jdbc:","SQLException","private");
        assertThat(health.live().getStatusCode().value()).isEqualTo(200);
    }

    @Test void PingFailureRestoresAndClosesTheConnection() throws Exception {
        when(statement.executeQuery("SELECT 1")).thenThrow(new SQLTimeoutException("secret-diagnostic"));
        assertThat(health.ready().getBody().checks()).containsEntry("database","down").containsEntry("schema","not_checked");
        verify(connection).setNetworkTimeout(any(),eq(9000)); verify(connection).close();
        verify(statement,never()).executeQuery(HealthController.CORE_SCHEMA);
    }

    @Test void absentCoreSchemaIsUnavailableWhileDatabaseAndLiveRemainUp() throws Exception {
        when(statement.executeQuery(HealthController.CORE_SCHEMA)).thenThrow(new SQLException("private missing table details"));
        var response=health.ready();
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody().checks()).containsEntry("database","up").containsEntry("schema","unavailable");
        assertThat(new ObjectMapper().writeValueAsString(response.getBody())).doesNotContain("private","table","SQLException");
        assertThat(health.live().getStatusCode().value()).isEqualTo(200);
        verify(connection).setNetworkTimeout(any(),eq(9000)); verify(connection).close();
    }

    @Test void missingCoordinationRowIsNotAReadySchema() throws Exception {
        when(schema.next()).thenReturn(false);
        assertThat(health.ready().getBody().checks()).containsEntry("database","up").containsEntry("schema","unavailable");
    }

    @Test void missingBuildMetadataIsHonestUnknown() {
        assertThat(version(null).value()).isEqualTo("unknown");
        assertThat(version(" ").value()).isEqualTo("unknown");
        health=new HealthController(availability,dataSource,version(null),gate,true);
        assertThat(health.live().getBody().version()).isEqualTo("unknown");
    }

    static BuildVersion version(String value) {
        var beans=new DefaultListableBeanFactory();
        if(value!=null) {
            var properties=new Properties(); properties.setProperty("version",value);
            beans.registerSingleton("buildProperties",new BuildProperties(properties));
        }
        return new BuildVersion(beans.getBeanProvider(BuildProperties.class));
    }
}
