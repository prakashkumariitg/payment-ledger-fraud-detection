package dev.prakash.ledger;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** Starts a real Postgres in Docker for tests: the same image as the local stack in 0-dev-platform. */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

	@Bean
	@ServiceConnection
	PostgreSQLContainer postgresContainer() {
		return new PostgreSQLContainer(
				DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));
	}

	/** Replaces the placeholder fraud check in every test context. Approves unless a test says otherwise. */
	@Bean
	@Primary
	ScriptedRiskDecider scriptedRiskDecider() {
		return new ScriptedRiskDecider();
	}

}
