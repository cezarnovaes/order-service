package com.cezar.orders.shared;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * A migration that runs outside a transaction (CREATE INDEX CONCURRENTLY) and fails is recorded as failed, and Flyway
 * then refuses to start until the record is removed. The migrations are written to be run again, so once the cause is
 * fixed one start with app.migration.repair-first removes the record and runs them. Off by default: repair also
 * accepts migration files that were edited after they ran, which must not happen unnoticed.
 */
@Configuration(proxyBeanMethods = false)
class MigrationConfig {

    @Bean
    FlywayMigrationStrategy migrationStrategy(@Value("${app.migration.repair-first}") boolean repairFirst) {
        return flyway -> {
            if (repairFirst) {
                flyway.repair();
            }
            flyway.migrate();
        };
    }
}
