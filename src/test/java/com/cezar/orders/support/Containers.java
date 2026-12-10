package com.cezar.orders.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@TestConfiguration(proxyBeanMethods = false)
public class Containers {

    // The same digests as compose.yaml (ImageVersionsTest checks), so the tests prove the versions the demo runs
    public static final String POSTGRES = "postgres:18-alpine@sha256:4239b4eefbca93fc6c8acc998198c6fdccfdf74d1c05f4aebf882998bdc01411";
    public static final String KAFKA = "apache/kafka:4.3.1@sha256:77e3df9054047a88b520d0cc46e16696d3b22022e1d580aeccd2632df6532837";

    /** With a digest, Testcontainers cannot tell by itself that the image is PostgreSQL. */
    public static DockerImageName postgresImage() {
        return DockerImageName.parse(POSTGRES).asCompatibleSubstituteFor("postgres");
    }

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer(postgresImage()).withUrlParam("reWriteBatchedInserts", "true");
    }

    @Bean
    @ServiceConnection
    KafkaContainer kafka() {
        return new KafkaContainer(DockerImageName.parse(KAFKA).asCompatibleSubstituteFor("apache/kafka"));
    }
}
